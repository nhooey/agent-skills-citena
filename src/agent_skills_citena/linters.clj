(ns agent-skills-citena.linters
  "Pure data-driven linter target registry, `:linter_rule` `citena.api`
  `:leaf-handlers` and `:projectors` adapters, multi-skill fragment composer,
  neutral `check-fragments.json` exporter, and allowlisted `hook_triggers`
  metadata emitter."
  (:require
   [agent-skills-citena.defaults :as defaults]
   [agent-skills-citena.linters.clippy :as clippy]
   [agent-skills-citena.linters.clj-kondo :as clj-kondo]
   [agent-skills-citena.linters.golangci-lint :as golangci-lint]
   [agent-skills-citena.linters.ruff :as ruff]
   [agent-skills-citena.linters.shellcheck :as shellcheck]
   [agent-skills-citena.linters.statix :as statix]
   [agent-skills-citena.profiles :as profiles]
   [agent-skills-citena.schema :as schema]
   [cheshire.core :as json]
   [citena.result :as result]
   [citena.schema :as citena-schema]
   [clojure.string :as string]))

(def builtin-targets
  "Closed Phase 1 data-driven map of `{target-keyword target-spec}`."
  {:ruff ruff/target-spec
   :shellcheck shellcheck/target-spec
   :clippy clippy/target-spec
   :clj-kondo clj-kondo/target-spec
   :statix statix/target-spec
   :golangci-lint golangci-lint/target-spec})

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
  (normalize-kw (or (:default_skill_projection (defaults/section :linter)) :omit)))

(defn default-output-dir
  "Returns the default linter fragment output directory from shipped defaults."
  []
  (or (:output_dir (defaults/section :linter)) "linters"))

(defn default-check-fragments-filename
  "Returns the default `check-fragments.json` filename from shipped defaults."
  []
  (or (:check_fragments_filename (defaults/section :linter)) "check-fragments.json"))

(defn resolve-targets
  "Returns the active `{target-keyword target-spec}` registry combining
  `builtin-targets` with any caller-registered `:extra-linter-targets` in
  `opts`."
  ([]
   builtin-targets)
  ([{:keys [extra-linter-targets]}]
   (if (empty? extra-linter-targets)
     builtin-targets
     (reduce-kv
      (fn [acc target-kw spec]
        (assoc acc
               target-kw
               (if (and (map? spec) (ifn? (:emit spec)))
                 (assoc spec :target target-kw)
                 {:target target-kw
                  :fragment-schema spec})))
      builtin-targets
      extra-linter-targets))))

(defn- extra-schema-map
  [extra-linter-targets]
  (when (seq extra-linter-targets)
    (reduce-kv
     (fn [acc target-kw spec]
       (assoc acc
              target-kw
              (if (and (map? spec) (contains? spec :fragment-schema))
                (:fragment-schema spec)
                spec)))
     {}
     extra-linter-targets)))

(defn- payload-schema-for-target
  [target-kw fragment-schema]
  [:map {:closed true}
   [:target [:= target-kw]]
   [:rule :citena/NonEmptyString]
   [:fragment fragment-schema]
   [:cost_class {:optional true} [:ref :skill/CostClass]]
   [:scope {:optional true} [:ref :skill/CheckScope]]
   [:autofixable {:optional true} :boolean]
   [:skill_projection {:optional true} [:ref :skill/SkillProjection]]])

(defn linter-rule-payload-schema
  "Builds a compiled self-contained Malli schema for `:linter_rule` payload
  fields (excluding common IR keys validated by `citena.ir`) suitable for
  `citena.api`'s `:leaf-handlers` `:schema`."
  ([]
   (linter-rule-payload-schema {}))
  ([{:keys [extra-linter-targets]}]
   (let [schema-extras (extra-schema-map extra-linter-targets)
         reg (schema/build-registry {:extra-linter-targets schema-extras})
         base-entries [[:ruff (payload-schema-for-target :ruff [:ref :skill/RuffFragment])]
                       [:shellcheck (payload-schema-for-target :shellcheck [:ref :skill/ShellcheckFragment])]
                       [:clippy (payload-schema-for-target :clippy [:ref :skill/ClippyFragment])]
                       [:clj-kondo (payload-schema-for-target :clj-kondo [:ref :skill/CljKondoFragment])]
                       [:statix (payload-schema-for-target :statix [:ref :skill/StatixFragment])]
                       [:golangci-lint (payload-schema-for-target :golangci-lint [:ref :skill/GolangciLintFragment])]]
         extra-entries (map (fn [target-kw]
                              [target-kw (payload-schema-for-target target-kw (get schema-extras target-kw))])
                            (sort-by name (keys schema-extras)))]
     (citena-schema/schema-for
      (into [:multi {:dispatch :target}] (concat base-entries extra-entries))
      reg))))

(defn- agent-reasons-for-node
  [node ctx]
  (let [from-ctx (:agent_reasons ctx)
        from-node (when (vector? (:reasons node))
                    (filterv #(= :agent (:audience %)) (:reasons node)))]
    (if (seq from-ctx) from-ctx (or from-node []))))

(defn- render-complete-linter-rule
  [node ctx]
  (let [target-name (name (or (:target node) :unknown))
        rule-id (:rule node)
        title (:title node)
        header (if (and (string? title) (not (string/blank? title)))
                 (str "- **" title "** (`" target-name "` / `" rule-id "`)")
                 (str "- **`" rule-id "`** (`" target-name "`)"))
        reasons (agent-reasons-for-node node ctx)
        reason-lines (map #(str "  - " (string/trim (:text %))) reasons)]
    (string/join "\n" (cons header reason-lines))))

(def ^:private projection-renderers
  {:omit (fn [_node _ctx] nil)
   :rule_name (fn [node _ctx]
                (str "- `" (:rule node) "`"))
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
          ;; When enforcement marks a rule off/periodic, retain conceptual prose
          ;; via `:agent` reasons if available instead of silently dropping it.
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
  [nodes targets path]
  (into []
        (mapcat
         (fn [[idx node]]
           (let [npath (conj path idx)
                 own-errs
                 (if (= :linter_rule (:kind node))
                   (let [target (normalize-kw (:target node))
                         proj (or (some-> (:skill_projection node) normalize-kw)
                                  (default-skill-projection))
                         agent-rs (filterv #(= :agent (:audience %)) (or (:reasons node) []))]
                     (cond-> []
                       (not (contains? targets target))
                       (conj (result/error :linters/unknown-target
                                           (str "Unknown linter target: " (pr-str (:target node)))
                                           (conj npath :target)))

                       (and (= :agent_reason proj) (empty? agent-rs))
                       (conj (result/error :linters/missing-agent-reason
                                           (str "Linter rule " (pr-str (:id node))
                                                " sets skill_projection :agent_reason but has no :agent reason")
                                           (conj npath :reasons)))))
                   [])
                 child-errs (if (vector? (:children node))
                              (walk-validate-rules (:children node) targets (conj npath :children))
                              [])]
             (concat own-errs child-errs))))
        (map-indexed vector nodes)))

(defn validate-linter-rules
  "Validates all `:linter_rule` nodes in `ir-doc-or-nodes` for known targets
  and `:agent_reason` reason presence, returning a `citena.result` envelope."
  ([ir-doc-or-nodes]
   (validate-linter-rules ir-doc-or-nodes {}))
  ([ir-doc-or-nodes opts]
   (let [targets (resolve-targets opts)
         nodes (if (map? ir-doc-or-nodes)
                 (or (:nodes ir-doc-or-nodes) [])
                 (vec ir-doc-or-nodes))
         base-path (if (map? ir-doc-or-nodes) [:nodes] [])
         errs (walk-validate-rules nodes targets base-path)]
     (if (seq errs)
       (result/errors errs)
       (result/ok ir-doc-or-nodes)))))

(defn validate-hook-triggers
  "Validates `hook_triggers` against the closed allowlist of registered linter
  target keywords (Phase 1 targets plus any `:extra-linter-targets`), rejecting
  unknown targets or arbitrary command strings."
  ([hook-triggers]
   (validate-hook-triggers hook-triggers {}))
  ([hook-triggers opts]
   (if (nil? hook-triggers)
     (result/ok [])
     (let [allowed (set (keys (resolve-targets opts)))
           errs (into []
                      (keep-indexed
                       (fn [idx trig]
                         (let [kw (normalize-kw trig)]
                           (when-not (and (keyword? kw) (contains? allowed kw))
                             (result/error :linters/invalid-hook-trigger
                                           (str "Hook trigger " (pr-str trig)
                                                " is not in the allowlisted linter targets: "
                                                (string/join ", " (sort (map name allowed))))
                                           [:hook_triggers idx])))))
                      hook-triggers)]
       (if (seq errs)
         (result/errors errs)
         (result/ok (vec (distinct (sort-by name (map normalize-kw hook-triggers))))))))))

(defn- canonical-json-data
  [v]
  (cond
    (map? v)
    (into (sorted-map)
          (map (fn [[k val]] [(if (keyword? k) (name k) (str k))
                              (canonical-json-data val)]))
          v)

    (set? v)
    (vec (sort-by pr-str (map canonical-json-data v)))

    (sequential? v)
    (mapv canonical-json-data v)

    (keyword? v)
    (name v)

    :else v))

(defn- emit-pretty-json
  [data]
  (str (json/generate-string (canonical-json-data data) {:pretty true}) "\n"))

(defn emit-hook-triggers
  "Validates and emits pure target-keyword metadata JSON for `hook_triggers`
  (never embedding shell commands or executable code)."
  ([hook-triggers]
   (emit-hook-triggers hook-triggers {}))
  ([hook-triggers opts]
   (result/map-ok
    (validate-hook-triggers hook-triggers opts)
    (fn [validated]
      (emit-pretty-json {:schema_version 1
                         :targets (mapv name validated)})))))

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
  (let [grouped (group-by (juxt #(normalize-kw (:target %)) :rule) rules)
        errs (into []
                   (keep (fn [[[target rule-id] entries]]
                           (let [frags (distinct (map :fragment entries))]
                             (when (> (count frags) 1)
                               (result/error :linters/conflict
                                             (str "Conflicting fragments for "
                                                  (name target) " rule " (pr-str rule-id))
                                             [target rule-id])))))
                   (sort-by (fn [[[t r] _]] [(name t) (str r)]) grouped))]
    (if (seq errs)
      (result/errors errs)
      (result/ok rules))))

(defn emit-check-fragments
  "Projects active `:linter_rule` nodes into canonical, tool-agnostic
  `check-fragments.json` conforming to `:skill/CheckFragments`."
  ([rules]
   (emit-check-fragments rules {}))
  ([rules {:keys [skill-name extra-linter-targets]}]
   (let [sorted-rules (sort-by (juxt #(name (normalize-kw (:target %))) :rule :id) rules)
         entries (mapv (fn [node]
                         (cond-> {:id (:id node)
                                  :target (normalize-kw (:target node))
                                  :rule (:rule node)
                                  :cost_class (or (some-> (:cost_class node) normalize-kw) :fast)
                                  :scope (or (some-> (:scope node) normalize-kw) :file)
                                  :autofixable (boolean (:autofixable node))
                                  :skill_projection (or (some-> (:skill_projection node) normalize-kw)
                                                        (default-skill-projection))
                                  :fragment (or (:fragment node) {})}
                           (seq (:tags node))
                           (assoc :tags (vec (sort (:tags node))))

                           (seq (:traces_to node))
                           (assoc :traces_to (vec (sort (:traces_to node))))))
                       sorted-rules)
         doc {:schema_version 1
              :skill_name (or skill-name "composed-linters")
              :fragments entries}
         schema-opts (when (seq extra-linter-targets)
                       {:extra-linter-targets (extra-schema-map extra-linter-targets)})]
     (result/map-ok
      (schema/validate :skill/CheckFragments doc (or schema-opts {}))
      (fn [valid-doc]
        (emit-pretty-json valid-doc))))))

(defn- prefix-output-dir
  [output-dir filename]
  (if (or (nil? output-dir) (string/blank? output-dir))
    filename
    (str (string/replace output-dir #"/+$" "") "/" filename)))

(defn emit-target-files
  "Merges active `:linter_rule` nodes across all registered targets via pure
  map dispatch, failing fast on conflicts, and returns a `citena.result`
  holding a sorted map `{relative-path -> utf8-content}` including
  `check-fragments.json`."
  ([rules]
   (emit-target-files rules {}))
  ([rules {:keys [output-dir check-fragments-filename emit-check-fragments?
                  hook-triggers]
           :or {emit-check-fragments? true}
           :as opts}]
   (let [targets (resolve-targets opts)
         out-dir (if (contains? opts :output-dir) output-dir (default-output-dir))
         cf-name (or check-fragments-filename (default-check-fragments-filename))]
     (result/let-ok [_ (validate-linter-rules rules opts)
                     _ (check-same-rule-conflicts rules)
                     :let [by-target (group-by #(normalize-kw (:target %)) rules)
                           target-keys (sort-by name (keys by-target))]
                     emitted-list
                     (result/collect
                      (map (fn [target-kw]
                             (let [spec (get targets target-kw)
                                   emit-fn (:emit spec)
                                   target-rules (sort-by (juxt :rule :id) (get by-target target-kw))]
                               (cond
                                 (nil? spec)
                                 (result/err :linters/unknown-target
                                             (str "Unknown linter target: " (name target-kw))
                                             [target-kw])

                                 (nil? emit-fn)
                                 (result/err :linters/missing-emitter
                                             (str "Linter target " (name target-kw) " has no :emit function")
                                             [target-kw])

                                 :else
                                 (emit-fn target-rules opts))))
                           target-keys))
                     cf-json (if (and emit-check-fragments? (seq rules))
                               (emit-check-fragments rules opts)
                               (result/ok nil))
                     triggers-json (if (seq hook-triggers)
                                     (emit-hook-triggers hook-triggers opts)
                                     (result/ok nil))]
       (let [target-files (reduce (fn [acc file-map]
                                    (reduce-kv (fn [m fname content]
                                                 (assoc m (prefix-output-dir out-dir fname) content))
                                               acc
                                               file-map))
                                  (sorted-map)
                                  emitted-list)
             with-cf (if (some? cf-json)
                       (assoc target-files (prefix-output-dir out-dir cf-name) cf-json)
                       target-files)
             with-triggers (if (some? triggers-json)
                             (assoc with-cf (prefix-output-dir out-dir "hook-triggers.json") triggers-json)
                             with-cf)]
         (result/ok with-triggers))))))

(defn compose-linter-fragments
  "Pure multi-skill linter fragment merger backing `agent-skills-citena
  compose-linters`. Accepts a collection of skill manifests, IR documents, or
  `:linter_rule` vectors, merges them deterministically across input orderings,
  detects cross-skill conflicts, and emits target config files plus
  `check-fragments.json`."
  ([inputs]
   (compose-linter-fragments inputs {}))
  ([inputs opts]
   (let [all-rules (into [] (mapcat extract-active-linter-rules) inputs)
         all-triggers (into [] (mapcat #(or (:hook_triggers %) [])) inputs)
         eff-opts (cond-> opts
                    (and (seq all-triggers) (not (contains? opts :hook-triggers)))
                    (assoc :hook-triggers all-triggers))]
     (emit-target-files all-rules eff-opts))))

(defn make-projector
  "Returns a `citena.api` `:projectors` function `(fn [resolved-ctx] ...)`
  that emits `linter-files` (when pre-computed) or extracts active
  `:linter_rule` nodes from `resolved-ctx`."
  ([opts]
   (if (contains? opts :precomputed-files)
     (let [files (:precomputed-files opts)]
       (fn [_resolved-ctx] files))
     (fn [resolved-ctx]
       (let [rules (extract-active-linter-rules resolved-ctx)
             res (emit-target-files rules opts)]
         (if (result/ok? res)
           (:value res)
           (throw (ex-info "Linter fragment projection failed"
                           {:errors (:errors res)}))))))))
