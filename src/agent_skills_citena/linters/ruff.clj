(ns agent-skills-citena.linters.ruff
  "Pure Ruff linter fragment merger and deterministic `ruff.toml` emitter."
  (:require
   [citena.result :as result]
   [clojure.string :as string]))

(defn- key->str
  [k]
  (if (keyword? k) (name k) (str k)))

(defn- bare-toml-key?
  [s]
  (boolean (re-matches #"[A-Za-z0-9_-]+" s)))

(defn- escape-toml-string
  [s]
  (-> s
      (string/replace "\\" "\\\\")
      (string/replace "\"" "\\\"")
      (string/replace "\n" "\\n")
      (string/replace "\r" "\\r")
      (string/replace "\t" "\\t")))

(defn- format-toml-key
  [k]
  (let [s (key->str k)]
    (if (bare-toml-key? s)
      s
      (str "\"" (escape-toml-string s) "\""))))

(defn- format-toml-value
  [v]
  (cond
    (string? v) (str "\"" (escape-toml-string v) "\"")
    (keyword? v) (str "\"" (escape-toml-string (name v)) "\"")
    (boolean? v) (if v "true" "false")
    (number? v) (str v)
    (sequential? v) (str "[" (string/join ", " (map format-toml-value v)) "]")
    (map? v) (str "{ "
                  (string/join ", "
                               (map (fn [[mk mv]]
                                      (str (format-toml-key mk) " = " (format-toml-value mv)))
                                    (sort-by (comp key->str key) v)))
                  " }")
    :else (str "\"" (escape-toml-string (str v)) "\"")))

(defn- merge-options-map
  [base incoming path]
  (reduce-kv
   (fn [acc k v]
     (let [ks (key->str k)]
       (if (contains? (:map acc) ks)
         (let [existing (get-in acc [:map ks])]
           (cond
             (= existing v) acc

             (and (map? existing) (map? v))
             (let [sub (merge-options-map {:map existing :errors []} v (conj path ks))]
               (-> acc
                   (assoc-in [:map ks] (:map sub))
                   (update :errors into (:errors sub))))

             :else
             (update acc :errors conj
                     (result/error :linters/conflict
                                   (str "Conflicting ruff option " (pr-str ks)
                                        ": " (pr-str existing) " vs " (pr-str v))
                                   (conj path ks)))))
         (assoc-in acc [:map ks] v))))
   base
   incoming))

(defn- merge-rules
  [rules]
  (let [init {:select #{}
              :ignore #{}
              :per-file-ignores {}
              :options {}
              :errors []}
        merged
        (reduce
         (fn [acc rule]
           (let [frag (:fragment rule)
                 opt-res (merge-options-map {:map (:options acc) :errors []}
                                            (or (:options frag) {})
                                            [:ruff :options])
                 next-pfi (reduce-kv
                           (fn [m glob codes]
                             (update m glob (fnil into #{}) codes))
                           (:per-file-ignores acc)
                           (or (:per_file_ignores frag) {}))]
             (-> acc
                 (update :select into (or (:select frag) []))
                 (update :ignore into (or (:ignore frag) []))
                 (assoc :per-file-ignores next-pfi)
                 (assoc :options (:map opt-res))
                 (update :errors into (:errors opt-res)))))
         init
         rules)
        overlap (sort (filter (:ignore merged) (:select merged)))
        overlap-errs (mapv (fn [code]
                             (result/error :linters/conflict
                                           (str "Conflicting ruff rule " (pr-str code)
                                                " present in both select and ignore")
                                           [:ruff :lint code]))
                           overlap)
        all-errs (into (:errors merged) overlap-errs)]
    (if (seq all-errs)
      (result/errors all-errs)
      (result/ok {:select (vec (sort (:select merged)))
                  :ignore (vec (sort (:ignore merged)))
                  :per-file-ignores (into (sorted-map)
                                          (map (fn [[glob codes]]
                                                 [glob (vec (sort codes))]))
                                          (:per-file-ignores merged))
                  :options (:options merged)}))))

(defn- render-ruff-toml
  [{:keys [select ignore per-file-ignores options]}]
  (let [sorted-opts (sort-by key options)
        top-scalars (filter (fn [[_ v]] (not (map? v))) sorted-opts)
        nested-tables (filter (fn [[_ v]] (map? v)) sorted-opts)
        top-block (when (seq top-scalars)
                    (string/join "\n"
                                 (map (fn [[k v]]
                                        (str (format-toml-key k) " = " (format-toml-value v)))
                                      top-scalars)))
        lint-lines (cond-> []
                     (seq select) (conj (str "select = " (format-toml-value select)))
                     (seq ignore) (conj (str "ignore = " (format-toml-value ignore))))
        lint-block (when (seq lint-lines)
                     (str "[lint]\n" (string/join "\n" lint-lines)))
        pfi-block (when (seq per-file-ignores)
                    (str "[lint.per-file-ignores]\n"
                         (string/join "\n"
                                      (map (fn [[glob codes]]
                                             (str (format-toml-key glob) " = " (format-toml-value codes)))
                                           per-file-ignores))))
        nested-blocks (map (fn [[tname tmap]]
                             (str "[" (format-toml-key tname) "]\n"
                                  (string/join "\n"
                                               (map (fn [[k v]]
                                                      (str (format-toml-key k) " = " (format-toml-value v)))
                                                    (sort-by (comp key->str key) tmap)))))
                           nested-tables)
        blocks (remove nil? (concat [top-block lint-block pfi-block] nested-blocks))]
    (if (seq blocks)
      (str (string/join "\n\n" blocks) "\n")
      "")))

(defn emit-files
  "Merges active `:ruff` `linter_rule` nodes deterministically and returns a
  `citena.result` holding `{\"ruff.toml\" toml-str}`."
  [rules _opts]
  (result/map-ok
   (merge-rules rules)
   (fn [merged]
     (sorted-map "ruff.toml" (render-ruff-toml merged)))))

(def target-spec
  "Data-driven target registry specification for `:ruff`."
  {:target :ruff
   :emit emit-files})
