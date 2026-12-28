(ns agent-skills-citena.linters.clj-kondo
  "Pure clj-kondo linter fragment merger and deterministic `clj-kondo.edn`
  emitter."
  (:require
   [citena.result :as result]
   [clojure.pprint :as pprint]
   [clojure.string :as string]))

(defn- sort-key
  [k]
  (if (keyword? k)
    (if-let [ns-part (namespace k)]
      (str ":" ns-part "/" (name k))
      (str ":" (name k)))
    (pr-str k)))

(defn- canonicalize
  [v]
  (cond
    (map? v)
    (into (sorted-map-by #(compare (sort-key %1) (sort-key %2)))
          (map (fn [[k val]] [k (canonicalize val)]))
          v)

    (set? v)
    (into (sorted-set-by #(compare (sort-key %1) (sort-key %2)))
          (map canonicalize)
          v)

    (vector? v)
    (mapv canonicalize v)

    (sequential? v)
    (mapv canonicalize v)

    :else v))

(defn- deep-merge-strict
  [base incoming path]
  (reduce-kv
   (fn [acc k v]
     (if (contains? (:map acc) k)
       (let [existing (get-in acc [:map k])]
         (cond
           (= existing v) acc

           (and (map? existing) (map? v))
           (let [sub (deep-merge-strict {:map existing :errors []} v (conj path k))]
             (-> acc
                 (assoc-in [:map k] (:map sub))
                 (update :errors into (:errors sub))))

           :else
           (update acc :errors conj
                   (result/error :linters/conflict
                                 (str "Conflicting clj-kondo configuration at "
                                      (pr-str (conj path k))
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
                 linters-res (deep-merge-strict {:map (:linters acc) :errors []}
                                                (or (:linters frag) {})
                                                [:clj-kondo :linters])
                 config-res (deep-merge-strict {:map (:config acc) :errors []}
                                               (or (:config frag) {})
                                               [:clj-kondo :config])]
             {:linters (:map linters-res)
              :config (:map config-res)
              :errors (-> (:errors acc)
                          (into (:errors linters-res))
                          (into (:errors config-res)))}))
         {:linters {} :config {} :errors []}
         rules)]
    (if (seq (:errors merged))
      (result/errors (:errors merged))
      (let [combined (cond-> (:config merged)
                       (seq (:linters merged))
                       (assoc :linters (:linters merged)))]
        (result/ok (canonicalize combined))))))

(defn- render-edn
  [data]
  (let [raw (binding [*print-length* nil
                      *print-level* nil
                      *print-namespace-maps* false]
              (with-out-str (pprint/pprint data)))
        trimmed (string/trimr raw)]
    (str trimmed "\n")))

(defn emit-files
  "Merges active `:clj-kondo` `linter_rule` nodes deterministically and returns
  a `citena.result` holding `{\"clj-kondo.edn\" edn-str}`."
  [rules _opts]
  (result/map-ok
   (merge-rules rules)
   (fn [merged]
     (sorted-map "clj-kondo.edn" (render-edn merged)))))

(def target-spec
  "Data-driven target registry specification for `:clj-kondo`."
  {:target :clj-kondo
   :emit emit-files})
