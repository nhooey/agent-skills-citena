(ns agent-skills-citena.cli
  "Static AOT/GraalVM-safe offline CLI shell for `agent-skills-citena` built on
  `babashka.cli`.

  Zero `requiring-resolve` calls are used so AOT uberjars and GraalVM
  `native-image` closed-world analysis stay intact.

  Exit-code truth table:
  - `0`: success (including `ablation_policy: warn` warnings without
    `--strict-ablation`).
  - `1`: verification failure (drift, `:watch` gap, `linter_rule` conflict,
    `synth.lock.json` mismatch, or ablation failure under `--strict-ablation`).
  - `2`: CLI usage error, invalid manifest/schema input, or path/symlink
    containment violation.
  - `3`: unexpected I/O or external `synth --cmd` execution failure."
  (:gen-class)
  (:require
   [agent-skills-citena.api :as api]
   [agent-skills-citena.schema :as schema]
   [agent-skills-citena.verify :as verify-mod]
   [babashka.cli :as cli]
   [babashka.fs :as bfs]
   [cheshire.core :as json]
   [citena.hash :as hash]
   [citena.result :as result]
   [citena.schema :as citena-schema]
   [citena.shell.fs :as fs]
   [citena.shell.sources :as sources]
   [citena.shell.synth-cmd :as synth-cmd]
   [clojure.java.io :as io]
   [clojure.string :as string]
   [medley.core :as medley])
  (:import
   (java.io IOException)))

(def ^:private version-resource "agent_skills_citena/VERSION")

(def ^:private cached-version
  (delay
    (if-let [url (io/resource version-resource)]
      (string/trim (slurp url :encoding "UTF-8"))
      "unknown")))

(defn cli-version
  "Returns the shipped `agent-skills-citena` version string."
  []
  @cached-version)

(def ^:private exit-ok 0)
(def ^:private exit-check-failed 1)
(def ^:private exit-usage-or-schema 2)
(def ^:private exit-io-or-exec 3)

(def ^:private io-or-exec-error-codes
  #{:fs/io-error
    :sources/io-error
    :cli/io-error
    :synth/timeout
    :synth/command-failed
    :synth/stdout-limit-exceeded
    :synth/io-error
    :synth/invalid-utf8})

(def ^:private check-failed-error-codes
  #{:compose/missing-synth-output
    :emit/profile-conditional-linter-divergence
    :linters/conflict
    :linters/missing-agent-reason
    :linters/unknown-target
    :linters/invalid-hook-trigger
    :linter/conflicting-rule
    :linter/duplicate-rule})

(defn- corrupt-synth-lock-error?
  [err]
  (let [path (:path err)
        code (:code err)]
    (and (= :synth-lock (first path))
         (contains? #{:api/invalid-json :schema/invalid :fs/json-parse-error} code))))

(defn exit-code-for-error
  "Maps a structured `citena.result` error map to exit code `1`, `2`, or `3`."
  [err]
  (let [code (:code err)
        ns-part (when (keyword? code) (namespace code))]
    (cond
      (contains? io-or-exec-error-codes code) exit-io-or-exec
      (= "graph" ns-part) exit-check-failed
      (= "policy" ns-part) exit-check-failed
      (contains? check-failed-error-codes code) exit-check-failed
      (and (= "ablation" ns-part) (not= :ablation/invalid-policy code)) exit-check-failed
      (corrupt-synth-lock-error? err) exit-check-failed
      :else exit-usage-or-schema)))

(defn exit-code-for-errors
  "Computes the CLI exit code for a non-empty vector of structured error maps."
  [errors]
  (let [codes (mapv exit-code-for-error errors)]
    (cond
      (some #(= exit-io-or-exec %) codes) exit-io-or-exec
      (and (seq codes) (every? #(= exit-check-failed %) codes)) exit-check-failed
      :else exit-usage-or-schema)))

(defn- format-json
  [data]
  (str (hash/canonical-json data) "\n"))

(defn- format-error-code
  [code]
  (cond
    (keyword? code) (if-let [ns-part (namespace code)]
                      (str ns-part "/" (name code))
                      (name code))
    (some? code) (str code)
    :else ""))

(defn- format-error-output
  [fmt errors]
  (if (= "json" fmt)
    {:stdout (format-json {:ok false :errors errors})
     :stderr ""}
    {:stdout ""
     :stderr (str (string/join
                   "\n"
                   (map (fn [{:keys [code message path]}]
                          (str "error [" (format-error-code code) "]"
                               (when (seq path)
                                 (str " " (string/join "." (map #(if (keyword? %) (name %) (str %)) path))))
                               ": " message))
                        errors))
                  "\n")}))

(defn- error-response
  [fmt errors]
  (merge {:exit (exit-code-for-errors errors)}
         (format-error-output fmt errors)))

(defn- result->cli-response
  ([fmt res ok-fn]
   (result->cli-response fmt res ok-fn error-response))
  ([fmt res ok-fn err-resp-fn]
   (if (result/err? res)
     (err-resp-fn fmt (:errors res))
     (ok-fn (:value res)))))

(defn- validate-out-dir-arg
  [out-dir]
  (cond
    (or (not (string? out-dir)) (string/blank? out-dir))
    (result/err :cli/invalid-out "Output directory --out must not be blank")

    (or (string/includes? out-dir "\u0000")
        (string/includes? out-dir "\r")
        (string/includes? out-dir "\n"))
    (result/err :fs/path-escape "Output directory --out contains forbidden control characters")

    :else
    (let [p (bfs/path out-dir)]
      (if (some #(= ".." (str %)) p)
        (result/err :fs/path-escape
                    (str "Output directory --out must not contain '..' traversal: " out-dir))
        (result/ok out-dir)))))

(defn- check-or-write-outputs
  [opts fmt out-dir files {:keys [check-ok check-fail write-human-fn]}]
  (result->cli-response
   fmt
   (validate-out-dir-arg out-dir)
   (fn [valid-out]
     (if (:check opts)
       (result->cli-response
        fmt
        (fs/check-outputs valid-out files)
        (fn [chk]
          {:exit (if (:up-to-date? chk) exit-ok exit-check-failed)
           :stdout (if (= "json" fmt)
                     (format-json chk)
                     (if (:up-to-date? chk) check-ok check-fail))
           :stderr ""}))
       (result->cli-response
        fmt
        (fs/write-outputs-atomically! valid-out files)
        (fn [wr]
          {:exit exit-ok
           :stdout (if (= "json" fmt)
                     (format-json wr)
                     (write-human-fn wr))
           :stderr ""}))))))

(defn- split-cmd-argv
  "Splits trailing `--cmd ARGV...` or `--cmd=PROG ARGV...` out of raw CLI args
  before `babashka.cli` option parsing so downstream flags are never swallowed
  by `agent-skills-citena synth`."
  [args]
  (let [v (vec args)
        idx (first (keep-indexed (fn [i a]
                                   (when (or (= "--cmd" a)
                                             (string/starts-with? (str a) "--cmd="))
                                     i))
                                 v))]
    (if (nil? idx)
      [v nil]
      (let [tok (nth v idx)
            before (subvec v 0 idx)
            after (subvec v (inc idx))
            trimmed-after (if (= "--" (first after))
                            (vec (rest after))
                            (vec after))]
        (if (= "--cmd" tok)
          [before trimmed-after]
          [before (into [(subs tok (count "--cmd="))] trimmed-after)])))))

(def ^:private format-opt-spec
  {:ref "<human|json>"
   :coerce :string
   :default "human"
   :desc "Output format"
   :validate {:pred #{"human" "json"}
              :ex-msg (fn [{:keys [value]}]
                        (str "Invalid --format value (expected human or json): " value))}})

(def ^:private project-base-spec
  {:project {:ref "<dir|file>" :desc "Skill project directory or skill.yaml file (default .)"}
   :config {:ref "<file>" :desc "Override citena.yaml configuration path"}
   :source {:ref "<ID=DIR>" :coerce [:string] :desc "Read-only offline source directory mapping (repeatable)"}
   :sources {:ref "<file>" :desc "Override sources.yaml path"}
   :citations {:ref "<file>" :desc "Override citations.yaml path"}
   :ledger {:ref "<file>" :coerce [:string] :desc "Observation or ablation ledger path (repeatable)"}
   :lock {:ref "<file>" :desc "Override synth.lock.yaml path"}
   :watch {:ref "<file>" :desc "Override watch.yaml path"}
   :allow-store-root {:ref "<path>" :coerce [:string] :desc "Declared read-only /nix/store symlink root (repeatable)"}
   :show-private {:coerce :boolean :desc "Disable private witness redaction"}
   :format format-opt-spec})

(def ^:private skill-manifest-candidates
  ["skill.yaml" "skill.yml" "skill.json"])

(def ^:private default-ledger-candidates
  ["ledger.yaml" "ledger.yml" "ledger.json"
   "ablation.yaml" "ablation.yml" "ablation.json"
   "ablation-ledger.yaml" "ablation-ledger.yml" "ablation-ledger.json"])

(defn- discover-existing-files
  [dir candidates]
  (into []
        (keep (fn [rel]
                (let [p (bfs/path (str dir) rel)]
                  (when (bfs/regular-file? p)
                    (str p)))))
        candidates))

(defn- read-skill-manifest-file
  [skill-path]
  (let [lower (string/lower-case (str skill-path))]
    (if (string/ends-with? lower ".json")
      (result/map-ok (fs/read-json-file skill-path) #(hash-map :skill %))
      (result/map-ok (fs/read-utf8-file skill-path) #(hash-map :skill-yaml %)))))

(defn- resolve-skill-target
  [project-arg]
  (let [target (or project-arg ".")
        p (bfs/path (str target))]
    (cond
      (not (bfs/exists? p))
      (result/err :fs/not-found (str "Skill project path not found: " target))

      (bfs/regular-file? p)
      (result/ok {:project-dir (or (some-> (bfs/parent p) str) ".")
                  :skill-path (str p)})

      (bfs/directory? p)
      (if-let [found (first (discover-existing-files p skill-manifest-candidates))]
        (result/ok {:project-dir (str p)
                    :skill-path found})
        (result/err :fs/not-found
                    (str "No skill.yaml, skill.yml, or skill.json found in " target)))

      :else
      (result/err :fs/not-found (str "Unsupported skill project path: " target)))))

(defn- load-enforcement-file
  [path]
  (if (nil? path)
    (result/ok nil)
    (let [lower (string/lower-case (str path))
          parsed-res (if (or (string/ends-with? lower ".yaml")
                             (string/ends-with? lower ".yml"))
                       (fs/read-yaml-file path {:key-fn keyword})
                       (fs/read-json-file path))]
      (result/bind
       parsed-res
       (fn [raw]
         (cond
           (not (map? raw))
           (result/err :schema/invalid
                       (str "Enforcement file must contain a JSON/YAML object: " path)
                       [:enforcement])

           (or (contains? raw :rules) (contains? raw "rules"))
           (let [decoded (schema/decode :skill/EffectiveEnforcement raw)]
             (result/map-error-path
              (schema/validate :skill/EffectiveEnforcement decoded)
              [:enforcement]))

           :else
           (result/ok raw)))))))

(defn- resolve-citena-dir
  [project-dir]
  (let [citena-sub (bfs/path (str project-dir) "citena")]
    (if (fs/dir-has-manifests? citena-sub)
      (str citena-sub)
      (str project-dir))))

(defn- discover-project-ledgers
  [project-dir citena-dir]
  (let [in-citena (discover-existing-files citena-dir default-ledger-candidates)
        in-root (when (not= citena-dir project-dir)
                  (discover-existing-files project-dir default-ledger-candidates))]
    (vec (distinct (concat in-citena in-root)))))

(defn- load-skill-project-and-sources
  [opts need-inventory?]
  (result/let-ok [{:keys [project-dir skill-path]} (resolve-skill-target (:project opts))
                  skill-entry (read-skill-manifest-file skill-path)
                  :let [citena-dir (resolve-citena-dir project-dir)
                        explicit-ledgers (:ledger opts)
                        discovered-ledgers (if (seq explicit-ledgers)
                                             explicit-ledgers
                                             (discover-project-ledgers project-dir citena-dir))
                        file-opts {:config (:config opts)
                                   :sources (:sources opts)
                                   :citations (:citations opts)
                                   :ledgers (when (seq discovered-ledgers) discovered-ledgers)
                                   :lock (:lock opts)
                                   :watch (:watch opts)}]
                  raw-dir (fs/read-project-dir citena-dir file-opts)
                  normalized-dir (verify-mod/normalize-raw-files raw-dir)
                  enforcement (load-enforcement-file (:enforcement opts))
                  :let [include-inventory? (and need-inventory?
                                                (some? (:watch normalized-dir)))
                        decoded-sources (when-let [s (:sources normalized-dir)]
                                          (let [d (citena-schema/decode :citena/SourcesCatalog s)]
                                            (when (map? d) (:sources d))))
                        snaps-dir (or (get-in normalized-dir [:defaults :project :snapshots_dir])
                                      (get-in normalized-dir [:defaults "project" "snapshots_dir"])
                                      "snapshots")]
                  explicit-res
                  (if (seq (:source opts))
                    (sources/open-source-store (:source opts)
                                               {:allowed-store-roots (:allow-store-root opts)
                                                :include-inventory? include-inventory?})
                    (result/ok {:source-store nil :inventory {}}))
                  snap-res
                  (sources/open-snapshot-store citena-dir
                                               {:sources-map decoded-sources
                                                :snapshots-dir snaps-dir
                                                :allowed-store-roots (:allow-store-root opts)
                                                :include-inventory? include-inventory?})]
    (result/ok {:raw-project (-> normalized-dir
                                 (dissoc :document :ir)
                                 (merge skill-entry)
                                 (assoc :skill-path skill-path))
                :enforcement enforcement
                :source-store (sources/compose-source-stores (:source-store explicit-res)
                                                             (:source-store snap-res))
                :source-inventory (merge (:inventory snap-res) (:inventory explicit-res))})))

(defn- format-drift-summary-line
  [s]
  (str "drift: total=" (:total s 0)
       " fresh=" (:fresh s 0)
       " ambient_update=" (:ambient_update s 0)
       " context_drift=" (:context_drift s 0)
       " quote_drift=" (:quote_drift s 0)
       " unanchored=" (:unanchored s 0)
       " watch-gaps=" (:watch_gaps s 0)
       "\n"))

(defn- human-verify
  [v]
  (let [d-sum (get-in v [:drift :summary])
        s-sum (get-in v [:synth :summary])
        ab (:ablation v)
        linter (:linter v)]
    (str (if (:passed? v) "verify: OK" "verify: FAILED")
         " (strict=" (boolean (:strict? v))
         ", ablation=" (name (or (:policy ab) :warn))
         "/" (name (or (:status ab) :passed)) ")\n"
         (format-drift-summary-line d-sum)
         "synth: total=" (:total s-sum 0)
         " fresh=" (:fresh s-sum 0) "\n"
         "linters: checked=" (:rules_checked linter 0)
         " failures=" (count (:failures linter))
         " warnings=" (count (:warnings linter)) "\n"
         "ablation: ledgers=" (get-in ab [:summary :ledgers_checked] 0)
         " warnings=" (count (:warnings ab))
         " failures=" (count (:failures ab)) "\n"
         (when (seq (:warnings v))
           (str "warnings:\n"
                (string/join ""
                             (map (fn [w]
                                    (str "  - [" (format-error-code (:code w)) "] " (:message w) "\n"))
                                  (:warnings v)))))
         (when (seq (:failures v))
           (str "failures: " (string/join ", " (map format-error-code (:failures v))) "\n")))))

(defn- human-drift
  [report]
  (str (format-drift-summary-line (:summary report))
       (string/join ""
                    (for [item (:results report)]
                      (str "  - " (:source_id item)
                           (when-let [cid (:citation_id item)] (str " (" cid ")"))
                           ": " (name (:status item))
                           " [" (name (:reason item)) "]\n")))))

(defn- human-recover
  [val]
  (let [props (:proposals val)]
    (if (empty? props)
      "recover: no drifted citations requiring recovery\n"
      (str "recover: " (count props) " proposal(s) (mutated=false)\n"
           (string/join ""
                        (for [p props]
                          (str "  - " (:source_id p)
                               (when-let [cid (:citation_id p)] (str " (" cid ")"))
                               ": " (count (:candidates p)) " candidate(s)\n")))))))

(defn- human-synth-plan
  [plan]
  (if (:up_to_date? plan)
    "synth: up to date\n"
    (str "synth: " (count (:items plan)) " stale/missing/corrupt node(s)\n"
         (string/join ""
                      (for [it (:items plan)]
                        (str "  - " (:node_id it) ": " (name (:status it)) "\n"))))))

(defn- handle-verify
  [opts fmt]
  (result->cli-response
   fmt
   (result/let-ok [{:keys [raw-project enforcement source-store source-inventory]}
                   (load-skill-project-and-sources opts true)]
     (api/verify raw-project
                 (medley/assoc-some
                  {:strict? (boolean (:strict opts))
                   :strict-ablation? (boolean (:strict-ablation opts))
                   :skip-drift? (boolean (:no-drift opts))
                   :public-only? (boolean (:public-only opts))
                   :show-private (boolean (:show-private opts))
                   :source-store source-store
                   :source-inventory source-inventory}
                  :enforcement enforcement
                  :as-of (:as-of opts)
                  :target-release (:target-release opts)
                  :ablation-policy (:ablation-policy opts)
                  :profile (:profile opts))))
   (fn [v]
     {:exit (:exit_code v)
      :stdout (if (= "json" fmt) (format-json v) (human-verify v))
      :stderr ""})))

(defn- handle-build
  [opts fmt]
  (if (and (:profile opts) (:all-profiles opts))
    (error-response fmt [(result/error :cli/conflicting-flags
                                       "Specify either --profile or --all-profiles, not both")])
    (result->cli-response
     fmt
     (result/let-ok [{:keys [raw-project enforcement source-store]}
                     (load-skill-project-and-sources opts false)]
       (api/build raw-project
                  (medley/assoc-some
                   {:all-profiles (boolean (:all-profiles opts))
                    :show-private (boolean (:show-private opts))
                    :require-synth? true
                    :source-store source-store}
                   :profile (:profile opts)
                   :enforcement enforcement
                   :as-of (:as-of opts)
                   :include-profile-metadata? (when (:include-profile-metadata opts) true))))
     (fn [{:keys [files]}]
       (check-or-write-outputs
        opts fmt (or (:out opts) "out") files
        {:check-ok "build --check: OK\n"
         :check-fail "build --check: OUT OF DATE\n"
         :write-human-fn (fn [wr]
                           (str "build: wrote " (count (:written wr))
                                ", unchanged " (count (:unchanged wr))
                                " under " (:out-dir wr) "\n"))})))))

(defn- handle-compose-linters
  [opts fmt]
  (let [raw-inputs (if (seq (:in opts))
                     (:in opts)
                     [(or (:project opts) ".")])]
    (result->cli-response
     fmt
     (result/let-ok [loaded-inputs
                     (result/collect
                      (map (fn [in-path]
                             (result/let-ok [{:keys [skill-path]} (resolve-skill-target in-path)]
                               (read-skill-manifest-file skill-path)))
                           raw-inputs))
                     enforcement (load-enforcement-file (:enforcement opts))
                     res (api/compose-linters loaded-inputs
                                              (medley/assoc-some {}
                                                                 :enforcement enforcement))]
       (result/ok (:files res)))
     (fn [files]
       (if-let [out-dir (:out opts)]
         (check-or-write-outputs
          opts fmt out-dir files
          {:check-ok "compose-linters --check: OK\n"
           :check-fail "compose-linters --check: OUT OF DATE\n"
           :write-human-fn (fn [wr]
                             (str "compose-linters: wrote " (count (:written wr))
                                  ", unchanged " (count (:unchanged wr))
                                  " under " (:out-dir wr) "\n"))})
         {:exit exit-ok
          :stdout (if (= "json" fmt)
                    (format-json {:files files})
                    (str "compose-linters: " (count files) " file(s)\n"
                         (string/join "" (map #(str "  - " % "\n") (keys files)))))
          :stderr ""})))))

(defn- handle-drift
  [opts fmt]
  (result->cli-response
   fmt
   (result/let-ok [{:keys [raw-project source-store source-inventory]}
                   (load-skill-project-and-sources opts true)]
     (api/drift raw-project
                {:strict? (boolean (:strict opts))
                 :show-private (boolean (:show-private opts))
                 :source-store source-store
                 :source-inventory source-inventory}))
   (fn [report]
     (let [failed? (or (pos? (get-in report [:summary :failed] 0))
                       (and (:strict report)
                            (pos? (get-in report [:summary :watch_gaps] 0))))]
       {:exit (if failed? exit-check-failed exit-ok)
        :stdout (if (= "json" fmt) (format-json report) (human-drift report))
        :stderr ""}))))

(defn- handle-recover
  [opts fmt]
  (result->cli-response
   fmt
   (result/let-ok [{:keys [raw-project source-store]}
                   (load-skill-project-and-sources opts false)]
     (api/recover raw-project
                  {:source-store source-store
                   :show-private (boolean (:show-private opts))}))
   (fn [v]
     {:exit exit-ok
      :stdout (if (= "json" fmt) (format-json v) (human-recover v))
      :stderr ""})))

(defn- check-no-manifest-synth-cmd
  [raw-project]
  (let [defaults-map (:defaults raw-project)
        has-cfg-cmd? (or (some? (get-in defaults-map [:synthesis :cmd]))
                         (some? (get-in defaults-map ["synthesis" "cmd"])))]
    (if has-cfg-cmd?
      (result/err :synth/manifest-command-forbidden
                  "Manifest-embedded synthesis commands are forbidden; pass --cmd <argv> explicitly on the CLI")
      (result/ok raw-project))))

(defn- validate-timeout-opt
  [timeout-val]
  (cond
    (nil? timeout-val) (result/ok nil)
    (and (integer? timeout-val) (pos? timeout-val)) (result/ok (long timeout-val))
    :else (result/err :cli/invalid-args
                      (str "Invalid --timeout value (expected positive integer seconds): "
                           (pr-str timeout-val)))))

(defn- handle-synth
  [cmd-argv opts fmt]
  (let [write-mode? (boolean (or (:write opts) (some? cmd-argv)))]
    (if (and (:check opts) write-mode?)
      (error-response fmt [(result/error :cli/conflicting-flags
                                         "Specify either --check or --write/--cmd, not both")])
      (result->cli-response
       fmt
       (result/let-ok [timeout-sec (validate-timeout-opt (:timeout opts))
                       {:keys [raw-project source-store]}
                       (load-skill-project-and-sources opts false)
                       _ (check-no-manifest-synth-cmd raw-project)
                       :let [common-opts {:source-store source-store
                                          :node-ids (:node opts)
                                          :show-private (boolean (:show-private opts))}]]
         (if write-mode?
           (result/let-ok [valid-argv (synth-cmd/validate-argv cmd-argv)
                           :let [runner (synth-cmd/make-runner
                                         valid-argv
                                         (medley/assoc-some {} :timeout-seconds timeout-sec))]
                           lock-val (api/synth-lock raw-project
                                                    (assoc common-opts
                                                           :synthesizer runner
                                                           :force? (boolean (:force opts))))
                           :let [lock-p (bfs/path (:lock-path raw-project))
                                 parent-dir (or (some-> (bfs/parent lock-p) str) ".")
                                 filename (bfs/file-name lock-p)]
                           _ (fs/write-outputs-atomically! parent-dir {filename (:lock-yaml lock-val)})]
             (result/ok {:mode :write :val lock-val}))
           (result/map-ok (api/synth-plan raw-project common-opts)
                          #(hash-map :mode :plan :val %))))
       (fn [{:keys [mode val]}]
         (if (= :write mode)
           {:exit exit-ok
            :stdout (if (= "json" fmt)
                      (format-json (select-keys val [:updated_ids :reused_ids :lock]))
                      (str "synth: updated " (count (:updated_ids val))
                           ", reused " (count (:reused_ids val)) "\n"))
            :stderr ""}
           {:exit (if (:up_to_date? val) exit-ok exit-check-failed)
            :stdout (if (= "json" fmt) (format-json val) (human-synth-plan val))
            :stderr ""}))))))

(defn- handle-pairs
  [opts fmt]
  (result->cli-response
   fmt
   (result/let-ok [{:keys [raw-project]} (load-skill-project-and-sources opts false)]
     (api/pairs raw-project {:show-private (boolean (:show-private opts))}))
   (fn [res]
     {:exit exit-ok
      :stdout (if (= "json" fmt)
                (verify-mod/format-pairs-json res)
                (verify-mod/format-pairs-human res))
      :stderr ""})))

(defn- handle-provenance
  [opts fmt]
  (let [query-kw (keyword (:query opts))]
    (result->cli-response
     fmt
     (result/let-ok [{:keys [raw-project]} (load-skill-project-and-sources opts false)]
       (api/provenance raw-project
                       (medley/assoc-some
                        {:query query-kw
                         :show-private (boolean (:show-private opts))}
                        :target (:target opts))))
     (fn [v]
       {:exit exit-ok
        :stdout (if (= :report query-kw)
                  (if (= "json" fmt)
                    (format-json (:report v))
                    (:yaml v))
                  (if (= "json" fmt)
                    (format-json v)
                    (str (json/generate-string v {:pretty true}) "\n")))
        :stderr ""}))))

(defn- handle-schema-export
  [opts fmt]
  (let [schemas (:value (api/export-schemas))]
    (if-let [out-dir (:out opts)]
      (result->cli-response
       fmt
       (result/bind (validate-out-dir-arg out-dir)
                    #(fs/write-outputs-atomically! % schemas))
       (fn [wr]
         {:exit exit-ok
          :stdout (if (= "json" fmt)
                    (format-json wr)
                    (str "Exported " (count schemas) " schemas to " (:out-dir wr) "\n"))
          :stderr ""}))
      {:exit exit-ok
       :stdout (format-json schemas)
       :stderr ""})))

(defn- wrap-command
  [handler-fn]
  (fn [{:keys [opts]}]
    (let [fmt (or (:format opts) "human")]
      (try
        (handler-fn opts fmt)
        (catch clojure.lang.ExceptionInfo ex
          (if-let [err (:citena/containment-error (ex-data ex))]
            (error-response fmt [err])
            (error-response fmt [(result/error :cli/error (.getMessage ex))])))
        (catch IOException ex
          (error-response fmt [(result/error :cli/io-error
                                             (str "Unexpected I/O error: " (.getMessage ex)))]))
        (catch Exception ex
          (error-response fmt [(result/error :cli/io-error
                                             (str "Unexpected error: " (.getMessage ex)))]))))))

(defn- command-entry
  [cmds doc spec handler-fn & {:keys [epilog]}]
  (let [order (conj (vec (sort-by name (keys spec))) :help)]
    (medley/assoc-some
     {:cmds cmds
      :doc doc
      :spec spec
      :order order
      :restrict true
      :fn (wrap-command handler-fn)}
     :epilog epilog)))

(defn- command-table
  [synth-cmd-argv]
  [(command-entry
    ["verify"]
    "Verify skill manifest, drift, watch gaps, linter rules, synth.lock.yaml, and ablation ledgers offline"
    (merge project-base-spec
           {:profile {:ref "<name>" :desc "Expected skill profile for ablation checks"}
            :enforcement {:ref "<file>" :desc "Optional effective-enforcement.json/yaml override"}
            :as-of {:ref "<ISO>" :desc "Deterministic ISO-8601 instant for ledger expiration checks"}
            :target-release {:ref "<ver>" :desc "Target release version for release_range checks"}
            :strict {:coerce :boolean :desc "Escalate context_drift, watch gaps, and warnings to exit 1"}
            :strict-ablation {:coerce :boolean :desc "Escalate ablation warnings to exit 1 (ablation_policy: strict)"}
            :ablation-policy {:ref "<warn|strict|off>" :desc "Override ablation_policy"}
            :no-drift {:coerce :boolean :desc "Skip citation drift checks against source trees"}
            :public-only {:coerce :boolean :desc "Reject local_file and non-public witnesses"}})
    handle-verify)
   (command-entry
    ["build"]
    "Compose and atomically emit SKILL.md, rationale.md, provenance.yaml, handbook.md, and linters/*"
    (merge project-base-spec
           {:profile {:ref "<name>" :desc "Single skill profile to emit"}
            :all-profiles {:coerce :boolean :desc "Emit profiles/<p>/SKILL.md for every configured profile"}
            :enforcement {:ref "<file>" :desc "Optional effective-enforcement.json/yaml override"}
            :as-of {:ref "<ISO>" :desc "Deterministic ISO-8601 instant for ledger evaluation"}
            :out {:ref "<dir>" :default "out" :desc "Output directory"}
            :check {:coerce :boolean :desc "Fail with exit 1 when output directory differs without writing"}
            :include-profile-metadata {:coerce :boolean :desc "Include profile name in SKILL.md frontmatter"}})
    handle-build)
   (command-entry
    ["compose-linters"]
    "Merge linter_rule fragments across one or more skills into target configs and check-fragments.json"
    {:project {:ref "<dir|file>" :desc "Default skill project when --in is omitted"}
     :in {:ref "<dir|file>" :coerce [:string] :desc "Skill directory or skill.yaml file to merge (repeatable)"}
     :enforcement {:ref "<file>" :desc "Optional effective-enforcement.json/yaml override"}
     :out {:ref "<dir>" :desc "Output directory for merged linter fragments"}
     :check {:coerce :boolean :desc "Fail with exit 1 when --out differs without writing"}
     :format format-opt-spec}
    handle-compose-linters)
   (command-entry
    ["drift"]
    "Inspect 4-state citation drift and watch gaps offline"
    (merge project-base-spec
           {:strict {:coerce :boolean :desc "Escalate context_drift and watch gaps to exit 1"}})
    handle-drift)
   (command-entry
    ["recover"]
    "Propose non-mutating heuristic re-anchor candidates for drifted citations"
    project-base-spec
    handle-recover)
   (command-entry
    ["synth"]
    "Plan/check synthesis lock or run explicit argv-only --cmd synthesizer"
    (merge project-base-spec
           {:check {:coerce :boolean :desc "Check synthesis lock freshness (default)"}
            :write {:coerce :boolean :desc "Run external synthesizer via --cmd and update synth.lock.yaml"}
            :node {:ref "<ID>" :coerce [:string] :desc "Restrict synthesis to specified node IDs (repeatable)"}
            :force {:coerce :boolean :desc "Re-run even fresh synthesis nodes"}
            :timeout {:ref "<sec>" :coerce :long :desc "External synthesizer command timeout in seconds"}})
    (partial handle-synth synth-cmd-argv)
    :epilog "Trailing options: [--cmd ARGV...] (or --cmd=PROG ARGV...)")
   (command-entry
    ["pairs"]
    "Emit claim-versus-source reviewer pairs enriched with skill fidelity and reasons"
    project-base-spec
    handle-pairs)
   (command-entry
    ["provenance"]
    "Query provenance report, clusters, frontier, or blast-radius offline"
    (merge project-base-spec
           {:query {:ref "<report|clusters|frontier|blast-radius>"
                    :default "report"
                    :desc "Provenance query kind"}
            :target {:ref "<ID>" :desc "Target ID or path for blast-radius"}})
    handle-provenance)
   {:cmds ["schema"]
    :doc "Export offline Draft 2020-12 JSON Schemas"}
   (command-entry
    ["schema" "export"]
    "Export authoritative offline Draft 2020-12 JSON Schemas"
    {:out {:ref "<dir>" :desc "Write exported schemas to directory"}
     :format format-opt-spec}
    handle-schema-export)])

(defn- render-help
  [{:keys [tree dispatch prog inherit]}]
  {:exit exit-ok
   :stdout (str (cli/format-command-help {:table tree
                                          :cmds dispatch
                                          :prog prog
                                          :inherit inherit})
                "\n")
   :stderr ""})

(defn- handle-dispatch-error
  [{:keys [cause dispatch wrong-input msg option opts tree prog inherit]}]
  (cond
    (or (= :input-exhausted cause)
        (and (= :no-match cause) (= "help" wrong-input)))
    (render-help {:tree tree :dispatch dispatch :prog prog :inherit inherit})

    (= :no-match cause)
    (let [err-msg (if (= ["schema"] dispatch)
                    (str "Expected 'agent-skills-citena schema export', got: " (pr-str wrong-input))
                    (str "Unknown subcommand: " wrong-input))]
      (error-response "human" [(result/error :cli/unknown-subcommand err-msg)]))

    (and (= :validate cause) (= :format option))
    (error-response "human" [(result/error :cli/invalid-format
                                           (or msg (str "Invalid --format value: " (:format opts))))])

    :else
    (error-response "human" [(result/error :cli/invalid-args
                                           (or msg (str "Invalid CLI option: " option)))])))

(defn run-cli
  "Pure-interface CLI dispatcher returning `{:exit int :stdout str :stderr str}`
  without calling `System/exit`."
  [argv]
  (let [v-args (vec argv)]
    (if (or (= ["--version"] v-args)
            (= ["-V"] v-args))
      {:exit exit-ok
       :stdout (str "agent-skills-citena " (cli-version) "\n")
       :stderr ""}
      (let [[dispatch-args synth-cmd-argv]
            (if (= "synth" (first v-args))
              (let [[flag-args cmd-argv] (split-cmd-argv (subvec v-args 1))]
                [(into ["synth"] flag-args) cmd-argv])
              [v-args nil])]
        (cli/dispatch (command-table synth-cmd-argv)
                      dispatch-args
                      {:prog "agent-skills-citena"
                       :restrict true
                       :help true
                       :help-fn render-help
                       :error-fn handle-dispatch-error})))))

(defn -main
  [& args]
  (let [{:keys [exit stdout stderr]} (run-cli args)]
    (when (seq stdout)
      (print stdout)
      (flush))
    (when (seq stderr)
      (binding [*out* *err*]
        (print stderr)
        (flush)))
    (shutdown-agents)
    (System/exit exit)))
