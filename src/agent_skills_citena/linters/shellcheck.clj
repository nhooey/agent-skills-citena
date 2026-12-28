(ns agent-skills-citena.linters.shellcheck
  "Pure ShellCheck linter fragment merger emitting both `.shellcheckrc` and
  deterministic `shellcheck.flags`."
  (:require
   [citena.result :as result]
   [clojure.string :as string]))

(defn- merge-scalar
  [acc field incoming]
  (cond
    (nil? incoming) acc
    (nil? (get acc field)) (assoc acc field incoming)
    (= (get acc field) incoming) acc
    :else
    (update acc :errors conj
            (result/error :linters/conflict
                          (str "Conflicting shellcheck " (name field)
                               ": " (pr-str (get acc field))
                               " vs " (pr-str incoming))
                          [:shellcheck field]))))

(defn- merge-rules
  [rules]
  (let [init {:enable #{}
              :disable #{}
              :severity nil
              :shell nil
              :external_sources nil
              :errors []}
        merged
        (reduce
         (fn [acc rule]
           (let [frag (:fragment rule)]
             (-> acc
                 (update :enable into (or (:enable frag) []))
                 (update :disable into (or (:disable frag) []))
                 (merge-scalar :severity (:severity frag))
                 (merge-scalar :shell (:shell frag))
                 (merge-scalar :external_sources (:external_sources frag)))))
         init
         rules)
        overlap (sort (filter (:disable merged) (:enable merged)))
        overlap-errs (mapv (fn [code]
                             (result/error :linters/conflict
                                           (str "Conflicting shellcheck check " (pr-str code)
                                                " present in both enable and disable")
                                           [:shellcheck code]))
                           overlap)
        all-errs (into (:errors merged) overlap-errs)]
    (if (seq all-errs)
      (result/errors all-errs)
      (result/ok {:enable (vec (sort (:enable merged)))
                  :disable (vec (sort (:disable merged)))
                  :severity (:severity merged)
                  :shell (:shell merged)
                  :external_sources (:external_sources merged)}))))

(defn- render-shellcheckrc
  [{:keys [enable disable severity shell external_sources]}]
  (let [lines (cond-> []
                (some? shell) (conj (str "shell=" (name shell)))
                (some? severity) (conj (str "severity=" (name severity)))
                (some? external_sources) (conj (str "external-sources=" (if external_sources "true" "false")))
                (seq enable) (conj (str "enable=" (string/join "," enable)))
                (seq disable) (conj (str "disable=" (string/join "," disable))))]
    (if (seq lines)
      (str (string/join "\n" lines) "\n")
      "")))

(defn- render-shellcheck-flags
  [{:keys [enable disable severity shell external_sources]}]
  (let [lines (cond-> []
                (some? shell) (conj (str "--shell=" (name shell)))
                (some? severity) (conj (str "--severity=" (name severity)))
                (true? external_sources) (conj "--external-sources")
                (seq enable) (conj (str "--enable=" (string/join "," enable)))
                (seq disable) (conj (str "--exclude=" (string/join "," disable))))]
    (if (seq lines)
      (str (string/join "\n" lines) "\n")
      "")))

(defn emit-files
  "Merges active `:shellcheck` `linter_rule` nodes deterministically and returns
  a `citena.result` holding `{\".shellcheckrc\" ..., \"shellcheck.flags\" ...}`."
  [rules _opts]
  (result/map-ok
   (merge-rules rules)
   (fn [merged]
     (sorted-map ".shellcheckrc" (render-shellcheckrc merged)
                 "shellcheck.flags" (render-shellcheck-flags merged)))))

(def target-spec
  "Data-driven target registry specification for `:shellcheck`."
  {:target :shellcheck
   :emit emit-files})
