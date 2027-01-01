(ns agent-skills-citena.verify-test
  (:require
   [agent-skills-citena.verify :as verify]
   [cheshire.core :as json]
   [citena.api :as citena-api]
   [citena.hash :as hash]
   [citena.result :as result]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]])
  (:import
   (java.nio.file Files)))

(def ^:private rust-doc-content
  (str "# Error Handling\n\n"
       "Return Result values instead of calling unwrap in production code.\n\n"
       "## Clippy\n\n"
       "Enable clippy::unwrap_used as deny in workspace lints.\n"))

(def ^:private extra-untracked-doc
  "# New Uncited Guide\n\nSome new upstream guidance.\n")

(def ^:private compiled-skill-md
  "# Rust Safety\n\nReturn Result values instead of calling unwrap in production code.\n")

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

(defn- sample-skill-manifest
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
                        :profile_modes {"frontier" :full}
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
                        :citations [cit-linter]}
                       {:kind :observation
                        :id "ablation-obs"
                        :ledger_id "ablation"
                        :entry_id "ab-1"
                        :verification_status :unsupported
                        :body "Tracked by ablation ledger."}]}]})

(deftest make-source-store-offline-adaptation-test
  (testing "resolves in-memory maps with normalized relative paths via 1-arg request map"
    (let [store (verify/make-source-store
                 {"src-a" {"docs/errors.md" rust-doc-content}
                  "src-raw" "direct snapshot"})]
      (is (= rust-doc-content (store {:source-id "src-a" :path "docs/errors.md" :overlay nil})))
      (is (= rust-doc-content (store {:source-id "src-a" :path "./docs/errors.md" :overlay nil})))
      (is (= rust-doc-content (store {:source-id "src-a" :path "/docs/errors.md" :overlay nil})))
      (is (nil? (store {:source-id "src-a" :path "docs/missing.md" :overlay nil})))
      (is (= "direct snapshot" (store {:source-id "src-raw" :path nil :overlay nil})))))

  (testing "adapts 1-arg request-map functions in per-source maps and directly"
    (let [map-store (verify/make-source-store
                     {"f1" (fn [{:keys [source-id path]}] (str "1:" source-id ":" path))})
          direct-fn (fn [{:keys [source-id path]}] (str "direct:" source-id ":" path))
          direct-store (verify/make-source-store direct-fn)]
      (is (= "1:f1:a.md" (map-store {:source-id "f1" :path "a.md" :overlay {}})))
      (is (= "direct:f2:b.md" (direct-store {:source-id "f2" :path "b.md" :overlay {}})))))

  (testing "reads local Path roots offline with path-traversal containment"
    (let [no-attrs (into-array java.nio.file.attribute.FileAttribute [])
          no-opts (into-array java.nio.file.OpenOption [])
          tmp-dir (Files/createTempDirectory "verify-source-tree-" no-attrs)
          sub-dir (.resolve tmp-dir "docs")
          file-path (.resolve sub-dir "guide.md")
          _ (Files/createDirectories sub-dir no-attrs)
          _ (Files/writeString file-path "local offline doc" no-opts)
          store (verify/make-source-store {"local-tree" tmp-dir})]
      (try
        (is (= "local offline doc"
               (String. ^bytes (store {:source-id "local-tree" :path "docs/guide.md" :overlay nil}) "UTF-8")))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"traverse|escapes|Invalid"
                              (store {:source-id "local-tree" :path "../outside.txt" :overlay nil})))
        (finally
          (Files/deleteIfExists file-path)
          (Files/deleteIfExists sub-dir)
          (Files/deleteIfExists tmp-dir))))))

(deftest unified-verify-and-ablation-policy-test
  (let [cit-prose (pin-citation "rust-guide" rust-doc-content
                                "Return Result values instead of calling unwrap in production code.")
        cit-linter (pin-citation "rust-guide" rust-doc-content
                                 "Enable clippy::unwrap_used as deny in workspace lints.")
        project {:skill (sample-skill-manifest cit-prose cit-linter)
                 :sources (sample-sources)
                 :ledgers [(sample-ablation-ledger compiled-skill-md)]}
        source-store {"rust-guide" {"docs/errors.md" rust-doc-content}}]

    (testing "passes end-to-end with fresh citations and fresh ablation ledger"
      (let [res (verify/verify project
                               {:source-store source-store
                                :compiled-skill compiled-skill-md
                                :as-of "2026-03-15T12:00:00Z"
                                :strict? true
                                :ablation-policy :strict})]
        (is (result/ok? res) (pr-str res))
        (let [val (:value res)]
          (is (true? (:passed? val)))
          (is (= 0 (:exit_code val)))
          (is (empty? (:failures val)))
          (is (empty? (:warnings val)))
          (is (= "rust-safety" (get-in val [:envelope :frontmatter :name])))
          (is (= 1 (get-in val [:linter :rules_checked])))
          (is (true? (get-in val [:observations :observation_nodes 0 :matched?])))
          (is (= {:verified 2 :partial 0 :unverified 1 :unsupported 1}
                 (get-in val [:observations :verification_status_counts]))))))

    (testing "ablation_policy warn emits warnings without failing verify --strict"
      (let [stale-project (dissoc project :ledgers)
            res (verify/verify stale-project
                               {:source-store source-store
                                :compiled-skill compiled-skill-md
                                :strict? true})]
        (is (result/ok? res) (pr-str res))
        (let [val (:value res)]
          (is (= :warn (get-in val [:ablation :policy])))
          (is (true? (:passed? val)))
          (is (= 0 (:exit_code val)))
          (is (= [:ablation/missing-ledger] (mapv :code (:warnings val)))))))

    (testing "ablation_policy strict fails verify on stale or missing ablation ledger"
      (let [res (verify/verify project
                               {:source-store source-store
                                :compiled-skill "# Modified SKILL.md\n"
                                :strict? true
                                :strict-ablation? true})]
        (is (result/ok? res) (pr-str res))
        (let [val (:value res)]
          (is (false? (:passed? val)))
          (is (= 1 (:exit_code val)))
          (is (some #{:ablation/hash-stale} (:failures val))))))

    (testing "ablation_policy off skips ablation gating"
      (let [res (verify/verify (dissoc project :ledgers)
                               {:source-store source-store
                                :strict? true
                                :ablation-policy :off})]
        (is (result/ok? res) (pr-str res))
        (is (true? (get-in res [:value :passed?])))
        (is (true? (get-in res [:value :ablation :skipped?])))
        (is (empty? (get-in res [:value :warnings])))))))

(deftest watch-gaps-and-linter-checks-test
  (let [cit-prose (pin-citation "rust-guide" rust-doc-content
                                "Return Result values instead of calling unwrap in production code.")
        cit-linter (pin-citation "rust-guide" rust-doc-content
                                 "Enable clippy::unwrap_used as deny in workspace lints.")
        project {:skill (sample-skill-manifest cit-prose cit-linter)
                 :sources (sample-sources)
                 :watch {:schema_version 1
                         :watch [{:source_id "rust-guide"
                                  :patterns ["docs/*.md"]
                                  :pinned_paths ["docs/errors.md"]}]}}
        source-store {"rust-guide" {"docs/errors.md" rust-doc-content
                                    "docs/new-guide.md" extra-untracked-doc}}]

    (testing "detects :watch gaps offline from in-memory :source-store"
      (let [res (verify/verify project
                               {:source-store source-store
                                :ablation-policy :off
                                :strict? true})]
        (is (result/ok? res) (pr-str res))
        (let [val (:value res)]
          (is (false? (:passed? val)))
          (is (some #{:watch_gaps} (:failures val)))
          (is (= 1 (get-in val [:drift :summary :watch_gaps]))))))

    (testing "detects conflicting linter_rule fragments and invokes optional :linter-check-fn"
      (let [conflicting-skill
            (update-in (sample-skill-manifest cit-prose cit-linter)
                       [:nodes 0 :children]
                       conj
                       {:kind :linter_rule
                        :id "clippy-unwrap-used-conflict"
                        :tool :clippy
                        :rule_id "clippy.unwrap_used"
                        :fragment {:lints {"unwrap_used" :warn}}})
            res (verify/verify (assoc project :skill conflicting-skill)
                               {:source-store {"rust-guide" {"docs/errors.md" rust-doc-content}}
                                :ablation-policy :off
                                :strict? false
                                :linter-check-fn
                                (fn [_manifest rules _opts]
                                  {:passed? false
                                   :findings [{:code :linter/custom-hook
                                               :severity :error
                                               :message (str "Checked " (count rules) " rules")
                                               :path [:linter]}]})})]
        (is (result/ok? res) (pr-str res))
        (let [val (:value res)]
          (is (false? (:passed? val)))
          (is (some #{:linter/conflicting-rule} (:failures val)))
          (is (some #{:linter/custom-hook} (:failures val))))))))

(deftest reviewer-pairs-enrichment-rendering-and-privacy-test
  (let [cit-prose (pin-citation "rust-guide" rust-doc-content
                                "Return Result values instead of calling unwrap in production code.")
        cit-linter (pin-citation "rust-guide" rust-doc-content
                                 "Enable clippy::unwrap_used as deny in workspace lints.")
        public-project {:skill (sample-skill-manifest cit-prose cit-linter)
                        :sources (sample-sources :private? false)}
        private-project {:skill (sample-skill-manifest cit-prose cit-linter)
                         :sources (sample-sources :private? true)}]

    (testing "enriches pairs with profile_modes, cue, skill_projection, and dual-audience reasons"
      (let [res (verify/pairs public-project)]
        (is (result/ok? res) (pr-str res))
        (let [report (:value res)
              by-id (into {} (map (juxt :node_id identity)) (:pairs report))
              prose-pair (get by-id "avoid-unwrap")
              linter-pair (get by-id "clippy-unwrap-used")
              human (verify/format-pairs-human report)
              json-str (verify/format-pairs-json report)
              parsed-json (json/parse-string json-str true)]
          (is (= 2 (get-in report [:summary :total])))
          (is (= :prose (:node_kind prose-pair)))
          (is (= {"frontier" :cue "standard" :full} (:profile_modes prose-pair)))
          (is (= {"frontier" :cue "standard" :full} (:effective_fidelity prose-pair)))
          (is (= "Prefer Result propagation over unwrap()." (:cue prose-pair)))
          (is (= 2 (count (:reasons prose-pair))))
          (is (= :linter_rule (:node_kind linter-pair)))
          (is (= :agent_reason (:skill_projection linter-pair)))
          (is (= :clippy (get-in linter-pair [:linter_rule :tool])))
          (is (string/includes? human "avoid-unwrap [cite -> rust-guide:docs/errors.md]"))
          (is (string/includes? human "skill_projection: agent_reason"))
          (is (string/includes? human "reason [maintainer]: Pinned against rust-guide section 1."))
          (is (string/ends-with? json-str "\n"))
          (is (= 2 (count (:pairs parsed-json)))))))

    (testing "redacts private local_file paths by default and reveals them with :show-private true"
      (let [redacted-res (verify/pairs private-project {:show-private false})
            shown-res (verify/pairs private-project {:show-private true})]
        (is (result/ok? redacted-res) (pr-str redacted-res))
        (is (result/ok? shown-res) (pr-str shown-res))
        (let [redacted-json (verify/format-pairs-json (:value redacted-res))
              shown-json (verify/format-pairs-json (:value shown-res))]
          (is (not (string/includes? redacted-json "/Users/secret/internal/errors.md")))
          (is (string/includes? shown-json "/Users/secret/internal/errors.md")))))))

(deftest skill-citation-leakage-in-verify-test
  (let [base-project {:skill {:schema_version 1
                              :frontmatter {:name "leakage-verify-test"
                                            :description "Verify leakage guard test."}
                              :profile_defs {"frontier" {:default_mode :full}
                                             "compact" {:default_mode :full}}
                              :nodes [{:kind :section
                                       :id "sec-1"
                                       :title "Guidance"
                                       :children [{:kind :prose
                                                   :id "p-1"
                                                   :body "Use pure functions and match `[^a-z]` identifiers."
                                                   :cue "Use pure functions."
                                                   :profile_modes {"frontier" :cue
                                                                   "compact" :full}
                                                   :reasons [{:audience :maintainer
                                                              :text "Backed by witness_id: w-1 and sha256:0123456789abcdef."}]}]}]}}]
    (testing "passes when provenance tokens stay outside SKILL.md"
      (let [res (verify/verify base-project {:ablation-policy :off :skip-drift? true})]
        (is (result/ok? res) (pr-str res))
        (is (true? (get-in res [:value :passed?])))
        (is (true? (get-in res [:value :leakage :passed?])))))

    (testing "fails closed with :emit/citation-leakage-in-skill when a node body leaks provenance tokens"
      (let [leaking (assoc-in base-project
                              [:skill :nodes 0 :children 0 :body]
                              "Use pure functions[^1] (source_id: docs-web).")
            res (verify/verify leaking {:ablation-policy :off :skip-drift? true})]
        (is (result/ok? res) (pr-str res))
        (is (false? (get-in res [:value :passed?])))
        (is (= 1 (get-in res [:value :exit_code])))
        (is (some #{:emit/citation-leakage-in-skill} (get-in res [:value :failures])))))

    (testing "fails closed when :compiled-skill or :skill-transform leaks Robust Links or digests"
      (let [res-compiled (verify/verify base-project
                                        {:ablation-policy :off
                                         :skip-drift? true
                                         :compiled-skill "# Clean\n\n<a data-versionurl=\"https://archive.example.invalid\">x</a>\n"})
            res-transform (verify/verify base-project
                                         {:ablation-policy :off
                                          :skip-drift? true
                                          :skill-transform (fn [md _ctx]
                                                             (str md "\nPinned sha256:0123456789abcdef.\n"))})]
        (is (false? (get-in res-compiled [:value :passed?])))
        (is (some #{:emit/citation-leakage-in-skill} (get-in res-compiled [:value :failures])))
        (is (false? (get-in res-transform [:value :passed?])))
        (is (some #{:emit/citation-leakage-in-skill} (get-in res-transform [:value :failures])))))))
