(ns agent-skills-citena.linters.clippy
  "Pure Clippy linter fragment merger splitting `lint_levels` (`clippy-lints.toml`
  and `clippy.flags`) from `config` thresholds (`clippy.toml`)."
  (:require
   [citena.result :as result]
   [clojure.string :as string]))

(def ^:private level->flag
  {:forbid "-F"
   :deny "-D"
   :warn "-W"
   :allow "-A"})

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

(defn- normalize-lint-name
  [lint-name]
  (let [s (key->str lint-name)]
    (if (string/starts-with? s "clippy::")
      (subs s (count "clippy::"))
      s)))

(defn- merge-strict-map
  [base incoming path label]
  (reduce-kv
   (fn [acc k v]
     (if (contains? (:map acc) k)
       (let [existing (get-in acc [:map k])]
         (if (= existing v)
           acc
           (update acc :errors conj
                   (result/error :linters/conflict
                                 (str "Conflicting clippy " label " for " (pr-str k)
                                      ": " (pr-str existing) " vs " (pr-str v))
                                 (conj path k)))))
       (assoc-in acc [:map k] v)))
   base
   incoming))

(defn- merge-rules
  [rules]
  (let [merged
        (reduce
         (fn [acc rule]
           (let [frag (:fragment rule)
                 levels-in (into {}
                                 (map (fn [[k v]]
                                        [(normalize-lint-name k) (if (keyword? v) v (keyword v))]))
                                 (or (:lint_levels frag) {}))
                 cfg-in (into {}
                              (map (fn [[k v]] [(key->str k) v]))
                              (or (:config frag) {}))
                 levels-res (merge-strict-map {:map (:lint-levels acc) :errors []}
                                              levels-in
                                              [:clippy :lint_levels]
                                              "lint level")
                 cfg-res (merge-strict-map {:map (:config acc) :errors []}
                                           cfg-in
                                           [:clippy :config]
                                           "config threshold")]
             {:lint-levels (:map levels-res)
              :config (:map cfg-res)
              :errors (-> (:errors acc)
                          (into (:errors levels-res))
                          (into (:errors cfg-res)))}))
         {:lint-levels {} :config {} :errors []}
         rules)]
    (if (seq (:errors merged))
      (result/errors (:errors merged))
      (result/ok {:lint-levels (into (sorted-map) (:lint-levels merged))
                  :config (into (sorted-map) (:config merged))}))))

(defn- render-clippy-lints-toml
  [lint-levels]
  (str "[lints.clippy]\n"
       (string/join "\n"
                    (map (fn [[lint level]]
                           (str (format-toml-key lint) " = " (format-toml-value (name level))))
                         lint-levels))
       "\n"))

(defn- render-clippy-flags
  [lint-levels]
  (str (string/join "\n"
                    (map (fn [[lint level]]
                           (str (get level->flag level "-W") " clippy::" lint))
                         lint-levels))
       "\n"))

(defn- render-clippy-toml
  [config]
  (str (string/join "\n"
                    (map (fn [[k v]]
                           (str (format-toml-key k) " = " (format-toml-value v)))
                         config))
       "\n"))

(defn emit-files
  "Merges active `:clippy` `linter_rule` nodes deterministically, splitting
  `lint_levels` (`clippy-lints.toml` + `clippy.flags`) from `config` thresholds
  (`clippy.toml`)."
  [rules _opts]
  (result/map-ok
   (merge-rules rules)
   (fn [{:keys [lint-levels config]}]
     (cond-> (sorted-map)
       (seq lint-levels)
       (assoc "clippy-lints.toml" (render-clippy-lints-toml lint-levels)
              "clippy.flags" (render-clippy-flags lint-levels))

       (seq config)
       (assoc "clippy.toml" (render-clippy-toml config))))))

(def target-spec
  "Data-driven target registry specification for `:clippy`."
  {:target :clippy
   :emit emit-files})
