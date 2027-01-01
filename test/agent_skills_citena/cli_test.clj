(ns agent-skills-citena.cli-test
  (:require
   [agent-skills-citena.cli :as cli]
   [babashka.fs :as bfs]
   [cheshire.core :as json]
   [citena.api :as citena-api]
   [citena.hash :as hash]
   [citena.result :as result]
   [citena.shell.http-server :as http-server]
   [citena.yaml :as yaml]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]])
  (:import
   (java.net URI)
   (java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse HttpResponse$BodyHandlers)
   (java.nio.file Files Path)
   (java.nio.file.attribute FileAttribute)
   (java.time Duration)))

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
  [^Path proj-dir ^Path src-dir & {:keys [private? watch? drifted? ablation-for-skill-md]}]
  (write-file! src-dir "docs/errors.md" (if drifted? drifted-rust-doc rust-doc-content))
  (let [cit-prose (pin-citation "rust-guide"
                                rust-doc-content
                                "Return Result values instead of calling unwrap in production code.")
        cit-linter (pin-citation "rust-guide"
                                 rust-doc-content
                                 "Enable clippy::unwrap_used as deny in workspace lints.")
        nodes [{:kind :section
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
                                       :text "Use ? to propagate Result errors."}]
                            :citations [cit-prose]}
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
                            :citations [cit-linter]}]}]
        manifest {:schema_version 1
                  :frontmatter {:name "rust-safety"
                                :description "Enforce safe Rust error handling."}
                  :profile_defs {"frontier" {:default_mode :full}
                                 "standard" {:default_mode :cue}}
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
                                        :kind :vcs_file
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
      (is (string/includes? (:stdout h) "render"))
      (is (string/includes? (:stdout h) "serve"))
      (is (not (string/includes? (:stdout h) "compose-linters")))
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
          (testing "verify succeeds with ablation_policy :warn (exit 0) in human, yaml, and json formats"
            (let [h (cli/run-cli ["verify" "--project" (str proj-dir)
                                  "--source" source-arg
                                  "--as-of" "2026-04-01T00:00:00Z"])
                  y (cli/run-cli ["verify" "--project" (str proj-dir)
                                  "--source" source-arg
                                  "--as-of" "2026-04-01T00:00:00Z"
                                  "--format" "yaml"])
                  j (cli/run-cli ["verify" "--project" (str proj-dir)
                                  "--source" source-arg
                                  "--as-of" "2026-04-01T00:00:00Z"
                                  "--format" "json"])]
              (is (= 0 (:exit h)) (pr-str h))
              (is (string/includes? (:stdout h) "verify: OK"))
              (is (= 0 (:exit y)) (pr-str y))
              (is (result/ok? (yaml/parse-string (:stdout y))))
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
            enf-file (write-yaml! tmp "effective-enforcement.yaml"
                                  {"schema_version" "1.0"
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
                                   "bypass_surfaces" []})
            bad-enf-file (write-file! tmp "bad-enforcement.yaml" "clippy.unwrap_used: off\n")]
        (write-sample-project! proj-dir src-dir)

        (let [bad-res (cli/run-cli ["build" "--project" (str proj-dir)
                                    "--enforcement" (str bad-enf-file)
                                    "--out" (str out-dir)])]
          (is (= 2 (:exit bad-res)) (pr-str bad-res)))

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
          (is (bfs/exists? (.resolve out-dir "CITATIONS.md")))
          (is (bfs/exists? (.resolve out-dir "view-model.json")))
          (is (bfs/exists? (.resolve out-dir "rationale.md")))
          (is (bfs/exists? (.resolve out-dir "provenance.yaml")))
          (is (bfs/exists? (.resolve out-dir "handbook.md")))
          (is (bfs/exists? (.resolve out-dir "linters/check-fragments.yaml")))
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
          (is (bfs/exists? (.resolve all-dir "SKILL.md")))
          (is (bfs/exists? (.resolve all-dir "model-tiers/standard.md"))))))))

(deftest schema-export-and-default-frontier-build-test
  (with-temp-dir
    (fn [^Path tmp]
      (let [out-schemas (.resolve tmp "schemas")
            exp (cli/run-cli ["schema" "export" "--out" (str out-schemas)])
            proj-dir (.resolve tmp "project")
            src-dir (.resolve tmp "sources")
            out-default (.resolve tmp "out-default")]
        (is (= 0 (:exit exp)) (pr-str exp))
        (is (bfs/exists? (.resolve out-schemas "skill.schema.json")))
        (is (bfs/exists? (.resolve out-schemas "linter-rule.schema.json")))
        (is (bfs/exists? (.resolve out-schemas "ablation-details.schema.json")))
        (write-sample-project! proj-dir src-dir)
        (let [built (cli/run-cli ["build" "--project" (str proj-dir) "--out" (str out-default)])]
          (is (= 0 (:exit built)) (pr-str built))
          (is (bfs/exists? (.resolve out-default "SKILL.md")))
          (is (not (bfs/exists? (.resolve out-default "model-tiers")))))
        (testing "unverified static skill_projection: omit fails closed with exit 1"
          (let [bad-dir (.resolve tmp "bad-omit")]
            (write-yaml! bad-dir "skill.yaml"
                         {:schema_version 1
                          :frontmatter {:name "bad-omit" :description "Unverified omit"}
                          :profile_defs {"frontier" {:default_mode :full}}
                          :nodes [{:kind :linter_rule
                                   :id "r1"
                                   :tool :ruff
                                   :rule_id "ruff.e501"
                                   :skill_projection :omit
                                   :fragment {:select ["E501"]}}]})
            (let [res (cli/run-cli ["build" "--project" (str bad-dir) "--out" (str (.resolve tmp "out-bad"))])]
              (is (= 1 (:exit res)) (pr-str res)))))))))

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
                               {:witness {:kind :vcs_file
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

(defn- send-http
  [^HttpClient client method url]
  (let [builder (-> (HttpRequest/newBuilder (URI/create url))
                    (.timeout (Duration/ofSeconds 5)))
        req (case method
              "GET" (.GET builder)
              "HEAD" (.method builder "HEAD" (HttpRequest$BodyPublishers/noBody))
              "POST" (.POST builder (HttpRequest$BodyPublishers/ofString "{}"))
              (.method builder method (HttpRequest$BodyPublishers/noBody)))
        ^HttpResponse resp (.send client (.build req) (HttpResponse$BodyHandlers/ofString))]
    {:status (.statusCode resp)
     :body (.body resp)
     :headers (into {}
                    (map (fn [[k vs]] [(string/lower-case k) (first vs)]))
                    (.map (.headers resp)))}))

(deftest citation-leakage-cli-exit-code-test
  (with-temp-dir
    (fn [^Path tmp]
      (let [proj-dir (.resolve tmp "leaking")
            out-dir (.resolve tmp "out")]
        (write-yaml! proj-dir "skill.yaml"
                     {:schema_version 1
                      :frontmatter {:name "leaking-skill" :description "Leaking skill test"}
                      :profile_defs {"frontier" {:default_mode :full}}
                      :nodes [{:kind :prose
                               :id "p-leak"
                               :body "Never leak provenance[^1] or data-versionurl=\"https://archive.example.invalid\"."}]})
        (let [v-res (cli/run-cli ["verify" "--project" (str proj-dir) "--no-drift" "--ablation-policy" "off" "--format" "json"])
              v-json (json/parse-string (:stdout v-res) true)
              b-res (cli/run-cli ["build" "--project" (str proj-dir) "--out" (str out-dir)])]
          (is (= 1 (:exit v-res)) (pr-str v-res))
          (is (some #{"emit/citation-leakage-in-skill"} (:failures v-json)))
          (is (= 1 (:exit b-res)) (pr-str b-res))
          (is (string/includes? (:stderr b-res) "emit/citation-leakage-in-skill")))))))

(deftest render-and-serve-cli-test
  (with-temp-dir
    (fn [^Path tmp]
      (let [proj-dir (.resolve tmp "project")
            src-dir (.resolve tmp "sources")
            source-arg (str "rust-guide=" src-dir)]
        (write-sample-project! proj-dir src-dir :private? true)

        (testing "render flag validation returns exit 2"
          (is (= 2 (:exit (cli/run-cli ["render" "--project" (str proj-dir) "--format" "json" "--single-file"]))))
          (is (= 2 (:exit (cli/run-cli ["render" "--project" (str proj-dir) "--format" "html"]))))
          (is (= 2 (:exit (cli/run-cli ["render" "--project" (str proj-dir) "--format" "json" "--check"]))))
          (is (= 2 (:exit (cli/run-cli ["render" "--project" (str proj-dir) "--format" "xml"])))))

        (testing "render supports json, md, html --single-file, html --out directory, --check, and privacy"
          (let [r-json (cli/run-cli ["render" "--project" (str proj-dir) "--source" source-arg
                                     "--format" "json" "--no-cache"])
                r-md (cli/run-cli ["render" "--project" (str proj-dir) "--source" source-arg
                                   "--format" "md" "--no-cache"])
                r-md-show (cli/run-cli ["render" "--project" (str proj-dir) "--source" source-arg
                                        "--format" "md" "--show-private" "--no-cache"])
                r-sf (cli/run-cli ["render" "--project" (str proj-dir) "--source" source-arg
                                   "--format" "html" "--single-file" "--no-cache"])
                site-dir (.resolve tmp "site")
                r-dir (cli/run-cli ["render" "--project" (str proj-dir) "--source" source-arg
                                    "--format" "html" "--out" (str site-dir) "--no-cache"])
                r-chk (cli/run-cli ["render" "--project" (str proj-dir) "--source" source-arg
                                    "--format" "html" "--out" (str site-dir) "--check" "--no-cache"])]
            (is (= 0 (:exit r-json)) (pr-str r-json))
            (is (= 0 (:exit r-md)) (pr-str r-md))
            (is (= 0 (:exit r-md-show)) (pr-str r-md-show))
            (is (= 0 (:exit r-sf)) (pr-str r-sf))
            (is (= 0 (:exit r-dir)) (pr-str r-dir))
            (is (= 0 (:exit r-chk)) (pr-str r-chk))
            (is (= "rust-safety" (get-in (json/parse-string (:stdout r-json) true) [:document :id])))
            (is (string/includes? (:stdout r-md) "clippy.unwrap_used"))
            (is (not (string/includes? (:stdout r-md) "/Users/secret/internal/errors.md")))
            (is (string/includes? (:stdout r-md) "[redacted-excerpt]"))
            (is (not (string/includes? (:stdout r-md-show) "[redacted-excerpt]")))
            (is (string/includes? (:stdout r-md-show) "docs/errors.md"))
            (is (string/includes? (:stdout r-sf) "<div id=\"citena-viewer-root\"></div>"))
            (is (string/includes? (:stdout r-sf) "<script id=\"citena-view-model\" type=\"application/json\">"))
            (is (string/includes? (:stdout r-sf) "tailwindcss"))
            (is (not (string/includes? (:stdout r-sf) "/nix/store")))
            (doseq [f ["index.html" "view-model.json" "viewer.css" "viewer.js"]]
              (is (bfs/exists? (.resolve site-dir f))))))

        (testing "serve refuses non-loopback bind and invalid port fail-closed with exit 2"
          (let [bad-bind (cli/run-cli ["serve" "--project" (str proj-dir) "--bind" "0.0.0.0" "--port" "0"])
                bad-port (cli/run-cli ["serve" "--project" (str proj-dir) "--port" "-1"])]
            (is (= 2 (:exit bad-bind)) (pr-str bad-bind))
            (is (string/includes? (:stderr bad-bind) "serve/non-loopback-refused"))
            (is (= 2 (:exit bad-port)) (pr-str bad-port))))

        (testing "serve serves /, /viewer.js, /viewer.css, and /view-model.json with strict CSP over loopback"
          (let [r-json (cli/run-cli ["render" "--project" (str proj-dir) "--source" source-arg
                                     "--format" "json" "--no-cache"])
                checked? (atom false)]
            (binding [cli/*serve-fn*
                      (fn [files opts]
                        (let [srv-res (http-server/start-server! files opts)]
                          (is (result/ok? srv-res) (pr-str srv-res))
                          (let [{:keys [url stop!]} (:value srv-res)
                                base (subs url 0 (dec (count url)))
                                client (-> (HttpClient/newBuilder)
                                           (.connectTimeout (Duration/ofSeconds 5))
                                           (.build))]
                            (try
                              (when-let [on-ready (:on-ready opts)]
                                (on-ready (select-keys (:value srv-res) [:host :port :url])))
                              (doseq [route ["/" "/index.html" "/viewer.js" "/viewer.css" "/view-model.json"]]
                                (let [resp (send-http client "GET" (str base route))]
                                  (is (= 200 (:status resp)) route)
                                  (is (= http-server/content-security-policy
                                         (get-in resp [:headers "content-security-policy"]))
                                      route)))
                              (is (= (:stdout r-json)
                                     (:body (send-http client "GET" (str base "/view-model.json")))))
                              (is (= 405 (:status (send-http client "POST" (str base "/view-model.json")))))
                              (is (= 404 (:status (send-http client "GET" (str base "/missing")))))
                              (reset! checked? true)
                              (result/ok (select-keys (:value srv-res) [:host :port :url]))
                              (finally
                                (stop!))))))]
              (let [s-res (cli/run-cli ["serve" "--project" (str proj-dir) "--source" source-arg
                                        "--port" "0" "--format" "json" "--no-cache"])]
                (is (= 0 (:exit s-res)) (pr-str s-res))
                (is (true? @checked?))))))))))
