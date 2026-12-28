(ns agent-skills-citena.linters.statix
  "Pure Statix linter fragment merger and deterministic `statix.toml` emitter."
  (:require
   [citena.result :as result]
   [clojure.string :as string]))

(defn- escape-toml-string
  [s]
  (-> s
      (string/replace "\\" "\\\\")
      (string/replace "\"" "\\\"")
      (string/replace "\n" "\\n")
      (string/replace "\r" "\\r")
      (string/replace "\t" "\\t")))

(defn- format-toml-string-array
  [xs]
  (str "["
       (string/join ", " (map #(str "\"" (escape-toml-string %) "\"") xs))
       "]"))

(defn- merge-rules
  [rules]
  (let [merged (reduce (fn [acc rule]
                         (let [frag (:fragment rule)]
                           (-> acc
                               (update :disabled into (or (:disabled frag) []))
                               (update :ignore into (or (:ignore frag) [])))))
                       {:disabled #{} :ignore #{}}
                       rules)]
    (result/ok {:disabled (vec (sort (:disabled merged)))
                :ignore (vec (sort (:ignore merged)))})))

(defn- render-statix-toml
  [{:keys [disabled ignore]}]
  (let [lines (cond-> []
                (seq disabled) (conj (str "disabled = " (format-toml-string-array disabled)))
                (seq ignore) (conj (str "ignore = " (format-toml-string-array ignore))))]
    (if (seq lines)
      (str (string/join "\n" lines) "\n")
      "")))

(defn emit-files
  "Merges active `:statix` `linter_rule` nodes deterministically and returns a
  `citena.result` holding `{\"statix.toml\" toml-str}`."
  [rules _opts]
  (result/map-ok
   (merge-rules rules)
   (fn [merged]
     (sorted-map "statix.toml" (render-statix-toml merged)))))

(def target-spec
  "Data-driven target registry specification for `:statix`."
  {:target :statix
   :emit emit-files})
