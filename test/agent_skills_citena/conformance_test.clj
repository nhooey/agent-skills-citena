(ns agent-skills-citena.conformance-test
  "Language-agnostic conformance suite runner discovering every standalone
  fixture directory under `spec/fixtures/`.

  Runs every fixture in-process against `agent-skills-citena.api` during
  `clojure -M:test` and runs every fixture against an explicit `--bin <path>`
  CLI binary when invoked via
  `clojure -M:test -m agent-skills-citena.conformance-test --bin <path>`,
  asserting byte-for-byte output parity between the in-process API and the
  external binary."
  (:require
   [agent-skills-citena.api :as api]
   [agent-skills-citena.schema :as schema]
   [cheshire.core :as json]
   [citena.result :as result]
   [citena.shell.fs :as fs]
   [citena.shell.sources :as sources]
   [citena.yaml :as yaml]
   [clojure.java.io :as io]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]])
  (:import
   (java.io ByteArrayOutputStream File)
   (java.nio.charset StandardCharsets)
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute)
   (java.util List)))

(def ^:private default-fixtures-dir "spec/fixtures")

(def ^:private default-ledger-candidates
  ["ledger.yaml" "ledger.yml" "ledger.json"
   "ablation.yaml" "ablation.yml" "ablation.json"
   "ablation-ledger.yaml" "ablation-ledger.yml" "ablation-ledger.json"])

(defn- discover-fixture-dirs
  [fixtures-dir]
  (let [root (io/file fixtures-dir)]
    (->> (file-seq root)
         (filter #(= "case.yaml" (.getName ^File %)))
         (map #(.getParentFile ^File %))
         (sort-by #(.getPath ^File %))
         vec)))

(defn- read-case
  [^File dir]
  (let [case-file (io/file dir "case.yaml")
        parsed (yaml/parse-string (slurp case-file :encoding "UTF-8") {:key-fn keyword})]
    (when (result/err? parsed)
      (throw (ex-info (str "Failed parsing " (.getPath case-file))
                      {:errors (:errors parsed)})))
    (:value parsed)))

(defn- fixture-source-specs
  [^File dir case-spec]
  (mapv (fn [{:keys [source_id sources_dir]}]
          (str source_id "=" (.getPath (io/file dir sources_dir))))
        (:sources_mounts case-spec)))

(defn- discover-ledgers
  [^File dir]
  (into []
        (keep (fn [rel]
                (let [f (io/file dir rel)]
                  (when (.isFile f)
                    (.getPath f)))))
        default-ledger-candidates))

(defn- load-enforcement
  [^File dir case-spec]
  (when-let [rel (:enforcement_file case-spec)]
    (let [f (io/file dir rel)
          parsed (json/parse-string (slurp f :encoding "UTF-8") true)
          decoded (schema/decode :skill/EffectiveEnforcement parsed)
          validated (schema/validate :skill/EffectiveEnforcement decoded)]
      (when (result/err? validated)
        (throw (ex-info (str "Invalid enforcement fixture " (.getPath f))
                        {:errors (:errors validated)})))
      (:value validated))))

(defn- load-skill-fixture
  [^File dir case-spec]
  (let [skill-file (io/file dir "skill.yaml")
        skill-yaml (slurp skill-file :encoding "UTF-8")
        ledgers (discover-ledgers dir)
        proj-res (fs/read-project-dir (.getPath dir)
                                      (cond-> {}
                                        (seq ledgers) (assoc :ledgers ledgers)))
        _ (when (result/err? proj-res)
            (throw (ex-info (str "Failed reading fixture " (.getPath dir))
                            {:errors (:errors proj-res)})))
        mount-specs (fixture-source-specs dir case-spec)
        store-res (if (seq mount-specs)
                    (sources/open-source-store mount-specs {:include-inventory? true})
                    (result/ok {:source-store nil :inventory {}}))
        _ (when (result/err? store-res)
            (throw (ex-info (str "Failed opening fixture sources " (.getPath dir))
                            {:errors (:errors store-res)})))
        raw-project (-> (:value proj-res)
                        (dissoc :document-yaml :ir)
                        (assoc :skill-yaml skill-yaml))]
    {:raw-project raw-project
     :enforcement (load-enforcement dir case-spec)
     :source-store (:source-store (:value store-res))
     :source-inventory (:inventory (:value store-res))}))

(defn- check-contains
  [label fname content needles]
  (doseq [needle needles]
    (is (string/includes? (or content "") needle)
        (str label " " fname " missing " (pr-str needle)))))

(defn- check-not-contains
  [label fname content needles]
  (doseq [needle needles]
    (is (not (string/includes? (or content "") needle))
        (str label " " fname " unexpectedly contained " (pr-str needle)))))

(defn- run-in-process-fixture!
  [^File dir]
  (let [label (.getPath dir)
        case-spec (read-case dir)
        {:keys [raw-project enforcement source-store source-inventory]}
        (load-skill-fixture dir case-spec)]
    (testing label
      (case (:kind case-spec)
        "pilot-linter-heavy"
        (let [build-res (api/build raw-project {:profile (:profile case-spec)
                                                :as-of (:as_of case-spec)})
              enforced-res (api/build raw-project {:profile (:profile case-spec)
                                                   :enforcement enforcement
                                                   :as-of (:as_of case-spec)})
              composed-res (api/compose-linters [raw-project] {})
              verify-res (api/verify raw-project {:strict? true
                                                  :as-of (:as_of case-spec)})]
          (is (result/ok? build-res) (pr-str (:errors build-res)))
          (is (result/ok? enforced-res) (pr-str (:errors enforced-res)))
          (is (result/ok? composed-res) (pr-str (:errors composed-res)))
          (is (result/ok? verify-res) (pr-str (:errors verify-res)))
          (when (result/ok? build-res)
            (let [files (get-in build-res [:value :files])]
              (is (= (vec (sort (:expected_files case-spec))) (vec (keys files)))
                  (str label " emitted files"))
              (check-contains label "SKILL.md" (get files "SKILL.md") (:skill_contains case-spec))
              (check-not-contains label "SKILL.md" (get files "SKILL.md") (:skill_not_contains case-spec))
              (check-contains label "handbook.md" (get files "handbook.md") (:handbook_contains case-spec))
              (check-contains label "rationale.md" (get files "rationale.md") (:rationale_contains case-spec))))
          (when (result/ok? enforced-res)
            (check-contains label "SKILL.md (enforced)"
                            (get-in enforced-res [:value :files "SKILL.md"])
                            (:enforced_skill_contains case-spec)))
          (when (result/ok? verify-res)
            (is (= (:expected_exit case-spec) (get-in verify-res [:value :exit_code]))
                (str label " verify exit_code"))))

        "pilot-principles-heavy"
        (let [build-res (api/build raw-project {:all-profiles true
                                                :as-of (:as_of case-spec)})
              verify-res (api/verify raw-project {:strict? true
                                                  :as-of (:as_of case-spec)})]
          (is (result/ok? build-res) (pr-str (:errors build-res)))
          (is (result/ok? verify-res) (pr-str (:errors verify-res)))
          (when (result/ok? build-res)
            (let [files (get-in build-res [:value :files])]
              (is (= (vec (sort (:expected_files case-spec))) (vec (keys files)))
                  (str label " emitted files"))
              (check-contains label "profiles/legacy/SKILL.md"
                              (get files "profiles/legacy/SKILL.md")
                              (:legacy_contains case-spec))
              (check-not-contains label "profiles/legacy/SKILL.md"
                                  (get files "profiles/legacy/SKILL.md")
                                  (:legacy_not_contains case-spec))
              (check-contains label "profiles/small/SKILL.md"
                              (get files "profiles/small/SKILL.md")
                              (:small_contains case-spec))
              (check-contains label "profiles/frontier/SKILL.md"
                              (get files "profiles/frontier/SKILL.md")
                              (:frontier_contains case-spec))
              (check-not-contains label "profiles/frontier/SKILL.md"
                                  (get files "profiles/frontier/SKILL.md")
                                  (:frontier_not_contains case-spec))
              (check-contains label "handbook.md"
                              (get files "handbook.md")
                              (:handbook_contains case-spec))
              (check-not-contains label "handbook.md"
                                  (get files "handbook.md")
                                  (:handbook_not_contains case-spec))
              (check-contains label "rationale.md"
                              (get files "rationale.md")
                              (:rationale_contains case-spec))))
          (when (result/ok? verify-res)
            (is (= (:expected_exit case-spec) (get-in verify-res [:value :exit_code]))
                (str label " verify exit_code"))
            (is (= 1 (get-in verify-res [:value :synth :summary :fresh]))
                (str label " fresh synth node"))))

        "pilot-source-anchored"
        (let [build-res (api/build raw-project {:profile (:profile case-spec)
                                                :as-of (:as_of case-spec)
                                                :source-store source-store})
              verify-res (api/verify raw-project {:strict? true
                                                  :as-of (:as_of case-spec)
                                                  :source-store source-store
                                                  :source-inventory source-inventory})
              pairs-res (api/pairs raw-project {})]
          (is (result/ok? build-res) (pr-str (:errors build-res)))
          (is (result/ok? verify-res) (pr-str (:errors verify-res)))
          (is (result/ok? pairs-res) (pr-str (:errors pairs-res)))
          (when (result/ok? build-res)
            (let [files (get-in build-res [:value :files])]
              (is (= (vec (sort (:expected_files case-spec))) (vec (keys files)))
                  (str label " emitted files"))
              (check-contains label "SKILL.md" (get files "SKILL.md") (:skill_contains case-spec))))
          (when (result/ok? verify-res)
            (let [v (:value verify-res)
                  dsum (get-in v [:drift :summary])
                  exp-d (:expected_drift_summary case-spec)
                  exp-vs (:expected_verification_status_counts case-spec)]
              (is (= (:expected_exit case-spec) (:exit_code v)) (str label " verify exit_code"))
              (is (= (:fresh exp-d) (:fresh dsum)) (str label " drift fresh"))
              (is (= (:unanchored exp-d) (:unanchored dsum)) (str label " drift unanchored"))
              (is (= (:watch_gaps exp-d) (:watch_gaps dsum)) (str label " watch_gaps"))
              (is (= exp-vs (get-in v [:observations :verification_status_counts]))
                  (str label " verification_status_counts"))
              (is (= 1 (count (get-in v [:observations :release_ranges])))
                  (str label " release_ranges count"))))
          (when (result/ok? pairs-res)
            (is (= (:expected_pairs_count case-spec)
                   (count (get-in pairs-res [:value :pairs])))
                (str label " pairs count"))))

        "verify-edge-case"
        (let [verify-res (api/verify raw-project {:strict? true
                                                  :as-of (:as_of case-spec)
                                                  :source-store source-store
                                                  :source-inventory source-inventory})
              strict-ab-res (api/verify raw-project {:strict-ablation? true
                                                     :skip-drift? true
                                                     :as-of (:as_of case-spec)})]
          (is (result/ok? verify-res) (pr-str (:errors verify-res)))
          (is (result/ok? strict-ab-res) (pr-str (:errors strict-ab-res)))
          (when (result/ok? verify-res)
            (let [v (:value verify-res)]
              (is (= (:expected_exit case-spec) (:exit_code v)) (str label " verify exit_code"))
              (is (= (:expected_quote_drift case-spec) (get-in v [:drift :summary :quote-drift]))
                  (str label " quote-drift count"))
              (is (= (:expected_watch_gaps case-spec) (get-in v [:drift :summary :watch_gaps]))
                  (str label " watch_gaps count"))
              (is (= (:expected_ablation_warn_count case-spec) (count (get-in v [:ablation :warnings])))
                  (str label " ablation warnings count"))))
          (when (result/ok? strict-ab-res)
            (is (= (:strict_ablation_expected_exit case-spec)
                   (get-in strict-ab-res [:value :exit_code]))
                (str label " strict-ablation exit_code"))))

        (throw (ex-info (str "Unknown conformance fixture kind: " (:kind case-spec))
                        {:dir label}))))))

(deftest conformance-suite-in-process-test
  (let [dirs (discover-fixture-dirs default-fixtures-dir)]
    (is (seq dirs) "Expected conformance fixtures under spec/fixtures/")
    (doseq [dir dirs]
      (run-in-process-fixture! dir))))

(defn- exec-bin
  [argv]
  (let [pb (ProcessBuilder. ^List (mapv str argv))
        proc (.start pb)
        out-baos (ByteArrayOutputStream.)
        err-baos (ByteArrayOutputStream.)
        out-f (future (.transferTo (.getInputStream proc) out-baos))
        err-f (future (.transferTo (.getErrorStream proc) err-baos))
        code (.waitFor proc)]
    @out-f
    @err-f
    {:exit code
     :out (String. (.toByteArray out-baos) StandardCharsets/UTF_8)
     :err (String. (.toByteArray err-baos) StandardCharsets/UTF_8)}))

(defn- delete-tree!
  [^File root]
  (when (.exists root)
    (doseq [^File f (reverse (file-seq root))]
      (.delete f))))

(defn- read-dir-files
  [^File root]
  (let [root-path (.toPath root)]
    (into (sorted-map)
          (keep (fn [^File f]
                  (when (.isFile f)
                    [(str (.relativize root-path (.toPath f)))
                     (slurp f :encoding "UTF-8")])))
          (file-seq root))))

(defn- assert-eq!
  [msg expected actual]
  (when (not= expected actual)
    (throw (ex-info msg {:expected expected :actual actual}))))

(defn- assert-build-parity!
  [label bin-path _dir cli-args expected-files-map]
  (let [out-dir (.toFile (Files/createTempDirectory "asc-conf-out-" (into-array FileAttribute [])))]
    (try
      (let [res (exec-bin (concat [bin-path] cli-args ["--out" (.getPath out-dir)]))]
        (assert-eq! (str label " CLI exit mismatch (stderr=" (:err res) ")") 0 (:exit res))
        (let [actual-files (read-dir-files out-dir)]
          (assert-eq! (str label " file list parity mismatch")
                      (vec (keys expected-files-map))
                      (vec (keys actual-files)))
          (doseq [[rel expected-content] expected-files-map]
            (assert-eq! (str label " byte-for-byte parity mismatch in " rel)
                        expected-content
                        (get actual-files rel)))))
      (finally
        (delete-tree! out-dir)))))

(defn- run-cli-fixture!
  [bin-path ^File dir]
  (let [label (.getPath dir)
        case-spec (read-case dir)
        {:keys [raw-project enforcement source-store]} (load-skill-fixture dir case-spec)
        source-args (vec (mapcat (fn [spec] ["--source" spec])
                                 (fixture-source-specs dir case-spec)))]
    (case (:kind case-spec)
      "pilot-linter-heavy"
      (let [api-build (api/build raw-project {:profile (:profile case-spec)
                                              :as-of (:as_of case-spec)})
            api-enforced (api/build raw-project {:profile (:profile case-spec)
                                                 :enforcement enforcement
                                                 :as-of (:as_of case-spec)})
            api-composed (api/compose-linters [raw-project] {})]
        (assert-build-parity!
         (str label " [build]")
         bin-path dir
         ["build" "--project" (.getPath dir)
          "--profile" (:profile case-spec)
          "--as-of" (:as_of case-spec)]
         (get-in api-build [:value :files]))
        (assert-build-parity!
         (str label " [build --enforcement]")
         bin-path dir
         ["build" "--project" (.getPath dir)
          "--profile" (:profile case-spec)
          "--enforcement" (.getPath (io/file dir (:enforcement_file case-spec)))
          "--as-of" (:as_of case-spec)]
         (get-in api-enforced [:value :files]))
        (assert-build-parity!
         (str label " [compose-linters]")
         bin-path dir
         ["compose-linters" "--in" (.getPath dir)]
         (get-in api-composed [:value :files]))
        (let [v-res (exec-bin [bin-path "verify" "--project" (.getPath dir)
                               "--strict" "--as-of" (:as_of case-spec) "--format" "json"])
              v-json (json/parse-string (:out v-res) true)]
          (assert-eq! (str label " CLI verify exit") (:expected_exit case-spec) (:exit v-res))
          (assert-eq! (str label " CLI verify passed?") true (:passed? v-json))))

      "pilot-principles-heavy"
      (let [api-build (api/build raw-project {:all-profiles true
                                              :as-of (:as_of case-spec)})]
        (assert-build-parity!
         (str label " [build --all-profiles]")
         bin-path dir
         ["build" "--project" (.getPath dir)
          "--all-profiles"
          "--as-of" (:as_of case-spec)]
         (get-in api-build [:value :files]))
        (let [v-res (exec-bin [bin-path "verify" "--project" (.getPath dir)
                               "--strict" "--as-of" (:as_of case-spec) "--format" "json"])
              v-json (json/parse-string (:out v-res) true)]
          (assert-eq! (str label " CLI verify exit") (:expected_exit case-spec) (:exit v-res))
          (assert-eq! (str label " CLI verify synth fresh") 1 (get-in v-json [:synth :summary :fresh]))))

      "pilot-source-anchored"
      (let [api-build (api/build raw-project {:profile (:profile case-spec)
                                              :as-of (:as_of case-spec)
                                              :source-store source-store})
            api-pairs (api/pairs raw-project {})]
        (assert-build-parity!
         (str label " [build]")
         bin-path dir
         (concat ["build" "--project" (.getPath dir)
                  "--profile" (:profile case-spec)
                  "--as-of" (:as_of case-spec)]
                 source-args)
         (get-in api-build [:value :files]))
        (let [v-res (exec-bin (concat [bin-path "verify" "--project" (.getPath dir)
                                       "--strict" "--as-of" (:as_of case-spec) "--format" "json"]
                                      source-args))
              v-json (json/parse-string (:out v-res) true)
              p-res (exec-bin [bin-path "pairs" "--project" (.getPath dir) "--format" "json"])
              p-json (json/parse-string (:out p-res) true)]
          (assert-eq! (str label " CLI verify exit") (:expected_exit case-spec) (:exit v-res))
          (assert-eq! (str label " CLI drift fresh")
                      (get-in case-spec [:expected_drift_summary :fresh])
                      (get-in v-json [:drift :summary :fresh]))
          (assert-eq! (str label " CLI drift unanchored")
                      (get-in case-spec [:expected_drift_summary :unanchored])
                      (get-in v-json [:drift :summary :unanchored]))
          (assert-eq! (str label " CLI watch_gaps")
                      (get-in case-spec [:expected_drift_summary :watch_gaps])
                      (get-in v-json [:drift :summary :watch_gaps]))
          (assert-eq! (str label " CLI pairs exit") 0 (:exit p-res))
          (assert-eq! (str label " CLI pairs node_ids parity")
                      (mapv :node_id (get-in api-pairs [:value :pairs]))
                      (mapv :node_id (:pairs p-json)))))

      "verify-edge-case"
      (let [v-res (exec-bin (concat [bin-path "verify" "--project" (.getPath dir)
                                     "--strict" "--as-of" (:as_of case-spec) "--format" "json"]
                                    source-args))
            v-json (json/parse-string (:out v-res) true)
            sa-res (exec-bin [bin-path "verify" "--project" (.getPath dir)
                              "--strict-ablation" "--no-drift"
                              "--as-of" (:as_of case-spec) "--format" "json"])]
        (assert-eq! (str label " CLI verify exit") (:expected_exit case-spec) (:exit v-res))
        (assert-eq! (str label " CLI quote-drift")
                    (:expected_quote_drift case-spec)
                    (get-in v-json [:drift :summary :quote-drift]))
        (assert-eq! (str label " CLI watch_gaps")
                    (:expected_watch_gaps case-spec)
                    (get-in v-json [:drift :summary :watch_gaps]))
        (assert-eq! (str label " CLI strict-ablation exit")
                    (:strict_ablation_expected_exit case-spec)
                    (:exit sa-res)))

      (throw (ex-info (str "Unknown conformance fixture kind: " (:kind case-spec))
                      {:dir label})))))

(defn -main
  "Standalone CLI conformance entrypoint: `--bin <path> [--fixtures <dir>]`."
  [& args]
  (let [opts (loop [rem args
                    acc {:fixtures default-fixtures-dir}]
               (cond
                 (empty? rem) acc
                 (= "--bin" (first rem)) (recur (drop 2 rem) (assoc acc :bin (second rem)))
                 (= "--fixtures" (first rem)) (recur (drop 2 rem) (assoc acc :fixtures (second rem)))
                 :else (throw (ex-info (str "Unknown argument: " (first rem)) {:args args}))))]
    (when (string/blank? (:bin opts))
      (binding [*out* *err*]
        (println "Usage: clojure -Sdeps '{:paths [\"src\" \"resources\" \"test\"]}' -M -m agent-skills-citena.conformance-test --bin <path> [--fixtures <dir>]"))
      (System/exit 2))
    (let [dirs (discover-fixture-dirs (:fixtures opts))
          cli-dirs (filterv #(= "both" (:mode (read-case %))) dirs)]
      (when (empty? cli-dirs)
        (binding [*out* *err*]
          (println "No CLI conformance fixtures found under" (:fixtures opts)))
        (System/exit 2))
      (doseq [dir cli-dirs]
        (run-cli-fixture! (:bin opts) dir))
      (println (str "CLI conformance OK (" (count cli-dirs) " fixtures, byte-for-byte parity verified)"))
      (shutdown-agents))))
