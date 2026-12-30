(ns agent-skills-citena.schema
  "Authoritative closed Malli schemas, `citena.api` extension seams, fidelity
  ladder invariants, `norma` v`1.0` wire-contract schemas (`check-fragments`
  and `effective-enforcement`), and offline Draft 2020-12 JSON Schema exporter
  for `agent-skills-citena`."
  (:require
   [agent-skills-citena.defaults :as defaults]
   [citena.result :as result]
   [citena.schema :as citena-schema]
   [citena.shell.fs :as citena-fs]
   [clojure.string :as string]))

(def builtin-tools
  "Closed allowlist of built-in `norma` deterministic tool keywords."
  [:ruff :shellcheck :clippy :clj-kondo :statix :golangci-lint
   :rumdl :ast-grep :command-guard :rubric-bundle])

(def skill-extension-keys
  "Skill-layer metadata keys permitted on every IR node via `citena.api`'s
  `:extension-keys` seam."
  #{:cue :profile_modes :model_absorbed})

(def ^:private unit-interval
  [:or
   [:double {:min 0.0 :max 1.0}]
   [:int {:min 0 :max 1}]])

(def ^:private rule-id-schema
  [:re {:error/message "must be a rule identifier matching [a-z][a-z0-9._:/-]*"}
   #"^[a-z][a-z0-9._:/-]*$"])

(def ^:private alias-key-schema
  [:re {:error/message "must be a lowercase alias matching [a-z][a-z0-9_-]*"}
   #"^[a-z][a-z0-9_-]*$"])

(def ^:private canonical-tool-id-schema
  [:re {:error/message "must be a canonical tool ID matching tool.[a-z][a-z0-9_.-]*"}
   #"^tool\.[a-z][a-z0-9_.-]*$"])

(def ^:private fidelity-node-entries
  [[:cue {:optional true} :citena/NonEmptyString]
   [:profile_modes {:optional true} [:ref :skill/ProfileModes]]
   [:model_absorbed {:optional true} :boolean]])

(defn- linter-rule-node-schema
  [tool-kw fragment-schema]
  (into [:map {:closed true}
         [:kind [:= :linter_rule]]
         [:tool [:= tool-kw]]
         [:rule_id [:ref :skill/RuleId]]
         [:fragment fragment-schema]
         [:check_kind {:optional true} [:ref :skill/DeterministicCheckKind]]
         [:determinism {:optional true} [:ref :skill/Determinism]]
         [:sandbox_safe {:optional true} :boolean]
         [:cost_class {:optional true} [:ref :skill/CostClass]]
         [:scope {:optional true} [:ref :skill/CheckScope]]
         [:supports_scopes {:optional true} [:vector {:min 1} [:ref :skill/CheckScope]]]
         [:canonical_tools {:optional true} [:vector {:min 1} [:ref :skill/CanonicalToolId]]]
         [:autofix {:optional true} [:ref :skill/Autofix]]
         [:default_placement {:optional true} [:ref :skill/DefaultPlacement]]
         [:description {:optional true} :citena/NonEmptyString]
         [:provenance_ref {:optional true} :citena/NonEmptyString]
         [:skill_projection {:optional true} [:ref :skill/SkillProjection]]
         [:universal_enforcement {:optional true} :boolean]]
        (concat citena-schema/ir-common-node-entries
                fidelity-node-entries)))

(def ^:private ir-node-schemas
  "Programmatically derived closed schemas for all 7 core `citena` IR node
  kinds plus `:skill/SkillNode`, avoiding any hand-copied `Ir*Node` definitions."
  (citena-schema/build-ir-node-schemas
   {:node-ref :skill/SkillNode
    :extra-common-entries fidelity-node-entries
    :extra-branches [[:linter_rule [:ref :skill/LinterRuleNode]]]}))

(def ^:private builtin-tool-fragment-definitions
  "Closed built-in tool fragment schemas matching `norma.schema` 1:1."
  {:skill/RuffFragment
   [:map {:closed true}
    [:select {:optional true} [:vector :citena/NonEmptyString]]
    [:ignore {:optional true} [:vector :citena/NonEmptyString]]
    [:extend_select {:optional true} [:vector :citena/NonEmptyString]]
    [:per_file_ignores {:optional true} [:map-of :citena/NonEmptyString [:vector :citena/NonEmptyString]]]
    [:options {:optional true} [:map]]]

   :skill/ShellcheckFragment
   [:map {:closed true}
    [:enable {:optional true} [:vector :citena/NonEmptyString]]
    [:disable {:optional true} [:vector :citena/NonEmptyString]]
    [:severity {:optional true} [:enum :error :warning :info :style]]
    [:dialect {:optional true} [:enum :sh :bash :dash :ksh]]
    [:external_sources {:optional true} :boolean]
    [:source_path {:optional true} :citena/NonEmptyString]]

   :skill/ClippyFragment
   [:map {:closed true}
    [:lints {:optional true}
     [:map-of :citena/NonEmptyString
      [:or
       [:enum :allow :warn :deny :forbid]
       [:map {:closed true}
        [:level [:enum :allow :warn :deny :forbid]]
        [:priority {:optional true} :int]]]]]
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
    [:exclusions {:optional true}
     [:map {:closed true}
      [:presets {:optional true} [:vector :citena/NonEmptyString]]
      [:rules {:optional true} [:vector [:map]]]]]
    [:formatters {:optional true}
     [:map {:closed true}
      [:enable {:optional true} [:vector :citena/NonEmptyString]]
      [:settings {:optional true} [:map]]]]]

   :skill/RumdlFragment
   [:map {:closed true}
    [:enable {:optional true} [:vector :citena/NonEmptyString]]
    [:disable {:optional true} [:vector :citena/NonEmptyString]]
    [:config {:optional true} [:map]]]

   :skill/AstGrepFragment
   [:map {:closed true}
    [:language :citena/NonEmptyString]
    [:rule [:map]]
    [:message :citena/NonEmptyString]
    [:severity {:optional true} [:enum :error :warning :info :hint]]
    [:fix {:optional true} :citena/NonEmptyString]
    [:note {:optional true} :citena/NonEmptyString]
    [:files {:optional true} [:vector :citena/NonEmptyString]]
    [:ignores {:optional true} [:vector :citena/NonEmptyString]]]

   :skill/CommandGuardFragment
   [:map {:closed true}
    [:parser [:enum :shell_ast]]
    [:action {:optional true} [:enum :deny :warn :allow]]
    [:match {:optional true} [:map]]
    [:deny_commands {:optional true} [:vector :citena/NonEmptyString]]
    [:deny_patterns {:optional true} [:vector :citena/NonEmptyString]]
    [:allow_commands {:optional true} [:vector :citena/NonEmptyString]]
    [:message :citena/NonEmptyString]]

   :skill/RubricBundleFragment
   [:map {:closed true}
    [:rubric :citena/NonEmptyString]
    [:verdict_schema {:optional true}
     [:map {:closed true}
      [:allowed_verdicts [:vector {:min 1} :citena/NonEmptyString]]
      [:require_rationale {:optional true} :boolean]
      [:require_evidence_refs {:optional true} :boolean]]]]})

(def tool->fragment-schema-key
  "Maps each built-in tool keyword to its closed Malli fragment schema key."
  {:ruff :skill/RuffFragment
   :shellcheck :skill/ShellcheckFragment
   :clippy :skill/ClippyFragment
   :clj-kondo :skill/CljKondoFragment
   :statix :skill/StatixFragment
   :golangci-lint :skill/GolangciLintFragment
   :rumdl :skill/RumdlFragment
   :ast-grep :skill/AstGrepFragment
   :command-guard :skill/CommandGuardFragment
   :rubric-bundle :skill/RubricBundleFragment})

(def ^:private tool->rule-node-key
  {:ruff :skill/RuffLinterRuleNode
   :shellcheck :skill/ShellcheckLinterRuleNode
   :clippy :skill/ClippyLinterRuleNode
   :clj-kondo :skill/CljKondoLinterRuleNode
   :statix :skill/StatixLinterRuleNode
   :golangci-lint :skill/GolangciLintLinterRuleNode
   :rumdl :skill/RumdlLinterRuleNode
   :ast-grep :skill/AstGrepLinterRuleNode
   :command-guard :skill/CommandGuardLinterRuleNode
   :rubric-bundle :skill/RubricBundleLinterRuleNode})

(def ^:private linter-rule-node-definitions
  (assoc
   (into {}
         (map (fn [tool-kw]
                [(get tool->rule-node-key tool-kw)
                 (linter-rule-node-schema tool-kw [:ref (get tool->fragment-schema-key tool-kw)])]))
         builtin-tools)
   :skill/LinterRuleNode
   (into [:multi {:dispatch :tool}]
         (map (fn [tool-kw]
                [tool-kw [:ref (get tool->rule-node-key tool-kw)]]))
         builtin-tools)))

;; ---------------------------------------------------------------------------
;; Norma v1.0 wire-contract schemas (closed, string-keyed for YAML/JSON parity)
;; ---------------------------------------------------------------------------

(def ^:private norma-wire-definitions
  {:norma/SchemaVersion [:= "1.0"]
   :norma/RuleId rule-id-schema
   :norma/AliasKey alias-key-schema
   :norma/CanonicalToolId canonical-tool-id-schema
   :norma/TracesTo [:or
                    :citena/NonEmptyString
                    [:vector {:min 1} :citena/NonEmptyString]]
   :norma/EnforcementMode [:enum "error" "warn" "advisory" "off"]
   :norma/WiringStatus [:enum "verified" "unverified" "missing"]
   :norma/FailPolicy [:enum "fail_open" "fail_closed"]
   :norma/EnforcementStrength [:enum "deterministic" "bypassable_deterministic"
                               "hybrid" "inferential" "human_gate"]
   :norma/EnforcementBucket [:enum "in_loop" "local_vcs" "nix_check" "forge_gate" "periodic"]
   :norma/Severity [:enum "critical" "high" "medium" "low" "info"]
   :norma/OnCapabilityGap [:enum "fail" "fallback_downstream" "fallback_sibling_surface"
                           "degrade_to_advisory" "degrade_to_prose_with_exception"]
   :norma/CostClass [:enum "instant" "fast" "medium" "slow"]
   :norma/Scope [:enum "file" "changed_files" "package" "repo"]
   :norma/Autofix [:enum "safe" "unsafe" "none"]
   :norma/Determinism [:enum "deterministic" "bounded_nondeterministic" "probabilistic"]

   :norma/CapabilityGap
   [:map {:closed true}
    ["code" :citena/NonEmptyString]
    ["severity" [:ref :norma/Severity]]
    ["message" :citena/NonEmptyString]
    ["stage" {:optional true} [:ref :norma/AliasKey]]
    ["mitigation" {:optional true} :citena/NonEmptyString]]

   :norma/DefaultPlacement
   [:map {:closed true}
    ["stages" {:optional true} [:vector {:min 1} [:ref :norma/AliasKey]]]
    ["mode" {:optional true} [:ref :norma/EnforcementMode]]
    ["max_vetoes" {:optional true} [:int {:min 1}]]
    ["on_capability_gap" {:optional true} [:ref :norma/OnCapabilityGap]]]

   :norma/DeterministicCheck
   [:map {:closed true}
    ["rule_id" [:ref :norma/RuleId]]
    ["tool" [:ref :norma/AliasKey]]
    ["modality" [:= "deterministic"]]
    ["kind" [:enum "linter_rule" "ast_pattern" "command_guard" "custom"]]
    ["determinism" [:ref :norma/Determinism]]
    ["sandbox_safe" :boolean]
    ["cost_class" [:ref :norma/CostClass]]
    ["scope" [:ref :norma/Scope]]
    ["supports_scopes" {:optional true} [:vector {:min 1} [:ref :norma/Scope]]]
    ["canonical_tools" {:optional true} [:vector {:min 1} [:ref :norma/CanonicalToolId]]]
    ["autofix" {:optional true} [:ref :norma/Autofix]]
    ["tags" {:optional true} [:vector :citena/NonEmptyString]]
    ["default_placement" {:optional true} [:ref :norma/DefaultPlacement]]
    ["description" {:optional true} :citena/NonEmptyString]
    ["provenance_ref" {:optional true} :citena/NonEmptyString]
    ["traces_to" {:optional true} [:ref :norma/TracesTo]]
    ["fragment" [:map-of :citena/NonEmptyString :any]]]

   :norma/CheckFragments
   [:map {:closed true}
    ["schema_version" [:ref :norma/SchemaVersion]]
    ["catalog_id" {:optional true} :citena/NonEmptyString]
    ["provenance_ref" {:optional true} :citena/NonEmptyString]
    ["traces_to" {:optional true} [:ref :norma/TracesTo]]
    ["checks" [:vector [:ref :norma/DeterministicCheck]]]]

   :norma/BucketEnforcementEntry
   [:map {:closed true}
    ["rule_id" [:ref :norma/RuleId]]
    ["stage" [:ref :norma/AliasKey]]
    ["tool" [:ref :norma/AliasKey]]
    ["mode" [:ref :norma/EnforcementMode]]
    ["kind" {:optional true} [:enum "fail" "review"]]
    ["wiring_status" [:ref :norma/WiringStatus]]
    ["fail_policy" [:ref :norma/FailPolicy]]
    ["enforcement_strength" [:ref :norma/EnforcementStrength]]
    ["capability_gaps" [:vector [:ref :norma/CapabilityGap]]]
    ["bypass_surfaces" [:vector :citena/NonEmptyString]]]

   :norma/TargetEnforcementBuckets
   [:map {:closed true}
    ["in_loop" [:vector [:ref :norma/BucketEnforcementEntry]]]
    ["local_vcs" [:vector [:ref :norma/BucketEnforcementEntry]]]
    ["nix_check" [:vector [:ref :norma/BucketEnforcementEntry]]]
    ["forge_gate" [:vector [:ref :norma/BucketEnforcementEntry]]]
    ["periodic" [:vector [:ref :norma/BucketEnforcementEntry]]]]

   :norma/RuleSummaryEntry
   [:map {:closed true}
    ["highest_strength" [:ref :norma/EnforcementStrength]]
    ["enforced_buckets" [:vector [:ref :norma/EnforcementBucket]]]
    ["advisory_buckets" [:vector [:ref :norma/EnforcementBucket]]]
    ["wiring_status" [:ref :norma/WiringStatus]]
    ["fail_policy" [:ref :norma/FailPolicy]]
    ["has_non_bypassable_anchor" :boolean]
    ["capability_gaps" [:vector [:ref :norma/CapabilityGap]]]
    ["bypass_surfaces" [:vector :citena/NonEmptyString]]
    ["provenance_ref" {:optional true} :citena/NonEmptyString]
    ["traces_to" {:optional true} [:ref :norma/TracesTo]]]

   :norma/EffectiveEnforcement
   [:map {:closed true}
    ["schema_version" [:ref :norma/SchemaVersion]]
    ["provenance_ref" {:optional true} :citena/NonEmptyString]
    ["traces_to" {:optional true} [:ref :norma/TracesTo]]
    ["targets" [:map-of [:ref :norma/AliasKey] [:ref :norma/TargetEnforcementBuckets]]]
    ["rule_summary" [:map-of [:ref :norma/RuleId] [:ref :norma/RuleSummaryEntry]]]
    ["capability_gaps" [:vector [:ref :norma/CapabilityGap]]]
    ["bypass_surfaces" [:vector :citena/NonEmptyString]]]})

(def ^:private skill-definitions
  (merge
   {:skill/LinterTool (into [:enum] builtin-tools)
    :skill/RuleId rule-id-schema
    :skill/AliasKey alias-key-schema
    :skill/CanonicalToolId canonical-tool-id-schema
    :skill/FidelityMode [:enum :full :cue :omit]
    :skill/SkillProjection [:enum :omit :rule_name :agent_reason]
    :skill/DeterministicCheckKind [:enum :linter_rule :ast_pattern :command_guard :custom]
    :skill/Determinism [:enum :deterministic :bounded_nondeterministic :probabilistic]
    :skill/CostClass [:enum :instant :fast :medium :slow]
    :skill/CheckScope [:enum :file :changed_files :package :repo]
    :skill/Autofix [:enum :safe :unsafe :none]
    :skill/EnforcementMode [:enum :error :warn :advisory :off]
    :skill/OnCapabilityGap [:enum :fail :fallback_downstream :fallback_sibling_surface
                            :degrade_to_advisory :degrade_to_prose_with_exception]
    :skill/GraderKind [:enum :deterministic :rubric :human :hybrid]
    :skill/AblationPolicy [:enum :warn :strict :off]

    :skill/DefaultPlacement
    [:map {:closed true}
     [:stages {:optional true} [:vector {:min 1} :citena/NonEmptyString]]
     [:mode {:optional true} [:ref :skill/EnforcementMode]]
     [:max_vetoes {:optional true} [:int {:min 1}]]
     [:on_capability_gap {:optional true} [:ref :skill/OnCapabilityGap]]]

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

    :skill/SkillManifest
    [:map {:closed true}
     [:schema_version [:= 1]]
     [:frontmatter [:ref :skill/Frontmatter]]
     [:profile_defs [:ref :skill/ProfileDefs]]
     [:id {:optional true} :citena/NonEmptyString]
     [:title {:optional true} :citena/NonEmptyString]
     [:description {:optional true} :string]
     [:tags {:optional true} [:vector :citena/NonEmptyString]]
     [:citations {:optional true} [:vector [:ref :citena/IrCitation]]]
     [:extensions {:optional true} [:map]]
     [:nodes [:vector [:ref :skill/SkillNode]]]]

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
     [:grader_kind [:ref :skill/GraderKind]]]}
   builtin-tool-fragment-definitions
   linter-rule-node-definitions
   ir-node-schemas
   norma-wire-definitions))

(def default-export-roots
  "Maps exported skill-owned schema base names to their root Malli registry
  schema key."
  {"ablation-details" :skill/AblationDetails
   "linter-rule" :skill/LinterRuleNode
   "skill" :skill/SkillManifest})

(def ledger-detail-schemas
  "Detail schema mapping plugging into `citena.api`'s `:ledger-detail-schemas`
  seam."
  {:ablation :skill/AblationDetails})

(defn build-registry
  "Builds the merged Malli schema registry combining `citena.schema/base-registry`
  with all `agent-skills-citena` and `norma` v`1.0` wire schemas.

  Options:
  - `:extra-linter-targets` — optional map of `{tool-keyword fragment-schema}`
    extending `:skill/LinterTool` and `:skill/LinterRuleNode` with additional
    typed tools."
  ([]
   (build-registry {}))
  ([{:keys [extra-linter-targets]}]
   (let [base (citena-schema/extend-registry skill-definitions)]
     (if (empty? extra-linter-targets)
       base
       (let [extra-keys (sort-by name (keys extra-linter-targets))
             tool-enum (into (:skill/LinterTool base) extra-keys)
             extra-node-defs
             (into {}
                   (map (fn [tool-kw]
                          (let [def-key (keyword "skill.ext" (str (name tool-kw) "-linter-rule"))
                                frag-schema (get extra-linter-targets tool-kw)]
                            [def-key (linter-rule-node-schema tool-kw frag-schema)])))
                   extra-keys)
             extended-multi
             (into (:skill/LinterRuleNode base)
                   (map (fn [tool-kw]
                          [tool-kw [:ref (keyword "skill.ext" (str (name tool-kw) "-linter-rule"))]]))
                   extra-keys)]
         (merge base
                extra-node-defs
                {:skill/LinterTool tool-enum
                 :skill/LinterRuleNode extended-multi}))))))

(defn strip-envelope
  "Separates the outer `skill.yaml` envelope (`:frontmatter`, `:profile_defs`)
  from the standard `citena` IR document before calling `citena.api`."
  [manifest]
  {:envelope (select-keys manifest [:frontmatter :profile_defs])
   :ir (dissoc manifest :frontmatter :profile_defs)})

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

(defn- stringify-keys-and-enums
  [v]
  (cond
    (map? v)
    (into (sorted-map)
          (map (fn [[k val]] [(if (keyword? k) (name k) (str k))
                              (stringify-keys-and-enums val)]))
          v)

    (sequential? v)
    (mapv stringify-keys-and-enums v)

    (keyword? v)
    (name v)

    :else v))

(defn validate-norma-effective-enforcement
  "Validates a parsed `norma` v`1.0` `effective-enforcement.yaml` document
  strictly fail-closed against `:norma/EffectiveEnforcement` (rejecting v1
  `rules[]` documents, flat maps, unknown keys, and non-`\"1.0\"` versions)."
  ([doc]
   (validate-norma-effective-enforcement doc {}))
  ([doc opts]
   (if-not (map? doc)
     (result/err :schema/invalid
                 "Effective enforcement document must be a norma v1.0 YAML/JSON mapping")
     (let [stringified (stringify-keys-and-enums doc)]
       (validate :norma/EffectiveEnforcement stringified opts)))))

(defn validate-norma-check-fragments
  "Validates a `norma` v`1.0` `check-fragments.yaml` document strictly against
  `:norma/CheckFragments`."
  ([doc]
   (validate-norma-check-fragments doc {}))
  ([doc opts]
   (if-not (map? doc)
     (result/err :schema/invalid
                 "Check fragments document must be a norma v1.0 YAML/JSON mapping")
     (let [stringified (stringify-keys-and-enums doc)]
       (validate :norma/CheckFragments stringified opts)))))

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
  "Thin effectful shell atomically writing exported Draft 2020-12 JSON Schemas
  into `out-dir` via `citena.shell.fs/write-outputs-atomically!`."
  ([out-dir]
   (write-json-schemas! out-dir {}))
  ([out-dir opts]
   (let [schemas (export-json-schemas opts)
         wr (citena-fs/write-outputs-atomically! out-dir schemas)]
     (if (result/ok? wr)
       (vec (keys schemas))
       (throw (ex-info (or (-> wr :errors first :message) "Failed to write schemas")
                       {:errors (:errors wr)}))))))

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
