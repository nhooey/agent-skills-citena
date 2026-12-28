(ns agent-skills-citena.profiles-test
  (:require
   [agent-skills-citena.linters :as linters]
   [agent-skills-citena.profiles :as profiles]
   [agent-skills-citena.schema :as schema]
   [citena.api :as citena]
   [citena.emit.markdown :as emit-md]
   [citena.result :as result]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]))

(def ^:private sample-profile-defs
  {"frontier" {:description "Frontier tier" :default_mode :full}
   "small" {:description "Small tier" :default_mode :full}
   "legacy" {:description "Legacy tier" :default_mode :full}})

(def ^:private sample-ir
  {:schema_version 1
   :nodes
   [{:kind :section
     :id "error-handling"
     :title "Error Handling"
     :children
     [{:kind :prose
       :id "prefer-result"
       :body "Always return structured Result values instead of throwing exceptions: {{ref:doc-1}}."
       :cue "Return Result values: {{ref:doc-1}}."
       :profile_modes {"frontier" :cue
                       "small" :full
                       "legacy" :full}
       :citations [{:id "doc-1"
                    :source_id "style-guide"
                    :mode :transclude
                    :pinned_text "errors as values"}]}
      {:kind :prose
       :id "basic-syntax"
       :body "Keep parentheses balanced in every expression."
       :model_absorbed true
       :reasons [{:audience :maintainer
                  :text "Modern models never misbalance Lisp parens."}]}
      {:kind :prose
       :id "deprecated-pattern"
       :body "Use global mutable atoms for request state."
       :disposition :rejected
       :reasons [{:audience :maintainer
                  :text "Rejected because global mutable state breaks determinism."}]}
      {:kind :linter_rule
       :id "clippy-unwrap"
       :target :clippy
       :rule "clippy::unwrap_used"
       :skill_projection :omit
       :fragment {:lint_levels {"unwrap_used" :deny}}}]}
    {:kind :section
     :id "legacy-only-section"
     :title "Legacy Guidance"
     :profile_modes {"frontier" :omit
                     "small" :omit
                     "legacy" :full}
     :children
     [{:kind :prose
       :id "legacy-child"
       :body "Step-by-step walkthrough only needed for legacy models."}]}]})

(deftest default-profiles-and-validation-test
  (testing "loads default profile definitions from shipped defaults.yaml"
    (let [defs (profiles/default-profile-defs)]
      (is (= #{"frontier" "legacy" "small"} (set (keys defs))))
      (is (= :full (profiles/default-fidelity)))))

  (testing "accepts declared profiles, custom profiles, and built-in complete"
    (let [custom-defs (assoc sample-profile-defs "edge-nano" {:default_mode :cue})]
      (is (result/ok? (profiles/validate-profile-name "frontier" custom-defs)))
      (is (result/ok? (profiles/validate-profile-name "edge-nano" custom-defs)))
      (is (result/ok? (profiles/validate-profile-name "complete" custom-defs)))
      (let [bad (profiles/validate-profile-name "unknown-tier" custom-defs)]
        (is (result/err? bad))
        (is (= :profiles/unknown-profile (-> bad :errors first :code))))))

  (testing "rejects unknown profile names in node profile_modes and missing :cue"
    (let [unknown-ir (assoc-in sample-ir [:nodes 0 :children 0 :profile_modes "bogus"] :omit)
          res-unknown (profiles/apply-cue-prepass unknown-ir "frontier" {:profile-defs sample-profile-defs})
          missing-cue-ir (update-in sample-ir [:nodes 0 :children 0] dissoc :cue)
          res-missing (profiles/apply-cue-prepass missing-cue-ir "frontier" {:profile-defs sample-profile-defs})]
      (is (result/err? res-unknown))
      (is (= :profiles/unknown-profile (-> res-unknown :errors first :code)))
      (is (result/err? res-missing))
      (is (= :profiles/missing-cue (-> res-missing :errors first :code))))))

(deftest cue-prepass-interpolation-and-tier-pruning-test
  (let [excerpts {"doc-1" "errors as values"}
        sources {:schema_version 1
                 :sources {"style-guide" {:witness {:witness_id "w-style"
                                                    :kind :web_doc
                                                    :url "https://example.org/style"}
                                          :path "style.md"}}}
        compose-for
        (fn [profile-name]
          (let [pre (profiles/apply-cue-prepass sample-ir profile-name {:profile-defs sample-profile-defs})]
            (is (result/ok? pre))
            (let [res (citena/compose {:ir (:value pre)
                                       :sources sources}
                                      {:excerpts excerpts
                                       :leaf-handlers (linters/leaf-handlers)
                                       :extension-keys schema/skill-extension-keys
                                       :node-classifier (profiles/make-node-classifier
                                                         profile-name
                                                         {:profile-defs sample-profile-defs})
                                       :ctx {:profile profile-name
                                             :complete? (= "complete" profile-name)}})]
              (is (result/ok? res) (pr-str res))
              (:value res))))]
    (testing "frontier substitutes cue before {{ref:id}} interpolation, omits model_absorbed, and collapses empty sections"
      (let [ctx (compose-for "frontier")
            md (emit-md/render ctx)]
        (is (string/includes? md "Return Result values: errors as values."))
        (is (not (string/includes? md "Always return structured Result values")))
        (is (not (string/includes? md "Keep parentheses balanced")))
        (is (not (string/includes? md "Legacy Guidance")))
        (is (not (string/includes? md "Step-by-step walkthrough")))
        (is (not (string/includes? md "global mutable atoms")))
        ;; Every node retains provenance record even when omitted/rejected.
        (is (= #{"error-handling" "prefer-result" "basic-syntax"
                 "deprecated-pattern" "clippy-unwrap"
                 "legacy-only-section" "legacy-child"}
               (set (map :id (:records ctx)))))
        ;; model_absorbed is classified :omitted with maintainer reason, distinct from :rejected.
        (let [by-id (into {} (map (juxt :id identity)) (:records ctx))]
          (is (= :omitted (get-in by-id ["basic-syntax" :disposition])))
          (is (= :included (get-in by-id ["basic-syntax" :declared_disposition])))
          (is (string/includes? (get-in by-id ["basic-syntax" :classifier_reason :text]) "model_absorbed"))
          (is (= :rejected (get-in by-id ["deprecated-pattern" :disposition])))
          (is (= :omitted (get-in by-id ["legacy-child" :disposition]))))))

    (testing "legacy retains full prose and legacy-only section while still omitting model_absorbed"
      (let [ctx (compose-for "legacy")
            md (emit-md/render ctx)]
        (is (string/includes? md "Always return structured Result values"))
        (is (string/includes? md "Legacy Guidance"))
        (is (string/includes? md "Step-by-step walkthrough"))
        (is (not (string/includes? md "Keep parentheses balanced")))))

    (testing "complete handbook renders full prose including model_absorbed and linter explanations, excluding rejected"
      (let [ctx (compose-for "complete")
            md (emit-md/render ctx)]
        (is (string/includes? md "Always return structured Result values"))
        (is (string/includes? md "Keep parentheses balanced"))
        (is (string/includes? md "Legacy Guidance"))
        (is (string/includes? md "clippy::unwrap_used"))
        (is (not (string/includes? md "global mutable atoms")))))))

(deftest enforcement-overrides-test
  (let [ir {:schema_version 1
            :nodes [{:kind :prose
                     :id "rule-enforced"
                     :body "Long conceptual explanation of why unwrap is unsafe in library code."
                     :cue "Never call unwrap() in library code."}
                    {:kind :prose
                     :id "rule-periodic"
                     :body "Long conceptual explanation of periodic-only architectural rule."
                     :cue "Short cue for periodic rule."}]}
        pdefs {"frontier" {:default_mode :full}
               "small" {:default_mode :cue}}]
    (testing "flat rule_id -> effective_mode compresses inner-loop enforced rules and retains prose for off/periodic"
      (let [enf {"rule-enforced" :enforced
                 "rule-periodic" :periodic}
            pre-frontier (profiles/apply-cue-prepass ir "frontier" {:profile-defs pdefs :enforcement enf})
            pre-small (profiles/apply-cue-prepass ir "small" {:profile-defs pdefs :enforcement enf})]
        (is (result/ok? pre-frontier))
        (is (= "Never call unwrap() in library code."
               (get-in pre-frontier [:value :nodes 0 :body])))
        (is (= "Long conceptual explanation of periodic-only architectural rule."
               (get-in pre-frontier [:value :nodes 1 :body])))
        (is (result/ok? pre-small))
        (is (= "Long conceptual explanation of periodic-only architectural rule."
               (get-in pre-small [:value :nodes 1 :body])))))

    (testing "accepts structured :skill/EffectiveEnforcement documents"
      (let [enf-doc {:schema_version 1
                     :rules [{:target :clippy
                              :rule "clippy::unwrap_used"
                              :enforced true
                              :severity :error}
                             {:target :ruff
                              :rule "E501"
                              :enforced false
                              :severity :off}]}
            norm (profiles/normalize-enforcement enf-doc)]
        (is (profiles/enforcement-blocking? (get norm [:clippy "clippy::unwrap_used"])))
        (is (profiles/enforcement-non-blocking? (get norm [:ruff "E501"])))))))

(deftest profile-coverage-matrix-test
  (let [res (profiles/profile-coverage-matrix sample-ir {:profile-defs sample-profile-defs})]
    (is (result/ok? res))
    (let [{:keys [columns profiles rows] :as matrix} (:value res)
          by-id (into {} (map (juxt :id identity)) rows)
          md (profiles/render-coverage-matrix-markdown matrix)]
      (is (= ["complete" "legacy" "small" "frontier" "linters"] columns))
      (is (= ["legacy" "small" "frontier"] profiles))
      (is (= "full" (get-in by-id ["prefer-result" :complete])))
      (is (= "cue" (get-in by-id ["prefer-result" :profiles "frontier"])))
      (is (= "full" (get-in by-id ["prefer-result" :profiles "small"])))
      (is (= "full" (get-in by-id ["basic-syntax" :complete])))
      (is (= "omit (absorbed)" (get-in by-id ["basic-syntax" :profiles "frontier"])))
      (is (= "rejected" (get-in by-id ["deprecated-pattern" :complete])))
      (is (= "rejected" (get-in by-id ["deprecated-pattern" :profiles "frontier"])))
      (is (= "linter" (get-in by-id ["clippy-unwrap" :profiles "frontier"])))
      (is (= "linter (clippy)" (get-in by-id ["clippy-unwrap" :linters])))
      (is (= "omit" (get-in by-id ["legacy-child" :profiles "frontier"])))
      (is (= "full" (get-in by-id ["legacy-child" :profiles "legacy"])))
      (is (string/includes? md "## Profile coverage matrix"))
      (is (string/includes? md "| `basic-syntax` | full | omit (absorbed) | omit (absorbed) | omit (absorbed) | — |")))))

(defspec provenance-preservation-across-profiles 30
  (prop/for-all [mode-frontier (gen/elements [:full :cue :omit])
                 mode-small (gen/elements [:full :cue :omit])
                 absorbed? gen/boolean]
                (let [ir {:schema_version 1
                          :nodes [{:kind :prose
                                   :id "n1"
                                   :body "Full body text."
                                   :cue "Cue body text."
                                   :model_absorbed absorbed?
                                   :profile_modes {"frontier" mode-frontier
                                                   "small" mode-small}}]}
                      pdefs {"frontier" {:default_mode :full}
                             "small" {:default_mode :full}}
                      pre-f (profiles/apply-cue-prepass ir "frontier" {:profile-defs pdefs})
                      comp-f (citena/compose {:ir (:value pre-f)}
                                             {:extension-keys schema/skill-extension-keys
                                              :node-classifier (profiles/make-node-classifier
                                                                "frontier"
                                                                {:profile-defs pdefs})})
                      comp-c (citena/compose {:ir ir}
                                             {:extension-keys schema/skill-extension-keys
                                              :node-classifier (profiles/make-node-classifier
                                                                "complete"
                                                                {:profile-defs pdefs})})]
                  (and (result/ok? pre-f)
                       (result/ok? comp-f)
                       (result/ok? comp-c)
                       (= ["n1"] (mapv :id (get-in comp-f [:value :records])))
                       (= ["n1"] (mapv :id (get-in comp-c [:value :records])))
                       (= :included (get-in comp-c [:value :records 0 :disposition]))))))
