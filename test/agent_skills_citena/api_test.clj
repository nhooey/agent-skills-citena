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
                          :kind :vcs_file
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
                  "standard" {:default_mode :cue}}
   :nodes [{:kind :section
            :id "error-handling"
            :title "Error Handling"
            :children [{:kind :prose
                        :id "avoid-unwrap"
                        :body "Return Result values instead of calling unwrap in production code."
                        :cue "Prefer Result propagation over unwrap()."
                        :profile_modes {"frontier" :cue
                                        "standard" :full}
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
                        :tool :clippy
                        :rule_id "clippy.unwrap_used"
                        :cost_class :fast
                        :scope :package
                        :autofix :none
                        :skill_projection :agent_reason
                        :verification_status :verified
                        :reasons [{:audience :agent
                                   :text "Avoid panicking on None or Err."}]
                        :fragment {:lints {"unwrap_used" :deny}}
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
                                     :tool :ruff
                                     :rule_id "ruff.e501"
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
                                     :tool :ruff
                                     :rule_id "ruff.e501"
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
  (testing "drift detects quote_drift and recover proposes non-mutating candidates"
    (let [proj (sample-project)
          fresh (api/drift proj {:source-store fresh-store})
          drifted (api/drift proj {:source-store drifted-store})
          rec (api/recover proj {:source-store drifted-store})]
      (is (result/ok? fresh))
      (is (= 0 (get-in fresh [:value :summary :failed])))
      (is (result/ok? drifted))
      (is (pos? (get-in drifted [:value :summary :quote_drift])))
      (is (result/ok? rec) (pr-str rec))
      (is (false? (:mutated (:value rec))))
      (is (= 1 (count (:proposals (:value rec))))))))

(deftest compose-and-build-with-enforcement-and-projectors-test
  (testing "compose applies cue pre-pass and node classifier per profile"
    (let [proj (sample-project)
          frontier (api/compose proj {:profile "frontier"})
          standard (api/compose proj {:profile "standard"})
          complete (api/compose proj {:profile "complete"})]
      (is (result/ok? frontier) (pr-str frontier))
      (is (result/ok? standard) (pr-str standard))
      (is (result/ok? complete) (pr-str complete))
      (let [frontier-ids (set (map :id (filter :included? (:records (:value frontier)))))
            complete-ids (set (map :id (filter :included? (:records (:value complete)))))]
        (is (not (contains? frontier-ids "basic-borrow")))
        (is (contains? complete-ids "basic-borrow")))))

  (testing "build emits all standard artifacts, supports --all-profiles, --enforcement, and custom :projectors"
    (let [proj (sample-project)
          enf {"schema_version" "1.0"
               "targets" {}
               "rule_summary" {"clippy.unwrap_used" {"highest_strength" "deterministic"
                                                     "enforced_buckets" []
                                                     "advisory_buckets" ["periodic"]
                                                     "wiring_status" "unverified"
                                                     "fail_policy" "fail_open"
                                                     "has_non_bypassable_anchor" false
                                                     "capability_gaps" []
                                                     "bypass_surfaces" []}}
               "capability_gaps" []
               "bypass_surfaces" []}
          single (api/build proj {:profile "frontier"
                                  :enforcement enf
                                  :projectors [(fn [_ctx] (result/ok {"extra/custom.txt" "hello\n"}))]})]
      (is (result/ok? single) (pr-str single))
      (let [files (:files (:value single))]
        (is (contains? files "SKILL.md"))
        (is (contains? files "CITATIONS.md"))
        (is (contains? files "view-model.json"))
        (is (contains? files "rationale.md"))
        (is (contains? files "provenance.yaml"))
        (is (contains? files "handbook.md"))
        (is (contains? files "linters/check-fragments.yaml"))
        (is (= "hello\n" (get files "extra/custom.txt")))))

    (testing "build fails closed when a custom :projectors entry leaks provenance markup into SKILL.md"
      (let [proj (sample-project)
            res (api/build proj {:profile "frontier"
                                 :projectors [(fn [_ctx]
                                                (result/ok {"SKILL.md" "# Leaked\n\nSee [^1] and source_id: x.\n"}))]})]
        (is (result/err? res))
        (is (= :emit/citation-leakage-in-skill (-> res :errors first :code)))))

    (let [proj (sample-project)
          all-res (api/build proj {:all-profiles true})]
      (is (result/ok? all-res) (pr-str all-res))
      (let [files (:files (:value all-res))]
        (is (contains? files "SKILL.md"))
        (is (contains? files "CITATIONS.md"))
        (is (contains? files "view-model.json"))
        (is (contains? files "model-tiers/standard.md"))
        (is (contains? files "handbook.md"))
        (is (contains? files "rationale.md"))
        (is (contains? files "provenance.yaml"))))))

(deftest view-model-and-render-test
  (let [proj (sample-project)
        priv-proj (sample-project :private? true)]
    (testing "view-model merges check-fragments enforcement badges and evaluates fresh drift"
      (let [res (api/view-model proj {:source-store fresh-store})]
        (is (result/ok? res) (pr-str res))
        (let [vm (:value res)
              by-id (into {} (map (juxt :id identity)) (:items vm))]
          (is (= "rust-safety" (get-in vm [:document :id])))
          (is (= :advisory (get-in by-id ["clippy-unwrap-used" :enforcement_badge :mode])))
          (is (= ["clippy.unwrap_used"] (get-in by-id ["clippy-unwrap-used" :enforcement_badge :rule_ids])))
          (is (= ["clippy"] (get-in by-id ["clippy-unwrap-used" :enforcement_badge :tools])))
          (is (= :fresh (get-in by-id ["avoid-unwrap" :drift_badge :status]))))))

    (testing "render emits json, md, multi-file html, and single-file html and respects privacy"
      (let [r-json (api/render proj {:format :json :source-store fresh-store})
            r-md (api/render proj {:format :md :source-store fresh-store})
            r-sf (api/render proj {:format :html :single-file true :source-store fresh-store})
            r-dir (api/render proj {:format :html :source-store fresh-store})
            r-priv (api/render priv-proj {:format :md})
            r-shown (api/render priv-proj {:format :md :show-private true})
            r-bad-fmt (api/render proj {:format :xml})
            r-conflict (api/render proj {:format :json :single-file true})]
        (is (result/ok? r-json) (pr-str r-json))
        (is (result/ok? r-md) (pr-str r-md))
        (is (result/ok? r-sf) (pr-str r-sf))
        (is (result/ok? r-dir) (pr-str r-dir))
        (is (string/includes? (:content (:value r-md)) "clippy.unwrap_used"))
        (is (string/includes? (:content (:value r-sf)) "<div id=\"citena-viewer-root\"></div>"))
        (is (string/includes? (:content (:value r-sf)) "<script id=\"citena-view-model\" type=\"application/json\">"))
        (is (= ["index.html" "view-model.json" "viewer.css" "viewer.js"]
               (vec (keys (:files (:value r-dir))))))
        (is (not (string/includes? (:content (:value r-priv)) "/Users/secret/internal/errors.md")))
        (is (string/includes? (:content (:value r-priv)) "[redacted-excerpt]"))
        (is (not (string/includes? (:content (:value r-shown)) "[redacted-excerpt]")))
        (is (string/includes? (:content (:value r-shown)) "docs/errors.md"))
        (is (result/err? r-bad-fmt))
        (is (= :api/invalid-format (-> r-bad-fmt :errors first :code)))
        (is (result/err? r-conflict))
        (is (= :api/conflicting-options (-> r-conflict :errors first :code)))))))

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
      (is (not (string/includes? (:yaml (:value prov-redacted)) "/Users/secret/internal/errors.md")))
      (is (string/includes? (:yaml (:value prov-shown)) "/Users/secret/internal/errors.md"))
      (is (result/ok? pairs-redacted) (pr-str pairs-redacted))
      (is (result/ok? pairs-shown) (pr-str pairs-shown))
      (is (not (string/includes? (json/generate-string (:value pairs-redacted))
                                 "/Users/secret/internal/errors.md")))
      (is (string/includes? (json/generate-string (:value pairs-shown))
                            "/Users/secret/internal/errors.md"))))

  (testing "export-schemas returns all 3 canonical Draft 2020-12 skill-owned JSON Schemas"
    (let [res (api/export-schemas)]
      (is (result/ok? res))
      (let [schemas (:value res)]
        (is (= #{"ablation-details.schema.json"
                 "linter-rule.schema.json"
                 "skill.schema.json"}
               (set (keys schemas))))))))
