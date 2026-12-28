(ns agent-skills-citena.linters-test
  (:require
   [agent-skills-citena.linters :as linters]
   [agent-skills-citena.schema :as schema]
   [cheshire.core :as json]
   [citena.api :as citena]
   [citena.emit.markdown :as emit-md]
   [citena.result :as result]
   [citena.yaml :as yaml]
   [clojure.edn :as edn]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop])
  (:import
   (org.tomlj Toml)))

(defn- parse-toml!
  [toml-str]
  (let [parsed (Toml/parse ^String toml-str)]
    (is (not (.hasErrors parsed))
        (str "TOML parse errors: " (mapv str (.errors parsed)) "\n" toml-str))
    parsed))

(def ^:private sample-rules
  [{:kind :linter_rule
    :id "ruff-e501"
    :target :ruff
    :rule "E501"
    :cost_class :fast
    :scope :file
    :autofixable false
    :tags ["style"]
    :skill_projection :omit
    :fragment {:select ["E501" "SIM108"]
               :per_file_ignores {"tests/**" ["S101"]}
               :options {:line-length 100}}}
   {:kind :linter_rule
    :id "ruff-d100"
    :target :ruff
    :rule "D100"
    :cost_class :fast
    :scope :file
    :autofixable false
    :skill_projection :omit
    :fragment {:select ["D100"]
               :ignore ["E203"]}}
   {:kind :linter_rule
    :id "kondo-unused"
    :target :clj-kondo
    :rule "unused-binding"
    :cost_class :fast
    :scope :project
    :autofixable false
    :skill_projection :omit
    :fragment {:linters {:unused-binding {:level :error}
                         :unused-referred-var {:level :warning}}}}
   {:kind :linter_rule
    :id "sc-quote"
    :target :shellcheck
    :rule "SC2086"
    :cost_class :fast
    :scope :file
    :autofixable false
    :skill_projection :omit
    :fragment {:enable ["quote-safe-variables" "avoid-nullary-conditions"]
               :disable ["SC2034"]
               :severity :warning
               :shell :bash
               :external_sources true}}
   {:kind :linter_rule
    :id "clippy-unwrap"
    :target :clippy
    :rule "clippy::unwrap_used"
    :cost_class :medium
    :scope :project
    :autofixable false
    :skill_projection :rule_name
    :traces_to ["safety-01"]
    :fragment {:lint_levels {"unwrap_used" :deny
                             "expect_used" :warn}
               :config {:cognitive-complexity-threshold 25}}}
   {:kind :linter_rule
    :id "statix-repeated"
    :target :statix
    :rule "W06"
    :cost_class :fast
    :scope :workspace
    :autofixable true
    :skill_projection :omit
    :fragment {:disabled ["repeated_keys" "bool_comparison"]
               :ignore ["result" ".direnv"]}}
   {:kind :linter_rule
    :id "go-errcheck"
    :target :golangci-lint
    :rule "errcheck"
    :cost_class :fast
    :scope :project
    :autofixable false
    :skill_projection :omit
    :fragment {:default :none
               :enable ["errcheck" "errorlint"]
               :settings {:errcheck {:check-type-assertions true}}
               :exclusions_presets [:std-error-handling]
               :formatters_enable ["gofumpt"]
               :formatters_settings {:gofumpt {:extra-rules true}}}}
   {:kind :linter_rule
    :id "go-bodyclose"
    :target :golangci-lint
    :rule "bodyclose"
    :cost_class :fast
    :scope :project
    :autofixable false
    :skill_projection :omit
    :fragment {:default :none
               :enable ["bodyclose"]
               :disable ["depguard"]
               :settings {:errcheck {:check-blank true}}
               :exclusions_presets [:common-false-positives]
               :formatters_enable ["goimports"]}}])

(deftest phase1-targets-and-toml-validation-test
  (let [res (linters/emit-target-files sample-rules {:skill-name "polyglot-hygiene"})]
    (is (result/ok? res) (pr-str res))
    (let [files (:value res)]
      (testing "emits all Phase 1 pure-data config files plus check-fragments.json"
        (is (= ["linters/.golangci.yaml"
                "linters/.shellcheckrc"
                "linters/check-fragments.json"
                "linters/clippy-lints.toml"
                "linters/clippy.flags"
                "linters/clippy.toml"
                "linters/clj-kondo.edn"
                "linters/ruff.toml"
                "linters/shellcheck.flags"
                "linters/statix.toml"]
               (vec (keys files)))))

      (testing "validates ruff.toml with real org.tomlj parser"
        (let [parsed (parse-toml! (get files "linters/ruff.toml"))]
          (is (= 100 (.getLong parsed "line-length")))
          (is (= ["D100" "E501" "SIM108"] (vec (.toList (.getArray parsed "lint.select")))))
          (is (= ["E203"] (vec (.toList (.getArray parsed "lint.ignore")))))))

      (testing "validates clj-kondo.edn round-trip"
        (let [parsed (edn/read-string (get files "linters/clj-kondo.edn"))]
          (is (= :error (get-in parsed [:linters :unused-binding :level])))
          (is (= :warning (get-in parsed [:linters :unused-referred-var :level])))))

      (testing "validates .shellcheckrc and shellcheck.flags"
        (let [rc (get files "linters/.shellcheckrc")
              flags (get files "linters/shellcheck.flags")]
          (is (string/includes? rc "shell=bash"))
          (is (string/includes? rc "severity=warning"))
          (is (string/includes? rc "external-sources=true"))
          (is (string/includes? rc "enable=avoid-nullary-conditions,quote-safe-variables"))
          (is (string/includes? rc "disable=SC2034"))
          (is (string/includes? flags "--shell=bash"))
          (is (string/includes? flags "--severity=warning"))
          (is (string/includes? flags "--external-sources"))
          (is (string/includes? flags "--enable=avoid-nullary-conditions,quote-safe-variables"))
          (is (string/includes? flags "--exclude=SC2034"))))

      (testing "splits clippy lint_levels from config thresholds and validates both TOMLs"
        (let [lints-toml (parse-toml! (get files "linters/clippy-lints.toml"))
              cfg-toml (parse-toml! (get files "linters/clippy.toml"))
              flags (get files "linters/clippy.flags")]
          (is (= "deny" (.getString lints-toml "lints.clippy.unwrap_used")))
          (is (= "warn" (.getString lints-toml "lints.clippy.expect_used")))
          (is (= 25 (.getLong cfg-toml "cognitive-complexity-threshold")))
          (is (= "-W clippy::expect_used\n-D clippy::unwrap_used\n" flags))))

      (testing "validates statix.toml with real org.tomlj parser"
        (let [parsed (parse-toml! (get files "linters/statix.toml"))]
          (is (= ["bool_comparison" "repeated_keys"] (vec (.toList (.getArray parsed "disabled")))))
          (is (= [".direnv" "result"] (vec (.toList (.getArray parsed "ignore")))))))

      (testing "validates .golangci.yaml v2 round-trip via YAML 1.2 parser"
        (let [raw-yml (get files "linters/.golangci.yaml")
              parsed-res (yaml/parse-string raw-yml)]
          (is (result/ok? parsed-res) (pr-str parsed-res))
          (let [doc (:value parsed-res)]
            (is (= "2" (get doc "version")))
            (is (= "none" (get-in doc ["linters" "default"])))
            (is (= ["bodyclose" "errcheck" "errorlint"] (get-in doc ["linters" "enable"])))
            (is (= ["depguard"] (get-in doc ["linters" "disable"])))
            (is (= ["common-false-positives" "std-error-handling"]
                   (get-in doc ["linters" "exclusions" "presets"])))
            (is (= {"check-blank" true "check-type-assertions" true}
                   (get-in doc ["linters" "settings" "errcheck"])))
            (is (= ["gofumpt" "goimports"] (get-in doc ["formatters" "enable"])))
            (is (= {"extra-rules" true}
                   (get-in doc ["formatters" "settings" "gofumpt"]))))))

      (testing "validates neutral check-fragments.json against :skill/CheckFragments"
        (let [raw-json (get files "linters/check-fragments.json")
              decoded (schema/decode :skill/CheckFragments (json/parse-string raw-json))]
          (is (result/ok? (schema/validate :skill/CheckFragments decoded)))
          (is (= "polyglot-hygiene" (:skill_name decoded)))
          (is (= 8 (count (:fragments decoded)))))))))

(deftest conflict-detection-test
  (testing "fails fast on ruff select vs ignore conflict"
    (let [res (linters/emit-target-files
               [{:kind :linter_rule :id "r1" :target :ruff :rule "E501"
                 :fragment {:select ["E501"]}}
                {:kind :linter_rule :id "r2" :target :ruff :rule "E501-off"
                 :fragment {:ignore ["E501"]}}])]
      (is (result/err? res))
      (is (= :linters/conflict (-> res :errors first :code)))))

  (testing "fails fast on clippy conflicting lint levels and thresholds"
    (let [res (linters/emit-target-files
               [{:kind :linter_rule :id "c1" :target :clippy :rule "clippy::unwrap_used"
                 :fragment {:lint_levels {"unwrap_used" :deny}}}
                {:kind :linter_rule :id "c2" :target :clippy :rule "clippy::unwrap_used_warn"
                 :fragment {:lint_levels {"unwrap_used" :warn}}}])]
      (is (result/err? res))
      (is (= :linters/conflict (-> res :errors first :code)))))

  (testing "fails fast on clj-kondo conflicting linter level"
    (let [res (linters/emit-target-files
               [{:kind :linter_rule :id "k1" :target :clj-kondo :rule "unused-binding"
                 :fragment {:linters {:unused-binding {:level :error}}}}
                {:kind :linter_rule :id "k2" :target :clj-kondo :rule "unused-binding-warn"
                 :fragment {:linters {:unused-binding {:level :warning}}}}])]
      (is (result/err? res))
      (is (= :linters/conflict (-> res :errors first :code)))))

  (testing "fails fast on shellcheck enable vs disable conflict"
    (let [res (linters/emit-target-files
               [{:kind :linter_rule :id "s1" :target :shellcheck :rule "SC2086"
                 :fragment {:enable ["SC2086"]}}
                {:kind :linter_rule :id "s2" :target :shellcheck :rule "SC2086-off"
                 :fragment {:disable ["SC2086"]}}])]
      (is (result/err? res))
      (is (= :linters/conflict (-> res :errors first :code)))))

  (testing "fails fast on golangci-lint enable vs disable, default, and settings conflicts"
    (let [overlap-res (linters/emit-target-files
                       [{:kind :linter_rule :id "g1" :target :golangci-lint :rule "errcheck"
                         :fragment {:enable ["errcheck"]}}
                        {:kind :linter_rule :id "g2" :target :golangci-lint :rule "errcheck-off"
                         :fragment {:disable ["errcheck"]}}])
          default-res (linters/emit-target-files
                       [{:kind :linter_rule :id "g3" :target :golangci-lint :rule "errcheck"
                         :fragment {:default :none :enable ["errcheck"]}}
                        {:kind :linter_rule :id "g4" :target :golangci-lint :rule "govet"
                         :fragment {:default :standard :enable ["govet"]}}])
          setting-res (linters/emit-target-files
                       [{:kind :linter_rule :id "g5" :target :golangci-lint :rule "errcheck"
                         :fragment {:settings {:errcheck {:check-blank true}}}}
                        {:kind :linter_rule :id "g6" :target :golangci-lint :rule "errcheck-2"
                         :fragment {:settings {:errcheck {:check-blank false}}}}])
          fmt-res (linters/emit-target-files
                   [{:kind :linter_rule :id "g7" :target :golangci-lint :rule "gofumpt-1"
                     :fragment {:formatters_settings {:gofumpt {:extra-rules true}}}}
                    {:kind :linter_rule :id "g8" :target :golangci-lint :rule "gofumpt-2"
                     :fragment {:formatters_settings {:gofumpt {:extra-rules false}}}}])]
      (is (result/err? overlap-res))
      (is (= :linters/conflict (-> overlap-res :errors first :code)))
      (is (result/err? default-res))
      (is (= :linters/conflict (-> default-res :errors first :code)))
      (is (result/err? setting-res))
      (is (= :linters/conflict (-> setting-res :errors first :code)))
      (is (result/err? fmt-res))
      (is (= :linters/conflict (-> fmt-res :errors first :code))))))

(deftest skill-projection-modes-and-empty-heading-collapse-test
  (let [ir {:schema_version 1
            :nodes [{:kind :section
                     :id "pure-linter-section"
                     :title "Auto-Enforced Formatting"
                     :children [{:kind :linter_rule
                                 :id "ruff-sim108"
                                 :target :ruff
                                 :rule "SIM108"
                                 :skill_projection :omit
                                 :reasons [{:audience :maintainer
                                            :text "Handled automatically by ruff."}]
                                 :fragment {:select ["SIM108"]}}]}
                    {:kind :section
                     :id "safety-section"
                     :title "Safety Rules"
                     :children [{:kind :linter_rule
                                 :id "clippy-unwrap"
                                 :target :clippy
                                 :rule "clippy::unwrap_used"
                                 :skill_projection :rule_name
                                 :fragment {:lint_levels {"unwrap_used" :deny}}}
                                {:kind :linter_rule
                                 :id "sc-2086"
                                 :target :shellcheck
                                 :rule "SC2086"
                                 :skill_projection :agent_reason
                                 :reasons [{:audience :agent
                                            :text "Always double-quote variable expansions in shell commands."}
                                           {:audience :maintainer
                                            :text "Prevents word splitting and globbing."}]
                                 :fragment {:enable ["quote-safe-variables"]}}]}]}]
    (testing "omit collapses empty parent headings, rule_name emits concise bullet, agent_reason omits raw codes without duplication"
      (let [res (citena/compose {:ir ir}
                                {:leaf-handlers (linters/leaf-handlers)
                                 :extension-keys schema/skill-extension-keys
                                 :include-agent-reasons? true})]
        (is (result/ok? res) (pr-str res))
        (let [md (emit-md/render (:value res))]
          (is (not (string/includes? md "Auto-Enforced Formatting")))
          (is (not (string/includes? md "SIM108")))
          (is (string/includes? md "Safety Rules"))
          (is (string/includes? md "`clippy::unwrap_used`"))
          (is (string/includes? md "Always double-quote variable expansions in shell commands."))
          ;; No cryptic raw code leaked for :agent_reason projection.
          (is (not (string/includes? md "SC2086")))
          ;; No maintainer reason leaked.
          (is (not (string/includes? md "Prevents word splitting")))
          ;; Agent reason appears exactly once (no duplicate appending).
          (is (= 1 (count (re-seq #"Always double-quote variable expansions" md))))
          (is (some #{"pure-linter-section"} (get-in res [:value :collapsed_ids]))))))

    (testing "fails validation when skill_projection :agent_reason has no :agent reason"
      (let [bad-ir {:schema_version 1
                    :nodes [{:kind :linter_rule
                             :id "bad-proj"
                             :target :ruff
                             :rule "D100"
                             :skill_projection :agent_reason
                             :reasons [{:audience :maintainer :text "Only maintainer reason."}]
                             :fragment {:select ["D100"]}}]}
            res (linters/validate-linter-rules bad-ir)]
        (is (result/err? res))
        (is (= :linters/missing-agent-reason (-> res :errors first :code)))))

    (testing "enforcement :off retains conceptual prose for :omit linter rules with :agent reasons"
      (let [ir-off {:schema_version 1
                    :nodes [{:kind :linter_rule
                             :id "ruff-d100"
                             :target :ruff
                             :rule "D100"
                             :skill_projection :omit
                             :reasons [{:audience :agent :text "Document every public Python module."}]
                             :fragment {:select ["D100"]}}]}
            res (citena/compose {:ir ir-off}
                                {:leaf-handlers (linters/leaf-handlers
                                                 {:enforcement {"D100" :off}})
                                 :extension-keys schema/skill-extension-keys})]
        (is (result/ok? res))
        (let [md (emit-md/render (:value res))]
          (is (string/includes? md "Document every public Python module."))
          (is (not (string/includes? md "D100"))))))))

(deftest extra-linter-targets-and-hook-triggers-test
  (testing "supports registering custom targets via :extra-linter-targets without code changes"
    (let [opts {:extra-linter-targets
                {:eslint {:fragment-schema [:map {:closed true}
                                            [:rules [:map-of :citena/NonEmptyString [:enum :off :warn :error]]]]
                          :emit (fn [rules _opts]
                                  (let [merged (into (sorted-map) (mapcat #(get-in % [:fragment :rules]) rules))]
                                    (result/ok (sorted-map "eslint.json" (str (json/generate-string merged) "\n")))))}}}
          res (linters/emit-target-files
               [{:kind :linter_rule
                 :id "eslint-no-eval"
                 :target :eslint
                 :rule "no-eval"
                 :fragment {:rules {"no-eval" :error}}}]
               opts)]
      (is (result/ok? res) (pr-str res))
      (is (contains? (:value res) "linters/eslint.json"))
      (is (contains? (:value res) "linters/check-fragments.json"))))

  (testing "validates hook_triggers against closed target allowlist and rejects shell commands"
    (let [ok-res (linters/emit-hook-triggers [:ruff :clippy :ruff])
          bad-res (linters/validate-hook-triggers [:ruff "rm -rf /"])]
      (is (result/ok? ok-res))
      (is (= {"schema_version" 1 "targets" ["clippy" "ruff"]}
             (json/parse-string (:value ok-res))))
      (is (result/err? bad-res))
      (is (= :linters/invalid-hook-trigger (-> bad-res :errors first :code))))))

(defspec multi-skill-compose-order-invariance 30
  (prop/for-all [shuffled (gen/shuffle sample-rules)]
                (let [r1 (linters/compose-linter-fragments [sample-rules] {:skill-name "composed"})
                      r2 (linters/compose-linter-fragments [shuffled] {:skill-name "composed"})]
                  (and (result/ok? r1)
                       (result/ok? r2)
                       (= (:value r1) (:value r2))))))
