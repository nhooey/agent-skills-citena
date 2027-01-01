(ns agent-skills-citena.linters-test
  (:require
   [agent-skills-citena.linters :as linters]
   [agent-skills-citena.schema :as schema]
   [citena.api :as citena]
   [citena.emit.markdown :as emit-md]
   [citena.result :as result]
   [citena.yaml :as yaml]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]))

(def ^:private sample-rules
  [{:kind :linter_rule
    :id "ruff-e501"
    :tool :ruff
    :rule_id "ruff.e501"
    :cost_class :fast
    :scope :file
    :autofix :none
    :tags ["style"]
    :skill_projection :omit
    :universal_enforcement true
    :fragment {:select ["E501" "SIM108"]
               :per_file_ignores {"tests/**" ["S101"]}
               :options {:line-length 100}}}
   {:kind :linter_rule
    :id "kondo-unused"
    :tool :clj-kondo
    :rule_id "clj-kondo.unused-binding"
    :cost_class :fast
    :scope :package
    :autofix :none
    :skill_projection :omit
    :universal_enforcement true
    :fragment {:linters {:unused-binding {:level :error}}}}
   {:kind :linter_rule
    :id "sc-quote"
    :tool :shellcheck
    :rule_id "shellcheck.sc2086"
    :cost_class :fast
    :scope :file
    :autofix :none
    :skill_projection :omit
    :universal_enforcement true
    :fragment {:enable ["quote-safe-variables"]
               :disable ["SC2034"]
               :severity :warning
               :dialect :bash
               :external_sources true}}
   {:kind :linter_rule
    :id "clippy-unwrap"
    :tool :clippy
    :rule_id "clippy.unwrap_used"
    :cost_class :medium
    :scope :package
    :autofix :none
    :skill_projection :rule_name
    :traces_to ["safety-01"]
    :fragment {:lints {"unwrap_used" :deny}
               :config {:cognitive-complexity-threshold 25}}}
   {:kind :linter_rule
    :id "statix-repeated"
    :tool :statix
    :rule_id "statix.w06"
    :cost_class :fast
    :scope :repo
    :autofix :safe
    :skill_projection :omit
    :universal_enforcement true
    :fragment {:disabled ["repeated_keys" "bool_comparison"]
               :ignore ["result" ".direnv"]}}
   {:kind :linter_rule
    :id "go-errcheck"
    :tool :golangci-lint
    :rule_id "golang.errcheck"
    :cost_class :fast
    :scope :package
    :autofix :none
    :skill_projection :omit
    :universal_enforcement true
    :fragment {:default :none
               :enable ["errcheck" "errorlint"]
               :settings {:errcheck {:check-type-assertions true}}
               :exclusions {:presets ["std-error-handling"]}
               :formatters {:enable ["gofumpt"]}}}])

(deftest norma-v1-check-fragments-emission-test
  (let [res (linters/emit-linter-files sample-rules {:skill-name "polyglot-hygiene"
                                                     :provenance-ref "provenance.yaml"})]
    (is (result/ok? res) (pr-str res))
    (let [files (:value res)]
      (testing "emits strictly linters/check-fragments.yaml with zero duplicate native configs"
        (is (= ["linters/check-fragments.yaml"] (vec (keys files)))))

      (testing "check-fragments.yaml conforms strictly to norma v1.0 schema without skill_projection"
        (let [raw-yaml (get files "linters/check-fragments.yaml")
              parsed-res (yaml/parse-string raw-yaml)]
          (is (result/ok? parsed-res) (pr-str parsed-res))
          (is (not (string/includes? raw-yaml "skill_projection")))
          (is (not (string/includes? raw-yaml "universal_enforcement")))
          (let [doc (:value parsed-res)]
            (is (result/ok? (schema/validate-norma-check-fragments doc)))
            (is (= "1.0" (get doc "schema_version")))
            (is (= "polyglot-hygiene" (get doc "catalog_id")))
            (is (= "provenance.yaml" (get doc "provenance_ref")))
            (is (= 6 (count (get doc "checks"))))
            (is (= ["clippy.unwrap_used"
                    "clj-kondo.unused-binding"
                    "golang.errcheck"
                    "ruff.e501"
                    "shellcheck.sc2086"
                    "statix.w06"]
                   (mapv #(get % "rule_id") (get doc "checks"))))))))))

(deftest conflict-detection-test
  (testing "fails fast on conflicting fragments for the same rule_id"
    (let [res (linters/emit-linter-files
               [{:kind :linter_rule :id "r1" :tool :ruff :rule_id "ruff.e501"
                 :skill_projection :rule_name
                 :fragment {:select ["E501"]}}
                {:kind :linter_rule :id "r2" :tool :ruff :rule_id "ruff.e501"
                 :skill_projection :rule_name
                 :fragment {:ignore ["E501"]}}])]
      (is (result/err? res))
      (is (= :linters/conflict (-> res :errors first :code))))))

(deftest skill-projection-modes-and-enforcement-calibration-test
  (let [ir {:schema_version 1
            :nodes [{:kind :section
                     :id "pure-linter-section"
                     :title "Auto-Enforced Formatting"
                     :children [{:kind :linter_rule
                                 :id "ruff-sim108"
                                 :tool :ruff
                                 :rule_id "ruff.sim108"
                                 :skill_projection :omit
                                 :universal_enforcement true
                                 :reasons [{:audience :maintainer
                                            :text "Handled automatically by ruff."}]
                                 :fragment {:select ["SIM108"]}}]}
                    {:kind :section
                     :id "safety-section"
                     :title "Safety Rules"
                     :children [{:kind :linter_rule
                                 :id "clippy-unwrap"
                                 :tool :clippy
                                 :rule_id "clippy.unwrap_used"
                                 :skill_projection :rule_name
                                 :fragment {:lints {"unwrap_used" :deny}}}
                                {:kind :linter_rule
                                 :id "sc-2086"
                                 :tool :shellcheck
                                 :rule_id "shellcheck.sc2086"
                                 :skill_projection :agent_reason
                                 :reasons [{:audience :agent
                                            :text "Always double-quote variable expansions in shell commands."}
                                           {:audience :maintainer
                                            :text "Prevents word splitting and globbing."}]
                                 :fragment {:enable ["quote-safe-variables"]}}]}]}]
    (testing "omit collapses empty parent headings, rule_name emits concise bullet, agent_reason omits raw codes"
      (let [res (citena/compose {:ir ir}
                                {:leaf-handlers (linters/leaf-handlers)
                                 :extension-keys schema/skill-extension-keys
                                 :include-agent-reasons? true})]
        (is (result/ok? res) (pr-str res))
        (let [md (emit-md/render (:value res))]
          (is (not (string/includes? md "Auto-Enforced Formatting")))
          (is (not (string/includes? md "ruff.sim108")))
          (is (string/includes? md "Safety Rules"))
          (is (string/includes? md "`clippy.unwrap_used`"))
          (is (string/includes? md "Always double-quote variable expansions in shell commands."))
          (is (not (string/includes? md "shellcheck.sc2086")))
          (is (not (string/includes? md "Prevents word splitting")))
          (is (= 1 (count (re-seq #"Always double-quote variable expansions" md))))
          (is (some #{"pure-linter-section"} (get-in res [:value :collapsed_ids]))))))

    (testing "fails validation when skill_projection :agent_reason has no :agent reason"
      (let [bad-ir {:schema_version 1
                    :nodes [{:kind :linter_rule
                             :id "bad-proj"
                             :tool :ruff
                             :rule_id "ruff.d100"
                             :skill_projection :agent_reason
                             :reasons [{:audience :maintainer :text "Only maintainer reason."}]
                             :fragment {:select ["D100"]}}]}
            res (linters/validate-linter-rules bad-ir)]
        (is (result/err? res))
        (is (= :linters/missing-agent-reason (-> res :errors first :code)))))

    (testing "default skill_projection is agent_reason and fails closed without an :agent reason"
      (let [default-missing {:schema_version 1
                             :nodes [{:kind :linter_rule
                                      :id "default-no-agent"
                                      :tool :ruff
                                      :rule_id "ruff.d101"
                                      :reasons [{:audience :maintainer :text "Only maintainer reason."}]
                                      :fragment {:select ["D101"]}}]}
            res (linters/validate-linter-rules default-missing)]
        (is (= :agent_reason (linters/default-skill-projection)))
        (is (result/err? res))
        (is (= :linters/missing-agent-reason (-> res :errors first :code)))))

    (testing "fails closed on static skill_projection :omit unless universal_enforcement or blocking enforcement proves it"
      (let [static-omit-ir {:schema_version 1
                            :nodes [{:kind :linter_rule
                                     :id "ruff-d102"
                                     :tool :ruff
                                     :rule_id "ruff.d102"
                                     :skill_projection :omit
                                     :fragment {:select ["D102"]}}]}
            blocking-enf {"schema_version" "1.0"
                          "targets" {}
                          "rule_summary" {"ruff.d102" {"highest_strength" "deterministic"
                                                       "enforced_buckets" ["local_vcs"]
                                                       "advisory_buckets" []
                                                       "wiring_status" "verified"
                                                       "fail_policy" "fail_closed"
                                                       "has_non_bypassable_anchor" true
                                                       "capability_gaps" []
                                                       "bypass_surfaces" []}}
                          "capability_gaps" []
                          "bypass_surfaces" []}
            advisory-enf {"schema_version" "1.0"
                          "targets" {}
                          "rule_summary" {"ruff.d102" {"highest_strength" "deterministic"
                                                       "enforced_buckets" []
                                                       "advisory_buckets" ["local_vcs"]
                                                       "wiring_status" "verified"
                                                       "fail_policy" "fail_closed"
                                                       "has_non_bypassable_anchor" false
                                                       "capability_gaps" []
                                                       "bypass_surfaces" []}}
                          "capability_gaps" []
                          "bypass_surfaces" []}
            res-unverified (linters/validate-linter-rules static-omit-ir)
            res-advisory (linters/validate-linter-rules static-omit-ir {:enforcement advisory-enf})
            res-blocking (linters/validate-linter-rules static-omit-ir {:enforcement blocking-enf})
            res-universal (linters/validate-linter-rules
                           (assoc-in static-omit-ir [:nodes 0 :universal_enforcement] true))]
        (is (result/err? res-unverified))
        (is (= :linters/unverified-omit (-> res-unverified :errors first :code)))
        (is (result/err? res-advisory))
        (is (= :linters/unverified-omit (-> res-advisory :errors first :code)))
        (is (result/ok? res-blocking))
        (is (result/ok? res-universal))))

    (testing "unverified/fail_open norma enforcement retains conceptual prose for :omit linter rules"
      (let [ir-off {:schema_version 1
                    :nodes [{:kind :linter_rule
                             :id "ruff-d100"
                             :tool :ruff
                             :rule_id "ruff.d100"
                             :skill_projection :omit
                             :universal_enforcement true
                             :reasons [{:audience :agent :text "Document every public Python module."}]
                             :fragment {:select ["D100"]}}]}
            unverified-enf {"schema_version" "1.0"
                            "targets" {}
                            "rule_summary" {"ruff.d100" {"highest_strength" "deterministic"
                                                         "enforced_buckets" ["in_loop"]
                                                         "advisory_buckets" []
                                                         "wiring_status" "unverified"
                                                         "fail_policy" "fail_closed"
                                                         "has_non_bypassable_anchor" false
                                                         "capability_gaps" []
                                                         "bypass_surfaces" []}}
                            "capability_gaps" []
                            "bypass_surfaces" []}
            res (citena/compose {:ir ir-off}
                                {:leaf-handlers (linters/leaf-handlers
                                                 {:enforcement unverified-enf})
                                 :extension-keys schema/skill-extension-keys})]
        (is (result/ok? res))
        (let [md (emit-md/render (:value res))]
          (is (string/includes? md "Document every public Python module."))
          (is (not (string/includes? md "ruff.d100"))))))))

(deftest effective-enforcement-for-view-model-test
  (testing "returns nil when neither active rules nor enforcement are provided"
    (is (nil? (linters/effective-enforcement-for-view-model [] nil))))

  (testing "synthesizes schema-valid norma v1.0 enforcement from check-fragments when --enforcement is omitted"
    (let [merged (linters/effective-enforcement-for-view-model sample-rules nil)]
      (is (result/ok? (schema/validate-norma-effective-enforcement merged)) (pr-str merged))
      (is (= "unverified" (get-in merged ["rule_summary" "ruff.e501" "wiring_status"])))
      (is (= "deterministic" (get-in merged ["rule_summary" "ruff.e501" "highest_strength"])))
      (is (= "fail_open" (get-in merged ["rule_summary" "ruff.e501" "fail_policy"])))
      (is (= ["safety-01"] (get-in merged ["rule_summary" "clippy.unwrap_used" "traces_to"])))
      (is (= 6 (count (get-in merged ["targets" "check_fragments" "periodic"]))))))

  (testing "preserves authoritative --enforcement entries while enriching tool metadata and traces_to"
    (let [enf {"schema_version" "1.0"
               "targets" {}
               "rule_summary" {"ruff.e501" {"highest_strength" "deterministic"
                                            "enforced_buckets" ["in_loop"]
                                            "advisory_buckets" []
                                            "wiring_status" "verified"
                                            "fail_policy" "fail_closed"
                                            "has_non_bypassable_anchor" true
                                            "capability_gaps" []
                                            "bypass_surfaces" []}
                               "clippy.unwrap_used" {"highest_strength" "deterministic"
                                                     "enforced_buckets" []
                                                     "advisory_buckets" ["periodic"]
                                                     "wiring_status" "unverified"
                                                     "fail_policy" "fail_open"
                                                     "has_non_bypassable_anchor" false
                                                     "capability_gaps" []
                                                     "bypass_surfaces" []}}
               "capability_gaps" []
               "bypass_surfaces" []}
          merged (linters/effective-enforcement-for-view-model sample-rules enf)]
      (is (result/ok? (schema/validate-norma-effective-enforcement merged)) (pr-str merged))
      (is (= "verified" (get-in merged ["rule_summary" "ruff.e501" "wiring_status"])))
      (is (= ["in_loop"] (get-in merged ["rule_summary" "ruff.e501" "enforced_buckets"])))
      (is (= "unverified" (get-in merged ["rule_summary" "clippy.unwrap_used" "wiring_status"])))
      (is (= ["safety-01"] (get-in merged ["rule_summary" "clippy.unwrap_used" "traces_to"])))
      (is (= "ruff" (get-in merged ["targets" "check_fragments" "in_loop" 0 "tool"])))
      (is (contains? (get merged "rule_summary") "shellcheck.sc2086")))))

(defspec check-fragments-order-invariance 30
  (prop/for-all [shuffled (gen/shuffle sample-rules)]
                (let [r1 (linters/emit-linter-files sample-rules {:skill-name "composed"})
                      r2 (linters/emit-linter-files shuffled {:skill-name "composed"})]
                  (and (result/ok? r1)
                       (result/ok? r2)
                       (= (:value r1) (:value r2))))))
