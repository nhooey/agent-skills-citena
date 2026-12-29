(ns agent-skills-citena.emit
  "Pure multi-output skill emitter composing `citena.api/compose` and
  `citena.api/build` with `agent-skills-citena.profiles` and
  `agent-skills-citena.linters` to return a deterministic sorted map
  `{relative-path -> utf8-content}`."
  (:require
   [agent-skills-citena.defaults :as defaults]
   [agent-skills-citena.linters :as linters]
   [agent-skills-citena.profiles :as profiles]
   [agent-skills-citena.schema :as schema]
   [citena.api :as citena]
   [citena.emit.markdown :as emit-md]
   [citena.privacy :as privacy]
   [citena.result :as result]
   [citena.yaml :as yaml]
   [clojure.string :as string]
   [medley.core :as medley]))

(defn prepend-frontmatter
  "Validates `frontmatter` against `:skill/Frontmatter`, serializes it as
  canonical sorted YAML 1.2 (optionally including `:profile` metadata when
  `:profile-metadata` is set in `opts`), and prepends `---` frontmatter onto
  composed Markdown `body`.

  Returns a `citena.result` holding the final UTF-8 Markdown string."
  ([frontmatter body]
   (prepend-frontmatter frontmatter body {}))
  ([frontmatter body {:keys [profile-metadata]}]
   (result/let-ok [valid-fm (schema/validate :skill/Frontmatter frontmatter)
                   :let [fm-map (cond-> valid-fm
                                  (and (string? profile-metadata)
                                       (not (string/blank? profile-metadata)))
                                  (assoc :profile profile-metadata))]
                   fm-yaml (yaml/emit-string fm-map)]
     (let [header (str "---\n" fm-yaml "---\n")]
       (result/ok
        (if (or (nil? body) (string/blank? body))
          header
          (str header "\n" body)))))))

(defn- format-tier-document
  [tier-name body]
  (let [header (str "<!-- tier: " tier-name " -->\n")]
    (if (or (nil? body) (string/blank? body))
      header
      (str header "\n" body))))

(defn- scrub-text
  [text resolved-ctx show-private]
  (if (or show-private (nil? text) (string/blank? text))
    text
    (let [placeholder (or (get-in resolved-ctx [:config :privacy :redacted_path_placeholder])
                          "[redacted-local-file]")
          priv-paths (privacy/collect-private-paths (or (:sources resolved-ctx) {})
                                                    (or (:witnesses resolved-ctx) {})
                                                    (or (:records resolved-ctx) []))]
      (privacy/scrub-string text priv-paths placeholder))))

(defn- append-matrix-to-rationale
  [rationale-md matrix]
  (let [matrix-md (profiles/render-coverage-matrix-markdown matrix)
        trimmed (string/trimr (or rationale-md ""))]
    (if (string/blank? trimmed)
      (str matrix-md "\n")
      (str trimmed "\n\n" matrix-md "\n"))))

(defn- check-profile-linter-divergence
  "Rejects unscoped profile-conditional `linter_rule` divergence when building
  `:all-profiles` with a shared `linters/check-fragments.yaml`."
  [ir-doc profile-defs enforcement]
  (let [ai-profiles (profiles/ordered-profile-names profile-defs)
        enf (profiles/normalize-enforcement enforcement)
        resolve-opts {:profile-defs profile-defs :enforcement enf}
        walk-nodes
        (fn walk-nodes [nodes ancestor-omitted-by-p path]
          (into []
                (mapcat
                 (fn [[idx node]]
                   (let [npath (conj path idx)
                         declared-disp (or (:disposition node) :included)
                         declared-excluded? (contains? #{:omitted :rejected :superseded} declared-disp)
                         omitted-by-p (into {}
                                            (map (fn [p]
                                                   [p (boolean
                                                       (or (get ancestor-omitted-by-p p false)
                                                           declared-excluded?
                                                           (= :omit (profiles/resolve-node-mode
                                                                     node p resolve-opts))))]))
                                            ai-profiles)
                         own-errs
                         (if (and (= :linter_rule (:kind node)) (not declared-excluded?))
                           (let [states (set (vals omitted-by-p))]
                             (if (> (count states) 1)
                               [(result/error :emit/profile-conditional-linter-divergence
                                              (str "Linter rule " (pr-str (:id node))
                                                   " diverges across profiles in --all-profiles mode")
                                              npath)]
                               []))
                           [])
                         child-errs (if (vector? (:children node))
                                      (walk-nodes (:children node) omitted-by-p (conj npath :children))
                                      [])]
                     (concat own-errs child-errs))))
                (map-indexed vector nodes)))
        errs (walk-nodes (:nodes ir-doc) {} [:nodes])]
    (if (seq errs)
      (result/errors errs)
      (result/ok ir-doc))))

(defn- normalize-project-input
  [project opts]
  (let [raw-skill (cond
                    (map? (:skill project)) (:skill project)
                    (string? (:skill-yaml project)) nil
                    (and (map? project) (contains? project :frontmatter))
                    (select-keys project [:schema_version :frontmatter :profile_defs
                                          :id :title :description :tags :citations :extensions :nodes])
                    :else nil)
        skill-res (cond
                    (some? raw-skill) (result/ok raw-skill)
                    (string? (:skill-yaml project))
                    (result/map-ok (yaml/parse-string (:skill-yaml project) {:key-fn keyword})
                                   #(schema/decode :skill/SkillManifest % opts))
                    :else
                    (result/err :emit/missing-skill
                                "Project must provide a skill manifest (or :skill / :skill-yaml)"))]
    (result/map-ok
     skill-res
     (fn [manifest]
       {:manifest (schema/decode :skill/SkillManifest manifest opts)
        :citena-base (select-keys project [:defaults :sources :citations :ledgers :synth-lock :watch])}))))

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

(defn- validate-enforcement-opt
  [enforcement]
  (if (nil? enforcement)
    (result/ok nil)
    (schema/validate-norma-effective-enforcement enforcement)))

(defn- build-citena-opts
  [opts leaf-handlers]
  (let [show-private (true? (:show-private opts))
        require-synth? (if (contains? opts :require-synth?)
                         (boolean (:require-synth? opts))
                         true)]
    (medley/assoc-some
     {:leaf-handlers leaf-handlers
      :extension-keys schema/skill-extension-keys
      :show-private show-private
      :require-synth? require-synth?}
     :source-store (:source-store opts)
     :parsers (:parsers opts))))

(defn- render-handbook
  [citena-base ir-doc base-citena-opts show-private]
  (result/let-ok [composed (citena/compose (assoc citena-base :ir ir-doc)
                                           (assoc base-citena-opts
                                                  :node-classifier (profiles/make-node-classifier
                                                                    profiles/complete-profile-name)
                                                  :ctx {:profile profiles/complete-profile-name
                                                        :complete? true}))]
    (let [raw-md (emit-md/render composed (select-keys base-citena-opts [:parsers]))
          scrubbed (scrub-text raw-md composed show-private)]
      (result/ok scrubbed))))

(defn- emit-single-profile
  [{:keys [citena-base ir envelope profile-defs profile-name matrix linter-files
           handbook-md base-citena-opts emit-cfg opts]}]
  (let [show-private (true? (:show-private opts))
        skill-path (or (:skill-path opts) (:skill_filename emit-cfg) "SKILL.md")
        rationale-path (or (:rationale-path opts) (:rationale_filename emit-cfg) "rationale.md")
        provenance-path (or (:provenance-path opts) (:provenance_filename emit-cfg) "provenance.yaml")
        handbook-path (or (:handbook-path opts) (:handbook_filename emit-cfg) "handbook.md")
        frontmatter (:frontmatter envelope)
        fm-opts (when (true? (:include-profile-metadata? opts))
                  {:profile-metadata profile-name})]
    (result/let-ok [prepassed-ir (profiles/apply-cue-prepass ir profile-name
                                                             {:profile-defs profile-defs
                                                              :enforcement (:enforcement opts)})
                    fm-check (prepend-frontmatter frontmatter "" fm-opts)
                    :let [_ fm-check
                          classifier (profiles/make-node-classifier profile-name
                                                                    {:profile-defs profile-defs
                                                                     :enforcement (:enforcement opts)})
                          primary-transform (fn [md resolved-ctx]
                                              (let [scrubbed (scrub-text md resolved-ctx show-private)]
                                                (:value (prepend-frontmatter frontmatter scrubbed fm-opts))))
                          projectors (cond-> [(fn [_ctx] linter-files)]
                                       (not (false? (:emit-handbook? opts)))
                                       (conj (fn [_ctx] {handbook-path handbook-md})))]
                    built (citena/build (assoc citena-base :ir prepassed-ir)
                                        (assoc base-citena-opts
                                               :node-classifier classifier
                                               :ctx {:profile profile-name
                                                     :enforcement (:enforcement opts)}
                                               :primary-output {:path skill-path
                                                                :transform primary-transform}
                                               :rationale-path rationale-path
                                               :provenance-path provenance-path
                                               :projectors projectors))]
      (let [files (:files built)
            updated (if (contains? files rationale-path)
                      (update files rationale-path
                              (fn [rat]
                                (scrub-text (append-matrix-to-rationale rat matrix)
                                            (:context built)
                                            show-private)))
                      files)]
        (result/ok (into (sorted-map) updated))))))

(defn- primary-profile-for
  [ai-profiles]
  (if (some #{profiles/primary-tier-name} ai-profiles)
    profiles/primary-tier-name
    (last ai-profiles)))

(defn- emit-all-profiles
  [{:keys [citena-base ir envelope profile-defs matrix linter-files
           handbook-md base-citena-opts emit-cfg opts]}]
  (let [show-private (true? (:show-private opts))
        skill-filename (or (:skill-path opts) (:skill_filename emit-cfg) "SKILL.md")
        rationale-path (or (:rationale-path opts) (:rationale_filename emit-cfg) "rationale.md")
        provenance-path (or (:provenance-path opts) (:provenance_filename emit-cfg) "provenance.yaml")
        handbook-path (or (:handbook-path opts) (:handbook_filename emit-cfg) "handbook.md")
        frontmatter (:frontmatter envelope)
        ai-profiles (profiles/ordered-profile-names profile-defs)
        primary-profile (primary-profile-for ai-profiles)]
    (result/let-ok [_ (check-profile-linter-divergence ir profile-defs (:enforcement opts))
                    profile-entries
                    (result/collect
                     (map (fn [pname]
                            (let [primary? (= pname primary-profile)
                                  fm-opts (when (and primary? (true? (:include-profile-metadata? opts)))
                                            {:profile-metadata pname})]
                              (result/let-ok [prepassed (profiles/apply-cue-prepass
                                                         ir pname
                                                         {:profile-defs profile-defs
                                                          :enforcement (:enforcement opts)})
                                              composed (citena/compose
                                                        (assoc citena-base :ir prepassed)
                                                        (assoc base-citena-opts
                                                               :node-classifier
                                                               (profiles/make-node-classifier
                                                                pname
                                                                {:profile-defs profile-defs
                                                                 :enforcement (:enforcement opts)})
                                                               :ctx {:profile pname
                                                                     :enforcement (:enforcement opts)}))
                                              :let [raw-md (emit-md/render composed (select-keys base-citena-opts [:parsers]))
                                                    scrubbed (scrub-text raw-md composed show-private)]
                                              final-md (if primary?
                                                         (prepend-frontmatter frontmatter scrubbed fm-opts)
                                                         (result/ok (format-tier-document pname scrubbed)))]
                                (result/ok [(if primary?
                                              skill-filename
                                              (str "model-tiers/" pname ".md"))
                                            final-md]))))
                          ai-profiles))
                    :let [profile-files (into (sorted-map) profile-entries)
                          projectors (cond-> [(fn [_ctx] profile-files)
                                              (fn [_ctx] linter-files)]
                                       (not (false? (:emit-handbook? opts)))
                                       (conj (fn [_ctx] {handbook-path handbook-md})))]
                    built (citena/build (assoc citena-base :ir ir)
                                        (assoc base-citena-opts
                                               :emit-primary? false
                                               :rationale-path rationale-path
                                               :provenance-path provenance-path
                                               :projectors projectors))]
      (let [files (:files built)
            updated (if (contains? files rationale-path)
                      (update files rationale-path
                              (fn [rat]
                                (scrub-text (append-matrix-to-rationale rat matrix)
                                            (:context built)
                                            show-private)))
                      files)]
        (result/ok (into (sorted-map) updated))))))

(defn emit-skill
  "Pure multi-output skill emitter returning a `citena.result` holding a
  deterministic sorted map `{relative-path -> utf8-content}`.

  Options:
  - `:profile` — single profile name to emit (e.g. `\"frontier\"`,
    `\"standard\"`, `\"compact\"`, or `\"complete\"`).
  - `:all-profiles` — when true, emits `SKILL.md` (`frontier`) plus
    `model-tiers/<tier>.md` (with `<!-- tier: <tier> -->` headers) alongside
    shared `provenance.yaml`, matrix `rationale.md`, `handbook.md`, and
    `linters/check-fragments.yaml`.
  - `:enforcement` — optional validated `norma` v`1.0`
    `effective-enforcement.yaml` map.
  - `:extra-linter-targets` — optional map of custom tool fragment schemas.
  - `:include-profile-metadata?` — when true, includes `profile: <name>` in
    `SKILL.md` YAML frontmatter (default `false`).
  - `:show-private` — disable `citena.privacy` redaction when true (default
    `false`).
  - `:require-synth?` — fail on missing synthesis lock entries when true
    (default `true`)."
  ([project]
   (emit-skill project {}))
  ([project opts]
   (let [emit-cfg (defaults/section :emit)
         schema-opts (extra-schema-opts opts)]
     (result/let-ok [{:keys [manifest citena-base]} (normalize-project-input project schema-opts)
                     valid-manifest (schema/validate :skill/SkillManifest manifest schema-opts)
                     valid-enf (validate-enforcement-opt (:enforcement opts))
                     :let [eff-opts (assoc opts :enforcement valid-enf)
                           {:keys [envelope ir]} (schema/strip-envelope valid-manifest)
                           profile-defs (profiles/normalize-profile-defs (:profile_defs envelope))
                           leaf-handlers (linters/leaf-handlers eff-opts)
                           base-citena-opts (build-citena-opts eff-opts leaf-handlers)]
                     _ (linters/validate-linter-rules ir eff-opts)
                     matrix (profiles/profile-coverage-matrix ir {:profile-defs profile-defs
                                                                  :enforcement valid-enf})
                     :let [active-rules (linters/extract-active-linter-rules ir)
                           provenance-path (or (:provenance-path eff-opts)
                                               (:provenance_filename emit-cfg)
                                               "provenance.yaml")]
                     linter-files (linters/emit-linter-files
                                   active-rules
                                   (assoc eff-opts
                                          :skill-name (get-in envelope [:frontmatter :name])
                                          :provenance-ref provenance-path))
                     handbook-md (if (false? (:emit-handbook? eff-opts))
                                   (result/ok nil)
                                   (render-handbook citena-base ir base-citena-opts (true? (:show-private eff-opts))))]
       (let [shared {:citena-base citena-base
                     :ir ir
                     :envelope envelope
                     :profile-defs profile-defs
                     :matrix matrix
                     :linter-files linter-files
                     :handbook-md handbook-md
                     :base-citena-opts base-citena-opts
                     :emit-cfg emit-cfg
                     :opts eff-opts}]
         (if (true? (:all-profiles eff-opts))
           (emit-all-profiles shared)
           (let [ai-profiles (profiles/ordered-profile-names profile-defs)
                 requested-profile (or (:profile eff-opts)
                                       (primary-profile-for ai-profiles))]
             (result/bind
              (profiles/validate-profile-name requested-profile profile-defs)
              (fn [pname]
                (emit-single-profile (assoc shared :profile-name pname)))))))))))
