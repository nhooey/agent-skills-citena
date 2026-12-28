(ns agent-skills-citena.api-test
  (:require
   [agent-skills-citena.api :as api]
   [cheshire.core :as json]
   [citena.api :as citena-api]
   [citena.hash :as hash]
   [citena.result :as result]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]))

(def ^:private rust-doc-content
  (str "# Error Handling\n\n"
       "Return Result values instead of calling unwrap in production code.\n\n"
       "## Clippy\n\n"
       "Enable clippy::unwrap_used as deny in workspace lints.\n"))

(def ^:private drifted-rust-doc
  (str "# Error Handling\n\n"
       "Always return Result values and avoid unwrap in production binaries.\n\n"
       "## Clippy\n\n"
       "Enable clippy::unwrap_used as deny in workspace lints.\n"))

(defn- pin-citation
  [source-id doc-text exact-text]
  (let [res (citena-api/pin doc-text
                            {:source_id source-id
                             :mode :cite
                             :path "docs/errors.md"
                             :span {:exact exact-text
                                    :match_mode :raw_markdown}})]
    (is (result/ok? res) (pr-str res))
    (:citation (:value res))))

(defn- sample-sources
  [& {:keys [private?]}]
  {:schema_version 1
   :sources {"rust-guide"
             {:witness (if private?
                         {:witness_id "w-private-guide"
                          :kind :local_file
                          :path "/Users/secret/internal/errors.md"
                          :private true
                          :visibility :private}
                         {:witness_id "w-rust-guide"
                          :kind :git_span
                          :repo "https://example.invalid/rust-guide"
                          :rev "0123456789abcdef"
                          :path "docs/errors.md"})
              :path "docs/errors.md"}}})

(defn- sample-ablation-ledger
  [skill-text]
  {:schema_version 1
   :ledger_id "ablation"
   :entries [{:id "ab-1"
              :subject "ablation"
              :observed_at "2026-03-01T12:00:00Z"
              :outcome :confirmed
              :max_age_days 90
              :artifact_hashes {"SKILL.md" (hash/sha256-string skill-text)}
              :details {:profile "frontier"
                        :model_id "claude-opus-4-6"
                        :trials_k 5
                        :with_skill {:pass_at_k 1.0 :pass_pow_k 0.85}
                        :without_skill {:pass_at_k 0.6 :pass_pow_k 0.25}
                        :token_delta 310
                        :grader_kind :deterministic}}]})

(defn- sample-manifest
  [cit-prose cit-linter]
  {:schema_version 1
   :frontmatter {:name "rust-safety"
                 :description "Enforce safe Rust error handling."
                 :tags ["rust"]
                 :applies_to ["**/*.rs"]}
   :profile_defs {"frontier" {:default_mode :full}
                  "small" {:default_mode :cue}}
   :hook_triggers [:clippy]
   :nodes [{:kind :section
            :id "error-handling"
            :title "Error Handling"
            :children [{:kind :prose
                        :id "avoid-unwrap"
                        :body "Return Result values instead of calling unwrap in production code."
                        :cue "Prefer Result propagation over unwrap()."
                        :profile_modes {"frontier" :cue
                                        "small" :full}
                        :verification_status :verified
                        :reasons [{:audience :agent
                                   :text "Use ? to propagate Result errors."}
                                  {:audience :maintainer
                                   :text "Pinned against rust-guide section 1."}]
                        :citations [cit-prose]}
                       {:kind :prose
                        :id "basic-borrow"
                        :body "Satisfy the borrow checker."
                        :model_absorbed true
                        :verification_status :unverified}
                       {:kind :linter_rule
                        :id "clippy-unwrap-used"
                        :target :clippy
                        :rule "clippy::unwrap_used"
                        :cost_class :fast
                        :scope :project
                        :autofixable false
                        :skill_projection :agent_reason
                        :verification_status :verified
                        :reasons [{:audience :agent
                                   :text "Avoid panicking on None or Err."}]
                        :fragment {:lint_levels {"unwrap_used" :deny}}
                        :citations [cit-linter]}]}]})

(defn- sample-project
  [& {:keys [private?]}]
  (let [cit-prose (pin-citation "rust-guide"
                                rust-doc-content
                                "Return Result values instead of calling unwrap in production code.")
        cit-linter (pin-citation "rust-guide"
                                 rust-doc-content
                                 "Enable clippy::unwrap_used as deny in workspace lints.")]
    {:skill (sample-manifest cit-prose cit-linter)
     :sources (sample-sources :private? private?)}))

(def ^:private fresh-store
  {"rust-guide" {"docs/errors.md" rust-doc-content}})

(def ^:private drifted-store
  {"rust-guide" {"docs/errors.md" drifted-rust-doc}})

(deftest load-skill-and-validation-test
  (testing "load-skill validates and pre-wires a skill project cleanly"
    (let [proj (sample-project)
          res (api/load-skill proj)]
      (is (result/ok? res) (pr-str res))
      (let [loaded (:value res)]
        (is (= "rust-safety" (get-in loaded [:envelope :frontmatter :name])))
        (is (contains? (:profile-defs loaded) "frontier"))
        (is (some? (:citena-loaded loaded)))
        ;; Loaded skill can be passed directly into downstream operations.
        (let [built (api/build loaded {:profile "frontier"})]
          (is (result/ok? built) (pr-str built))
          (is (contains? (get-in built [:value :files]) "SKILL.md"))))))

  (testing "load-skill rejects invalid manifests and missing :agent reason on :agent_reason projection"
    (let [bad-proj {:skill {:schema_version 1
                            :frontmatter {:name "bad" :description "Missing agent reason"}
                            :profile_defs {"frontier" {:default_mode :full}}
                            :nodes [{:kind :linter_rule
                                     :id "r1"
                                     :target :ruff
                                     :rule "E501"
                                     :skill_projection :agent_reason
                                     :fragment {:select ["E501"]}}]}}
          res (api/load-skill bad-proj)]
      (is (result/err? res))
      (is (some #(= :linters/missing-agent-reason (:code %)) (:errors res))))))

(deftest verify-prewired-linters-ablation-and-policy-checks-test
  (testing "verify succeeds on fresh sources with ablation_policy :warn"
    (let [proj (sample-project)
          res (api/verify proj {:source-store fresh-store
                                :as-of "2026-04-01T00:00:00Z"})]
      (is (result/ok? res) (pr-str res))
      (is (true? (:passed? (:value res))))
      (is (= 0 (:exit_code (:value res))))
      (is (= :warn (get-in res [:value :ablation :status])))))

  (testing "verify fails under --strict-ablation when ablation ledger is missing, and passes when fresh"
    (let [proj (sample-project)
          strict-fail (api/verify proj {:source-store fresh-store
                                        :strict-ablation? true
                                        :as-of "2026-04-01T00:00:00Z"})]
      (is (result/ok? strict-fail))
      (is (false? (:passed? (:value strict-fail))))
      (is (= 1 (:exit_code (:value strict-fail))))
      (let [built (api/build proj {:profile "frontier"})
            skill-md (get-in built [:value :files "SKILL.md"])
            proj-with-ablation (assoc proj :ablation-ledger (sample-ablation-ledger skill-md))
            strict-pass (api/verify proj-with-ablation
                                    {:source-store fresh-store
                                     :strict-ablation? true
                                     :compiled-skill skill-md
                                     :as-of "2026-04-01T00:00:00Z"})]
        (is (result/ok? strict-pass) (pr-str strict-pass))
        (is (true? (:passed? (:value strict-pass)))))))

  (testing "verify wires linters/validate-linter-rules as default :linter-check-fn"
    (let [bad-proj {:skill {:schema_version 1
                            :frontmatter {:name "bad-linter" :description "Missing agent reason"}
                            :profile_defs {"frontier" {:default_mode :full}}
                            :nodes [{:kind :linter_rule
                                     :id "r1"
                                     :target :ruff
                                     :rule "E501"
                                     :skill_projection :agent_reason
                                     :fragment {:select ["E501"]}}]}}
          res (api/verify bad-proj {:ablation-policy :off})]
      (is (result/ok? res) (pr-str res))
      (is (false? (:passed? (:value res))))
      (is (some #(= :linters/missing-agent-reason %) (:failures (:value res))))))

  (testing "verify forwards caller :policy-checks"
    (let [proj (sample-project)
          custom-check (fn [_graph _drift _ledgers _opts]
                         [{:code :policy/custom-rule
                           :severity :error
                           :message "Custom policy gate failed"
                           :path [:custom]}])
          res (api/verify proj {:source-store fresh-store
                                :ablation-policy :off
                                :policy-checks [custom-check]})]
      (is (result/ok? res) (pr-str res))
      (is (false? (:passed? (:value res))))
      (is (some #(= :policy/custom-rule %) (:failures (:value res)))))))

(deftest drift-and-recover-test
  (testing "drift detects quote-drift and recover proposes non-mutating candidates"
    (let [proj (sample-project)
          fresh (api/drift proj {:source-store fresh-store})
          drifted (api/drift proj {:source-store drifted-store})
          rec (api/recover proj {:source-store drifted-store})]
      (is (result/ok? fresh))
      (is (= 0 (get-in fresh [:value :summary :failed])))
      (is (result/ok? drifted))
      (is (pos? (get-in drifted [:value :summary :quote-drift])))
      (is (result/ok? rec) (pr-str rec))
      (is (false? (:mutated (:value rec))))
      (is (= 1 (count (:proposals (:value rec))))))))

(deftest compose-and-build-with-enforcement-and-projectors-test
  (testing "compose applies cue pre-pass and node classifier per profile"
    (let [proj (sample-project)
          frontier (api/compose proj {:profile "frontier"})
          small (api/compose proj {:profile "small"})
          complete (api/compose proj {:profile "complete"})]
      (is (result/ok? frontier) (pr-str frontier))
      (is (result/ok? small) (pr-str small))
      (is (result/ok? complete) (pr-str complete))
      (let [frontier-ids (set (map :id (filter :included? (:records (:value frontier)))))
            complete-ids (set (map :id (filter :included? (:records (:value complete)))))]
        (is (not (contains? frontier-ids "basic-borrow")))
        (is (contains? complete-ids "basic-borrow")))))

  (testing "build emits all standard artifacts, supports --all-profiles, --enforcement, and custom :projectors"
    (let [proj (sample-project)
          single (api/build proj {:profile "frontier"
                                  :enforcement {"clippy::unwrap_used" :off}
                                  :projectors [(fn [_ctx] {"extra/custom.txt" "hello\n"})]})]
      (is (result/ok? single) (pr-str single))
      (let [files (:files (:value single))]
        (is (contains? files "SKILL.md"))
        (is (contains? files "rationale.md"))
        (is (contains? files "provenance.json"))
        (is (contains? files "handbook.md"))
        (is (contains? files "linters/check-fragments.json"))
        (is (= "hello\n" (get files "extra/custom.txt")))))

    (let [proj (sample-project)
          all-res (api/build proj {:all-profiles true})]
      (is (result/ok? all-res) (pr-str all-res))
      (let [files (:files (:value all-res))]
        (is (contains? files "profiles/frontier/SKILL.md"))
        (is (contains? files "profiles/small/SKILL.md"))
        (is (contains? files "handbook.md"))
        (is (contains? files "rationale.md"))
        (is (contains? files "provenance.json"))))))

(deftest compose-linters-merge-and-conflict-test
  (let [skill-a {:schema_version 1
                 :frontmatter {:name "skill-a" :description "Skill A"}
                 :profile_defs {"frontier" {:default_mode :full}}
                 :nodes [{:kind :linter_rule
                          :id "ruff-e501"
                          :target :ruff
                          :rule "E501"
                          :fragment {:select ["E501"]}}]}
        skill-b {:schema_version 1
                 :frontmatter {:name "skill-b" :description "Skill B"}
                 :profile_defs {"frontier" {:default_mode :full}}
                 :nodes [{:kind :linter_rule
                          :id "ruff-f401"
                          :target :ruff
                          :rule "F401"
                          :fragment {:select ["F401"]}}]}
        skill-conflict {:schema_version 1
                        :frontmatter {:name "skill-c" :description "Skill C"}
                        :profile_defs {"frontier" {:default_mode :full}}
                        :nodes [{:kind :linter_rule
                                 :id "ruff-e501-conflict"
                                 :target :ruff
                                 :rule "E501"
                                 :fragment {:ignore ["E501"]}}]}]
    (testing "merges multi-skill linter rules deterministically regardless of input order"
      (let [ab (api/compose-linters [skill-a skill-b])
            ba (api/compose-linters [skill-b skill-a])]
        (is (result/ok? ab) (pr-str ab))
        (is (result/ok? ba) (pr-str ba))
        (is (= (:files (:value ab)) (:files (:value ba))))
        (is (contains? (:files (:value ab)) "linters/check-fragments.json"))
        (is (contains? (:files (:value ab)) "linters/ruff.toml"))))

    (testing "fails fast on conflicting rule fragments across skills"
      (let [res (api/compose-linters [skill-a skill-conflict])]
        (is (result/err? res))
        (is (some #(= :linters/conflict (:code %)) (:errors res)))))))

(deftest synth-plan-and-synth-lock-test
  (let [proj {:skill {:schema_version 1
                      :frontmatter {:name "synth-skill" :description "Skill with synthesis"}
                      :profile_defs {"frontier" {:default_mode :full}}
                      :nodes [{:kind :synthesize
                               :id "summary"
                               :prompt "Summarize the key rule."
                               :model "test-model"
                               :children [{:kind :prose
                                           :id "rule-1"
                                           :body "Always handle errors explicitly."}]}]}}
        plan-before (api/synth-plan proj)]
    (is (result/ok? plan-before) (pr-str plan-before))
    (is (false? (:up_to_date? (:value plan-before))))
    (let [locked (api/synth-lock proj {:synthesizer (fn [_payload] "Handle errors explicitly.")})]
      (is (result/ok? locked) (pr-str locked))
      (is (= ["summary"] (:updated_ids (:value locked))))
      (is (string? (:lock-json (:value locked))))
      (let [proj-locked (assoc proj :synth-lock-json (:lock-json (:value locked)))
            plan-after (api/synth-plan proj-locked)]
        (is (result/ok? plan-after) (pr-str plan-after))
        (is (true? (:up_to_date? (:value plan-after))))))))

(deftest provenance-pairs-and-export-schemas-test
  (testing "provenance and pairs respect :show-private redaction"
    (let [proj (sample-project :private? true)
          prov-redacted (api/provenance proj {:query :report})
          prov-shown (api/provenance proj {:query :report :show-private true})
          clusters (api/provenance proj {:query :clusters})
          pairs-redacted (api/pairs proj)
          pairs-shown (api/pairs proj {:show-private true})]
      (is (result/ok? prov-redacted) (pr-str prov-redacted))
      (is (result/ok? prov-shown) (pr-str prov-shown))
      (is (result/ok? clusters) (pr-str clusters))
      (is (not (string/includes? (:json (:value prov-redacted)) "/Users/secret/internal/errors.md")))
      (is (string/includes? (:json (:value prov-shown)) "/Users/secret/internal/errors.md"))
      (is (result/ok? pairs-redacted) (pr-str pairs-redacted))
      (is (result/ok? pairs-shown) (pr-str pairs-shown))
      (is (not (string/includes? (json/generate-string (:value pairs-redacted))
                                 "/Users/secret/internal/errors.md")))
      (is (string/includes? (json/generate-string (:value pairs-shown))
                            "/Users/secret/internal/errors.md"))))

  (testing "export-schemas returns all 5 canonical Draft 2020-12 JSON Schemas"
    (let [res (api/export-schemas)]
      (is (result/ok? res))
      (let [schemas (:value res)]
        (is (= #{"ablation-details.schema.json"
                 "check-fragments.schema.json"
                 "effective-enforcement.schema.json"
                 "linter-rule.schema.json"
                 "skill.schema.json"}
               (set (keys schemas))))))))
