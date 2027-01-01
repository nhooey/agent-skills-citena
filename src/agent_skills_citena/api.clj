(ns agent-skills-citena.api
  "Small, deep, pure public Clojure library facade for `agent-skills-citena`
  hiding internal wiring over `citena.api` behind uniform `citena.result`
  envelopes and explicit dependency injection.

  Every function performs zero implicit filesystem, clock, or network I/O,
  pre-wires skill-layer `:leaf-handlers`, `:extension-keys`, profile fidelity
  passes, `norma` v`1.0` `check-fragments.yaml` emission, ablation detail
  schemas, and `verify` linter checks, while allowing callers to override
  `:source-store`, `:as-of`, `:show-private`, `:enforcement`,
  `:extra-linter-targets`, `:projectors`, and `:policy-checks`."
  (:require
   [agent-skills-citena.ablation :as ablation]
   [agent-skills-citena.defaults :as defaults]
   [agent-skills-citena.emit :as emit]
   [agent-skills-citena.linters :as linters]
   [agent-skills-citena.profiles :as profiles]
   [agent-skills-citena.schema :as schema]
   [agent-skills-citena.verify :as verify-mod]
   [citena.api :as citena]
   [citena.emit.citations-md :as emit-citations]
   [citena.emit.html :as emit-html]
   [citena.hash :as hash]
   [citena.result :as result]
   [citena.yaml :as yaml]
   [clojure.string :as string]
   [medley.core :as medley]))

(def ^:private skill-manifest-keys
  [:schema_version :frontmatter :profile_defs
   :id :title :description :tags :citations :extensions :nodes])

(def ^:private citena-project-keys
  [:defaults :raw-files :sources :citations :ledgers
   :ablation-ledger :ablation-ledgers :watch])

(defn- extra-schema-opts
  [opts]
  (if (seq (:extra-linter-targets opts))
    {:extra-linter-targets
     (reduce-kv (fn [acc k v]
                  (assoc acc k (if (and (map? v) (contains? v :fragment-schema))
                                 (:fragment-schema v)
                                 v)))
                {}
                (:extra-linter-targets opts))}
    {}))

(defn- unwrap-project
  [project]
  (cond
    (not (map? project))
    project

    (true? (::loaded? project))
    (or (:raw-project project)
        (assoc (:citena-project project) :skill (:manifest project)))

    (and (contains? project :frontmatter)
         (not (contains? project :skill))
         (not (contains? project :skill-yaml)))
    (assoc (select-keys project citena-project-keys)
           :skill (select-keys project skill-manifest-keys))

    :else
    project))

(defn- parse-skill-manifest
  [project opts]
  (let [s-opts (extra-schema-opts opts)]
    (cond
      (not (map? project))
      (result/err :api/invalid-project "Skill project must be a map")

      (some? (:skill-yaml project))
      (result/let-ok [parsed (result/map-error-path
                              (yaml/parse-string (:skill-yaml project) {:key-fn keyword})
                              [:skill])]
        (let [decoded (schema/decode :skill/SkillManifest parsed s-opts)]
          (result/map-error-path
           (schema/validate :skill/SkillManifest decoded s-opts)
           [:skill])))

      (some? (:skill project))
      (let [decoded (schema/decode :skill/SkillManifest (:skill project) s-opts)]
        (result/map-error-path
         (schema/validate :skill/SkillManifest decoded s-opts)
         [:skill]))

      :else
      (result/err :api/missing-skill
                  "Project must provide a skill manifest (or :skill / :skill-yaml)"
                  [:skill]))))

(defn- split-ablation-ledgers
  [project opts]
  (let [explicit-ablation (cond
                            (vector? (:ablation-ledgers opts)) (:ablation-ledgers opts)
                            (some? (:ablation-ledger opts)) [(:ablation-ledger opts)]
                            (vector? (:ablation-ledgers project)) (:ablation-ledgers project)
                            (some? (:ablation-ledger project)) [(:ablation-ledger project)]
                            :else [])
        project-ledgers (if (vector? (:ledgers project))
                          (:ledgers project)
                          [])
        {inferred-ablation true
         other-ledgers false} (group-by ablation/ablation-ledger? project-ledgers)]
    {:ablation-ledgers (vec (concat explicit-ablation inferred-ablation))
     :other-ledgers (vec (or other-ledgers []))}))

(defn- prewired-citena-opts
  [opts]
  (let [s-opts (extra-schema-opts opts)
        leaf-handlers (merge (linters/leaf-handlers opts) (:leaf-handlers opts))
        ext-keys (into schema/skill-extension-keys (:extension-keys opts))
        detail-schemas (ablation/ablation-detail-schemas
                        {:include-default? false
                         :extra-schemas (:ledger-detail-schemas opts)})
        registry (or (:registry opts) (schema/build-registry s-opts))
        raw-store (:source-store opts)
        adapted-store (verify-mod/make-source-store raw-store)
        inferred-inventory (when (and (nil? (:source-inventory opts))
                                      (map? raw-store))
                             (verify-mod/source-inventory raw-store))]
    (-> opts
        (dissoc :profile :all-profiles :enforcement :extra-linter-targets
                :strict-ablation? :ablation-policy :ablation-ledger :ablation-ledgers
                :compiled-skill :skill-filename :min-trials-k :min-pass-pow-k-lift
                :max-token-delta :max-age-days :expected-profile :linter-check-fn
                :skill-defaults :include-profile-metadata? :emit-handbook?
                :emit-view-model? :emit-citations-md? :skill-transform
                :skill-path :rationale-path :provenance-path :handbook-path
                :citations-path :view-model-path)
        (assoc :leaf-handlers leaf-handlers
               :extension-keys ext-keys
               :ledger-detail-schemas detail-schemas
               :registry registry)
        (medley/assoc-some :source-store adapted-store
                           :source-inventory (or (:source-inventory opts)
                                                 inferred-inventory)))))

(defn- build-citena-project
  [project ir other-ledgers]
  (-> (select-keys project [:defaults :sources :citations :watch])
      (assoc :ir ir)
      (cond-> (seq other-ledgers) (assoc :ledgers other-ledgers))))

(defn load-skill
  "Validates and normalizes an in-memory skill project into a canonical loaded
  skill map with zero filesystem, clock, or network I/O.

  Pre-wires `agent-skills-citena`'s `:leaf-handlers`, `:extension-keys`,
  profile definitions, linter rule validation, ablation detail schemas, and
  `citena.api/load-project`.

  Returns a `citena.result` envelope."
  ([project]
   (load-skill project {}))
  ([project opts]
   (let [raw (unwrap-project project)]
     (if-not (map? raw)
       (result/err :api/invalid-project "Skill project must be a map")
       (result/let-ok [normalized (verify-mod/normalize-raw-files raw)
                       manifest (parse-skill-manifest normalized opts)
                       skill-cfg (defaults/resolve-config (or (:skill-defaults opts)
                                                              (:skill-defaults normalized)))
                       :let [{:keys [envelope ir]} (schema/strip-envelope manifest)
                             profile-defs (profiles/normalize-profile-defs (:profile_defs envelope))
                             {:keys [ablation-ledgers other-ledgers]}
                             (split-ablation-ledgers normalized opts)]
                       _ (profiles/validate-ir-profiles ir profile-defs)
                       _ (linters/validate-linter-rules ir opts)
                       :let [citena-project (build-citena-project normalized ir other-ledgers)
                             citena-opts (prewired-citena-opts opts)]
                       citena-loaded (citena/load-project citena-project citena-opts)]
         (result/ok {::loaded? true
                     :manifest manifest
                     :envelope envelope
                     :ir ir
                     :profile-defs profile-defs
                     :skill-config skill-cfg
                     :ablation-ledgers ablation-ledgers
                     :citena-project citena-project
                     :citena-loaded citena-loaded
                     :raw-project (assoc normalized :skill manifest)}))))))

(defn- default-linter-check-fn
  [_manifest linter-nodes opts]
  (let [rules-res (linters/validate-linter-rules linter-nodes opts)]
    (if (result/err? rules-res)
      (result/ok {:passed? false
                  :findings (mapv #(assoc % :severity :error) (:errors rules-res))})
      (result/ok {:passed? true
                  :findings []}))))

(defn- compose-linter-check-fns
  [caller-fn]
  (if (ifn? caller-fn)
    (fn [manifest linter-nodes opts]
      (result/let-ok [base (default-linter-check-fn manifest linter-nodes opts)
                      extra-raw (let [r (caller-fn manifest linter-nodes opts)]
                                  (if (and (map? r) (contains? r :ok))
                                    r
                                    (result/ok r)))]
        (result/ok {:passed? (and (true? (:passed? base))
                                  (not (false? (:passed? extra-raw))))
                    :findings (vec (concat (:findings base) (:findings extra-raw)))})))
    default-linter-check-fn))

(defn- schema-only-leaf-handlers
  [opts]
  (let [base (update-vals (linters/leaf-handlers opts) #(dissoc % :render-markdown))]
    (merge base (:leaf-handlers opts))))

(defn verify
  "Runs unified offline skill verification composing manifest/schema checks,
  `citena.api/verify`, `linters/validate-linter-rules`,
  `ablation/verify-ablation`, and optional caller `:policy-checks` /
  `:linter-check-fn`.

  Returns a `citena.result` envelope."
  ([project]
   (verify project {}))
  ([project opts]
   (let [raw (unwrap-project project)]
     (if-not (map? raw)
       (result/err :api/invalid-project "Skill project must be a map")
       (result/let-ok [normalized (verify-mod/normalize-raw-files raw)]
         (let [s-opts (extra-schema-opts opts)
               eff-opts (-> opts
                            (merge s-opts)
                            (assoc :leaf-handlers (schema-only-leaf-handlers opts)
                                   :extension-keys (into schema/skill-extension-keys
                                                         (:extension-keys opts))
                                   :linter-check-fn (compose-linter-check-fns
                                                     (:linter-check-fn opts))))]
           (verify-mod/verify normalized eff-opts)))))))

(defn drift
  "Evaluates 4-state citation drift and `:watch` gaps strictly offline for a
  skill project.

  Returns a `citena.result` envelope."
  ([project]
   (drift project {}))
  ([project opts]
   (let [raw (unwrap-project project)]
     (if-not (map? raw)
       (result/err :api/invalid-project "Skill project must be a map")
       (result/let-ok [normalized (verify-mod/normalize-raw-files raw)]
         (let [s-opts (extra-schema-opts opts)
               eff-opts (-> opts
                            (merge s-opts)
                            (assoc :leaf-handlers (merge (linters/leaf-handlers opts)
                                                         (:leaf-handlers opts))
                                   :extension-keys (into schema/skill-extension-keys
                                                         (:extension-keys opts))))]
           (verify-mod/drift normalized eff-opts)))))))

(defn recover
  "Proposes isolated, non-mutating heuristic re-anchor candidates for drifted
  skill citations via `citena.api/recover`.

  Returns a `citena.result` envelope."
  ([project]
   (recover project {}))
  ([project opts]
   (result/let-ok [loaded (load-skill project opts)]
     (citena/recover (:citena-project loaded)
                     (prewired-citena-opts opts)))))

(defn compose
  "Deterministically composes a skill's IR tree for `:profile` (defaulting to
  `frontier` when present, else the last configured profile in `profile_defs`)
  using `profiles` cue pre-pass and `:node-classifier`, `linters/leaf-handlers`,
  and `citena.api/compose`.

  Returns a `citena.result` envelope."
  ([project]
   (compose project {}))
  ([project opts]
   (result/let-ok [loaded (load-skill project opts)
                   valid-enf (if (some? (:enforcement opts))
                               (schema/validate-norma-effective-enforcement (:enforcement opts))
                               (result/ok nil))
                   :let [eff-opts (assoc opts :enforcement valid-enf)
                         profile-defs (:profile-defs loaded)
                         ordered (profiles/ordered-profile-names profile-defs)
                         requested (or (:profile eff-opts)
                                       (if (some #{profiles/primary-tier-name} ordered)
                                         profiles/primary-tier-name
                                         (last ordered)))]
                   pname (profiles/validate-profile-name requested profile-defs)
                   prepassed-ir (profiles/apply-cue-prepass
                                 (:ir loaded)
                                 pname
                                 {:profile-defs profile-defs
                                  :enforcement valid-enf})]
     (let [classifier (profiles/make-node-classifier
                       pname
                       {:profile-defs profile-defs
                        :enforcement valid-enf})
           citena-opts (assoc (prewired-citena-opts eff-opts)
                              :node-classifier classifier
                              :ctx (merge {:profile pname
                                           :complete? (profiles/complete-profile? pname)
                                           :enforcement valid-enf}
                                          (:ctx eff-opts)))]
       (citena/compose (assoc (:citena-project loaded) :ir prepassed-ir)
                       citena-opts)))))

(defn- apply-extra-projectors
  [project base-files projectors opts]
  (if (empty? projectors)
    (result/ok base-files)
    (result/let-ok [resolved-ctx (compose project opts)
                    projected (result/collect
                               (map-indexed
                                (fn [idx proj-fn]
                                  (if-not (ifn? proj-fn)
                                    (result/err :api/invalid-projector
                                                "Each projector must be a function"
                                                [:projectors idx])
                                    (let [out (proj-fn resolved-ctx)]
                                      (cond
                                        (and (map? out) (contains? out :ok)) out
                                        (map? out) (result/ok out)
                                        :else
                                        (result/err :api/invalid-projector-output
                                                    "Projector must return a map of {relative-path utf8-content}"
                                                    [:projectors idx])))))
                                projectors))]
      (result/ok (into (sorted-map) (apply merge base-files projected))))))

(defn- agent-facing-skill-paths
  [files opts]
  (let [skill-path (or (:skill-path opts)
                       (:skill_filename (defaults/section :emit))
                       "SKILL.md")]
    (into [skill-path]
          (filter (fn [k]
                    (and (string? k)
                         (string/starts-with? k "model-tiers/")
                         (string/ends-with? k ".md"))))
          (keys files))))

(defn build
  "Composes and emits a deterministic `{:files {relative-path -> utf8-content}}`
  map (`SKILL.md`, `model-tiers/<tier>.md`, `rationale.md`, `provenance.yaml`,
  `handbook.md`, `view-model.json`, `CITATIONS.md`,
  `linters/check-fragments.yaml`, plus any custom `:projectors`) without
  writing to disk.

  Enforces `:emit/citation-leakage-in-skill` across all emitted agent-facing
  skill files (`SKILL.md` and `model-tiers/*.md`).

  Returns a `citena.result` envelope."
  ([project]
   (build project {}))
  ([project opts]
   (let [raw (unwrap-project project)]
     (if-not (map? raw)
       (result/err :api/invalid-project "Skill project must be a map")
       (result/let-ok [normalized (verify-mod/normalize-raw-files raw)
                       :let [raw-store (:source-store opts)
                             inferred-inv (when (and (nil? (:source-inventory opts))
                                                     (map? raw-store))
                                            (verify-mod/source-inventory raw-store))
                             emit-opts (cond-> opts
                                         (some? raw-store)
                                         (assoc :source-store
                                                (verify-mod/make-source-store raw-store))
                                         (some? inferred-inv)
                                         (assoc :source-inventory inferred-inv))]
                       base-files (emit/emit-skill normalized emit-opts)
                       final-files (apply-extra-projectors
                                    normalized
                                    base-files
                                    (:projectors opts)
                                    opts)
                       _ (emit/validate-skill-outputs final-files
                                                      (agent-facing-skill-paths final-files opts))]
         (result/ok {:files final-files}))))))

(defn view-model
  "Derives a deterministic, Malli-validated `:citena/ViewModel` for a skill
  project, automatically feeding active `check-fragments` rules and optional
  `--enforcement` (`effective-enforcement.yaml`) into `citena.api/view-model`.

  Returns a `citena.result` envelope."
  ([project]
   (view-model project {}))
  ([project opts]
   (let [raw (unwrap-project project)]
     (if-not (map? raw)
       (result/err :api/invalid-project "Skill project must be a map")
       (result/let-ok [normalized (verify-mod/normalize-raw-files raw)]
         (let [raw-store (:source-store opts)
               inferred-inv (when (and (nil? (:source-inventory opts))
                                       (map? raw-store))
                              (verify-mod/source-inventory raw-store))
               vm-opts (cond-> opts
                         (some? raw-store)
                         (assoc :source-store (verify-mod/make-source-store raw-store))
                         (some? inferred-inv)
                         (assoc :source-inventory inferred-inv))]
           (emit/build-skill-view-model normalized vm-opts)))))))

(defn render
  "Renders a skill project's derived `:citena/ViewModel` into canonical JSON
  (`:json`), GitHub-native Markdown (`:md`), or the static ClojureScript
  viewer (`:html`, either multi-file map or `:single-file true` standalone
  HTML).

  Returns a `citena.result` envelope."
  ([project]
   (render project {}))
  ([project opts]
   (let [fmt (keyword (or (:format opts) :json))
         single-file? (true? (:single-file opts))]
     (cond
       (not (contains? #{:json :md :html} fmt))
       (result/err :api/invalid-format
                   (str "Invalid render format (expected :json, :md, or :html): "
                        (pr-str (:format opts)))
                   [:format])

       (and single-file? (not= :html fmt))
       (result/err :api/conflicting-options
                   ":single-file is only supported with :format :html"
                   [:single-file])

       :else
       (result/let-ok [vm (view-model project opts)]
         (let [canonical-json (hash/canonical-json vm)
               show-private (true? (:show-private opts))
               title (:title opts)
               html-opts (merge (select-keys opts [:index-template :single-file-template
                                                   :viewer-js :viewer-css])
                                (medley/assoc-some {:view-model-json canonical-json}
                                                   :title title))]
           (case fmt
             :json
             (result/ok {:format :json
                         :view-model vm
                         :content (str canonical-json "\n")})

             :md
             (result/map-ok
              (emit-citations/render-result vm (medley/assoc-some {:show-private show-private}
                                                                  :title title))
              (fn [md]
                {:format :md
                 :view-model vm
                 :content md}))

             :html
             (if single-file?
               (result/map-ok
                (emit-html/render-single-file vm html-opts)
                (fn [html]
                  {:format :html
                   :single-file true
                   :view-model vm
                   :content html}))
               (result/map-ok
                (emit-html/render-directory vm html-opts)
                (fn [files]
                  {:format :html
                   :single-file false
                   :view-model vm
                   :files files}))))))))))

(defn provenance
  "Executes provenance queries (`:report`, `:clusters`, `:frontier`, or
  `:blast-radius`) against a validated skill project via
  `citena.api/provenance`.

  Returns a `citena.result` envelope."
  ([project]
   (provenance project {}))
  ([project opts]
   (result/let-ok [loaded (load-skill project opts)]
     (citena/provenance (:citena-project loaded)
                        (prewired-citena-opts opts)))))

(defn pairs
  "Returns deterministic reviewer claim-versus-source pairs enriched with skill
  profile fidelity, `linter_rule` `skill_projection`, and dual-audience
  `reasons`, redacted via `citena.privacy` unless `:show-private true`.

  Returns a `citena.result` envelope."
  ([project]
   (pairs project {}))
  ([project opts]
   (let [raw (unwrap-project project)]
     (if-not (map? raw)
       (result/err :api/invalid-project "Skill project must be a map")
       (result/let-ok [normalized (verify-mod/normalize-raw-files raw)]
         (let [s-opts (extra-schema-opts opts)
               eff-opts (-> opts
                            (merge s-opts)
                            (assoc :leaf-handlers (merge (linters/leaf-handlers opts)
                                                         (:leaf-handlers opts))
                                   :extension-keys (into schema/skill-extension-keys
                                                         (:extension-keys opts))))]
           (verify-mod/pairs normalized eff-opts)))))))

(defn export-schemas
  "Exports canonical offline Draft 2020-12 JSON Schemas for
  `agent-skills-citena` as a sorted map `{\"<name>.schema.json\" \"<pretty JSON>\"}`
  wrapped in a `citena.result` envelope."
  ([]
   (export-schemas {}))
  ([opts]
   (let [s-opts (merge (select-keys opts [:registry :exports])
                       (extra-schema-opts opts))]
     (result/ok (schema/export-json-schemas s-opts)))))
