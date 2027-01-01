(ns agent-skills-citena.verify
  "Pure skill verification coordinator composing `citena.api/verify`,
  `citena.api/drift`, `citena.api/pairs`, `agent-skills-citena.profiles`, and
  `agent-skills-citena.ablation`.

  Strips the `skill.yaml` outer envelope, plugs skill extension keys and
  `linter_rule` leaf validation into `citena.api`, merges `ablation` and
  optional `:linter-check-fn` diagnostics into one structured `citena.result`
  report, enriches reviewer `pairs` with skill fidelity and dual-audience
  reasons, and adapts offline `--source TREE` overrides into `citena.api`'s
  `:source-store` seam via `citena.shell.sources`."
  (:require
   [agent-skills-citena.ablation :as ablation]
   [agent-skills-citena.defaults :as defaults]
   [agent-skills-citena.emit :as emit]
   [agent-skills-citena.linters :as linters]
   [agent-skills-citena.profiles :as profiles]
   [agent-skills-citena.schema :as schema]
   [cheshire.core :as json]
   [citena.api :as citena-api]
   [citena.emit.markdown :as emit-md]
   [citena.frontends.manifests :as manifests]
   [citena.ir :as ir]
   [citena.privacy :as privacy]
   [citena.result :as result]
   [citena.shell.sources :as shell-sources]
   [citena.yaml :as yaml]
   [clojure.string :as string]
   [medley.core :as medley])
  (:import
   (java.io File)
   (java.nio.file Path)))

(def ^:private linter-rule-citena-leaf-schema
  "Self-contained Malli schema for `:linter_rule` leaves registered with
  `citena.ir` (full tool-specific closed validation runs via
  `agent-skills-citena.schema/validate`)."
  [:map {:closed false}
   [:tool :keyword]
   [:rule_id :citena/NonEmptyString]
   [:fragment [:map]]])

(def skill-leaf-handlers
  "Default `:leaf-handlers` map registering `:linter_rule` with `citena.api`."
  {:linter_rule {:schema linter-rule-citena-leaf-schema}})

(defn- normalize-rel-path
  [rel-path]
  (when (string? rel-path)
    (-> rel-path
        (string/replace #"^(\./)+" "")
        (string/replace #"^/+" ""))))

(defn- lookup-in-memory-tree
  [tree rel-path]
  (cond
    (nil? rel-path) nil
    (contains? tree rel-path) (get tree rel-path)
    :else
    (let [norm (normalize-rel-path rel-path)]
      (or (get tree norm)
          (get tree (str "./" norm))
          (get tree (str "/" norm))))))

(defn- read-root-via-shell-sources
  [root-path source-id rel-path]
  (let [opened (shell-sources/open-source-store {source-id (str root-path)})]
    (when (result/ok? opened)
      ((:source-store (:value opened))
       {:source-id source-id :path rel-path :overlay nil}))))

(defn- resolve-source-entry
  [spec source-id rel-path overlay]
  (cond
    (nil? spec) nil
    (string? spec) spec
    (bytes? spec) spec
    (map? spec) (lookup-in-memory-tree spec rel-path)
    (instance? File spec) (read-root-via-shell-sources (.toPath ^File spec) source-id rel-path)
    (instance? Path spec) (read-root-via-shell-sources ^Path spec source-id rel-path)

    (ifn? spec)
    (spec {:source-id source-id
           :path rel-path
           :overlay overlay})

    :else nil))

(defn make-source-store
  "Adapts an offline `--source TREE` override specification into the canonical
  1-arg `(fn [{:keys [source-id path overlay]}] bytes-or-str-or-nil)`
  `:source-store` seam expected by `citena.api`, delegating filesystem reads
  to `citena.shell.sources/open-source-store` for strict `real-path` symlink
  containment and `max_file_bytes` enforcement."
  [source-spec]
  (cond
    (nil? source-spec) nil

    (map? source-spec)
    (fn [{:keys [source-id path overlay]}]
      (if (contains? source-spec source-id)
        (resolve-source-entry (get source-spec source-id) source-id path overlay)
        (when (contains? source-spec [source-id path])
          (get source-spec [source-id path]))))

    :else source-spec))

(defn source-inventory
  "Extracts an in-memory `{source-id {rel-path content}}` inventory map from a
  `source-spec` map for `:watch` gap detection in `citena.api`."
  [source-spec]
  (if (map? source-spec)
    (reduce-kv (fn [acc k v]
                 (if (and (string? k) (map? v))
                   (assoc acc k v)
                   acc))
               {}
               source-spec)
    {}))

(defn- parse-skill-manifest
  [project opts]
  (cond
    (some? (:skill-yaml project))
    (result/let-ok [parsed (result/map-error-path
                            (yaml/parse-string (:skill-yaml project))
                            [:skill])]
      (let [decoded (schema/decode :skill/SkillManifest parsed opts)]
        (result/map-error-path
         (schema/validate :skill/SkillManifest decoded opts)
         [:skill])))

    (some? (:skill project))
    (let [decoded (schema/decode :skill/SkillManifest (:skill project) opts)]
      (result/map-error-path
       (schema/validate :skill/SkillManifest decoded opts)
       [:skill]))

    :else
    (result/ok nil)))

(def ^:private canonical-citena-project-keys
  [:defaults :sources :citations :watch])

(defn- collect-raw-ledger-entries
  [raw-files]
  (let [top (when (contains? raw-files "ledger.yaml")
              [["ledger.yaml" (get raw-files "ledger.yaml")]])
        nested (->> raw-files
                    (filter (fn [[k _]]
                              (and (string? k)
                                   (string/starts-with? k "ledgers/")
                                   (string/ends-with? k ".yaml"))))
                    (sort-by key))]
    (vec (concat top nested))))

(defn normalize-raw-files
  "Lowers an optional `:raw-files` `{relative-path utf8-string-or-bytes}` map
  into canonical parsed project keys (`:skill`, `:sources`, `:citations`,
  `:watch`, `:ledgers`) using strict `.yaml` manifest filenames (`skill.yaml`,
  `sources.yaml`, `citations.yaml`, `watch.yaml`, `ledger.yaml`,
  `ledgers/*.yaml`)."
  [project]
  (if-not (and (map? project) (some? (:raw-files project)))
    (result/ok project)
    (let [raw-files (:raw-files project)]
      (if-not (map? raw-files)
        (result/err :frontend/invalid-raw-files
                    "raw-files must be a map of {relative-path content}"
                    [:raw-files])
        (let [skill-raw (when (and (nil? (:skill project)) (nil? (:skill-yaml project)))
                          (get raw-files "skill.yaml"))
              src-raw (when (nil? (:sources project))
                        (get raw-files "sources.yaml"))
              cit-raw (when (nil? (:citations project))
                        (get raw-files "citations.yaml"))
              watch-raw (when (nil? (:watch project))
                          (get raw-files "watch.yaml"))
              ledger-entries (collect-raw-ledger-entries raw-files)]
          (result/let-ok [[parsed-skill parsed-src parsed-cit parsed-watch parsed-ledgers]
                          (result/collect
                           [(if (some? skill-raw)
                              (manifests/parse-yaml-file "skill.yaml" skill-raw)
                              (result/ok nil))
                            (if (some? src-raw)
                              (manifests/parse-yaml-file "sources.yaml" src-raw)
                              (result/ok nil))
                            (if (some? cit-raw)
                              (manifests/parse-yaml-file "citations.yaml" cit-raw)
                              (result/ok nil))
                            (if (some? watch-raw)
                              (result/bind
                               (manifests/parse-yaml-file "watch.yaml" watch-raw)
                               (fn [v]
                                 (if (nil? v)
                                   (result/err :schema/invalid
                                               "watch.yaml must contain a mapping with schema_version and watch"
                                               [:watch])
                                   (result/ok v))))
                              (result/ok nil))
                            (result/collect
                             (map (fn [[lp lraw]]
                                    (manifests/parse-yaml-file lp lraw))
                                  ledger-entries))])]
            (let [existing-ledgers (if (vector? (:ledgers project)) (:ledgers project) [])
                  merged-ledgers (vec (concat existing-ledgers parsed-ledgers))]
              (result/ok
               (-> (dissoc project :raw-files)
                   (medley/assoc-some :skill parsed-skill
                                      :sources parsed-src
                                      :citations parsed-cit
                                      :watch parsed-watch)
                   (cond-> (seq merged-ledgers) (assoc :ledgers merged-ledgers)))))))))))

(defn- split-ledgers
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

(defn- prepare-citena-project-and-opts
  [project manifest other-ledgers opts]
  (let [{:keys [envelope ir]} (when manifest (schema/strip-envelope manifest))
        base-project (-> (select-keys project canonical-citena-project-keys)
                         (cond->
                          (some? ir) (assoc :ir ir)
                          (and (nil? ir) (some? (:ir project))) (assoc :ir (:ir project))
                          (seq other-ledgers) (assoc :ledgers other-ledgers)))
        raw-store (:source-store opts)
        adapted-store (make-source-store raw-store)
        inferred-inventory (when (and (nil? (:source-inventory opts))
                                      (map? raw-store))
                             (source-inventory raw-store))
        ext-keys (into schema/skill-extension-keys (:extension-keys opts))
        leaf-handlers (merge skill-leaf-handlers (:leaf-handlers opts))
        detail-schemas (ablation/ablation-detail-schemas
                        {:include-default? false
                         :extra-schemas (:ledger-detail-schemas opts)})
        registry (or (:registry opts) (schema/build-registry opts))
        citena-opts (-> opts
                        (dissoc :skill-filename :compiled-skill :ablation-policy
                                :strict-ablation? :min-trials-k :min-pass-pow-k-lift
                                :max-token-delta :max-age-days :profile :expected-profile
                                :linter-check-fn :ablation-ledger :ablation-ledgers
                                :extra-linter-targets :config :enforcement :skill-transform)
                        (assoc :extension-keys ext-keys
                               :leaf-handlers leaf-handlers
                               :ledger-detail-schemas detail-schemas
                               :registry registry)
                        (medley/assoc-some :source-store adapted-store
                                           :source-inventory (or (:source-inventory opts)
                                                                 inferred-inventory)))]
    {:envelope envelope
     :ir (or ir (:ir project))
     :citena-project base-project
     :citena-opts citena-opts}))

(defn- collect-linter-rule-nodes
  [ir-doc]
  (if (and (map? ir-doc) (vector? (:nodes ir-doc)))
    (into []
          (keep (fn [{:keys [node path]}]
                  (when (= :linter_rule (:kind node))
                    {:node node :path path})))
          (ir/flatten-nodes ir-doc))
    []))

(defn- check-linter-rules
  [manifest ir-doc opts]
  (let [linter-entries (collect-linter-rule-nodes ir-doc)
        declared-profiles (when-let [pdefs (:profile_defs manifest)]
                            (set (keys pdefs)))
        validate-opts (medley/assoc-some opts :declared-profiles declared-profiles)
        schema-errs (into []
                          (mapcat (fn [{:keys [node path]}]
                                    (result/errors-at
                                     (schema/validate :skill/LinterRuleNode node validate-opts)
                                     path)))
                          linter-entries)]
    (if (seq schema-errs)
      (result/errors schema-errs)
      (let [by-rule-id (group-by (comp :rule_id :node) linter-entries)
            builtin-conflicts
            (into []
                  (keep (fn [[rule-id entries]]
                          (when (> (count entries) 1)
                            (let [shapes (distinct (map #(select-keys (:node %) [:tool :fragment]) entries))
                                  conflict? (> (count shapes) 1)]
                              {:code (if conflict?
                                       :linter/conflicting-rule
                                       :linter/duplicate-rule)
                               :severity (if conflict? :error :warning)
                               :tool (:tool (:node (first entries)))
                               :rule_id rule-id
                               :node_ids (mapv (comp :id :node) entries)
                               :message (if conflict?
                                          (str "Conflicting linter_rule fragments for " rule-id)
                                          (str "Duplicate linter_rule declarations for " rule-id))
                               :path (:path (first entries))}))))
                  (sort-by key by-rule-id))
            check-fn (:linter-check-fn opts)
            custom-res (if (ifn? check-fn)
                         (let [res (check-fn manifest (mapv :node linter-entries) opts)]
                           (if (and (map? res) (contains? res :ok))
                             res
                             (result/ok res)))
                         (result/ok nil))]
        (result/map-ok
         custom-res
         (fn [custom]
           (let [custom-findings (vec (or (:findings custom) []))
                 all-findings (into builtin-conflicts custom-findings)
                 strict? (true? (:strict? opts))
                 failures (filterv (fn [f]
                                     (or (= :error (:severity f))
                                         (and strict? (= :warning (:severity f)))))
                                   all-findings)
                 warnings (filterv (fn [f]
                                     (and (= :warning (:severity f))
                                          (not strict?)))
                                   all-findings)
                 passed? (and (empty? failures)
                              (not (false? (:passed? custom))))]
             {:passed? passed?
              :rules_checked (count linter-entries)
              :findings all-findings
              :warnings warnings
              :failures failures})))))))

(defn drift
  "Evaluates 4-state citation drift and `:watch` gaps offline for a skill
  project, stripping any `skill.yaml` outer envelope and adapting `:source-store`
  via `make-source-store`.

  Returns a `citena.result` envelope."
  ([project]
   (drift project {}))
  ([project opts]
   (result/let-ok [normalized (normalize-raw-files project)
                   manifest (parse-skill-manifest normalized opts)]
     (let [{:keys [other-ledgers]} (split-ledgers normalized opts)
           {:keys [citena-project citena-opts]}
           (prepare-citena-project-and-opts normalized manifest other-ledgers opts)]
       (citena-api/drift citena-project citena-opts)))))

(defn- fallback-excerpts-from-ir
  [ir-doc]
  (if-not (and (map? ir-doc) (vector? (:nodes ir-doc)))
    {}
    (reduce (fn [acc {:keys [node]}]
              (reduce (fn [m cit]
                        (let [txt (or (:pinned_text cit) (:quote cit) "")]
                          (cond-> m
                            (some? (:id cit)) (assoc (:id cit) txt)
                            (and (some? (:source_id cit))
                                 (not (contains? m (:source_id cit))))
                            (assoc (:source_id cit) txt))))
                      acc
                      (or (:citations node) [])))
            {}
            (ir/flatten-nodes ir-doc))))

(defn- safe-linter-leaf-handlers
  [opts]
  (let [base (linters/leaf-handlers opts)
        orig-render (get-in base [:linter_rule :render-markdown])]
    (assoc-in base [:linter_rule :render-markdown]
              (fn [node ctx]
                (let [out (orig-render node ctx)]
                  (when (string? out) out))))))

(defn- target-ai-profiles
  [manifest opts]
  (let [profile-defs (profiles/normalize-profile-defs (:profile_defs manifest))
        requested (:profile opts)]
    (if (and (some? requested)
             (not (profiles/complete-profile? requested))
             (contains? profile-defs requested))
      [requested]
      (profiles/ordered-profile-names profile-defs))))

(defn- check-skill-citation-leakage
  [manifest ir citena-project citena-opts opts]
  (let [compiled (:compiled-skill opts)
        compiled-findings
        (if (string? compiled)
          (mapv (fn [{:keys [rule match description]}]
                  {:code :emit/citation-leakage-in-skill
                   :severity :error
                   :profile (or (:profile opts) "compiled")
                   :rule rule
                   :match match
                   :message (str "Forbidden provenance/citation token leaked into SKILL.md ("
                                 description ": " (pr-str match) ")")
                   :path [:skill "SKILL.md" rule]})
                (emit/find-skill-citation-leakage compiled))
          [])
        ir-findings
        (if (and (some? manifest) (some? ir))
          (mapv (fn [{:keys [profile node-id rule match description]}]
                  {:code :emit/citation-leakage-in-skill
                   :severity :error
                   :profile profile
                   :rule rule
                   :match match
                   :message (str "Forbidden provenance/citation token leaked into skill node "
                                 (pr-str node-id)
                                 " for profile " (pr-str profile)
                                 " (" description ": " (pr-str match) ")")
                   :path [:skill profile node-id rule]})
                (emit/find-active-ir-skill-leakage ir
                                                   (:profile_defs manifest)
                                                   (target-ai-profiles manifest opts)
                                                   (:enforcement opts)))
          [])
        profile-findings
        (if (and (some? manifest) (some? ir) (empty? ir-findings))
          (let [profile-defs (profiles/normalize-profile-defs (:profile_defs manifest))
                target-profiles (target-ai-profiles manifest opts)
                fallback-excerpts (merge (fallback-excerpts-from-ir ir) (:excerpts opts))
                compose-opts (-> citena-opts
                                 (assoc :leaf-handlers (safe-linter-leaf-handlers opts)
                                        :excerpts fallback-excerpts))
                transform-fn (:skill-transform opts)]
            (into []
                  (mapcat
                   (fn [pname]
                     (let [pre-res (profiles/apply-cue-prepass
                                    ir pname
                                    {:profile-defs profile-defs
                                     :enforcement (:enforcement opts)})]
                       (when (result/ok? pre-res)
                         (let [comp-res (citena-api/compose
                                         (assoc citena-project :ir (:value pre-res))
                                         (assoc compose-opts
                                                :node-classifier
                                                (profiles/make-node-classifier
                                                 pname
                                                 {:profile-defs profile-defs
                                                  :enforcement (:enforcement opts)})
                                                :ctx {:profile pname
                                                      :enforcement (:enforcement opts)}))]
                           (when (result/ok? comp-res)
                             (let [raw-md (emit-md/render (:value comp-res)
                                                          (select-keys compose-opts [:parsers]))
                                   final-md (if (ifn? transform-fn)
                                              (transform-fn raw-md (:value comp-res))
                                              raw-md)]
                               (mapv (fn [{:keys [rule match description]}]
                                       {:code :emit/citation-leakage-in-skill
                                        :severity :error
                                        :profile pname
                                        :rule rule
                                        :match match
                                        :message (str "Forbidden provenance/citation token leaked into SKILL.md for profile "
                                                      (pr-str pname)
                                                      " (" description ": " (pr-str match) ")")
                                        :path [:skill pname rule]})
                                     (emit/find-skill-citation-leakage final-md)))))))))
                  target-profiles))
          [])
        all-findings (vec (concat compiled-findings ir-findings profile-findings))]
    {:passed? (empty? all-findings)
     :findings all-findings
     :failures all-findings}))

(defn- inline-hash-leakage-only?
  [res]
  (and (result/err? res)
       (seq (:errors res))
       (every? #(= :ir/inline-hash-leakage (:code %)) (:errors res))))

(defn verify
  "Runs unified offline skill verification composing:
  - `agent-skills-citena.schema` manifest, fidelity-ladder, and `linter_rule` validation
  - `citena.api/verify` (4-state + `:unanchored` drift, `:watch` gaps,
    observation ledgers, unused witnesses, policy checks)
  - `agent-skills-citena.ablation/verify-ablation` (honoring `ablation_policy`:
    `:warn` | `:strict` | `:off` and deterministic `:as-of`)
  - Optional `:linter-check-fn` hook for linter conflict checks
  - Fail-closed `:emit/citation-leakage-in-skill` check over rendered AI-profile
    `SKILL.md` outputs (and optional `:compiled-skill` / `:skill-transform`)
  - Executable observation parity summary (`observation` leaves, 4-state
    `verification_status`, and unified `release_range`)

  Returns a `citena.result` envelope."
  ([project]
   (verify project {}))
  ([project opts]
   (result/let-ok [normalized (normalize-raw-files project)
                   manifest (parse-skill-manifest normalized opts)]
     (let [{:keys [ablation-ledgers other-ledgers]} (split-ledgers normalized opts)
           {:keys [envelope ir citena-project citena-opts]}
           (prepare-citena-project-and-opts normalized manifest other-ledgers opts)
           leakage-report (check-skill-citation-leakage manifest ir citena-project citena-opts opts)
           raw-citena-res (citena-api/verify citena-project citena-opts)
           citena-res (if (and (not (:passed? leakage-report))
                               (inline-hash-leakage-only? raw-citena-res))
                        (result/ok {:passed false
                                    :strict (boolean (:strict? opts))
                                    :exit_code 1
                                    :failures []
                                    :policy_findings []
                                    :unused_witnesses []
                                    :drift {:summary {:total 0 :fresh 0 :ambient_update 0
                                                      :context_drift 0 :quote_drift 0
                                                      :unanchored 0 :watch_gaps 0 :failed 0}
                                            :results []}
                                    :ledgers []})
                        raw-citena-res)]
       (result/let-ok [linter-report (check-linter-rules manifest ir opts)
                       citena-report citena-res
                       ablation-report (ablation/verify-ablation ablation-ledgers opts)]
         (let [all-evaluated-ledgers (into (vec (:ledgers citena-report))
                                           (:ledgers ablation-report))
               observations (ablation/summarize-observations (or manifest ir)
                                                             all-evaluated-ledgers)
               ablation-failure-codes (mapv :code (:failures ablation-report))
               linter-failure-codes (mapv :code (:failures linter-report))
               leakage-failure-codes (mapv :code (:failures leakage-report))
               failures (vec (concat (:failures citena-report)
                                     ablation-failure-codes
                                     linter-failure-codes
                                     leakage-failure-codes))
               warnings (vec (concat (:warnings ablation-report)
                                     (:warnings linter-report)))
               passed? (and (true? (:passed citena-report))
                            (true? (:passed? ablation-report))
                            (true? (:passed? linter-report))
                            (true? (:passed? leakage-report)))]
           (result/ok
            (medley/assoc-some
             {:passed? passed?
              :strict? (:strict citena-report)
              :exit_code (if passed? 0 1)
              :failures failures
              :warnings warnings
              :citena citena-report
              :drift (:drift citena-report)
              :ledgers all-evaluated-ledgers
              :ablation ablation-report
              :linter linter-report
              :leakage leakage-report
              :observations observations}
             :envelope envelope))))))))

(defn- effective-profile-fidelity
  [node profile-defs enforcement]
  (when (seq profile-defs)
    (let [resolve-opts {:profile-defs profile-defs
                        :enforcement enforcement}]
      (into (sorted-map)
            (map (fn [pname]
                   [pname (profiles/resolve-node-mode node pname resolve-opts)]))
            (sort (keys profile-defs))))))

(defn- index-nodes-by-id
  [ir-doc]
  (if (and (map? ir-doc) (vector? (:nodes ir-doc)))
    (into {}
          (map (fn [{:keys [node]}]
                 [(:id node) node]))
          (ir/flatten-nodes ir-doc))
    {}))

(defn- enrich-pair
  [pair node profile-defs enforcement default-skill-projection]
  (let [citation (nth (:citations node) (:citation_index pair) nil)
        source-excerpt (or (:pinned_text citation)
                           (get-in pair [:span :exact]))
        linter-info (when (= :linter_rule (:kind node))
                      (medley/assoc-some
                       {:tool (:tool node)
                        :rule_id (:rule_id node)
                        :skill_projection (or (:skill_projection node)
                                              default-skill-projection)}
                       :cost_class (:cost_class node)
                       :scope (:scope node)
                       :autofix (:autofix node)))
        eff-fidelity (when node
                       (effective-profile-fidelity node profile-defs enforcement))
        claim (or (:claim pair) (:body node) (:cue node) (:title node))]
    (medley/assoc-some
     pair
     :claim claim
     :source_excerpt source-excerpt
     :node_kind (:kind node)
     :profile_modes (:profile_modes node)
     :effective_fidelity eff-fidelity
     :cue (:cue node)
     :model_absorbed (:model_absorbed node)
     :skill_projection (when (= :linter_rule (:kind node))
                         (or (:skill_projection node)
                             default-skill-projection))
     :linter_rule linter-info
     :reasons (when (seq (:reasons node))
                (:reasons node)))))

(defn pairs
  "Returns deterministic reviewer claim-versus-source pairs enriched with skill
  profile fidelity (`profile_modes`, `effective_fidelity`, `cue`,
  `model_absorbed`), `linter_rule` `skill_projection`, and dual-audience
  `reasons` (`{:audience :maintainer|:agent :text ...}`), redacted via
  `citena.privacy` unless `:show-private true`.

  Returns a `citena.result` envelope."
  ([project]
   (pairs project {}))
  ([project opts]
   (result/let-ok [normalized (normalize-raw-files project)
                   manifest (parse-skill-manifest normalized opts)
                   cfg (if-let [c (:config opts)]
                         (result/ok c)
                         (defaults/resolve-config (:defaults opts)))]
     (let [{:keys [other-ledgers]} (split-ledgers normalized opts)
           {:keys [envelope ir citena-project citena-opts]}
           (prepare-citena-project-and-opts normalized manifest other-ledgers opts)
           show-private (true? (:show-private opts))
           node-idx (index-nodes-by-id (or manifest ir))
           profile-defs (:profile_defs envelope)
           default-proj (keyword (get-in cfg [:linter :default_skill_projection] :agent_reason))]
       (result/map-ok
        (citena-api/pairs citena-project citena-opts)
        (fn [raw-pairs-map]
          (let [enriched (mapv (fn [p]
                                 (enrich-pair p
                                              (get node-idx (:node_id p))
                                              profile-defs
                                              (:enforcement opts)
                                              default-proj))
                               (:pairs raw-pairs-map))
                redacted (privacy/redact-provenance {:pairs enriched}
                                                    {:show-private show-private})
                final-pairs (:pairs redacted)]
            {:pairs final-pairs
             :summary {:total (count final-pairs)
                       :by_mode (frequencies (map :mode final-pairs))
                       :by_node_kind (frequencies (keep :node_kind final-pairs))}})))))))

(defn- format-pair-block
  [idx pair]
  (let [header (str (inc idx) ". " (:node_id pair)
                    " [" (name (:mode pair)) " -> " (:source_id pair)
                    (when-let [p (:path pair)] (str ":" p))
                    "]")
        lines (cond-> [header]
                (:node_kind pair)
                (conj (str "   kind: " (name (:node_kind pair))))

                (:claim pair)
                (conj (str "   claim: " (:claim pair)))

                (:source_excerpt pair)
                (conj (str "   source: " (:source_excerpt pair)))

                (:verification_status pair)
                (conj (str "   verification_status: " (name (:verification_status pair))))

                (seq (:profile_modes pair))
                (conj (str "   profile_modes: "
                           (string/join ", "
                                        (map (fn [[k v]] (str k "=" (name v)))
                                             (sort-by key (:profile_modes pair))))))

                (:cue pair)
                (conj (str "   cue: " (:cue pair)))

                (true? (:model_absorbed pair))
                (conj "   model_absorbed: true")

                (:skill_projection pair)
                (conj (str "   skill_projection: " (name (:skill_projection pair))))

                (seq (:reasons pair))
                (into (map (fn [{:keys [audience text]}]
                             (str "   reason [" (name audience) "]: " text))
                           (:reasons pair))))]
    (string/join "\n" lines)))

(defn format-pairs-human
  "Renders a `pairs` report map into a deterministic human-readable review
  string."
  [pairs-report]
  (let [items (:pairs pairs-report)]
    (if (empty? items)
      "No claim-source pairs found.\n"
      (str (string/join "\n\n" (map-indexed format-pair-block items))
           "\n"))))

(defn format-pairs-json
  "Renders a `pairs` report map into deterministic pretty-printed JSON with a
  trailing newline."
  [pairs-report]
  (str (json/generate-string pairs-report {:pretty true}) "\n"))

(defn format-pairs-yaml
  "Renders a `pairs` report map into deterministic YAML 1.2 with a trailing
  newline."
  [pairs-report]
  (let [res (yaml/emit-string pairs-report)]
    (if (result/ok? res)
      (:value res)
      (format-pairs-json pairs-report))))
