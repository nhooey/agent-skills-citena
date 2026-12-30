(ns agent-skills-citena.schema-test
  (:require
   [agent-skills-citena.defaults :as defaults]
   [agent-skills-citena.schema :as schema]
   [cheshire.core :as json]
   [citena.result :as result]
   [citena.yaml :as yaml]
   [clojure.java.io :as io]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop])
  (:import
   (com.networknt.schema InputFormat SchemaRegistry SpecificationVersion)))

(defn- validate-draft-2020-12
  [schema-json instance-json]
  (let [registry (SchemaRegistry/withDefaultDialect SpecificationVersion/DRAFT_2020_12)
        compiled (.getSchema registry ^String schema-json InputFormat/JSON)]
    (.validate compiled ^String instance-json InputFormat/JSON)))

(defn- load-yaml-fixture
  [filename]
  (let [raw (slurp (io/file "test/fixtures/schemas" filename) :encoding "UTF-8")
        parsed (yaml/parse-string raw)]
    (is (result/ok? parsed) (str filename " should parse as valid YAML 1.2"))
    (:value parsed)))

(deftest defaults-loading-and-merge-test
  (testing "loads shipped defaults from resources/agent_skills_citena/defaults.yaml"
    (let [res (defaults/shipped-defaults)]
      (is (result/ok? res))
      (is (= "warn" (get-in res [:value :ablation :policy])))
      (is (= "agent_reason" (get-in res [:value :linter :default_skill_projection])))
      (is (= "check-fragments.yaml" (get-in res [:value :linter :check_fragments_filename])))
      (is (= "SKILL.md" (get-in res [:value :emit :skill_filename])))
      (is (= "handbook.md" (get-in res [:value :emit :handbook_filename])))
      (is (= "full" (get-in res [:value :profiles :default_fidelity])))
      (is (= #{:compact :standard :frontier}
             (set (keys (get-in res [:value :profiles :definitions])))))))

  (testing "merges maps recursively while replacing vectors whole"
    (let [res (defaults/resolve-config
               {"ablation" {"policy" "strict"}
                "linter" {"targets" ["ruff" "clippy"]}})]
      (is (result/ok? res))
      (is (= "strict" (get-in res [:value :ablation :policy])))
      (is (= 90 (get-in res [:value :ablation :max_age_days])))
      (is (= ["ruff" "clippy"] (get-in res [:value :linter :targets])))
      (is (= "linters" (get-in res [:value :linter :output_dir])))))

  (testing "rejects unknown keys and invalid enum overrides"
    (let [unknown-res (defaults/resolve-config {:unknown_section {:a 1}})
          bad-enum-res (defaults/resolve-config {:ablation {:policy "invalid"}})]
      (is (result/err? unknown-res))
      (is (= :defaults/unknown-key (-> unknown-res :errors first :code)))
      (is (result/err? bad-enum-res))
      (is (= :defaults/invalid-value (-> bad-enum-res :errors first :code)))))

  (testing "delegates core citena defaults to citena.defaults"
    (is (result/ok? (defaults/citena-defaults)))
    (let [res (defaults/resolve-citena-config {:drift {:strict false}})]
      (is (result/ok? res))
      (is (false? (get-in res [:value :drift :strict]))))))

(deftest skill-envelope-and-fidelity-ladder-test
  (let [base-skill {:schema_version 1
                    :frontmatter {:name "clojure-hygiene"
                                  :description "Pure core and strict schema discipline."
                                  :tags ["clojure"]
                                  :applies_to ["**/*.clj"]}
                    :profile_defs {"frontier" {:default_mode :full}
                                   "standard" {:default_mode :cue}
                                   "compact" {:default_mode :full}}
                    :nodes [{:kind :section
                             :id "core"
                             :title "Core Rules"
                             :children [{:kind :prose
                                         :id "pure-core"
                                         :body "Keep domain logic pure and push I/O to the edges."
                                         :cue "Keep core logic pure; push I/O to edges."
                                         :profile_modes {"frontier" :cue
                                                         "standard" :full}}
                                        {:kind :prose
                                         :id "basic-syntax"
                                         :body "Use balanced parentheses."
                                         :model_absorbed true}]}]}]
    (testing "accepts valid skill manifest and strips outer envelope cleanly"
      (is (result/ok? (schema/validate :skill/SkillManifest base-skill)))
      (let [{:keys [envelope ir]} (schema/strip-envelope base-skill)]
        (is (= #{:frontmatter :profile_defs} (set (keys envelope))))
        (is (not (contains? ir :frontmatter)))
        (is (not (contains? ir :profile_defs)))
        (is (= 1 (:schema_version ir)))))

    (testing "rejects unknown profile names in profile_modes with exact path"
      (let [bad (assoc-in base-skill [:nodes 0 :children 0 :profile_modes "unknown-tier"] :omit)
            res (schema/validate :skill/SkillManifest bad)]
        (is (result/err? res))
        (is (= :skill/unknown-profile (-> res :errors first :code)))
        (is (= [:nodes 0 :children 0 :profile_modes "unknown-tier"]
               (-> res :errors first :path)))))

    (testing "rejects :cue mode when node omits :cue string"
      (let [bad (update-in base-skill [:nodes 0 :children 0] dissoc :cue)
            res (schema/validate :skill/SkillManifest bad)]
        (is (result/err? res))
        (is (= :skill/missing-cue (-> res :errors first :code)))
        (is (= [:nodes 0 :children 0 :cue] (-> res :errors first :path)))))

    (testing "rejects removed hook_triggers and unknown closed-map keys"
      (is (result/err? (schema/validate :skill/SkillManifest
                                        (assoc base-skill :hook_triggers [:ruff]))))
      (is (result/err? (schema/validate :skill/SkillManifest
                                        (assoc-in base-skill [:frontmatter :extra] "nope")))))))

(deftest linter-rule-tools-and-extensibility-test
  (let [variants [{:kind :linter_rule
                   :id "ruff-e501"
                   :tool :ruff
                   :rule_id "ruff.e501"
                   :cost_class :fast
                   :scope :file
                   :autofix :none
                   :skill_projection :omit
                   :universal_enforcement true
                   :fragment {:select ["E501"]
                              :options {:line-length 100}}}
                  {:kind :linter_rule
                   :id "sc-2086"
                   :tool :shellcheck
                   :rule_id "shellcheck.sc2086"
                   :cost_class :fast
                   :scope :file
                   :autofix :none
                   :skill_projection :rule_name
                   :fragment {:enable ["quote-safe-variables"]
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
                   :skill_projection :agent_reason
                   :reasons [{:audience :agent :text "Return Result instead of panicking."}]
                   :fragment {:lints {"unwrap_used" :deny}
                              :config {:cognitive-complexity-threshold 25}}}
                  {:kind :linter_rule
                   :id "kondo-unused"
                   :tool :clj-kondo
                   :rule_id "clj-kondo.unused-binding"
                   :cost_class :fast
                   :scope :package
                   :autofix :none
                   :skill_projection :omit
                   :fragment {:linters {:unused-binding {:level :error}}}}
                  {:kind :linter_rule
                   :id "statix-eta"
                   :tool :statix
                   :rule_id "statix.w06"
                   :cost_class :fast
                   :scope :repo
                   :autofix :safe
                   :skill_projection :omit
                   :fragment {:disabled ["repeated_keys"]}}
                  {:kind :linter_rule
                   :id "go-errcheck"
                   :tool :golangci-lint
                   :rule_id "golang.errcheck"
                   :cost_class :fast
                   :scope :package
                   :autofix :none
                   :skill_projection :omit
                   :fragment {:default :none
                              :enable ["errcheck"]
                              :exclusions {:presets ["std-error-handling"]}
                              :formatters {:enable ["gofumpt"]}}}
                  {:kind :linter_rule
                   :id "rumdl-md013"
                   :tool :rumdl
                   :rule_id "rumdl.md013"
                   :fragment {:disable ["MD013"]}}
                  {:kind :linter_rule
                   :id "sg-no-eval"
                   :tool :ast-grep
                   :rule_id "ast-grep.no-eval"
                   :fragment {:language "javascript"
                              :rule {:pattern "eval($X)"}
                              :message "Avoid eval."}}
                  {:kind :linter_rule
                   :id "cg-no-rm-rf"
                   :tool :command-guard
                   :rule_id "command-guard.no-rm-rf"
                   :fragment {:parser :shell_ast
                              :deny_commands ["rm"]
                              :message "Do not run destructive rm."}}
                  {:kind :linter_rule
                   :id "rb-review"
                   :tool :rubric-bundle
                   :rule_id "rubric.arch"
                   :fragment {:rubric "Check pure core separation."}}]]
    (testing "accepts all 10 reconciled norma built-in tool variants"
      (doseq [v variants]
        (is (result/ok? (schema/validate :skill/LinterRuleNode v)) (pr-str v))))

    (testing "rejects mismatched fragment shape, unknown tools, legacy shellcheck :shell key, and missing cue"
      (is (result/err? (schema/validate :skill/LinterRuleNode
                                        (assoc (nth variants 2) :fragment {:select ["E501"]}))))
      (is (result/err? (schema/validate :skill/LinterRuleNode
                                        (assoc (nth variants 1) :fragment {:shell :bash}))))
      (is (result/err? (schema/validate :skill/LinterRuleNode
                                        {:kind :linter_rule
                                         :id "unknown"
                                         :tool :eslint
                                         :rule_id "eslint.no-eval"
                                         :fragment {}})))
      (let [missing-cue (schema/validate :skill/LinterRuleNode
                                         (assoc (first variants)
                                                :profile_modes {"frontier" :cue}))]
        (is (result/err? missing-cue))
        (is (= :skill/missing-cue (-> missing-cue :errors first :code)))))

    (testing "allows callers to register additional typed tools explicitly via opts"
      (let [opts {:extra-linter-targets
                  {:eslint [:map {:closed true}
                            [:rules [:map-of :citena/NonEmptyString [:enum :off :warn :error]]]]}}
            custom-rule {:kind :linter_rule
                         :id "eslint-no-eval"
                         :tool :eslint
                         :rule_id "eslint.no-eval"
                         :fragment {:rules {"no-eval" :error}}}
            bad-custom (assoc custom-rule :fragment {:unknown true})]
        (is (result/ok? (schema/validate :skill/LinterRuleNode custom-rule opts)))
        (is (result/err? (schema/validate :skill/LinterRuleNode bad-custom opts)))))))

(deftest norma-effective-enforcement-fail-closed-test
  (testing "accepts valid norma v1.0 effective-enforcement document"
    (let [doc {"schema_version" "1.0"
               "targets" {}
               "rule_summary" {"ruff.e501" {"highest_strength" "deterministic"
                                            "enforced_buckets" ["in_loop"]
                                            "advisory_buckets" []
                                            "wiring_status" "verified"
                                            "fail_policy" "fail_closed"
                                            "has_non_bypassable_anchor" true
                                            "capability_gaps" []
                                            "bypass_surfaces" []}}
               "capability_gaps" []
               "bypass_surfaces" []}]
      (is (result/ok? (schema/validate-norma-effective-enforcement doc)))
      (is (result/err? (schema/validate-norma-effective-enforcement
                        (update-in doc ["rule_summary" "ruff.e501"] dissoc "advisory_buckets"))))))

  (testing "rejects legacy v1 rules[] format and flat maps fail-closed"
    (is (result/err? (schema/validate-norma-effective-enforcement
                      {"schema_version" 1 "rules" []})))
    (is (result/err? (schema/validate-norma-effective-enforcement
                      {"ruff.e501" "off"})))))

(deftest exported-json-schemas-and-fixtures-test
  (let [exported (schema/export-json-schemas)]
    (testing "exports canonical Draft 2020-12 skill-owned schema files with zero remote $id or /nix/store paths"
      (is (= ["ablation-details.schema.json"
              "linter-rule.schema.json"
              "skill.schema.json"]
             (vec (keys exported))))
      (doseq [[filename content] exported]
        (let [parsed (json/parse-string content)]
          (is (string/ends-with? content "\n") filename)
          (is (= "https://json-schema.org/draft/2020-12/schema" (get parsed "$schema")) filename)
          (is (not (contains? parsed "definitions")) filename)
          (is (nil? (re-find #"#/definitions/" content)) filename)
          (is (nil? (re-find #"\"\$id\"\s*:\s*\"https?://" content)) filename)
          (is (not (string/includes? content "/nix/store")) filename))))

    (testing "validates all valid and invalid YAML fixtures with Draft 2020-12 validator and Malli"
      (doseq [[base schema-key] [["ablation-details" :skill/AblationDetails]
                                 ["linter-rule" :skill/LinterRuleNode]
                                 ["skill" :skill/SkillManifest]]]
        (let [schema-str (get exported (str base ".schema.json"))
              valid-data (load-yaml-fixture (str base ".valid.yaml"))
              invalid-data (load-yaml-fixture (str base ".invalid.yaml"))
              decoded-valid (schema/decode schema-key valid-data)]
          (is (empty? (validate-draft-2020-12 schema-str (json/generate-string valid-data)))
              (str base ".valid.yaml should pass JSON Schema"))
          (is (seq (validate-draft-2020-12 schema-str (json/generate-string invalid-data)))
              (str base ".invalid.yaml should fail JSON Schema"))
          (is (result/ok? (schema/validate schema-key decoded-valid))
              (str base ".valid.yaml should pass Malli validation")))))))

(def ^:private gen-rule-id
  (gen/fmap (fn [[head tail]] (apply str head tail))
            (gen/tuple (gen/elements (seq "abcdefghijklmnopqrstuvwxyz"))
                       (gen/vector (gen/elements (seq "abcdefghijklmnopqrstuvwxyz0123456789._-")) 1 12))))

(def ^:private gen-unit-double
  (gen/double* {:min 0.0 :max 1.0 :NaN? false :infinite? false}))

(defspec ablation-details-json-round-trip 50
  (prop/for-all [profile gen-rule-id
                 model-id gen-rule-id
                 trials-k (gen/choose 1 20)
                 w-at-k gen-unit-double
                 w-pow-k gen-unit-double
                 wo-at-k gen-unit-double
                 wo-pow-k gen-unit-double
                 token-delta (gen/choose -5000 5000)
                 grader (gen/elements [:deterministic :rubric :human :hybrid])]
                (let [record {:profile profile
                              :model_id model-id
                              :trials_k trials-k
                              :with_skill {:pass_at_k w-at-k :pass_pow_k w-pow-k}
                              :without_skill {:pass_at_k wo-at-k :pass_pow_k wo-pow-k}
                              :token_delta token-delta
                              :grader_kind grader}
                      round-tripped (-> record
                                        json/generate-string
                                        json/parse-string
                                        (->> (schema/decode :skill/AblationDetails)))]
                  (and (result/ok? (schema/validate :skill/AblationDetails record))
                       (result/ok? (schema/validate :skill/AblationDetails round-tripped))
                       (= record round-tripped)))))

(defspec linter-rule-round-trip-across-builtin-tools 40
  (prop/for-all [id gen-rule-id
                 rule-id gen-rule-id
                 tool (gen/elements schema/builtin-tools)
                 projection (gen/elements [:omit :rule_name :agent_reason])]
                (let [fragment (case tool
                                 :ruff {:select ["E501"]}
                                 :shellcheck {:enable ["quote-safe-variables"] :dialect :bash}
                                 :clippy {:lints {"unwrap_used" :deny}}
                                 :clj-kondo {:linters {:unused-binding {:level :error}}}
                                 :statix {:disabled ["bool_comparison"]}
                                 :golangci-lint {:default :none :enable ["errcheck"]}
                                 :rumdl {:disable ["MD013"]}
                                 :ast-grep {:language "go" :rule {:pattern "panic($X)"} :message "Avoid panic."}
                                 :command-guard {:parser :shell_ast :deny_commands ["rm"] :message "No rm."}
                                 :rubric-bundle {:rubric "Review architecture."})
                      node {:kind :linter_rule
                            :id id
                            :tool tool
                            :rule_id rule-id
                            :skill_projection projection
                            :fragment fragment}
                      round-tripped (-> node
                                        json/generate-string
                                        json/parse-string
                                        (->> (schema/decode :skill/LinterRuleNode)))]
                  (and (result/ok? (schema/validate :skill/LinterRuleNode node))
                       (result/ok? (schema/validate :skill/LinterRuleNode round-tripped))
                       (= tool (:tool round-tripped))
                       (= projection (:skill_projection round-tripped))))))
