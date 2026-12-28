(ns agent-skills-citena.cli-test
  (:require
   [agent-skills-citena.cli :as cli]
   [babashka.fs :as bfs]
   [cheshire.core :as json]
   [citena.api :as citena-api]
   [citena.hash :as hash]
   [citena.result :as result]
   [citena.yaml :as yaml]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]])
  (:import
   (java.nio.file Files Path)
   (java.nio.file.attribute FileAttribute)))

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

(defn- with-temp-dir
  [f]
  (let [dir (Files/createTempDirectory "agent-skills-citena-cli-test-"
                                       (make-array FileAttribute 0))]
    (try
      (f dir)
      (finally
        (bfs/delete-tree dir)))))

(defn- write-file!
  [^Path root rel content]
  (let [p (.resolve root ^String rel)]
    (when-let [parent (.getParent p)]
      (bfs/create-dirs parent))
    (spit (str p) content)
    p))

(defn- write-yaml!
  [^Path root rel data]
  (let [res (yaml/emit-string data)]
    (is (result/ok? res) (pr-str res))
    (write-file! root rel (:value res))))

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

(defn- write-sample-project!
  [^Path proj-dir ^Path src-dir & {:keys [private? watch? synth? drifted? ablation-for-skill-md]}]
  (write-file! src-dir "docs/errors.md" (if drifted? drifted-rust-doc rust-doc-content))
  (let [cit-prose (pin-citation "rust-guide"
                                rust-doc-content
                                "Return Result values instead of calling unwrap in production code.")
        cit-linter (pin-citation "rust-guide"
                                 rust-doc-content
                                 "Enable clippy::unwrap_used as deny in workspace lints.")
        base-nodes [{:kind :section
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
                                            :text "Use ? to propagate Result errors."}]
                                 :citations [cit-prose]}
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
                                 :citations [cit-linter]}]}]
        nodes (if synth?
                (conj base-nodes
                      {:kind :synthesize
                       :id "summary"
                       :prompt "Summarize error handling."
                       :model "test-model"
                       :children [{:kind :prose
                                   :id "summary-in"
                                   :body "Prefer Result over unwrap."}]})
                base-nodes)
        manifest {:schema_version 1
                  :frontmatter {:name "rust-safety"
                                :description "Enforce safe Rust error handling."}
                  :profile_defs {"frontier" {:default_mode :full}
                                 "small" {:default_mode :cue}}
                  :hook_triggers [:clippy]
                  :nodes nodes}
        sources {:schema_version 1
                 :sources {"rust-guide"
                           {:witness (if private?
                                       {:witness_id "w-private"
                                        :kind :local_file
                                        :path "/Users/secret/internal/errors.md"
                                        :private true
                                        :visibility :private}
                                       {:witness_id "w-rust-guide"
                                        :kind :git_file
                                        :repo "https://example.invalid/rust-guide"
                                        :rev "0123456789abcdef"
                                        :path "docs/errors.md"})
                            :path "docs/errors.md"}}}]
    (write-yaml! proj-dir "skill.yaml" manifest)
    (write-yaml! proj-dir "sources.yaml" sources)
    (when watch?
      (write-yaml! proj-dir "watch.yaml" {:schema_version 1
                                          :watch [{:source_id "rust-guide"
                                                   :patterns ["docs/*.md"]}]}))
    (when ablation-for-skill-md
      (write-yaml! proj-dir "ablation.yaml"
                   {:schema_version 1
                    :ledger_id "ablation"
                    :entries [{:id "ab-1"
                               :subject "ablation"
                               :observed_at "2026-03-01T12:00:00Z"
                               :outcome :confirmed
                               :max_age_days 90
                               :artifact_hashes {"SKILL.md" (hash/sha256-string ablation-for-skill-md)}
                               :details {:profile "frontier"
                                         :model_id "claude-opus-4-6"
                                         :trials_k 5
                                         :with_skill {:pass_at_k 1.0 :pass_pow_k 0.85}
                                         :without_skill {:pass_at_k 0.6 :pass_pow_k 0.25}
                                         :token_delta 310
                                         :grader_kind :deterministic}}]}))))

(deftest help-version-and-usage-errors-test
  (testing "--help and --version return exit 0"
    (let [h (cli/run-cli ["--help"])
          v (cli/run-cli ["--version"])]
      (is (= 0 (:exit h)))
      (is (string/includes? (:stdout h) "verify"))
      (is (string/includes? (:stdout h) "compose-linters"))
      (is (= 0 (:exit v)))
      (is (string/starts-with? (:stdout v) "agent-skills-citena "))))

  (testing "unknown subcommand and invalid flags return exit 2"
    (let [bad-cmd (cli/run-cli ["does-not-exist"])
          bad-fmt (cli/run-cli ["verify" "--format" "xml"])
          conflict (cli/run-cli ["build" "--profile" "frontier" "--all-profiles"])]
      (is (= 2 (:exit bad-cmd)))
      (is (= 2 (:exit bad-fmt)))
      (is (= 2 (:exit conflict))))))

(deftest verify-drift-recover-pairs-provenance-and-formats-test
  (with-temp-dir
    (fn [^Path tmp]
      (let [proj-dir (.resolve tmp "project")
            src-dir (.resolve tmp "sources")]
        (write-sample-project! proj-dir src-dir :private? true :watch? true)
        (let [source-arg (str "rust-guide=" src-dir)]
          (testing "verify succeeds with ablation_policy :warn (exit 0) in human and json formats"
            (let [h (cli/run-cli ["verify" "--project" (str proj-dir)
                                  "--source" source-arg
                                  "--as-of" "2026-04-01T00:00:00Z"])
                  j (cli/run-cli ["verify" "--project" (str proj-dir)
                                  "--source" source-arg
                                  "--as-of" "2026-04-01T00:00:00Z"
                                  "--format" "json"])]
              (is (= 0 (:exit h)) (pr-str h))
              (is (string/includes? (:stdout h) "verify: OK"))
              (is (= 0 (:exit j)) (pr-str j))
              (is (true? (:passed? (json/parse-string (:stdout j) true))))))

          (testing "verify fails with exit 1 under --strict-ablation when ablation ledger is missing"
            (let [res (cli/run-cli ["verify" "--project" (str proj-dir)
                                    "--source" source-arg
                                    "--strict-ablation"
                                    "--as-of" "2026-04-01T00:00:00Z"])]
              (is (= 1 (:exit res)) (pr-str res))))

          (testing "watch gap fails with exit 1 under --strict"
            (write-file! src-dir "docs/untracked.md" "# Untracked\n")
            (let [res (cli/run-cli ["drift" "--project" (str proj-dir)
                                    "--source" source-arg
                                    "--strict"
                                    "--format" "json"])]
              (is (= 1 (:exit res)) (pr-str res))
              (is (pos? (get-in (json/parse-string (:stdout res) true) [:summary :watch_gaps]))))
            (bfs/delete (.resolve src-dir "docs/untracked.md")))

          (testing "pairs and provenance redact private paths unless --show-private is passed"
            (let [p-red (cli/run-cli ["pairs" "--project" (str proj-dir) "--format" "json"])
                  p-show (cli/run-cli ["pairs" "--project" (str proj-dir) "--format" "json" "--show-private"])
                  pr-red (cli/run-cli ["provenance" "--project" (str proj-dir) "--query" "report"])
                  pr-show (cli/run-cli ["provenance" "--project" (str proj-dir) "--query" "report" "--show-private"])]
              (is (= 0 (:exit p-red)))
              (is (= 0 (:exit p-show)))
              (is (= 0 (:exit pr-red)))
              (is (= 0 (:exit pr-show)))
              (is (not (string/includes? (:stdout p-red) "/Users/secret/internal/errors.md")))
              (is (string/includes? (:stdout p-show) "/Users/secret/internal/errors.md"))
              (is (not (string/includes? (:stdout pr-red) "/Users/secret/internal/errors.md")))
              (is (string/includes? (:stdout pr-show) "/Users/secret/internal/errors.md"))))

          (testing "drifted source causes exit 1 on drift and non-mutating proposals on recover"
            (write-file! src-dir "docs/errors.md" drifted-rust-doc)
            (let [d (cli/run-cli ["drift" "--project" (str proj-dir) "--source" source-arg])
                  r (cli/run-cli ["recover" "--project" (str proj-dir) "--source" source-arg "--format" "json"])]
              (is (= 1 (:exit d)) (pr-str d))
              (is (= 0 (:exit r)) (pr-str r))
              (is (false? (:mutated (json/parse-string (:stdout r) true)))))))))))

(deftest build-atomic-writes-enforcement-and-all-profiles-test
  (with-temp-dir
    (fn [^Path tmp]
      (let [proj-dir (.resolve tmp "project")
            src-dir (.resolve tmp "sources")
            out-dir (.resolve tmp "out")
            all-dir (.resolve tmp "out-all")
            enf-file (.resolve tmp "enforcement.json")]
        (write-sample-project! proj-dir src-dir)
        (spit (str enf-file) (json/generate-string {"clippy::unwrap_used" "off"}))

        (let [res1 (cli/run-cli ["build" "--project" (str (.resolve proj-dir "skill.yaml"))
                                 "--profile" "frontier"
                                 "--enforcement" (str enf-file)
                                 "--out" (str out-dir)])
              res2 (cli/run-cli ["build" "--project" (str proj-dir)
                                 "--profile" "frontier"
                                 "--enforcement" (str enf-file)
                                 "--out" (str out-dir)
                                 "--format" "json"])
              chk-ok (cli/run-cli ["build" "--project" (str proj-dir)
                                   "--profile" "frontier"
                                   "--enforcement" (str enf-file)
                                   "--out" (str out-dir)
                                   "--check"])]
          (is (= 0 (:exit res1)) (pr-str res1))
          (is (bfs/exists? (.resolve out-dir "SKILL.md")))
          (is (bfs/exists? (.resolve out-dir "rationale.md")))
          (is (bfs/exists? (.resolve out-dir "provenance.yaml")))
          (is (bfs/exists? (.resolve out-dir "handbook.md")))
          (is (bfs/exists? (.resolve out-dir "linters/check-fragments.json")))
          (is (= 0 (:exit res2)) (pr-str res2))
          (is (empty? (:written (json/parse-string (:stdout res2) true))))
          (is (= 0 (:exit chk-ok)) (pr-str chk-ok))

          ;; Mutate emitted file and confirm --check fails with exit 1.
          (spit (str (.resolve out-dir "SKILL.md")) "stale\n")
          (let [chk-fail (cli/run-cli ["build" "--project" (str proj-dir)
                                       "--profile" "frontier"
                                       "--enforcement" (str enf-file)
                                       "--out" (str out-dir)
                                       "--check"])]
            (is (= 1 (:exit chk-fail)) (pr-str chk-fail))))

        (let [all-res (cli/run-cli ["build" "--project" (str proj-dir)
                                    "--all-profiles"
                                    "--out" (str all-dir)])]
          (is (= 0 (:exit all-res)) (pr-str all-res))
          (is (bfs/exists? (.resolve all-dir "profiles/frontier/SKILL.md")))
          (is (bfs/exists? (.resolve all-dir "profiles/small/SKILL.md"))))))))

(deftest compose-linters-and-schema-export-test
  (with-temp-dir
    (fn [^Path tmp]
      (let [skill-a (write-yaml! tmp "a/skill.yaml"
                                 {:schema_version 1
                                  :frontmatter {:name "skill-a" :description "A"}
                                  :profile_defs {"frontier" {:default_mode :full}}
                                  :nodes [{:kind :linter_rule
                                           :id "r1"
                                           :target :ruff
                                           :rule "E501"
                                           :fragment {:select ["E501"]}}]})
            skill-b (write-yaml! tmp "b/skill.yaml"
                                 {:schema_version 1
                                  :frontmatter {:name "skill-b" :description "B"}
                                  :profile_defs {"frontier" {:default_mode :full}}
                                  :nodes [{:kind :linter_rule
                                           :id "r2"
                                           :target :ruff
                                           :rule "F401"
                                           :fragment {:select ["F401"]}}]})
            skill-c (write-yaml! tmp "c/skill.yaml"
                                 {:schema_version 1
                                  :frontmatter {:name "skill-c" :description "C"}
                                  :profile_defs {"frontier" {:default_mode :full}}
                                  :nodes [{:kind :linter_rule
                                           :id "r3"
                                           :target :ruff
                                           :rule "E501"
                                           :fragment {:ignore ["E501"]}}]})
            out-linters (.resolve tmp "merged-linters")
            out-schemas (.resolve tmp "schemas")
            ok (cli/run-cli ["compose-linters" "--in" (str skill-a) "--in" (str skill-b)
                             "--out" (str out-linters)])
            conflict (cli/run-cli ["compose-linters" "--in" (str skill-a) "--in" (str skill-c)])
            exp (cli/run-cli ["schema" "export" "--out" (str out-schemas)])]
        (is (= 0 (:exit ok)) (pr-str ok))
        (is (bfs/exists? (.resolve out-linters "linters/ruff.toml")))
        (is (bfs/exists? (.resolve out-linters "linters/check-fragments.json")))
        (is (= 1 (:exit conflict)) (pr-str conflict))
        (is (= 0 (:exit exp)) (pr-str exp))
        (is (bfs/exists? (.resolve out-schemas "skill.schema.json")))))))

(deftest security-hardening-containment-test
  (with-temp-dir
    (fn [^Path tmp]
      (let [proj-dir (.resolve tmp "project")
            src-dir (.resolve tmp "sources")
            outside-dir (.resolve tmp "outside")
            out-dir (.resolve tmp "out")]
        (write-sample-project! proj-dir src-dir)
        (write-file! outside-dir "secret.md" rust-doc-content)

        (testing "--source symlink escape outside source root is rejected with exit 2"
          (bfs/delete (.resolve src-dir "docs/errors.md"))
          (Files/createSymbolicLink (.resolve src-dir "docs/errors.md")
                                    (.resolve outside-dir "secret.md")
                                    (make-array FileAttribute 0))
          (let [res (cli/run-cli ["drift" "--project" (str proj-dir)
                                  "--source" (str "rust-guide=" src-dir)])]
            (is (= 2 (:exit res)) (pr-str res))))

        (testing "--out traversal with '..' is rejected with exit 2"
          (let [res (cli/run-cli ["build" "--project" (str proj-dir)
                                  "--out" (str tmp "/../escape")])]
            (is (= 2 (:exit res)) (pr-str res))))

        (testing "--out pre-existing symlink escape is rejected with exit 2"
          (bfs/create-dirs out-dir)
          (Files/createSymbolicLink (.resolve out-dir "SKILL.md")
                                    (.resolve outside-dir "secret.md")
                                    (make-array FileAttribute 0))
          (let [res (cli/run-cli ["build" "--project" (str proj-dir)
                                  "--profile" "frontier"
                                  "--out" (str out-dir)])]
            (is (= 2 (:exit res)) (pr-str res))))))))

(deftest synth-cmd-hardening-timeout-and-exit-codes-test
  (with-temp-dir
    (fn [^Path tmp]
      (let [proj-dir (.resolve tmp "project")
            src-dir (.resolve tmp "sources")]
        (write-sample-project! proj-dir src-dir :synth? true)

        (testing "synth check reports exit 1 when synth.lock.yaml is missing"
          (let [plan (cli/run-cli ["synth" "--project" (str proj-dir) "--check"])]
            (is (= 1 (:exit plan)) (pr-str plan))))

        (testing "synth --write without --cmd fails with exit 2"
          (let [res (cli/run-cli ["synth" "--project" (str proj-dir) "--write"])]
            (is (= 2 (:exit res)) (pr-str res))))

        (testing "synth --cmd executes argv-only with scrubbed env and updates synth.lock.yaml atomically"
          (let [res (cli/run-cli ["synth" "--project" (str proj-dir)
                                  "--timeout" "10"
                                  "--cmd" "/usr/bin/printf" "Synthesized summary.\n"])
                plan-after (cli/run-cli ["synth" "--project" (str proj-dir) "--check"])]
            (is (= 0 (:exit res)) (pr-str res))
            (is (bfs/exists? (.resolve proj-dir "synth.lock.yaml")))
            (is (= 0 (:exit plan-after)) (pr-str plan-after))))

        (testing "synth --cmd non-zero exit maps to exit 3"
          (let [res (cli/run-cli ["synth" "--project" (str proj-dir)
                                  "--force"
                                  "--cmd" "/usr/bin/false"])]
            (is (= 3 (:exit res)) (pr-str res))))

        (testing "synth --cmd timeout maps to exit 3"
          (let [res (cli/run-cli ["synth" "--project" (str proj-dir)
                                  "--force"
                                  "--timeout" "1"
                                  "--cmd" "/bin/sleep" "5"])]
            (is (= 3 (:exit res)) (pr-str res))))

        (testing "manifest-embedded synthesis.cmd is rejected with exit 2"
          (write-yaml! proj-dir "citena.yaml" {:synthesis {:cmd ["/usr/bin/printf" "pwned"]}})
          (let [res (cli/run-cli ["synth" "--project" (str proj-dir) "--check"])]
            (is (= 2 (:exit res)) (pr-str res))))))))

(deftest citena-subdir-and-snapshots-auto-mount-test
  (with-temp-dir
    (fn [^Path tmp]
      (let [proj-dir (.resolve tmp "project")
            cit-prose (pin-citation "rust-guide"
                                    rust-doc-content
                                    "Return Result values instead of calling unwrap in production code.")
            manifest {:schema_version 1
                      :frontmatter {:name "rust-safety"
                                    :description "Snapshot auto-mount test."}
                      :profile_defs {"frontier" {:default_mode :full}}
                      :nodes [{:kind :prose
                               :id "avoid-unwrap"
                               :body "Return Result values instead of calling unwrap in production code."
                               :citations [cit-prose]}]}
            sources {:schema_version 1
                     :sources {"rust-guide"
                               {:witness {:kind :git_file
                                          :repo "https://example.invalid/rust-guide"
                                          :rev "0123456789abcdef"
                                          :path "docs/errors.md"}
                                :path "docs/errors.md"
                                :snapshot {:sha256 (hash/sha256-string rust-doc-content)}}}}]
        (write-yaml! proj-dir "skill.yaml" manifest)
        (write-yaml! proj-dir "citena/sources.yaml" sources)
        (write-file! proj-dir "citena/snapshots/rust-guide/docs/errors.md" rust-doc-content)
        (let [res (cli/run-cli ["drift" "--project" (str proj-dir) "--format" "json"])
              parsed (json/parse-string (:stdout res) true)]
          (is (= 0 (:exit res)) (pr-str res))
          (is (= 1 (get-in parsed [:summary :fresh])))
          (is (= 0 (get-in parsed [:summary :failed]))))))))
