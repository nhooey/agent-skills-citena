(ns agent-skills-citena.cli
  "Static AOT/GraalVM-safe offline CLI shell for `agent-skills-citena` built on
  `babashka.cli`.

  Zero `requiring-resolve` calls are used so AOT uberjars and GraalVM
  `native-image` closed-world analysis stay intact.

  Exit-code truth table:
  - `0`: success (including `ablation_policy: warn` warnings without
    `--strict-ablation`).
  - `1`: verification failure (drift, `:watch` gap, `linter_rule` conflict,
    or ablation failure under `--strict-ablation`).
  - `2`: CLI usage error, invalid manifest/schema input, or path/symlink
    containment violation.
  - `3`: unexpected I/O failure."
  (:gen-class)
  (:require
   [agent-skills-citena.api :as api]
   [agent-skills-citena.emit :as emit]
   [agent-skills-citena.schema :as schema]
   [agent-skills-citena.verify :as verify-mod]
   [babashka.cli :as cli]
   [babashka.fs :as bfs]
   [cheshire.core :as json]
   [citena.defaults :as citena-defaults]
   [citena.emit.citations-md :as emit-citations]
   [citena.emit.html :as emit-html]
   [citena.hash :as hash]
   [citena.result :as result]
   [citena.schema :as citena-schema]
   [citena.shell.fs :as fs]
   [citena.shell.http-server :as http-server]
   [citena.shell.sources :as sources]
   [citena.shell.view-cache :as view-cache]
   [citena.yaml :as yaml]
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
    :cli/io-error})

(def ^:private check-failed-error-codes
  #{:emit/citation-leakage-in-skill
    :emit/profile-conditional-linter-divergence
    :linters/conflict
    :linters/missing-agent-reason
    :linters/unverified-omit
    :linters/unknown-tool
    :linter/conflicting-rule
    :linter/duplicate-rule})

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

(defn- format-yaml
  [data]
  (let [res (yaml/emit-string data)]
    (if (result/ok? res)
      (:value res)
      (format-json data))))

(defn- format-structured
  [fmt data human-fn]
  (case fmt
    "json" (format-json data)
    "yaml" (format-yaml data)
    (human-fn data)))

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
  (case fmt
    "json" {:stdout (format-json {:ok false :errors errors})
            :stderr ""}
    "yaml" {:stdout (format-yaml {:ok false :errors errors})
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
    (or (nil? out-dir) (string/blank? out-dir))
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
           :stdout (format-structured fmt chk (fn [c] (if (:up-to-date? c) check-ok check-fail)))
           :stderr ""}))
       (result->cli-response
        fmt
        (fs/write-outputs-atomically! valid-out files)
        (fn [wr]
          {:exit exit-ok
           :stdout (format-structured fmt wr write-human-fn)
           :stderr ""}))))))

(defn- format-expected-label
  [allowed-formats]
  (let [ordered (vec (sort allowed-formats))]
    (case (count ordered)
      1 (first ordered)
      2 (str (first ordered) " or " (second ordered))
      (str (string/join ", " (pop ordered)) ", or " (peek ordered)))))

(defn- format-option-spec
  [allowed-formats default-fmt ref]
  (let [expected (format-expected-label allowed-formats)]
    {:ref ref
     :coerce :string
     :default default-fmt
     :desc "Output format"
     :validate {:pred allowed-formats
                :ex-msg (fn [{:keys [value]}]
                          (str "Invalid --format value (expected " expected "): " value))}}))

(def ^:private format-opt-spec
  (format-option-spec #{"human" "yaml" "json"} "human" "<human|yaml|json>"))

(def ^:private render-format-opt-spec
  (format-option-spec #{"json" "md" "html"} "json" "<json|md|html>"))

(def ^:private serve-format-opt-spec
  (format-option-spec #{"human" "json"} "human" "<human|json>"))

(def ^:private project-base-spec
  {:project {:ref "<dir|file>" :desc "Skill project directory or skill.yaml file (default .)"}
   :config {:ref "<file>" :desc "Override citena.yaml configuration path"}
   :source {:ref "<ID=DIR>" :coerce [:string] :desc "Read-only offline source directory mapping (repeatable)"}
   :sources {:ref "<file>" :desc "Override sources.yaml path"}
   :citations {:ref "<file>" :desc "Override citations.yaml path"}
   :ledger {:ref "<file>" :coerce [:string] :desc "Observation or ablation ledger path (repeatable)"}
   :watch {:ref "<file>" :desc "Override watch.yaml path"}
   :allow-store-root {:ref "<path>" :coerce [:string] :desc "Declared read-only /nix/store symlink root (repeatable)"}
   :show-private {:coerce :boolean :desc "Disable private witness redaction"}
   :format format-opt-spec})

(def ^:private skill-manifest-candidates
  ["skill.yaml"])

(def ^:private default-ledger-candidates
  ["ledger.yaml" "ablation.yaml" "ablation-ledger.yaml"])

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
  (result/map-ok (fs/read-utf8-file skill-path) #(hash-map :skill-yaml %)))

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
                    (str "No skill.yaml found in " target)))

      :else
      (result/err :fs/not-found (str "Unsupported skill project path: " target)))))

(defn- load-enforcement-file
  "Reads and validates a `norma` v`1.0` `effective-enforcement.yaml` (or JSON)
  file strictly fail-closed against `:norma/EffectiveEnforcement`."
  [path]
  (if (nil? path)
    (result/ok nil)
    (let [parsed-res (fs/read-yaml-file path)]
      (result/bind
       parsed-res
       (fn [raw]
         (result/map-error-path
          (schema/validate-norma-effective-enforcement raw)
          [:enforcement]))))))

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
        ab (:ablation v)
        linter (:linter v)
        leakage (:leakage v)]
    (str (if (:passed? v) "verify: OK" "verify: FAILED")
         " (strict=" (boolean (:strict? v))
         ", ablation=" (name (or (:policy ab) :warn))
         "/" (name (or (:status ab) :passed)) ")\n"
         (format-drift-summary-line d-sum)
         "linters: checked=" (:rules_checked linter 0)
         " failures=" (count (:failures linter))
         " warnings=" (count (:warnings linter)) "\n"
         "ablation: ledgers=" (get-in ab [:summary :ledgers_checked] 0)
         " warnings=" (count (:warnings ab))
         " failures=" (count (:failures ab)) "\n"
         (when (seq (:failures leakage))
           (str "leakage: failures=" (count (:failures leakage)) "\n"))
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
      :stdout (format-structured fmt v human-verify)
      :stderr ""})))

(defn- handle-build
  [opts fmt]
  (if (and (:profile opts) (:all-profiles opts))
    (error-response fmt [(result/error :cli/conflicting-flags
                                       "Specify either --profile or --all-profiles, not both")])
    (result->cli-response
     fmt
     (result/let-ok [{:keys [raw-project enforcement source-store source-inventory]}
                     (load-skill-project-and-sources opts true)]
       (api/build raw-project
                  (medley/assoc-some
                   {:all-profiles (boolean (:all-profiles opts))
                    :show-private (boolean (:show-private opts))
                    :source-store source-store
                    :source-inventory source-inventory}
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
        :stdout (format-structured fmt report human-drift)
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
      :stdout (format-structured fmt v human-recover)
      :stderr ""})))

(defn- handle-pairs
  [opts fmt]
  (result->cli-response
   fmt
   (result/let-ok [{:keys [raw-project enforcement]} (load-skill-project-and-sources opts false)]
     (api/pairs raw-project
                (medley/assoc-some
                 {:show-private (boolean (:show-private opts))}
                 :enforcement enforcement)))
   (fn [res]
     {:exit exit-ok
      :stdout (case fmt
                "json" (verify-mod/format-pairs-json res)
                "yaml" (verify-mod/format-pairs-yaml res)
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
                  (case fmt
                    "json" (format-json v)
                    "yaml" (format-yaml v)
                    (str (json/generate-string v {:pretty true}) "\n")))
        :stderr ""}))))

(defn- split-output-file-target
  [out-path]
  (result/bind
   (validate-out-dir-arg out-path)
   (fn [valid-out]
     (let [p (bfs/path valid-out)
           file-name (bfs/file-name p)]
       (cond
         (or (string/blank? file-name)
             (contains? #{"." ".."} file-name))
         (result/err :cli/invalid-out
                     (str "Output path must name a file, not a directory: " valid-out))

         (bfs/directory? p)
         (result/err :cli/invalid-out
                     (str "Output path is an existing directory: " valid-out))

         :else
         (result/ok {:parent-dir (or (some-> (bfs/parent p) str) ".")
                     :filename file-name}))))))

(defn- render-error-response
  [fmt errors]
  (error-response (if (= "json" fmt) "json" "human") errors))

(defn- resolve-skill-view-model!
  [opts]
  (result/let-ok [{:keys [raw-project enforcement source-store source-inventory]}
                  (load-skill-project-and-sources opts true)
                  {:keys [citena-project citena-opts show-private]}
                  (emit/prepare-skill-view-model-inputs
                   raw-project
                   (medley/assoc-some
                    {:source-store source-store
                     :source-inventory source-inventory
                     :strict? (if (contains? opts :strict) (boolean (:strict opts)) true)
                     :skip-drift? (boolean (or (:no-drift opts) (:graph-only opts)))
                     :full-audit (when (:full-audit opts) true)
                     :no-suppress? (boolean (:no-suppress opts))
                     :show-private (boolean (:show-private opts))}
                    :enforcement enforcement
                    :as-of (:as-of opts)
                    :target-release (:target-release opts)))
                  vm-res (view-cache/resolve-view-model!
                          citena-project
                          (assoc citena-opts
                                 :no-cache (boolean (:no-cache opts))
                                 :citena-version (str (citena-defaults/citena-version)
                                                      "+agent-skills-citena-"
                                                      (cli-version))))]
    (result/ok (assoc vm-res :show-private? show-private))))

(defn- validate-render-flags
  [opts fmt]
  (cond
    (and (:single-file opts) (not= "html" fmt))
    (result/err :cli/conflicting-flags "--single-file is only supported with --format html")

    (and (:check opts) (string/blank? (:out opts)))
    (result/err :cli/missing-out "render --check requires --out <path>")

    (and (= "html" fmt) (not (:single-file opts)) (string/blank? (:out opts)))
    (result/err :cli/missing-out "render --format html without --single-file requires --out <dir>")

    :else
    (result/ok nil)))

(defn- emit-render-single-file
  [opts fmt content]
  (if-let [out-path (:out opts)]
    (result->cli-response
     fmt
     (split-output-file-target out-path)
     (fn [{:keys [parent-dir filename]}]
       (check-or-write-outputs
        opts "human" parent-dir {filename content}
        {:check-ok "render --check: OK\n"
         :check-fail "render --check: OUT OF DATE\n"
         :write-human-fn (fn [_] (str "render: wrote " out-path "\n"))}))
     render-error-response)
    {:exit exit-ok
     :stdout content
     :stderr ""}))

(defn- handle-render
  [opts fmt]
  (let [flag-res (validate-render-flags opts fmt)]
    (if (result/err? flag-res)
      (render-error-response fmt (:errors flag-res))
      (result->cli-response
       fmt
       (result/let-ok [{:keys [view-model json show-private?]} (resolve-skill-view-model! opts)]
         (case fmt
           "json"
           (result/ok {:kind :single-file
                       :content (str json "\n")})

           "md"
           (result/map-ok
            (emit-citations/render-result
             view-model
             (medley/assoc-some {:show-private show-private?}
                                :title (:title opts)))
            (fn [md] {:kind :single-file :content md}))

           "html"
           (if (:single-file opts)
             (result/map-ok
              (emit-html/render-single-file
               view-model
               (medley/assoc-some {:view-model-json json}
                                  :title (:title opts)))
              (fn [html] {:kind :single-file :content html}))
             (result/map-ok
              (emit-html/render-directory
               view-model
               (medley/assoc-some {:view-model-json json}
                                  :title (:title opts)))
              (fn [files] {:kind :directory :files files})))))
       (fn [{:keys [kind content files]}]
         (if (= :directory kind)
           (check-or-write-outputs
            opts "human" (:out opts) files
            {:check-ok "render --check: OK\n"
             :check-fail "render --check: OUT OF DATE\n"
             :write-human-fn (fn [wr]
                               (str "render: wrote " (count (:written wr))
                                    ", unchanged " (count (:unchanged wr))
                                    " under " (:out-dir wr) "\n"))})
           (emit-render-single-file opts fmt content)))
       render-error-response))))

(defn- print-serve-ready!
  [fmt {:keys [host port url]}]
  (let [line (if (= "json" fmt)
               (format-json {:bind host :port port :url url})
               (str "Serving agent-skills-citena viewer at " url "\n"))]
    (print line)
    (flush)))

(def ^:dynamic *serve-fn*
  "Blocking HTTP server function invoked by `serve` (overridable in unit tests)."
  http-server/serve-blocking!)

(defn- handle-serve
  [opts fmt]
  (let [bind-host (if (contains? opts :bind) (:bind opts) http-server/default-bind)
        port (if (contains? opts :port) (:port opts) http-server/default-port)
        allow-non-loopback? (true? (:allow-non-loopback opts))]
    (result->cli-response
     fmt
     (result/let-ok [_ (http-server/validate-bind-address bind-host allow-non-loopback?)
                     _ (http-server/validate-port port)
                     {:keys [view-model json]} (resolve-skill-view-model! opts)
                     files (emit-html/render-directory
                            view-model
                            (medley/assoc-some {:view-model-json json}
                                               :title (:title opts)))]
       (*serve-fn* files {:bind bind-host
                          :port port
                          :allow-non-loopback allow-non-loopback?
                          :on-ready #(print-serve-ready! fmt %)}))
     (fn [_]
       {:exit exit-ok :stdout "" :stderr ""}))))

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
          :stdout (format-structured
                   fmt
                   wr
                   (fn [w] (str "Exported " (count schemas) " schemas to " (:out-dir w) "\n")))
          :stderr ""}))
      {:exit exit-ok
       :stdout (if (= "yaml" fmt) (format-yaml schemas) (format-json schemas))
       :stderr ""})))

(defn- wrap-command
  ([handler-fn]
   (wrap-command handler-fn error-response))
  ([handler-fn err-resp-fn]
   (fn [{:keys [opts]}]
     (let [fmt (or (:format opts) "human")]
       (try
         (handler-fn opts fmt)
         (catch clojure.lang.ExceptionInfo ex
           (if-let [err (:citena/containment-error (ex-data ex))]
             (err-resp-fn fmt [err])
             (err-resp-fn fmt [(result/error :cli/error (.getMessage ex))])))
         (catch IOException ex
           (err-resp-fn fmt [(result/error :cli/io-error
                                           (str "Unexpected I/O error: " (.getMessage ex)))]))
         (catch Exception ex
           (err-resp-fn fmt [(result/error :cli/io-error
                                           (str "Unexpected error: " (.getMessage ex)))])))))))

(defn- command-entry
  [cmds doc spec handler-fn & {:keys [epilog err-resp-fn]}]
  (let [order (conj (vec (sort-by name (keys spec))) :help)]
    (medley/assoc-some
     {:cmds cmds
      :doc doc
      :spec spec
      :order order
      :restrict true
      :fn (wrap-command handler-fn (or err-resp-fn error-response))}
     :epilog epilog)))

(def ^:private view-project-spec
  (merge (dissoc project-base-spec :format)
         {:enforcement {:ref "<file>" :desc "Optional norma v1.0 effective-enforcement.yaml override"}
          :as-of {:ref "<ISO>" :desc "Deterministic ISO-8601 instant for ledger expiration checks"}
          :target-release {:ref "<ver>" :desc "Target release version for release_range checks"}
          :strict {:coerce :boolean :desc "Escalate context_drift and watch gaps when computing drift badges (default true; pass --no-strict to disable)"}
          :no-drift {:coerce :boolean :desc "Skip source drift evaluation when deriving view-model.json"}
          :graph-only {:coerce :boolean :desc "Alias for --no-drift"}
          :full-audit {:coerce :boolean :desc "Disable layered short-circuiting and recompute all Level 1-3 hashes"}
          :no-suppress {:coerce :boolean :desc "Disable outer_churn: suppress globally when evaluating drift"}
          :no-cache {:coerce :boolean :desc "Bypass $XDG_CACHE_HOME/citena/views/<sha256>.json cache"}
          :title {:ref "<text>" :desc "Override title for rendered Markdown or HTML viewer"}}))

(defn- command-table
  []
  [(command-entry
    ["verify"]
    "Verify skill manifest, drift, watch gaps, linter rules, and ablation ledgers offline"
    (merge project-base-spec
           {:profile {:ref "<name>" :desc "Expected skill profile for ablation checks"}
            :enforcement {:ref "<file>" :desc "Optional norma v1.0 effective-enforcement.yaml override"}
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
    "Compose and atomically emit SKILL.md, model-tiers/*.md, rationale.md, provenance.yaml, handbook.md, view-model.json, CITATIONS.md, and linters/check-fragments.yaml"
    (merge project-base-spec
           {:profile {:ref "<name>" :desc "Single skill profile to emit"}
            :all-profiles {:coerce :boolean :desc "Emit SKILL.md (frontier) plus model-tiers/<tier>.md for non-primary tiers"}
            :enforcement {:ref "<file>" :desc "Optional norma v1.0 effective-enforcement.yaml override"}
            :as-of {:ref "<ISO>" :desc "Deterministic ISO-8601 instant for ledger evaluation"}
            :out {:ref "<dir>" :default "out" :desc "Output directory"}
            :check {:coerce :boolean :desc "Fail with exit 1 when output directory differs without writing"}
            :include-profile-metadata {:coerce :boolean :desc "Include profile name in SKILL.md frontmatter"}})
    handle-build)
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
    ["pairs"]
    "Emit claim-versus-source reviewer pairs enriched with skill fidelity and reasons"
    (merge project-base-spec
           {:enforcement {:ref "<file>" :desc "Optional norma v1.0 effective-enforcement.yaml override"}})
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
   (command-entry
    ["render"]
    "Render view-model.json, GitHub-native CITATIONS.md, or static HTML viewer"
    (merge view-project-spec
           {:format render-format-opt-spec
            :out {:ref "<path>" :desc "Write rendered file (json, md, or html --single-file) or directory (html)"}
            :single-file {:coerce :boolean :desc "Emit a self-contained single HTML document (--format html only)"}
            :check {:coerce :boolean :desc "Fail with exit 1 when --out differs from rendered output without writing"}})
    handle-render
    :err-resp-fn render-error-response)
   (command-entry
    ["serve"]
    "Serve the interactive ClojureScript provenance viewer over local loopback HTTP"
    (merge view-project-spec
           {:bind {:ref "<addr>"
                   :coerce :string
                   :default http-server/default-bind
                   :desc "Bind address (default 127.0.0.1; non-loopback requires --allow-non-loopback)"}
            :port {:ref "<port>"
                   :coerce :long
                   :default http-server/default-port
                   :desc "TCP port to listen on (0 for an ephemeral OS-assigned port)"}
            :allow-non-loopback {:coerce :boolean :desc "Explicitly permit binding non-loopback network interfaces"}
            :format serve-format-opt-spec})
    handle-serve)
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
      (cli/dispatch (command-table)
                    v-args
                    {:prog "agent-skills-citena"
                     :restrict true
                     :help true
                     :help-fn render-help
                     :error-fn handle-dispatch-error}))))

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
