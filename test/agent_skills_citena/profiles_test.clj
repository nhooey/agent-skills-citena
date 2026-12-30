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
   "standard" {:description "Standard tier" :default_mode :full}
   "compact" {:description "Compact tier" :default_mode :full}})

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
                       "standard" :full
                       "compact" :full}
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
       :tool :clippy
       :rule_id "clippy.unwrap_used"
       :skill_projection :omit
       :fragment {:lints {"unwrap_used" :deny}}}]}
    {:kind :section
     :id "compact-only-section"
     :title "Compact Guidance"
     :profile_modes {"frontier" :omit
                     "standard" :omit
                     "compact" :full}
     :children
     [{:kind :prose
       :id "compact-child"
       :body "Step-by-step walkthrough only needed for compact models."}]}]})

(deftest default-profiles-and-validation-test
  (testing "loads default profile definitions from shipped defaults.yaml"
    (let [defs (profiles/default-profile-defs)]
      (is (= #{"frontier" "compact" "standard"} (set (keys defs))))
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
        (is (not (string/includes? md "Compact Guidance")))
        (is (not (string/includes? md "Step-by-step walkthrough")))
        (is (not (string/includes? md "global mutable atoms")))
        (is (= #{"error-handling" "prefer-result" "basic-syntax"
                 "deprecated-pattern" "clippy-unwrap"
                 "compact-only-section" "compact-child"}
               (set (map :id (:records ctx)))))
        (let [by-id (into {} (map (juxt :id identity)) (:records ctx))]
          (is (= :omitted (get-in by-id ["basic-syntax" :disposition])))
          (is (= :included (get-in by-id ["basic-syntax" :declared_disposition])))
          (is (string/includes? (get-in by-id ["basic-syntax" :classifier_reason :text]) "model_absorbed"))
          (is (= :rejected (get-in by-id ["deprecated-pattern" :disposition])))
          (is (= :omitted (get-in by-id ["compact-child" :disposition]))))))

    (testing "compact retains full prose and compact-only section while still omitting model_absorbed"
      (let [ctx (compose-for "compact")
            md (emit-md/render ctx)]
        (is (string/includes? md "Always return structured Result values"))
        (is (string/includes? md "Compact Guidance"))
        (is (string/includes? md "Step-by-step walkthrough"))
        (is (not (string/includes? md "Keep parentheses balanced")))))

    (testing "complete handbook renders full prose including model_absorbed and linter explanations, excluding rejected"
      (let [ctx (compose-for "complete")
            md (emit-md/render ctx)]
        (is (string/includes? md "Always return structured Result values"))
        (is (string/includes? md "Keep parentheses balanced"))
        (is (string/includes? md "Compact Guidance"))
        (is (string/includes? md "clippy.unwrap_used"))
        (is (not (string/includes? md "global mutable atoms")))))))

(deftest norma-v1-fail-closed-enforcement-overrides-test
  (let [ir {:schema_version 1
            :nodes [{:kind :prose
                     :id "rule.verified"
                     :body "Long conceptual explanation of verified deterministic rule."
                     :cue "Short cue for verified rule."}
                    {:kind :prose
                     :id "rule.unverified"
                     :body "Long conceptual explanation of unverified wiring rule."
                     :cue "Short cue for unverified rule."}
                    {:kind :prose
                     :id "rule.fail-open"
                     :body "Long conceptual explanation of fail-open rule."
                     :cue "Short cue for fail-open rule."}
                    {:kind :prose
                     :id "rule.periodic"
                     :body "Long conceptual explanation of periodic-only rule."
                     :cue "Short cue for periodic rule."}]}
        pdefs {"frontier" {:default_mode :full}
               "standard" {:default_mode :cue}}
        enf-doc {"schema_version" "1.0"
                 "targets" {}
                 "rule_summary"
                 {"rule.verified" {"highest_strength" "deterministic"
                                   "enforced_buckets" ["local_vcs"]
                                   "advisory_buckets" []
                                   "wiring_status" "verified"
                                   "fail_policy" "fail_closed"
                                   "has_non_bypassable_anchor" true
                                   "capability_gaps" []
                                   "bypass_surfaces" []}
                  "rule.unverified" {"highest_strength" "deterministic"
                                     "enforced_buckets" ["in_loop"]
                                     "advisory_buckets" []
                                     "wiring_status" "unverified"
                                     "fail_policy" "fail_closed"
                                     "has_non_bypassable_anchor" false
                                     "capability_gaps" []
                                     "bypass_surfaces" []}
                  "rule.fail-open" {"highest_strength" "deterministic"
                                    "enforced_buckets" ["in_loop"]
                                    "advisory_buckets" []
                                    "wiring_status" "verified"
                                    "fail_policy" "fail_open"
                                    "has_non_bypassable_anchor" false
                                    "capability_gaps" []
                                    "bypass_surfaces" []}
                  "rule.periodic" {"highest_strength" "deterministic"
                                   "enforced_buckets" []
                                   "advisory_buckets" ["periodic"]
                                   "wiring_status" "verified"
                                   "fail_policy" "fail_closed"
                                   "has_non_bypassable_anchor" false
                                   "capability_gaps" []
                                   "bypass_surfaces" []}}
                 "capability_gaps" []
                 "bypass_surfaces" []}]
    (testing "only verified + deterministic + fail_closed + active bucket rules compress to cue"
      (let [pre-frontier (profiles/apply-cue-prepass ir "frontier" {:profile-defs pdefs :enforcement enf-doc})
            pre-standard (profiles/apply-cue-prepass ir "standard" {:profile-defs pdefs :enforcement enf-doc})]
        (is (result/ok? pre-frontier))
        (is (= "Short cue for verified rule."
               (get-in pre-frontier [:value :nodes 0 :body])))
        (is (= "Long conceptual explanation of unverified wiring rule."
               (get-in pre-frontier [:value :nodes 1 :body])))
        (is (= "Long conceptual explanation of fail-open rule."
               (get-in pre-frontier [:value :nodes 2 :body])))
        (is (= "Long conceptual explanation of periodic-only rule."
               (get-in pre-frontier [:value :nodes 3 :body])))
        (is (result/ok? pre-standard))
        (is (= "Long conceptual explanation of periodic-only rule."
               (get-in pre-standard [:value :nodes 3 :body])))))))

(deftest profile-coverage-matrix-test
  (let [res (profiles/profile-coverage-matrix sample-ir {:profile-defs sample-profile-defs})]
    (is (result/ok? res))
    (let [{:keys [columns profiles rows] :as matrix} (:value res)
          by-id (into {} (map (juxt :id identity)) rows)
          md (profiles/render-coverage-matrix-markdown matrix)]
      (is (= ["complete" "compact" "standard" "frontier" "linters"] columns))
      (is (= ["compact" "standard" "frontier"] profiles))
      (is (= "full" (get-in by-id ["prefer-result" :complete])))
      (is (= "cue" (get-in by-id ["prefer-result" :profiles "frontier"])))
      (is (= "full" (get-in by-id ["prefer-result" :profiles "standard"])))
      (is (= "full" (get-in by-id ["basic-syntax" :complete])))
      (is (= "omit (absorbed)" (get-in by-id ["basic-syntax" :profiles "frontier"])))
      (is (= "rejected" (get-in by-id ["deprecated-pattern" :complete])))
      (is (= "rejected" (get-in by-id ["deprecated-pattern" :profiles "frontier"])))
      (is (= "linter" (get-in by-id ["clippy-unwrap" :profiles "frontier"])))
      (is (= "linter (clippy)" (get-in by-id ["clippy-unwrap" :linters])))
      (is (= "omit" (get-in by-id ["compact-child" :profiles "frontier"])))
      (is (= "full" (get-in by-id ["compact-child" :profiles "compact"])))
      (is (string/includes? md "## Profile coverage matrix"))
      (is (string/includes? md "| `basic-syntax` | full | omit (absorbed) | omit (absorbed) | omit (absorbed) | — |")))))

(defspec provenance-preservation-across-profiles 30
  (prop/for-all [mode-frontier (gen/elements [:full :cue :omit])
                 mode-standard (gen/elements [:full :cue :omit])
                 absorbed? gen/boolean]
                (let [ir {:schema_version 1
                          :nodes [{:kind :prose
                                   :id "n1"
                                   :body "Full body text."
                                   :cue "Cue body text."
                                   :model_absorbed absorbed?
                                   :profile_modes {"frontier" mode-frontier
                                                   "standard" mode-standard}}]}
                      pdefs {"frontier" {:default_mode :full}
                             "standard" {:default_mode :full}}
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
