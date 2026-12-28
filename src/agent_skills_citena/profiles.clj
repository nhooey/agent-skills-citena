(ns agent-skills-citena.profiles
  "Pure 3-level model-tier fidelity ladder (`:full | :cue | :omit`),
  `model_absorbed: true` handling, non-pruning `complete` handbook view,
  `cue` IR pre-pass, `citena.api` `:node-classifier` generator, optional
  `effective-enforcement.json` overrides, and Profile Coverage Matrix builder."
  (:require
   [agent-skills-citena.defaults :as defaults]
   [citena.result :as result]
   [clojure.string :as string]))

(def complete-profile-name
  "Built-in non-pruning human handbook profile name."
  "complete")

(def fidelity-modes
  "Valid fidelity modes in the 3-level ladder."
  #{:full :cue :omit})

(def ^:private non-included-dispositions
  #{:omitted :rejected :superseded})

(def ^:private container-kinds
  #{:section :combine :synthesize})

(def ^:private blocking-enforcement-modes
  #{:enforced :blocking :pre-tool :post-edit :pre-commit :ci :error :warning})

(def ^:private non-blocking-enforcement-modes
  #{:off :periodic :none :disabled})

(def ^:private default-tier-order
  {"legacy" 0
   "small" 1
   "frontier" 2})

(defn- normalize-key-str
  [k]
  (cond
    (string? k) k
    (keyword? k) (name k)
    :else (str k)))

(defn- normalize-mode
  [m]
  (cond
    (keyword? m) m
    (string? m) (keyword m)
    :else m))

(defn default-fidelity
  "Returns the shipped default fidelity keyword from
  `resources/agent_skills_citena/defaults.yaml`."
  []
  (normalize-mode (or (:default_fidelity (defaults/section :profiles)) :full)))

(defn default-profile-defs
  "Returns normalized default profile definitions `{profile-name-str def-map}`
  loaded from `resources/agent_skills_citena/defaults.yaml`."
  []
  (let [raw-defs (:definitions (defaults/section :profiles))]
    (into (sorted-map)
          (map (fn [[k v]]
                 [(normalize-key-str k)
                  (cond-> (into {} v)
                    (contains? v :default_mode)
                    (update :default_mode normalize-mode))]))
          raw-defs)))

(defn normalize-profile-defs
  "Normalizes a `profile_defs` map to string profile names and keyword
  `:default_mode` values, falling back to shipped defaults when `profile-defs`
  is nil or empty."
  [profile-defs]
  (if (empty? profile-defs)
    (default-profile-defs)
    (into (sorted-map)
          (map (fn [[k v]]
                 [(normalize-key-str k)
                  (cond-> (into {} v)
                    (contains? v :default_mode)
                    (update :default_mode normalize-mode))]))
          profile-defs)))

(defn complete-profile?
  "Returns true when `profile-name` selects the built-in non-pruning
  `complete` handbook view."
  [profile-name]
  (= complete-profile-name (normalize-key-str profile-name)))

(defn ordered-profile-names
  "Returns configured AI profile names in canonical display order (placing
  `legacy`, `small`, `frontier` first when present, followed by any custom
  profiles sorted lexicographically)."
  [profile-defs]
  (let [names (keys (normalize-profile-defs profile-defs))]
    (vec (sort-by (fn [p] [(get default-tier-order p 100) p]) names))))

(defn validate-profile-name
  "Validates `profile-name` strictly against declared `profile-defs` (also
  accepting the built-in `complete` handbook profile). Returns a `citena.result`
  holding the normalized profile name string."
  [profile-name profile-defs]
  (let [pname (when (some? profile-name) (normalize-key-str profile-name))
        defs (normalize-profile-defs profile-defs)]
    (cond
      (or (nil? pname) (string/blank? pname))
      (result/err :profiles/invalid-profile
                  "Profile name must be a non-empty string or keyword"
                  [:profile])

      (or (= complete-profile-name pname) (contains? defs pname))
      (result/ok pname)

      :else
      (result/err :profiles/unknown-profile
                  (str "Unknown profile " (pr-str pname)
                       "; declared profiles are: "
                       (string/join ", " (sort (keys defs))))
                  [:profile]))))

(defn- normalize-enforcement-entry
  [v]
  (cond
    (true? v) :enforced
    (false? v) :off
    (keyword? v) v
    (string? v) (keyword (string/lower-case v))
    (map? v) (let [enforced (:enforced v)
                   sev (some-> (:severity v) normalize-mode)]
               (cond
                 (false? enforced) :off
                 (= :off sev) :off
                 (true? enforced) (or sev :enforced)
                 (some? (:mode v)) (normalize-mode (:mode v))
                 :else nil))
    :else nil))

(defn normalize-enforcement
  "Normalizes an optional `:enforcement` input (either a flat
  `{rule-id -> effective-mode}` map or a validated `:skill/EffectiveEnforcement`
  document with `:rules`) into a lookup map keyed by rule ID string and
  `[target-kw rule-str]`."
  [enforcement]
  (cond
    (nil? enforcement) {}

    (and (map? enforcement) (sequential? (:rules enforcement)))
    (reduce (fn [acc entry]
              (let [mode (normalize-enforcement-entry entry)
                    rule (:rule entry)
                    target (some-> (:target entry) normalize-mode)]
                (cond-> acc
                  (and (some? rule) (some? mode)) (assoc rule mode)
                  (and (some? target) (some? rule) (some? mode)) (assoc [target rule] mode))))
            {}
            (:rules enforcement))

    (map? enforcement)
    (reduce-kv (fn [acc k v]
                 (let [mode (normalize-enforcement-entry v)]
                   (if (some? mode)
                     (assoc acc (if (vector? k) k (normalize-key-str k)) mode)
                     acc)))
               {}
               enforcement)

    :else {}))

(defn lookup-enforcement-mode
  "Looks up the normalized effective enforcement mode for `node` in
  `enforcement-map` (matching `[target rule]`, `:id`, or `:rule`)."
  [node enforcement-map]
  (when (seq enforcement-map)
    (let [target (some-> (:target node) normalize-mode)
          rule (:rule node)
          nid (:id node)]
      (or (when (and target rule) (get enforcement-map [target rule]))
          (when nid (get enforcement-map nid))
          (when rule (get enforcement-map rule))))))

(defn enforcement-blocking?
  "Returns true when normalized enforcement mode `m` blocks in the inner loop."
  [m]
  (contains? blocking-enforcement-modes m))

(defn enforcement-non-blocking?
  "Returns true when normalized enforcement mode `m` is disabled or periodic-only."
  [m]
  (contains? non-blocking-enforcement-modes m))

(defn- normalize-node-profile-modes
  [profile-modes]
  (when (map? profile-modes)
    (into {}
          (map (fn [[k v]] [(normalize-key-str k) (normalize-mode v)]))
          profile-modes)))

(defn- has-cue?
  [node]
  (and (string? (:cue node)) (not (string/blank? (:cue node)))))

(defn resolve-node-mode
  "Resolves the effective fidelity mode (`:full`, `:cue`, or `:omit`) for a
  single `node` under `profile-name`.

  Options:
  - `:profile-defs` — declared profile definitions map (defaults to shipped).
  - `:enforcement` — optional flat `rule_id -> mode` map or
    `:skill/EffectiveEnforcement` document.
  - `:ancestor-omitted?` — true when an ancestor section is omitted."
  [node profile-name {:keys [profile-defs enforcement ancestor-omitted?]}]
  (let [pname (normalize-key-str profile-name)
        defs (normalize-profile-defs profile-defs)
        enf-map (normalize-enforcement enforcement)
        enf-mode (lookup-enforcement-mode node enf-map)
        declared-disp (or (:disposition node) :included)]
    (cond
      (= complete-profile-name pname)
      :full

      (or ancestor-omitted? (contains? non-included-dispositions declared-disp))
      :omit

      (true? (:model_absorbed node))
      :omit

      :else
      (let [pmodes (normalize-node-profile-modes (:profile_modes node))
            explicit (get pmodes pname)
            profile-default (or (get-in defs [pname :default_mode])
                                (default-fidelity))
            base-mode (or explicit profile-default)]
        (cond
          (= :omit base-mode) :omit

          ;; Inner-loop enforced rule with a cue compresses automatically to `:cue`.
          (and (enforcement-blocking? enf-mode)
               (= :full base-mode)
               (has-cue? node))
          :cue

          ;; Disabled / periodic-only rule retains conceptual prose unless explicitly omitted.
          (and (enforcement-non-blocking? enf-mode)
               (nil? explicit))
          :full

          ;; Inherited `:default_mode :cue` on structural containers or nodes without `:cue`
          ;; falls back to `:full` so containers and linter rules do not require synthetic cues.
          (and (nil? explicit)
               (= :cue base-mode)
               (or (contains? container-kinds (:kind node))
                   (= :linter_rule (:kind node))
                   (not (has-cue? node))))
          :full

          :else base-mode)))))

(defn- validate-node-profiles
  [node profile-defs path]
  (let [pmodes (normalize-node-profile-modes (:profile_modes node))
        unknown-errs
        (if (map? pmodes)
          (into []
                (keep (fn [[pname _]]
                        (when-not (contains? profile-defs pname)
                          (result/error :profiles/unknown-profile
                                        (str "Profile " (pr-str pname)
                                             " is not declared in profile_defs")
                                        (conj path :profile_modes pname)))))
                (sort-by key pmodes))
          [])
        invalid-mode-errs
        (if (map? pmodes)
          (into []
                (keep (fn [[pname mode]]
                        (when-not (contains? fidelity-modes mode)
                          (result/error :profiles/invalid-mode
                                        (str "Invalid fidelity mode " (pr-str mode)
                                             " for profile " (pr-str pname))
                                        (conj path :profile_modes pname)))))
                (sort-by key pmodes))
          [])
        explicit-cue? (boolean (some #(= :cue %) (vals pmodes)))
        missing-cue-errs
        (if (and explicit-cue? (not (has-cue? node)))
          [(result/error :profiles/missing-cue
                         "Node selects :cue mode in profile_modes but omits a non-empty :cue string"
                         (conj path :cue))]
          [])
        child-errs
        (if (vector? (:children node))
          (into []
                (mapcat (fn [[idx child]]
                          (validate-node-profiles child profile-defs (conj path :children idx))))
                (map-indexed vector (:children node)))
          [])]
    (vec (concat unknown-errs invalid-mode-errs missing-cue-errs child-errs))))

(defn validate-ir-profiles
  "Validates all `profile_modes` keys, fidelity modes, and `cue` invariants
  across `ir-doc` against declared `profile-defs`."
  [ir-doc profile-defs]
  (let [defs (normalize-profile-defs profile-defs)
        errs (into []
                   (mapcat (fn [[idx node]]
                             (validate-node-profiles node defs [:nodes idx])))
                   (map-indexed vector (:nodes ir-doc)))]
    (if (seq errs)
      (result/errors errs)
      (result/ok ir-doc))))

(defn- transform-node-cue
  [node pname opts ancestor-omitted?]
  (let [declared-disp (or (:disposition node) :included)
        mode (resolve-node-mode node pname (assoc opts :ancestor-omitted? ancestor-omitted?))
        omitted? (or ancestor-omitted?
                     (contains? non-included-dispositions declared-disp)
                     (= :omit mode))
        swapped (if (and (not omitted?) (= :cue mode) (has-cue? node))
                  (assoc node :body (:cue node))
                  node)]
    (if (vector? (:children swapped))
      (update swapped :children
              (fn [children]
                (mapv #(transform-node-cue % pname opts omitted?) children)))
      swapped)))

(defn apply-cue-prepass
  "Pure IR pre-pass that validates `profile-name` and all node `profile_modes`
  strictly against declared `:profile-defs`, then swaps `:body` -> `:cue` for
  active `:cue`-mode nodes (respecting top-down subtree `omit` inheritance and
  optional `:enforcement`) before `citena.api/compose` runs `{{ref:id}}`
  interpolation and heading rebasing.

  For the built-in `complete` handbook profile, returns `ir-doc` without
  pruning or cue substitution."
  ([ir-doc profile-name]
   (apply-cue-prepass ir-doc profile-name {}))
  ([ir-doc profile-name {:keys [profile-defs enforcement]}]
   (let [defs (normalize-profile-defs profile-defs)
         enf (normalize-enforcement enforcement)]
     (result/let-ok [pname (validate-profile-name profile-name defs)
                     _ (validate-ir-profiles ir-doc defs)]
       (if (= complete-profile-name pname)
         (result/ok ir-doc)
         (let [resolve-opts {:profile-defs defs :enforcement enf}]
           (result/ok
            (update ir-doc :nodes
                    (fn [nodes]
                      (mapv #(transform-node-cue % pname resolve-opts false)
                            nodes))))))))))

(defn make-node-classifier
  "Returns a pure `citena.api` `:node-classifier` function `(fn [node ctx] ...)`
  for `profile-name`:
  - Returns `nil` for the built-in `complete` handbook profile (preserving
    `model_absorbed` and `profile_modes` nodes at full fidelity while letting
    `citena.rationale` exclude declared `:rejected`/`:superseded`/`:omitted`).
  - For AI profiles, returns `{:disposition :omitted :reason {:audience :maintainer :text ...}}`
    for `model_absorbed: true` nodes and nodes resolved to `:omit`, and `nil`
    for `:included` nodes. Top-down subtree omission inheritance is enforced
    by `citena.compose`."
  ([profile-name]
   (make-node-classifier profile-name {}))
  ([profile-name {:keys [profile-defs enforcement]}]
   (let [pname (normalize-key-str profile-name)
         defs (normalize-profile-defs profile-defs)
         enf (normalize-enforcement enforcement)
         resolve-opts {:profile-defs defs :enforcement enf}]
     (if (= complete-profile-name pname)
       (fn [_node _ctx] nil)
       (fn [node _ctx]
         (cond
           (true? (:model_absorbed node))
           {:disposition :omitted
            :reason {:audience :maintainer
                     :text (str "Omitted from profile \"" pname
                                "\" because concept is marked model_absorbed.")}}

           (= :omit (resolve-node-mode node pname resolve-opts))
           {:disposition :omitted
            :reason {:audience :maintainer
                     :text (str "Omitted from profile \"" pname
                                "\" by profile_modes.")}}

           :else nil))))))

(defn- default-skill-projection
  []
  (normalize-mode (or (:default_skill_projection (defaults/section :linter)) :omit)))

(defn- profile-cell-label
  [node pname resolve-opts ancestor-omitted?]
  (let [declared-disp (or (:disposition node) :included)]
    (cond
      (= :rejected declared-disp) "rejected"
      (= :superseded declared-disp) "superseded"
      (= :omitted declared-disp) "omit"
      ancestor-omitted? "omit"
      (true? (:model_absorbed node)) "omit (absorbed)"
      :else
      (let [mode (resolve-node-mode node pname (assoc resolve-opts :ancestor-omitted? false))]
        (cond
          (= :omit mode) "omit"
          (= :linter_rule (:kind node))
          (let [proj (or (some-> (:skill_projection node) normalize-mode)
                         (default-skill-projection))
                enf-mode (lookup-enforcement-mode node (:enforcement resolve-opts))]
            (cond
              (enforcement-non-blocking? enf-mode)
              (if (= :omit proj) "full" (name mode))

              (= :omit proj) "linter"
              (= :rule_name proj) "cue"
              (= :cue mode) "cue"
              :else "full"))
          (= :cue mode) "cue"
          :else "full")))))

(defn- complete-cell-label
  [node ancestor-declared-excluded?]
  (let [declared-disp (or (:disposition node) :included)]
    (cond
      (= :rejected declared-disp) "rejected"
      (= :superseded declared-disp) "superseded"
      (= :omitted declared-disp) "omit"
      ancestor-declared-excluded? "omit"
      :else "full")))

(defn- linter-cell-label
  [node enf-map ancestor-declared-excluded?]
  (let [declared-disp (or (:disposition node) :included)]
    (cond
      (not= :linter_rule (:kind node)) "—"
      (or ancestor-declared-excluded? (contains? non-included-dispositions declared-disp)) "—"
      (enforcement-non-blocking? (lookup-enforcement-mode node enf-map))
      (str "linter (" (name (:target node)) ", off)")
      :else
      (str "linter (" (name (:target node)) ")"))))

(defn- walk-matrix-rows
  [nodes profiles resolve-opts ancestor-omitted-by-profile ancestor-declared-excluded?]
  (into []
        (mapcat
         (fn [node]
           (let [declared-disp (or (:disposition node) :included)
                 self-declared-excluded? (or ancestor-declared-excluded?
                                             (contains? non-included-dispositions declared-disp))
                 profile-cells (into (array-map)
                                     (map (fn [p]
                                            [p (profile-cell-label
                                                node
                                                p
                                                resolve-opts
                                                (get ancestor-omitted-by-profile p false))]))
                                     profiles)
                 next-omitted (into {}
                                    (map (fn [p]
                                           [p (boolean
                                               (or (get ancestor-omitted-by-profile p false)
                                                   self-declared-excluded?
                                                   (true? (:model_absorbed node))
                                                   (= :omit (resolve-node-mode node p resolve-opts))))]))
                                    profiles)
                 row {:id (:id node)
                      :kind (:kind node)
                      :title (:title node)
                      :complete (complete-cell-label node ancestor-declared-excluded?)
                      :profiles profile-cells
                      :linters (linter-cell-label node (:enforcement resolve-opts) ancestor-declared-excluded?)}
                 child-rows (if (vector? (:children node))
                              (walk-matrix-rows (:children node)
                                                profiles
                                                resolve-opts
                                                next-omitted
                                                self-declared-excluded?)
                              [])]
             (cons row child-rows))))
        nodes))

(defn profile-coverage-matrix
  "Pure function computing the side-by-side Profile Coverage Matrix across
  `complete`, configured AI profiles (e.g. `legacy`, `small`, `frontier`), and
  `linters`.

  Returns a `citena.result` holding `{:columns [...] :profiles [...] :rows [...]}`."
  ([ir-doc]
   (profile-coverage-matrix ir-doc {}))
  ([ir-doc {:keys [profile-defs enforcement]}]
   (let [defs (normalize-profile-defs profile-defs)
         enf (normalize-enforcement enforcement)]
     (result/map-ok
      (validate-ir-profiles ir-doc defs)
      (fn [valid-ir]
        (let [profiles (ordered-profile-names defs)
              resolve-opts {:profile-defs defs :enforcement enf}
              rows (walk-matrix-rows (:nodes valid-ir) profiles resolve-opts {} false)]
          {:columns (vec (concat [complete-profile-name] profiles ["linters"]))
           :profiles profiles
           :rows rows}))))))

(defn render-coverage-matrix-markdown
  "Renders a Profile Coverage Matrix map (from `profile-coverage-matrix`) into
  a deterministic GFM Markdown section suitable for `rationale.md` or
  `handbook.md`."
  [{:keys [columns profiles rows]}]
  (let [header (str "| Node | " (string/join " | " columns) " |")
        sep (str "| --- | " (string/join " | " (repeat (count columns) "---")) " |")
        row-lines (map (fn [{:keys [id complete linters] :as row}]
                         (let [pvals (map #(get-in row [:profiles %] "—") profiles)]
                           (str "| `" id "` | "
                                (string/join " | " (concat [complete] pvals [linters]))
                                " |")))
                       rows)]
    (str "## Profile coverage matrix\n\n"
         (string/join "\n" (concat [header sep] row-lines)))))
