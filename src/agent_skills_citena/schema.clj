(ns agent-skills-citena.schema
  "Authoritative closed Malli schemas, `citena.api` extension seams, fidelity
  ladder invariants, and offline Draft 2020-12 JSON Schema exporter for
  `agent-skills-citena`."
  (:require
   [agent-skills-citena.defaults :as defaults]
   [citena.result :as result]
   [citena.schema :as citena-schema]
   [clojure.java.io :as io]
   [clojure.string :as string]))

(def phase1-linter-targets
  "Closed Phase 1 allowlist of linter target keywords."
  [:ruff :shellcheck :clippy :clj-kondo :statix :golangci-lint])

(def skill-extension-keys
  "Skill-layer metadata keys permitted on every IR node via `citena.api`'s
  `:extension-keys` seam."
  #{:cue :profile_modes :model_absorbed})

(def ^:private unit-interval
  [:or
   [:double {:min 0.0 :max 1.0}]
   [:int {:min 0 :max 1}]])

(def ^:private fidelity-node-entries
  [[:cue {:optional true} :citena/NonEmptyString]
   [:profile_modes {:optional true} [:ref :skill/ProfileModes]]
   [:model_absorbed {:optional true} :boolean]])

(defn- closed-skill-ir-node
  [kind fields]
  (into [:map {:closed true}
         [:kind [:= kind]]]
        (concat citena-schema/ir-common-node-entries
                fidelity-node-entries
                fields)))

(defn- linter-rule-node-schema
  [target-kw fragment-schema]
  (into [:map {:closed true}
         [:kind [:= :linter_rule]]
         [:target [:= target-kw]]
         [:rule :citena/NonEmptyString]
         [:fragment fragment-schema]
         [:cost_class {:optional true} [:ref :skill/CostClass]]
         [:scope {:optional true} [:ref :skill/CheckScope]]
         [:autofixable {:optional true} :boolean]
         [:skill_projection {:optional true} [:ref :skill/SkillProjection]]]
        (concat citena-schema/ir-common-node-entries
                fidelity-node-entries)))

(def ^:private skill-definitions
  {:skill/LinterTarget (into [:enum] phase1-linter-targets)
   :skill/FidelityMode [:enum :full :cue :omit]
   :skill/SkillProjection [:enum :omit :rule_name :agent_reason]
   :skill/CostClass [:enum :fast :medium :slow]
   :skill/CheckScope [:enum :file :project :workspace :diff]
   :skill/GraderKind [:enum :deterministic :rubric :human :hybrid]
   :skill/AblationPolicy [:enum :warn :strict :off]
   :skill/EnforcementSeverity [:enum :error :warning :info :off]

   :skill/ProfileModes
   [:map-of :citena/NonEmptyString [:ref :skill/FidelityMode]]

   :skill/Frontmatter
   [:map {:closed true}
    [:name :citena/NonEmptyString]
    [:description :citena/NonEmptyString]
    [:tags {:optional true} [:vector :citena/NonEmptyString]]
    [:applies_to {:optional true} [:vector :citena/NonEmptyString]]]

   :skill/ProfileDef
   [:map {:closed true}
    [:description {:optional true} :string]
    [:default_mode {:optional true} [:ref :skill/FidelityMode]]
    [:model_tier {:optional true} :citena/NonEmptyString]]

   :skill/ProfileDefs
   [:map-of :citena/NonEmptyString [:ref :skill/ProfileDef]]

   :skill/RuffFragment
   [:map {:closed true}
    [:select {:optional true} [:vector :citena/NonEmptyString]]
    [:ignore {:optional true} [:vector :citena/NonEmptyString]]
    [:per_file_ignores {:optional true} [:map-of :citena/NonEmptyString [:vector :citena/NonEmptyString]]]
    [:options {:optional true} [:map]]]

   :skill/ShellcheckFragment
   [:map {:closed true}
    [:enable {:optional true} [:vector :citena/NonEmptyString]]
    [:disable {:optional true} [:vector :citena/NonEmptyString]]
    [:severity {:optional true} [:enum :error :warning :info :style]]
    [:shell {:optional true} [:enum :sh :bash :dash :ksh]]
    [:external_sources {:optional true} :boolean]]

   :skill/ClippyFragment
   [:map {:closed true}
    [:lint_levels {:optional true} [:map-of :citena/NonEmptyString [:enum :allow :warn :deny :forbid]]]
    [:config {:optional true} [:map]]]

   :skill/CljKondoFragment
   [:map {:closed true}
    [:linters {:optional true} [:map]]
    [:config {:optional true} [:map]]]

   :skill/StatixFragment
   [:map {:closed true}
    [:disabled {:optional true} [:vector :citena/NonEmptyString]]
    [:ignore {:optional true} [:vector :citena/NonEmptyString]]]

   :skill/GolangciLintFragment
   [:map {:closed true}
    [:default {:optional true} [:enum :standard :all :none :fast]]
    [:enable {:optional true} [:vector :citena/NonEmptyString]]
    [:disable {:optional true} [:vector :citena/NonEmptyString]]
    [:settings {:optional true} [:map]]
    [:exclusions_presets {:optional true} [:vector [:enum :comments :std-error-handling :common-false-positives :legacy]]]
    [:formatters_enable {:optional true} [:vector :citena/NonEmptyString]]
    [:formatters_settings {:optional true} [:map]]]

   :skill/RuffLinterRuleNode
   (linter-rule-node-schema :ruff [:ref :skill/RuffFragment])

   :skill/ShellcheckLinterRuleNode
   (linter-rule-node-schema :shellcheck [:ref :skill/ShellcheckFragment])

   :skill/ClippyLinterRuleNode
   (linter-rule-node-schema :clippy [:ref :skill/ClippyFragment])

   :skill/CljKondoLinterRuleNode
   (linter-rule-node-schema :clj-kondo [:ref :skill/CljKondoFragment])

   :skill/StatixLinterRuleNode
   (linter-rule-node-schema :statix [:ref :skill/StatixFragment])

   :skill/GolangciLintLinterRuleNode
   (linter-rule-node-schema :golangci-lint [:ref :skill/GolangciLintFragment])

   :skill/LinterRuleNode
   [:multi {:dispatch :target}
    [:ruff [:ref :skill/RuffLinterRuleNode]]
    [:shellcheck [:ref :skill/ShellcheckLinterRuleNode]]
    [:clippy [:ref :skill/ClippyLinterRuleNode]]
    [:clj-kondo [:ref :skill/CljKondoLinterRuleNode]]
    [:statix [:ref :skill/StatixLinterRuleNode]]
    [:golangci-lint [:ref :skill/GolangciLintLinterRuleNode]]]

   :skill/IrSectionNode
   (closed-skill-ir-node :section
                         [[:level {:optional true} [:int {:min 1 :max 6}]]
                          [:body {:optional true} :string]
                          [:slots {:optional true} [:vector :citena/NonEmptyString]]
                          [:children [:vector [:ref :skill/SkillNode]]]])

   :skill/IrProseNode
   (closed-skill-ir-node :prose
                         [[:level {:optional true} [:int {:min 1 :max 6}]]
                          [:body :string]
                          [:slots {:optional true} [:vector :citena/NonEmptyString]]])

   :skill/IrExcerptNode
   (closed-skill-ir-node :excerpt
                         [[:source_id {:optional true} :citena/NonEmptyString]
                          [:citation_id {:optional true} :citena/NonEmptyString]
                          [:quote {:optional true} :string]
                          [:body {:optional true} :string]
                          [:slots {:optional true} [:vector :citena/NonEmptyString]]])

   :skill/IrObservationNode
   (closed-skill-ir-node :observation
                         [[:ledger_id {:optional true} :citena/NonEmptyString]
                          [:entry_id {:optional true} :citena/NonEmptyString]
                          [:subject {:optional true} :citena/NonEmptyString]
                          [:body {:optional true} :string]
                          [:slots {:optional true} [:vector :citena/NonEmptyString]]
                          [:details {:optional true} [:map]]])

   :skill/IrBibliographicNode
   (closed-skill-ir-node :bibliographic
                         [[:work_id {:optional true} :citena/NonEmptyString]
                          [:witness_id {:optional true} :citena/NonEmptyString]
                          [:body {:optional true} :string]
                          [:slots {:optional true} [:vector :citena/NonEmptyString]]])

   :skill/IrCombineNode
   (closed-skill-ir-node :combine
                         [[:level {:optional true} [:int {:min 1 :max 6}]]
                          [:separator {:optional true} :string]
                          [:body {:optional true} :string]
                          [:slots {:optional true} [:vector :citena/NonEmptyString]]
                          [:children [:vector [:ref :skill/SkillNode]]]])

   :skill/IrSynthesizeNode
   (closed-skill-ir-node :synthesize
                         [[:level {:optional true} [:int {:min 1 :max 6}]]
                          [:prompt :citena/NonEmptyString]
                          [:model :citena/NonEmptyString]
                          [:params {:optional true} [:map]]
                          [:lock_id {:optional true} :citena/NonEmptyString]
                          [:children [:vector [:ref :skill/SkillNode]]]])

   :skill/SkillNode
   [:multi {:dispatch :kind}
    [:section [:ref :skill/IrSectionNode]]
    [:prose [:ref :skill/IrProseNode]]
    [:excerpt [:ref :skill/IrExcerptNode]]
    [:observation [:ref :skill/IrObservationNode]]
    [:bibliographic [:ref :skill/IrBibliographicNode]]
    [:combine [:ref :skill/IrCombineNode]]
    [:synthesize [:ref :skill/IrSynthesizeNode]]
    [:linter_rule [:ref :skill/LinterRuleNode]]]

   :skill/SkillManifest
   [:map {:closed true}
    [:schema_version [:= 1]]
    [:frontmatter [:ref :skill/Frontmatter]]
    [:profile_defs [:ref :skill/ProfileDefs]]
    [:hook_triggers {:optional true} [:vector [:ref :skill/LinterTarget]]]
    [:id {:optional true} :citena/NonEmptyString]
    [:title {:optional true} :citena/NonEmptyString]
    [:description {:optional true} :string]
    [:tags {:optional true} [:vector :citena/NonEmptyString]]
    [:citations {:optional true} [:vector [:ref :citena/IrCitation]]]
    [:extensions {:optional true} [:map]]
    [:nodes [:vector [:ref :skill/SkillNode]]]]

   :skill/CheckFragmentEntry
   [:map {:closed true}
    [:id :citena/NonEmptyString]
    [:target [:ref :skill/LinterTarget]]
    [:rule :citena/NonEmptyString]
    [:cost_class [:ref :skill/CostClass]]
    [:scope [:ref :skill/CheckScope]]
    [:autofixable :boolean]
    [:tags {:optional true} [:vector :citena/NonEmptyString]]
    [:skill_projection [:ref :skill/SkillProjection]]
    [:fragment [:map]]
    [:traces_to {:optional true} [:vector :citena/NonEmptyString]]]

   :skill/CheckFragments
   [:map {:closed true}
    [:schema_version [:= 1]]
    [:skill_name :citena/NonEmptyString]
    [:fragments [:vector [:ref :skill/CheckFragmentEntry]]]]

   :skill/EffectiveRuleEntry
   [:map {:closed true}
    [:target [:ref :skill/LinterTarget]]
    [:rule :citena/NonEmptyString]
    [:enforced :boolean]
    [:severity {:optional true} [:ref :skill/EnforcementSeverity]]
    [:scope {:optional true} [:ref :skill/CheckScope]]
    [:reason {:optional true} :string]]

   :skill/EffectiveEnforcement
   [:map {:closed true}
    [:schema_version [:= 1]]
    [:generated_at {:optional true} [:ref :citena/Iso8601]]
    [:source {:optional true} :citena/NonEmptyString]
    [:rules [:vector [:ref :skill/EffectiveRuleEntry]]]]

   :skill/AblationMetrics
   [:map {:closed true}
    [:pass_at_k unit-interval]
    [:pass_pow_k unit-interval]]

   :skill/AblationDetails
   [:map {:closed true}
    [:profile :citena/NonEmptyString]
    [:model_id :citena/NonEmptyString]
    [:trials_k [:int {:min 1}]]
    [:with_skill [:ref :skill/AblationMetrics]]
    [:without_skill [:ref :skill/AblationMetrics]]
    [:token_delta :int]
    [:grader_kind [:ref :skill/GraderKind]]]})

(def default-export-roots
  "Maps exported schema base names to their root Malli registry schema key."
  {"ablation-details" :skill/AblationDetails
   "check-fragments" :skill/CheckFragments
   "effective-enforcement" :skill/EffectiveEnforcement
   "linter-rule" :skill/LinterRuleNode
   "skill" :skill/SkillManifest})

(def ledger-detail-schemas
  "Detail schema mapping plugging into `citena.api`'s `:ledger-detail-schemas`
  seam."
  {:ablation :skill/AblationDetails})

(defn build-registry
  "Builds the merged Malli schema registry combining `citena.schema/base-registry`
  with all `agent-skills-citena` schemas.

  Options:
  - `:extra-linter-targets` — optional map of `{target-keyword fragment-schema}`
    extending `:skill/LinterTarget` and `:skill/LinterRuleNode` with additional
    typed linter targets."
  ([]
   (build-registry {}))
  ([{:keys [extra-linter-targets]}]
   (let [base (citena-schema/extend-registry skill-definitions)]
     (if (empty? extra-linter-targets)
       base
       (let [extra-keys (sort-by name (keys extra-linter-targets))
             target-enum (into (:skill/LinterTarget base) extra-keys)
             extra-node-defs
             (into {}
                   (map (fn [target-kw]
                          (let [def-key (keyword "skill.ext" (str (name target-kw) "-linter-rule"))
                                frag-schema (get extra-linter-targets target-kw)]
                            [def-key (linter-rule-node-schema target-kw frag-schema)])))
                   extra-keys)
             extended-multi
             (into (:skill/LinterRuleNode base)
                   (map (fn [target-kw]
                          [target-kw [:ref (keyword "skill.ext" (str (name target-kw) "-linter-rule"))]]))
                   extra-keys)]
         (merge base
                extra-node-defs
                {:skill/LinterTarget target-enum
                 :skill/LinterRuleNode extended-multi}))))))

(defn strip-envelope
  "Separates the outer `skill.yaml` envelope (`:frontmatter`, `:profile_defs`,
  `:hook_triggers`) from the standard `citena` IR document before calling
  `citena.api`."
  [manifest]
  {:envelope (select-keys manifest [:frontmatter :profile_defs :hook_triggers])
   :ir (dissoc manifest :frontmatter :profile_defs :hook_triggers)})

(defn decode
  "Decodes parsed YAML/JSON data `value` against `schema-key` using
  `citena.schema/decode` and the skill schema registry."
  ([schema-key value]
   (decode schema-key value {}))
  ([schema-key value opts]
   (let [reg (or (:registry opts) (build-registry opts))]
     (citena-schema/decode schema-key value {:registry reg}))))

(defn- check-node-fidelity-invariants
  [node declared-profiles path]
  (let [profile-modes (:profile_modes node)
        cue (:cue node)
        unknown-profile-errs
        (if (and (some? declared-profiles) (map? profile-modes))
          (into []
                (keep (fn [profile-name]
                        (when-not (contains? declared-profiles profile-name)
                          (result/error :skill/unknown-profile
                                        (str "Profile " (pr-str profile-name)
                                             " is not declared in profile_defs")
                                        (conj path :profile_modes profile-name)))))
                (sort (keys profile-modes)))
          [])
        needs-cue? (boolean (some #(= :cue %) (vals profile-modes)))
        missing-cue-errs
        (if (and needs-cue? (or (nil? cue) (string/blank? cue)))
          [(result/error :skill/missing-cue
                         "Node selects :cue mode in profile_modes but omits a non-empty :cue string"
                         (conj path :cue))]
          [])
        child-errs
        (if (vector? (:children node))
          (into []
                (mapcat (fn [[idx child]]
                          (check-node-fidelity-invariants
                           child
                           declared-profiles
                           (conj path :children idx))))
                (map-indexed vector (:children node)))
          [])]
    (vec (concat unknown-profile-errs missing-cue-errs child-errs))))

(defn- skill-invariant-errors
  [schema-key value opts]
  (case schema-key
    :skill/SkillManifest
    (let [declared-profiles (set (keys (:profile_defs value)))]
      (into []
            (mapcat (fn [[idx node]]
                      (check-node-fidelity-invariants node declared-profiles [:nodes idx])))
            (map-indexed vector (:nodes value))))

    (:skill/LinterRuleNode :skill/SkillNode)
    (check-node-fidelity-invariants value (:declared-profiles opts) [])

    []))

(defn validate
  "Validates `value` against registry keyword or inline Malli schema
  `schema-or-key` plus skill-layer fidelity and profile-name invariants,
  returning a `citena.result` envelope."
  ([schema-or-key value]
   (validate schema-or-key value {}))
  ([schema-or-key value opts]
   (let [reg (or (:registry opts) (build-registry opts))
         res (citena-schema/validate schema-or-key value {:registry reg})]
     (if (result/err? res)
       res
       (let [inv-errs (if (keyword? schema-or-key)
                        (skill-invariant-errors schema-or-key value opts)
                        [])]
         (if (seq inv-errs)
           (result/errors inv-errs)
           res))))))

(defn export-json-schemas
  "Exports canonical offline Draft 2020-12 JSON Schemas for
  `agent-skills-citena` as a sorted map of
  `{\"<name>.schema.json\" \"<pretty JSON with trailing newline>\"}`."
  ([]
   (export-json-schemas {}))
  ([{:keys [registry exports] :as opts}]
   (let [reg (or registry (build-registry opts))
         schema-cfg (defaults/section :schema)
         pairs (or exports
                   (keep (fn [base-name]
                           (when-let [schema-key (get default-export-roots base-name)]
                             [base-name schema-key]))
                         (:exported_schemas schema-cfg)))]
     (citena-schema/export-json-schemas {:registry reg
                                         :exports pairs}))))

(defn write-json-schemas!
  "Thin effectful shell writing exported Draft 2020-12 JSON Schemas into
  `out-dir`."
  ([out-dir]
   (write-json-schemas! out-dir {}))
  ([out-dir opts]
   (let [dir (io/file out-dir)
         schemas (export-json-schemas opts)]
     (.mkdirs dir)
     (doseq [[filename content] schemas]
       (spit (io/file dir filename) content))
     (vec (keys schemas)))))

(defn -main
  "CLI helper supporting `export <out-dir>` for offline schema generation and
  parity checks."
  [& args]
  (let [[cmd out-dir] args]
    (if (and (= "export" cmd) (some? out-dir))
      (do
        (write-json-schemas! out-dir)
        (shutdown-agents))
      (do
        (binding [*out* *err*]
          (println "Usage: clojure -M -m agent-skills-citena.schema export <out-dir>"))
        (System/exit 1)))))
