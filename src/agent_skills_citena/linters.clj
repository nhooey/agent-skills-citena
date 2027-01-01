(ns agent-skills-citena.linters
  "Pure `:linter_rule` `citena.api` `:leaf-handlers` and `:projectors` adapters
  plus canonical `norma` v`1.0` `check-fragments.yaml` emitter.

  Native tool config compilation (`ruff.toml`, `.golangci.yaml`, etc.) is owned
  exclusively by `norma`; `agent-skills-citena` emits strictly `norma` v`1.0`
  `check-fragments.yaml` (never leaking `skill_projection`)."
  (:require
   [agent-skills-citena.defaults :as defaults]
   [agent-skills-citena.profiles :as profiles]
   [agent-skills-citena.schema :as schema]
   [citena.result :as result]
   [citena.schema :as citena-schema]
   [citena.yaml :as yaml]
   [clojure.string :as string]))

(def ^:private non-included-dispositions
  #{:omitted :rejected :superseded})

(defn- normalize-kw
  [x]
  (cond
    (keyword? x) x
    (string? x) (keyword x)
    :else x))

(defn default-skill-projection
  "Returns the default `:skill_projection` keyword from shipped defaults."
  []
  (normalize-kw (or (:default_skill_projection (defaults/section :linter)) :agent_reason)))

(defn default-output-dir
  "Returns the default check-fragments output directory from shipped defaults."
  []
  (or (:output_dir (defaults/section :linter)) "linters"))

(defn default-check-fragments-filename
  "Returns the default `check-fragments.yaml` filename from shipped defaults."
  []
  (or (:check_fragments_filename (defaults/section :linter)) "check-fragments.yaml"))

(defn- extra-schema-map
  [extra-linter-targets]
  (when (seq extra-linter-targets)
    (reduce-kv
     (fn [acc tool-kw spec]
       (assoc acc
              tool-kw
              (if (and (map? spec) (contains? spec :fragment-schema))
                (:fragment-schema spec)
                spec)))
     {}
     extra-linter-targets)))

(defn resolve-tools
  "Returns the set of registered tool keywords combining `schema/builtin-tools`
  with any caller-registered `:extra-linter-targets` in `opts`."
  ([]
   (set schema/builtin-tools))
  ([{:keys [extra-linter-targets]}]
   (into (set schema/builtin-tools) (keys extra-linter-targets))))

(defn- payload-schema-for-tool
  [tool-kw fragment-schema]
  [:map {:closed true}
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
   [:universal_enforcement {:optional true} :boolean]])

(defn linter-rule-payload-schema
  "Builds a compiled self-contained Malli schema for `:linter_rule` payload
  fields (excluding common IR keys validated by `citena.ir`) suitable for
  `citena.api`'s `:leaf-handlers` `:schema`."
  ([]
   (linter-rule-payload-schema {}))
  ([{:keys [extra-linter-targets]}]
   (let [schema-extras (extra-schema-map extra-linter-targets)
         reg (schema/build-registry {:extra-linter-targets schema-extras})
         base-entries (map (fn [tool-kw]
                             [tool-kw (payload-schema-for-tool
                                       tool-kw
                                       [:ref (get schema/tool->fragment-schema-key tool-kw)])])
                           schema/builtin-tools)
         extra-entries (map (fn [tool-kw]
                              [tool-kw (payload-schema-for-tool tool-kw (get schema-extras tool-kw))])
                            (sort-by name (keys schema-extras)))]
     (citena-schema/schema-for
      (into [:multi {:dispatch :tool}] (concat base-entries extra-entries))
      reg))))

(defn- agent-reasons-for-node
  [node ctx]
  (let [from-ctx (:agent_reasons ctx)
        from-node (when (vector? (:reasons node))
                    (filterv #(= :agent (:audience %)) (:reasons node)))]
    (if (seq from-ctx) from-ctx (or from-node []))))

(defn- render-complete-linter-rule
  [node ctx]
  (let [tool-name (name (or (:tool node) :unknown))
        rule-id (:rule_id node)
        title (:title node)
        header (if (and (string? title) (not (string/blank? title)))
                 (str "- **" title "** (`" tool-name "` / `" rule-id "`)")
                 (str "- **`" rule-id "`** (`" tool-name "`)"))
        reasons (agent-reasons-for-node node ctx)
        reason-lines (map #(str "  - " (string/trim (:text %))) reasons)]
    (string/join "\n" (cons header reason-lines))))

(def ^:private projection-renderers
  {:omit (fn [_node _ctx] nil)
   :rule_name (fn [node _ctx]
                (str "- `" (:rule_id node) "`"))
   :agent_reason (fn [node ctx]
                   (let [reasons (agent-reasons-for-node node ctx)]
                     (if (seq reasons)
                       (string/join "\n"
                                    (map #(str "- " (string/trim (:text %)))
                                         reasons))
                       ::missing-agent-reason)))})

(defn- render-linter-rule-markdown
  [node ctx default-enf]
  (if (true? (:complete? ctx))
    (render-complete-linter-rule node ctx)
    (let [enf-map (profiles/normalize-enforcement (or (:enforcement ctx) default-enf))
          enf-mode (profiles/lookup-enforcement-mode node enf-map)
          declared-proj (or (some-> (:skill_projection node) normalize-kw)
                            (default-skill-projection))
          ;; When enforcement is present and not verified/deterministic/fail_closed,
          ;; retain conceptual prose via `:agent` reasons instead of omitting it.
          effective-proj (if (and (= :omit declared-proj)
                                  (profiles/enforcement-non-blocking? enf-mode)
                                  (seq (agent-reasons-for-node node ctx)))
                           :agent_reason
                           declared-proj)
          renderer (get projection-renderers effective-proj (:omit projection-renderers))]
      (renderer node ctx))))

(defn leaf-handlers
  "Builds the `citena.api` `:leaf-handlers` map registering `:linter_rule`
  with its compiled Malli payload schema and `:render-markdown` projector."
  ([]
   (leaf-handlers {}))
  ([opts]
   (let [compiled-schema (linter-rule-payload-schema opts)
         default-enf (:enforcement opts)]
     {:linter_rule {:schema compiled-schema
                    :render-markdown (fn [node ctx]
                                       (render-linter-rule-markdown node ctx default-enf))}})))

(defn- walk-validate-rules
  [nodes allowed-tools enf-map path]
  (into []
        (mapcat
         (fn [[idx node]]
           (let [npath (conj path idx)
                 own-errs
                 (if (= :linter_rule (:kind node))
                   (let [tool (normalize-kw (:tool node))
                         proj (or (some-> (:skill_projection node) normalize-kw)
                                  (default-skill-projection))
                         agent-rs (filterv #(= :agent (:audience %)) (or (:reasons node) []))
                         enf-mode (profiles/lookup-enforcement-mode node enf-map)
                         omit-allowed? (or (true? (:universal_enforcement node))
                                           (profiles/enforcement-blocking? enf-mode))]
                     (cond-> []
                       (not (contains? allowed-tools tool))
                       (conj (result/error :linters/unknown-tool
                                           (str "Unknown linter tool: " (pr-str (:tool node)))
                                           (conj npath :tool)))

                       (and (= :agent_reason proj) (empty? agent-rs))
                       (conj (result/error :linters/missing-agent-reason
                                           (str "Linter rule " (pr-str (:id node))
                                                " resolves to skill_projection :agent_reason but has no :agent reason")
                                           (conj npath :reasons)))

                       (and (= :omit proj) (not omit-allowed?))
                       (conj (result/error :linters/unverified-omit
                                           (str "Linter rule " (pr-str (:id node))
                                                " sets skill_projection :omit without universal_enforcement: true"
                                                " or verified deterministic fail-closed --enforcement")
                                           (conj npath :skill_projection)))))
                   [])
                 child-errs (if (vector? (:children node))
                              (walk-validate-rules (:children node) allowed-tools enf-map (conj npath :children))
                              [])]
             (concat own-errs child-errs))))
        (map-indexed vector nodes)))

(defn validate-linter-rules
  "Validates all `:linter_rule` nodes in `ir-doc-or-nodes` for known tools,
  `:agent_reason` reason presence, and fail-closed static `:omit` gating
  (requiring `universal_enforcement: true` or verified deterministic
  fail-closed `:blocking` `--enforcement`), returning a `citena.result`
  envelope."
  ([ir-doc-or-nodes]
   (validate-linter-rules ir-doc-or-nodes {}))
  ([ir-doc-or-nodes opts]
   (let [allowed-tools (resolve-tools opts)
         enf-map (profiles/normalize-enforcement (:enforcement opts))
         nodes (if (map? ir-doc-or-nodes)
                 (or (:nodes ir-doc-or-nodes) [])
                 (vec ir-doc-or-nodes))
         base-path (if (map? ir-doc-or-nodes) [:nodes] [])
         errs (walk-validate-rules nodes allowed-tools enf-map base-path)]
     (if (seq errs)
       (result/errors errs)
       (result/ok ir-doc-or-nodes)))))

(defn extract-active-linter-rules
  "Extracts all active (`:included` disposition, with no non-included ancestor)
  `:linter_rule` nodes from an IR document, skill manifest, or vector of nodes."
  [input]
  (let [walk-nodes
        (fn walk-nodes [nodes]
          (into []
                (mapcat
                 (fn [node]
                   (let [disp (or (:disposition node) :included)]
                     (when-not (contains? non-included-dispositions disp)
                       (let [self (when (= :linter_rule (:kind node)) [node])
                             kids (when (vector? (:children node))
                                    (walk-nodes (:children node)))]
                         (concat self kids))))))
                nodes))]
    (cond
      (nil? input) []
      (and (map? input) (vector? (:nodes input))) (walk-nodes (:nodes input))
      (and (map? input) (vector? (:records input)))
      (into []
            (keep (fn [rec]
                    (when (and (:included? rec) (= :linter_rule (:kind rec)))
                      (:node rec))))
            (:records input))
      (sequential? input) (walk-nodes input)
      :else [])))

(defn- check-same-rule-conflicts
  [rules]
  (let [grouped (group-by :rule_id rules)
        errs (into []
                   (keep (fn [[rule-id entries]]
                           (let [shapes (distinct (map #(select-keys % [:tool :fragment]) entries))]
                             (when (> (count shapes) 1)
                               (result/error :linters/conflict
                                             (str "Conflicting fragments for rule_id " (pr-str rule-id))
                                             [:checks rule-id])))))
                   (sort-by key grouped))]
    (if (seq errs)
      (result/errors errs)
      (result/ok rules))))

(defn- canonical-wire-data
  [v]
  (cond
    (map? v)
    (into (sorted-map)
          (map (fn [[k val]] [(if (keyword? k) (name k) (str k))
                              (canonical-wire-data val)]))
          v)

    (set? v)
    (vec (sort-by pr-str (map canonical-wire-data v)))

    (sequential? v)
    (mapv canonical-wire-data v)

    (keyword? v)
    (name v)

    :else v))

(defn- node->norma-check
  [node]
  (let [tool-str (name (normalize-kw (:tool node)))
        kind-str (name (or (some-> (:check_kind node) normalize-kw) :linter_rule))
        det-str (name (or (some-> (:determinism node) normalize-kw) :deterministic))
        cost-str (name (or (some-> (:cost_class node) normalize-kw) :fast))
        scope-str (name (or (some-> (:scope node) normalize-kw) :file))
        sandbox-safe (if (contains? node :sandbox_safe)
                       (boolean (:sandbox_safe node))
                       true)
        base (sorted-map
              "rule_id" (:rule_id node)
              "tool" tool-str
              "modality" "deterministic"
              "kind" kind-str
              "determinism" det-str
              "sandbox_safe" sandbox-safe
              "cost_class" cost-str
              "scope" scope-str
              "fragment" (canonical-wire-data (or (:fragment node) {})))]
    (cond-> base
      (seq (:supports_scopes node))
      (assoc "supports_scopes" (mapv #(name (normalize-kw %)) (:supports_scopes node)))

      (seq (:canonical_tools node))
      (assoc "canonical_tools" (vec (:canonical_tools node)))

      (some? (:autofix node))
      (assoc "autofix" (name (normalize-kw (:autofix node))))

      (seq (:tags node))
      (assoc "tags" (vec (sort (:tags node))))

      (some? (:default_placement node))
      (assoc "default_placement" (canonical-wire-data (:default_placement node)))

      (some? (:description node))
      (assoc "description" (:description node))

      (some? (:provenance_ref node))
      (assoc "provenance_ref" (:provenance_ref node))

      (seq (:traces_to node))
      (assoc "traces_to" (vec (sort (:traces_to node)))))))

(def ^:private enforcement-bucket-order
  ["in_loop" "local_vcs" "nix_check" "forge_gate" "periodic"])

(def ^:private enforcement-bucket-set
  (set enforcement-bucket-order))

(def ^:private empty-target-buckets
  (into (sorted-map) (map (fn [b] [b []])) enforcement-bucket-order))

(defn- dedupe-linter-rules
  [rules]
  (->> rules
       (sort-by (juxt :rule_id #(name (normalize-kw (:tool %))) :id))
       (reduce (fn [{:keys [seen items]} node]
                 (if (contains? seen (:rule_id node))
                   {:seen seen :items items}
                   {:seen (conj seen (:rule_id node))
                    :items (conj items node)}))
               {:seen #{} :items []})
       :items))

(defn- collect-active-target-rule-ids
  [targets]
  (reduce-kv
   (fn [acc _target-id buckets]
     (if-not (map? buckets)
       acc
       (reduce-kv
        (fn [acc2 _bucket entries]
          (reduce (fn [acc3 entry]
                    (let [rid (get entry "rule_id")
                          mode (get entry "mode")]
                      (if (and (string? rid) (not= "off" mode))
                        (conj acc3 rid)
                        acc3)))
                  acc2
                  (or entries [])))
        acc
        buckets)))
   #{}
   (or targets {})))

(defn- normalize-target-buckets
  [targets]
  (into (sorted-map)
        (map (fn [[tid buckets]]
               [tid (merge empty-target-buckets (or buckets {}))]))
        (or targets {})))

(defn effective-enforcement-for-view-model
  "Merges active `:linter_rule` checks (equivalent to `check-fragments.yaml`)
  with an optional validated `norma` v`1.0` `effective-enforcement.yaml` map
  for `citena.api/view-model`.

  Preserves authoritative `--enforcement` `wiring_status`, `fail_policy`, and
  bucket classifications while enriching tool/stage/reverse-reference metadata
  from `check-fragments.yaml` and attaching deterministic `:advisory`
  (`wiring_status: \"unverified\"`) badges for declared rules not yet covered
  by `--enforcement`. Returns `nil` when neither active rules nor enforcement
  are present."
  ([rules-or-ir]
   (effective-enforcement-for-view-model rules-or-ir nil))
  ([rules-or-ir enforcement]
   (let [rules (if (map? rules-or-ir)
                 (extract-active-linter-rules rules-or-ir)
                 (vec (or rules-or-ir [])))
         checks (mapv node->norma-check (dedupe-linter-rules rules))
         base-enf (when (some? enforcement) (canonical-wire-data enforcement))]
     (cond
       (and (empty? checks) (nil? base-enf)) nil
       (empty? checks) base-enf
       :else
       (let [init-summary (into (sorted-map) (or (get base-enf "rule_summary") {}))
             init-targets (normalize-target-buckets (get base-enf "targets"))
             existing-placed (collect-active-target-rule-ids init-targets)
             {:keys [rule-summary targets]}
             (reduce
              (fn [{:keys [rule-summary targets]} check]
                (let [rid (get check "rule_id")
                      tool (get check "tool")
                      traces (get check "traces_to")
                      prov-ref (get check "provenance_ref")
                      dp (get check "default_placement")
                      dp-stages (get dp "stages")
                      dp-mode (get dp "mode")
                      existing (get rule-summary rid)]
                  (if (some? existing)
                    (let [enriched (cond-> existing
                                     (and (nil? (get existing "provenance_ref")) (some? prov-ref))
                                     (assoc "provenance_ref" prov-ref)

                                     (and (nil? (get existing "traces_to")) (seq traces))
                                     (assoc "traces_to" traces))
                          enforced-b (get enriched "enforced_buckets")
                          advisory-b (get enriched "advisory_buckets")
                          needs-tool-entry? (and (not (contains? existing-placed rid))
                                                 (or (seq enforced-b) (seq advisory-b)))
                          next-targets
                          (if needs-tool-entry?
                            (let [bucket (or (first enforced-b) (first advisory-b) "periodic")
                                  stage (or (first dp-stages) bucket)
                                  entry (sorted-map
                                         "rule_id" rid
                                         "stage" stage
                                         "tool" tool
                                         "mode" (if (seq enforced-b) "error" "advisory")
                                         "wiring_status" (get enriched "wiring_status")
                                         "fail_policy" (get enriched "fail_policy")
                                         "enforcement_strength" (get enriched "highest_strength")
                                         "capability_gaps" []
                                         "bypass_surfaces" [])]
                              (-> targets
                                  (update "check_fragments" #(or % empty-target-buckets))
                                  (update-in ["check_fragments" bucket] conj entry)))
                            targets)]
                      {:rule-summary (assoc rule-summary rid enriched)
                       :targets next-targets})
                    (let [off? (= "off" dp-mode)
                          summary-entry (cond-> (sorted-map
                                                 "highest_strength" "deterministic"
                                                 "enforced_buckets" []
                                                 "advisory_buckets" []
                                                 "wiring_status" "unverified"
                                                 "fail_policy" "fail_open"
                                                 "has_non_bypassable_anchor" false
                                                 "capability_gaps" []
                                                 "bypass_surfaces" [])
                                          (some? prov-ref) (assoc "provenance_ref" prov-ref)
                                          (seq traces) (assoc "traces_to" traces))
                          next-targets
                          (if off?
                            targets
                            (let [bucket (or (some enforcement-bucket-set dp-stages) "periodic")
                                  stage (or (first dp-stages) "check_fragments")
                                  entry (sorted-map
                                         "rule_id" rid
                                         "stage" stage
                                         "tool" tool
                                         "mode" (or dp-mode "advisory")
                                         "wiring_status" "unverified"
                                         "fail_policy" "fail_open"
                                         "enforcement_strength" "deterministic"
                                         "capability_gaps" []
                                         "bypass_surfaces" [])]
                              (-> targets
                                  (update "check_fragments" #(or % empty-target-buckets))
                                  (update-in ["check_fragments" bucket] conj entry))))]
                      {:rule-summary (assoc rule-summary rid summary-entry)
                       :targets next-targets}))))
              {:rule-summary init-summary
               :targets init-targets}
              checks)]
         (cond-> (sorted-map
                  "schema_version" "1.0"
                  "targets" targets
                  "rule_summary" rule-summary
                  "capability_gaps" (vec (or (get base-enf "capability_gaps") []))
                  "bypass_surfaces" (vec (or (get base-enf "bypass_surfaces") [])))
           (some? (get base-enf "provenance_ref"))
           (assoc "provenance_ref" (get base-enf "provenance_ref"))

           (some? (get base-enf "traces_to"))
           (assoc "traces_to" (get base-enf "traces_to"))))))))

(defn emit-check-fragments
  "Projects active `:linter_rule` nodes into canonical, skill-agnostic `norma`
  v`1.0` `check-fragments.yaml` (never emitting `skill_projection`), validated
  strictly against `:norma/CheckFragments`."
  ([rules]
   (emit-check-fragments rules {}))
  ([rules {:keys [skill-name provenance-ref traces-to]}]
   (result/let-ok [_ (check-same-rule-conflicts rules)
                   :let [deduped (dedupe-linter-rules rules)
                         checks (mapv node->norma-check deduped)
                         doc (cond-> (sorted-map
                                      "schema_version" "1.0"
                                      "checks" checks)
                               (and (string? skill-name) (not (string/blank? skill-name)))
                               (assoc "catalog_id" skill-name)

                               (and (string? provenance-ref) (not (string/blank? provenance-ref)))
                               (assoc "provenance_ref" provenance-ref)

                               (seq traces-to)
                               (assoc "traces_to" (vec (sort traces-to))))]
                   valid-doc (schema/validate-norma-check-fragments doc)]
     (yaml/emit-string valid-doc))))

(defn- prefix-output-dir
  [output-dir filename]
  (if (or (nil? output-dir) (string/blank? output-dir))
    filename
    (str (string/replace output-dir #"/+$" "") "/" filename)))

(defn emit-linter-files
  "Validates active `:linter_rule` nodes and emits `linters/check-fragments.yaml`
  when at least one active rule is present (returning an empty sorted map when
  no rules are active)."
  ([rules]
   (emit-linter-files rules {}))
  ([rules {:keys [output-dir check-fragments-filename] :as opts}]
   (let [out-dir (if (contains? opts :output-dir) output-dir (default-output-dir))
         cf-name (or check-fragments-filename (default-check-fragments-filename))]
     (result/let-ok [_ (validate-linter-rules rules opts)
                     _ (check-same-rule-conflicts rules)]
       (if (empty? rules)
         (result/ok (sorted-map))
         (result/map-ok
          (emit-check-fragments rules opts)
          (fn [yaml-str]
            (sorted-map (prefix-output-dir out-dir cf-name) yaml-str))))))))
