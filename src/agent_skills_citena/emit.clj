(ns agent-skills-citena.emit
  "Pure multi-output skill emitter composing `citena.api/compose`,
  `citena.api/build`, `citena.api/view-model`, and `citena.emit.citations-md`
  with `agent-skills-citena.profiles` and `agent-skills-citena.linters` to
  enforce the strict dual-audience split and return a deterministic sorted map
  `{relative-path -> utf8-content}`."
  (:require
   [agent-skills-citena.ablation :as ablation]
   [agent-skills-citena.defaults :as defaults]
   [agent-skills-citena.linters :as linters]
   [agent-skills-citena.profiles :as profiles]
   [agent-skills-citena.schema :as schema]
   [citena.api :as citena]
   [citena.emit.citations-md :as emit-citations]
   [citena.emit.markdown :as emit-md]
   [citena.hash :as hash]
   [citena.privacy :as privacy]
   [citena.result :as result]
   [citena.yaml :as yaml]
   [clojure.string :as string]
   [medley.core :as medley]))

;; ---------------------------------------------------------------------------
;; Strict dual-audience leakage guard (:emit/citation-leakage-in-skill)
;; ---------------------------------------------------------------------------

(def ^:private skill-leakage-rules
  "Data-driven registry of provenance and citation patterns forbidden inside
  agent-facing skill Markdown (`SKILL.md` and `model-tiers/*.md`)."
  [{:rule :inline-footnote
    :scope :prose
    :pattern #"\[\^[A-Za-z0-9_.-]+\]"
    :description "inline Markdown citation footnote"}
   {:rule :footnote-definition
    :scope :full
    :pattern #"(?m)^\s*\[\^[^\s\]]+\]:"
    :description "Markdown citation footnote definition"}
   {:rule :source-id-tag
    :scope :full
    :pattern #"\bsource_id\b"
    :description "source_id provenance tag"}
   {:rule :witness-id-tag
    :scope :full
    :pattern #"\bwitness_id\b"
    :description "witness_id provenance tag"}
   {:rule :sha256-digest
    :scope :full
    :pattern #"(?i)\bsha256:[0-9a-f]{8,64}\b"
    :description "SHA-256 provenance digest"}
   {:rule :anchor-hash-field
    :scope :full
    :pattern #"\b(?:file|container_exact|container_norm|quote)_sha256\b"
    :description "anchor hash provenance field"}
   {:rule :robust-links-attr
    :scope :full
    :pattern #"(?i)\bdata-(?:originalurl|versionurl|versiondate)\b"
    :description "Robust Links HTML attribute"}])

(defn- strip-fenced-code-lines
  [text]
  (let [lines (string/split-lines text)]
    (loop [remaining lines
           fence-char nil
           fence-len 0
           acc (transient [])]
      (if (empty? remaining)
        (string/join "\n" (persistent! acc))
        (let [line (first remaining)
              rest-lines (rest remaining)]
          (if (some? fence-char)
            (let [trimmed (string/trim line)
                  closing? (and (>= (count trimmed) fence-len)
                                (every? #(= fence-char %) trimmed))]
              (recur rest-lines
                     (when-not closing? fence-char)
                     (if closing? 0 fence-len)
                     (conj! acc "")))
            (if-let [[_ marker] (re-find #"^\s{0,3}(`{3,}|~{3,})" line)]
              (recur rest-lines
                     (first marker)
                     (count marker)
                     (conj! acc ""))
              (recur rest-lines nil 0 (conj! acc line)))))))))

(defn- strip-code-for-prose-scan
  "Strips fenced code blocks and inline code spans so prose-only footnote
  detection does not false-positive on regex character classes like `[^a-z]`."
  [text]
  (-> (strip-fenced-code-lines text)
      (string/replace #"`+[^`\n]*`+" " ")))

(defn find-skill-citation-leakage
  "Scans agent-facing skill Markdown `markdown` against `skill-leakage-rules`,
  returning a vector of structured finding maps `{:rule :match :description}`
  (empty when clean)."
  [markdown]
  (if-not (and (string? markdown) (not (string/blank? markdown)))
    []
    (let [prose-text (strip-code-for-prose-scan markdown)]
      (into []
            (mapcat (fn [{:keys [rule scope pattern description]}]
                      (let [target (if (= :prose scope) prose-text markdown)]
                        (map (fn [m]
                               {:rule rule
                                :match (if (vector? m) (first m) m)
                                :description description})
                             (re-seq pattern target)))))
            skill-leakage-rules))))

(defn validate-skill-markdown
  "Validates that agent-facing skill Markdown `markdown` for `rel-path`
  contains zero citation footnotes, `source_id`/`witness_id` tags, SHA-256
  digests, or Robust Links attributes. Fails closed with
  `:emit/citation-leakage-in-skill`."
  [rel-path markdown]
  (let [findings (find-skill-citation-leakage markdown)]
    (if (empty? findings)
      (result/ok markdown)
      (result/errors
       (mapv (fn [{:keys [rule match description]}]
               (result/error
                :emit/citation-leakage-in-skill
                (str "Forbidden provenance/citation token leaked into " rel-path
                     " (" description ": " (pr-str match) ")")
                [rel-path rule]))
             findings)))))

(defn find-active-ir-skill-leakage
  "Scans AI-profile-visible node text (`:body`, `:cue`, `:agent` `:reasons`)
  across `target-profiles` in `ir-doc` prior to `citena.api` calls so full
  64-hex `sha256:` digests and other provenance tokens in node bodies fail
  closed uniformly with `:emit/citation-leakage-in-skill`."
  [ir-doc profile-defs target-profiles enforcement]
  (let [defs (profiles/normalize-profile-defs profile-defs)
        enf (profiles/normalize-enforcement enforcement)
        resolve-opts {:profile-defs defs :enforcement enf}
        walk-nodes
        (fn walk-nodes [nodes pname ancestor-omitted?]
          (into []
                (mapcat
                 (fn [node]
                   (let [disp (or (:disposition node) :included)
                         mode (profiles/resolve-node-mode
                               node pname
                               (assoc resolve-opts :ancestor-omitted? ancestor-omitted?))
                         omitted? (or ancestor-omitted?
                                      (contains? #{:omitted :rejected :superseded} disp)
                                      (= :omit mode))
                         own-texts
                         (when-not omitted?
                           (cond
                             (= :linter_rule (:kind node))
                             (map :text (filter #(= :agent (:audience %)) (or (:reasons node) [])))

                             (= :cue mode)
                             (remove nil? [(:cue node)])

                             :else
                             (remove nil? [(:body node) (:quote node)])))
                         own-findings
                         (into []
                               (mapcat (fn [txt]
                                         (map #(assoc % :profile pname :node-id (:id node))
                                              (find-skill-citation-leakage txt))))
                               own-texts)
                         child-findings
                         (if (vector? (:children node))
                           (walk-nodes (:children node) pname omitted?)
                           [])]
                     (concat own-findings child-findings))))
                nodes))]
    (into []
          (mapcat (fn [pname]
                    (when-not (profiles/complete-profile? pname)
                      (walk-nodes (:nodes ir-doc) pname false))))
          target-profiles)))

(defn- validate-active-ir-skill-leakage
  [ir-doc profile-defs target-profiles enforcement]
  (let [findings (find-active-ir-skill-leakage ir-doc profile-defs target-profiles enforcement)]
    (if (empty? findings)
      (result/ok ir-doc)
      (result/errors
       (mapv (fn [{:keys [profile node-id rule match description]}]
               (result/error
                :emit/citation-leakage-in-skill
                (str "Forbidden provenance/citation token leaked into skill node "
                     (pr-str node-id)
                     " for profile " (pr-str profile)
                     " (" description ": " (pr-str match) ")")
                [:skill profile node-id rule]))
             findings)))))

(defn validate-skill-outputs
  "Validates every agent-facing skill path in `skill-paths` present inside
  `files` map, failing closed with `:emit/citation-leakage-in-skill`."
  [files skill-paths]
  (let [errs (into []
                   (mapcat (fn [rel-path]
                             (when (contains? files rel-path)
                               (let [res (validate-skill-markdown rel-path (get files rel-path))]
                                 (when (result/err? res)
                                   (:errors res))))))
                   skill-paths)]
    (if (seq errs)
      (result/errors errs)
      (result/ok files))))

;; ---------------------------------------------------------------------------
;; Frontmatter, privacy scrubbing, and project preparation
;; ---------------------------------------------------------------------------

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
        :citena-base (select-keys project [:defaults :sources :citations :ledgers :watch])
        :extra-ablation-ledgers (cond
                                  (vector? (:ablation-ledgers project)) (:ablation-ledgers project)
                                  (some? (:ablation-ledger project)) [(:ablation-ledger project)]
                                  :else [])}))))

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

(defn- prepare-ledgers
  [citena-base extra-ablation-ledgers opts registry]
  (let [opt-ablation (cond
                       (vector? (:ablation-ledgers opts)) (:ablation-ledgers opts)
                       (some? (:ablation-ledger opts)) [(:ablation-ledger opts)]
                       :else [])
        raw-ledgers (vec (concat (when (vector? (:ledgers citena-base)) (:ledgers citena-base))
                                 extra-ablation-ledgers
                                 opt-ablation))]
    (mapv (fn [l]
            (if (ablation/ablation-ledger? l)
              (ablation/decode-ablation-ledger l registry nil)
              l))
          raw-ledgers)))

(defn- enrich-ir-document-metadata
  [ir envelope]
  (let [fm (:frontmatter envelope)]
    (cond-> ir
      (nil? (:id ir)) (assoc :id (:name fm))
      (nil? (:title ir)) (assoc :title (:name fm))
      (and (nil? (:description ir)) (some? (:description fm))) (assoc :description (:description fm))
      (and (nil? (:tags ir)) (seq (:tags fm))) (assoc :tags (:tags fm)))))

(defn- build-citena-opts
  [opts leaf-handlers registry]
  (let [show-private (true? (:show-private opts))]
    (medley/assoc-some
     {:leaf-handlers leaf-handlers
      :extension-keys schema/skill-extension-keys
      :ledger-detail-schemas (ablation/ablation-detail-schemas)
      :registry registry
      :show-private show-private}
     :source-store (:source-store opts)
     :source-inventory (:source-inventory opts)
     :as-of (:as-of opts)
     :target-release (:target-release opts)
     :target-hashes (:target-hashes opts)
     :parsers (:parsers opts)
     :normalizers (:normalizers opts))))

(defn prepare-skill-view-model-inputs
  "Pure helper normalizing a skill project and wiring `check-fragments` plus
  optional `--enforcement` (`effective-enforcement.yaml`) into ready-to-run
  `citena.api/view-model` / `citena.shell.view-cache/resolve-view-model!`
  inputs (`{:citena-project :citena-opts :manifest :envelope :ir :show-private}`)."
  ([project]
   (prepare-skill-view-model-inputs project {}))
  ([project opts]
   (let [schema-opts (extra-schema-opts opts)
         registry (or (:registry opts) (schema/build-registry schema-opts))]
     (result/let-ok [{:keys [manifest citena-base extra-ablation-ledgers]}
                     (normalize-project-input project schema-opts)
                     valid-manifest (schema/validate :skill/SkillManifest manifest schema-opts)
                     valid-enf (validate-enforcement-opt (:enforcement opts))
                     :let [eff-opts (assoc opts :enforcement valid-enf)
                           {:keys [envelope ir]} (schema/strip-envelope valid-manifest)
                           profile-defs (profiles/normalize-profile-defs (:profile_defs envelope))
                           leaf-handlers (linters/leaf-handlers eff-opts)]
                     _ (profiles/validate-ir-profiles ir profile-defs)
                     _ (linters/validate-linter-rules ir eff-opts)
                     :let [active-rules (linters/extract-active-linter-rules ir)
                           merged-enf (linters/effective-enforcement-for-view-model active-rules valid-enf)
                           vm-ir (enrich-ir-document-metadata ir envelope)
                           ledgers (prepare-ledgers citena-base extra-ablation-ledgers eff-opts registry)
                           vm-project (-> citena-base
                                          (assoc :ir vm-ir)
                                          (cond-> (seq ledgers) (assoc :ledgers ledgers)))
                           show-private (true? (:show-private eff-opts))
                           vm-opts (-> (build-citena-opts eff-opts leaf-handlers registry)
                                       (assoc :node-classifier
                                              (profiles/make-node-classifier profiles/complete-profile-name)
                                              :ctx {:profile profiles/complete-profile-name
                                                    :complete? true
                                                    :enforcement valid-enf})
                                       (medley/assoc-some
                                        :enforcement merged-enf
                                        :strict? (:strict? eff-opts)
                                        :skip-drift? (when (or (:skip-drift? eff-opts)
                                                               (:graph-only? eff-opts))
                                                       true)
                                        :full-audit (when (:full-audit eff-opts) true)
                                        :no-suppress? (when (:no-suppress? eff-opts) true)))]]
       (result/ok {:citena-project vm-project
                   :citena-opts vm-opts
                   :manifest valid-manifest
                   :envelope envelope
                   :ir ir
                   :merged-enforcement merged-enf
                   :show-private show-private})))))

(defn build-skill-view-model
  "Purely derives a validated `:citena/ViewModel` for a skill project,
  automatically merging emitted `check-fragments.yaml` rule metadata with any
  optional `--enforcement` (`effective-enforcement.yaml`) so every
  `linter_rule`-backed guideline displays deterministic `norma` enforcement
  badges alongside its origin and ground pin-cites."
  ([project]
   (build-skill-view-model project {}))
  ([project opts]
   (result/let-ok [{:keys [citena-project citena-opts]}
                   (prepare-skill-view-model-inputs project opts)]
     (citena/view-model citena-project citena-opts))))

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

(defn- build-companion-files
  [{:keys [citena-base ir envelope active-rules valid-enf base-citena-opts emit-cfg opts]}]
  (let [emit-vm? (not (false? (:emit-view-model? opts)))
        emit-cit? (not (false? (:emit-citations-md? opts)))]
    (if-not (or emit-vm? emit-cit?)
      (result/ok (sorted-map))
      (let [show-private (true? (:show-private opts))
            vm-path (or (:view-model-path opts) (:view_model_filename emit-cfg) "view-model.json")
            cit-path (or (:citations-path opts) (:citations_filename emit-cfg) "CITATIONS.md")
            merged-enf (linters/effective-enforcement-for-view-model active-rules valid-enf)
            vm-ir (enrich-ir-document-metadata ir envelope)
            vm-opts (-> base-citena-opts
                        (assoc :node-classifier
                               (profiles/make-node-classifier profiles/complete-profile-name)
                               :ctx {:profile profiles/complete-profile-name
                                     :complete? true
                                     :enforcement valid-enf})
                        (medley/assoc-some :enforcement merged-enf
                                           :strict? (:strict? opts)
                                           :skip-drift? (when (or (:skip-drift? opts)
                                                                  (:graph-only? opts))
                                                          true)
                                           :full-audit (when (:full-audit opts) true)
                                           :no-suppress? (when (:no-suppress? opts) true)))]
        (result/let-ok [vm (citena/view-model (assoc citena-base :ir vm-ir) vm-opts)
                        cit-md (if emit-cit?
                                 (emit-citations/render-result vm {:show-private show-private})
                                 (result/ok nil))]
          (result/ok
           (cond-> (sorted-map)
             emit-vm? (assoc vm-path (str (hash/canonical-json vm) "\n"))
             emit-cit? (assoc cit-path cit-md))))))))

(defn- apply-optional-skill-transform
  [md resolved-ctx opts]
  (if-let [transform-fn (:skill-transform opts)]
    (transform-fn md resolved-ctx)
    md))

(defn- emit-single-profile
  [{:keys [citena-base ir envelope profile-defs profile-name matrix linter-files
           companion-files handbook-md base-citena-opts emit-cfg opts]}]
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
                                              (let [scrubbed (scrub-text md resolved-ctx show-private)
                                                    with-fm (:value (prepend-frontmatter frontmatter scrubbed fm-opts))]
                                                (apply-optional-skill-transform with-fm resolved-ctx opts)))
                          projectors (cond-> [(fn [_ctx] linter-files)
                                              (fn [_ctx] companion-files)]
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
                                               :projectors projectors))
                    :let [files (:files built)
                          updated (into (sorted-map)
                                        (if (contains? files rationale-path)
                                          (update files rationale-path
                                                  (fn [rat]
                                                    (scrub-text (append-matrix-to-rationale rat matrix)
                                                                (:context built)
                                                                show-private)))
                                          files))]
                    _ (validate-skill-outputs updated [skill-path])]
      (result/ok updated))))

(defn- primary-profile-for
  [ai-profiles]
  (if (some #{profiles/primary-tier-name} ai-profiles)
    profiles/primary-tier-name
    (last ai-profiles)))

(defn- emit-all-profiles
  [{:keys [citena-base ir envelope profile-defs matrix linter-files
           companion-files handbook-md base-citena-opts emit-cfg opts]}]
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
                                              base-md (if primary?
                                                        (prepend-frontmatter frontmatter scrubbed fm-opts)
                                                        (result/ok (format-tier-document pname scrubbed)))
                                              :let [final-md (apply-optional-skill-transform base-md composed opts)]]
                                (result/ok [(if primary?
                                              skill-filename
                                              (str "model-tiers/" pname ".md"))
                                            final-md]))))
                          ai-profiles))
                    :let [profile-files (into (sorted-map) profile-entries)
                          skill-paths (vec (keys profile-files))
                          projectors (cond-> [(fn [_ctx] profile-files)
                                              (fn [_ctx] linter-files)
                                              (fn [_ctx] companion-files)]
                                       (not (false? (:emit-handbook? opts)))
                                       (conj (fn [_ctx] {handbook-path handbook-md})))]
                    built (citena/build (assoc citena-base :ir ir)
                                        (assoc base-citena-opts
                                               :emit-primary? false
                                               :rationale-path rationale-path
                                               :provenance-path provenance-path
                                               :projectors projectors))
                    :let [files (:files built)
                          updated (into (sorted-map)
                                        (if (contains? files rationale-path)
                                          (update files rationale-path
                                                  (fn [rat]
                                                    (scrub-text (append-matrix-to-rationale rat matrix)
                                                                (:context built)
                                                                show-private)))
                                          files))]
                    _ (validate-skill-outputs updated skill-paths)]
      (result/ok updated))))

(defn emit-skill
  "Pure multi-output skill emitter returning a `citena.result` holding a
  deterministic sorted map `{relative-path -> utf8-content}`.

  Enforces the strict dual-audience split: agent-facing `SKILL.md` (and any
  `model-tiers/<tier>.md`) fail closed with `:emit/citation-leakage-in-skill`
  if any citation footnote, `source_id`/`witness_id` tag, SHA-256 digest, or
  Robust Links attribute leaks in, while human companion projections
  `view-model.json` and GitHub-native `CITATIONS.md` are emitted with `norma`
  enforcement badges wired from `check-fragments.yaml` and `--enforcement`.

  Options:
  - `:profile` — single profile name to emit (e.g. `\"frontier\"`,
    `\"standard\"`, `\"compact\"`, or `\"complete\"`).
  - `:all-profiles` — when true, emits `SKILL.md` (`frontier`) plus
    `model-tiers/<tier>.md` (with `<!-- tier: <tier> -->` headers) alongside
    shared `provenance.yaml`, matrix `rationale.md`, `handbook.md`,
    `view-model.json`, `CITATIONS.md`, and `linters/check-fragments.yaml`.
  - `:enforcement` — optional validated `norma` v`1.0`
    `effective-enforcement.yaml` map.
  - `:extra-linter-targets` — optional map of custom tool fragment schemas.
  - `:include-profile-metadata?` — when true, includes `profile: <name>` in
    `SKILL.md` YAML frontmatter (default `false`).
  - `:skill-transform` — optional `(fn [md ctx] md)` transform applied to
    emitted agent-facing skill Markdown prior to fail-closed leakage checks.
  - `:emit-view-model?` — emit `view-model.json` when not `false` (default `true`).
  - `:emit-citations-md?` — emit `CITATIONS.md` when not `false` (default `true`).
  - `:show-private` — disable `citena.privacy` redaction when true (default
    `false`)."
  ([project]
   (emit-skill project {}))
  ([project opts]
   (let [emit-cfg (defaults/section :emit)
         schema-opts (extra-schema-opts opts)
         registry (or (:registry opts) (schema/build-registry schema-opts))]
     (result/let-ok [{:keys [manifest citena-base extra-ablation-ledgers]}
                     (normalize-project-input project schema-opts)
                     valid-manifest (schema/validate :skill/SkillManifest manifest schema-opts)
                     valid-enf (validate-enforcement-opt (:enforcement opts))
                     :let [eff-opts (assoc opts :enforcement valid-enf)
                           {:keys [envelope ir]} (schema/strip-envelope valid-manifest)
                           profile-defs (profiles/normalize-profile-defs (:profile_defs envelope))
                           leaf-handlers (linters/leaf-handlers eff-opts)
                           ledgers (prepare-ledgers citena-base extra-ablation-ledgers eff-opts registry)
                           prepared-citena-base (cond-> citena-base
                                                  (seq ledgers) (assoc :ledgers ledgers))
                           base-citena-opts (build-citena-opts eff-opts leaf-handlers registry)]
                     _ (linters/validate-linter-rules ir eff-opts)
                     target-profiles (if (true? (:all-profiles eff-opts))
                                       (result/ok (profiles/ordered-profile-names profile-defs))
                                       (let [ai-profiles (profiles/ordered-profile-names profile-defs)
                                             requested (or (:profile eff-opts)
                                                           (primary-profile-for ai-profiles))]
                                         (result/map-ok
                                          (profiles/validate-profile-name requested profile-defs)
                                          vector)))
                     _ (validate-active-ir-skill-leakage ir profile-defs target-profiles valid-enf)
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
                                   (render-handbook prepared-citena-base ir base-citena-opts (true? (:show-private eff-opts))))
                     companion-files (build-companion-files
                                      {:citena-base prepared-citena-base
                                       :ir ir
                                       :envelope envelope
                                       :active-rules active-rules
                                       :valid-enf valid-enf
                                       :base-citena-opts base-citena-opts
                                       :emit-cfg emit-cfg
                                       :opts eff-opts})]
       (let [shared {:citena-base prepared-citena-base
                     :ir ir
                     :envelope envelope
                     :profile-defs profile-defs
                     :matrix matrix
                     :linter-files linter-files
                     :companion-files companion-files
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
