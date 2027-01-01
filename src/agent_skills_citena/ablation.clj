(ns agent-skills-citena.ablation
  "Pure, strictly offline ablation-ledger verification layered on `citena`'s
  unified 3-state observation ledger (`citena.ledger`).

  Verifies content-hash freshness via top-level `artifact_hashes`, evaluates
  nested `:details` (`:skill/AblationDetails`) reliability and cost thresholds
  against `resources/agent_skills_citena/defaults.yaml`, enforces configurable
  `ablation_policy` (`:warn` | `:strict` | `:off`), forwards deterministic
  `:as-of` clock injection with zero wall-clock calls, and summarizes
  executable observation parity (`observation` leaves, 4-state
  `verification_status`, and unified `release_range`)."
  (:require
   [agent-skills-citena.defaults :as defaults]
   [agent-skills-citena.schema :as schema]
   [citena.hash :as hash]
   [citena.ir :as ir]
   [citena.ledger :as ledger]
   [citena.result :as result]
   [citena.schema :as citena-schema]
   [clojure.string :as string]
   [medley.core :as medley]))

(def ^:private valid-policies
  #{:warn :strict :off})

(def ^:private verification-statuses
  [:verified :partial :unverified :unsupported])

(def ^:private release-failing-statuses
  #{:changed :differs :fails :before_since})

(defn- normalize-policy
  [raw]
  (cond
    (keyword? raw) raw
    (and (string? raw) (pos? (count raw))) (keyword raw)
    :else raw))

(defn resolve-policy
  "Resolves the effective `ablation_policy` (`:warn` | `:strict` | `:off`) from
  `opts` and shipped defaults (`resources/agent_skills_citena/defaults.yaml`).

  Recognized `opts` keys (in precedence order):
  - `:strict-ablation?` — when `true`, selects `:strict`.
  - `:ablation-policy` — explicit policy keyword or string.
  - `:policy` — alias for `:ablation-policy`.
  - `:config` — pre-resolved skill config map (`[:ablation :policy]`).
  - `:defaults` — sparse skill config override map."
  ([]
   (resolve-policy {}))
  ([opts]
   (result/let-ok [cfg (if-let [c (:config opts)]
                         (result/ok c)
                         (defaults/resolve-config (:defaults opts)))]
     (let [raw (cond
                 (true? (:strict-ablation? opts)) :strict
                 (contains? opts :ablation-policy) (:ablation-policy opts)
                 (contains? opts :policy) (:policy opts)
                 :else (get-in cfg [:ablation :policy] :warn))
           policy (normalize-policy raw)]
       (if (contains? valid-policies policy)
         (result/ok policy)
         (result/err :ablation/invalid-policy
                     (str "Invalid ablation_policy " (pr-str raw)
                          "; expected one of :warn, :strict, or :off")
                     [:ablation-policy]))))))

(defn resolve-thresholds
  "Resolves effective ablation verification thresholds from shipped defaults
  plus optional overrides in `opts`.

  Options:
  - `:config` / `:defaults` — skill config or sparse overrides.
  - `:max-age-days` — overrides `ablation.max_age_days` (default `90`).
  - `:min-trials-k` — overrides `ablation.min_trials_k` (default `5`).
  - `:min-pass-pow-k-lift` — minimum required `pass_pow_k` lift (default `0.0`,
    meaning zero or negative lift is flagged).
  - `:max-token-delta` — optional maximum allowed `token_delta` (default `nil`,
    disabling absolute token-cap check unless specified).
  - `:skill-filename` — overrides `emit.skill_filename` (default `\"SKILL.md\"`)."
  ([]
   (resolve-thresholds {}))
  ([opts]
   (result/let-ok [cfg (if-let [c (:config opts)]
                         (result/ok c)
                         (defaults/resolve-config (:defaults opts)))]
     (let [ablation-cfg (:ablation cfg)
           emit-cfg (:emit cfg)]
       (result/ok
        {:max_age_days (if (contains? opts :max-age-days)
                         (:max-age-days opts)
                         (:max_age_days ablation-cfg 90))
         :min_trials_k (if (contains? opts :min-trials-k)
                         (:min-trials-k opts)
                         (:min_trials_k ablation-cfg 5))
         :min_pass_pow_k_lift (double (if (contains? opts :min-pass-pow-k-lift)
                                        (:min-pass-pow-k-lift opts)
                                        0.0))
         :max_token_delta (:max-token-delta opts)
         :skill_filename (or (:skill-filename opts)
                             (:skill_filename emit-cfg)
                             "SKILL.md")})))))

(defn compute-target-hashes
  "Computes the `{artifact-name \"sha256:...\"}` map for content-hash freshness
  checks from `:compiled-skill` (UTF-8 string or `byte[]`) via `citena.hash`
  merged with any explicit `:target-hashes` map.

  Returns `nil` when neither `:compiled-skill` nor `:target-hashes` is
  provided."
  [opts]
  (let [skill-filename (or (:skill-filename opts)
                           (get (defaults/section :emit) :skill_filename)
                           "SKILL.md")
        compiled (:compiled-skill opts)
        computed (cond
                   (string? compiled)
                   {skill-filename (hash/sha256-string compiled)}

                   (bytes? compiled)
                   {skill-filename (hash/sha256-bytes compiled)}

                   :else nil)
        explicit (:target-hashes opts)]
    (when (or computed (seq explicit))
      (merge computed explicit))))

(defn ablation-detail-schemas
  "Adapts `agent-skills-citena.schema/ledger-detail-schemas` into a
  `citena.ledger` `:ledger-detail-schemas` map.

  When `:include-default?` is true, binds `:default` to
  `(:ablation schema/ledger-detail-schemas)` so every entry in an ablation
  ledger is validated against `:skill/AblationDetails` regardless of its
  `:ledger_id`."
  ([]
   (ablation-detail-schemas {}))
  ([{:keys [include-default? extra-schemas]}]
   (let [ablation-schema (:ablation schema/ledger-detail-schemas)]
     (merge {"ablation" ablation-schema
             :ablation ablation-schema}
            (when include-default?
              {:default ablation-schema})
            extra-schemas))))

(defn ablation-ledger?
  "Returns true when `ledger` represents an ablation observation ledger
  (identified by `:ledger_id` starting with `\"ablation\"` or any entry with
  `:subject \"ablation\"`)."
  [ledger]
  (when (map? ledger)
    (let [lid (or (:ledger_id ledger) (get ledger "ledger_id"))
          entries (or (:entries ledger) (get ledger "entries"))]
      (boolean
       (or (and (string? lid)
                (or (= "ablation" lid)
                    (string/starts-with? lid "ablation-")
                    (string/starts-with? lid "ablation_")
                    (string/starts-with? lid "ablation/")))
           (some (fn [e]
                   (let [subj (or (:subject e) (get e "subject"))]
                     (= "ablation" subj)))
                 entries))))))

(defn decode-ablation-ledger
  "Decodes `raw-ledger` against `:citena/Ledger` and decodes each entry's
  `:details` against `:skill/AblationDetails` (optionally applying
  `default-max-age-days` when `:max_age_days` is omitted)."
  ([raw-ledger]
   (decode-ablation-ledger raw-ledger (schema/build-registry) nil))
  ([raw-ledger registry default-max-age-days]
   (let [decoded (citena-schema/decode :citena/Ledger raw-ledger {:registry registry})]
     (if (and (map? decoded) (vector? (:entries decoded)))
       (update decoded :entries
               (fn [entries]
                 (mapv (fn [entry]
                         (if (map? entry)
                           (cond-> entry
                             (map? (:details entry))
                             (update :details #(schema/decode :skill/AblationDetails % {:registry registry}))

                             (and (nil? (:max_age_days entry))
                                  (some? default-max-age-days))
                             (assoc :max_age_days default-max-age-days))
                           entry))
                       entries)))
       decoded))))

(defn evaluate-ablation-entry
  "Evaluates reliability, cost, and profile invariants on a single
  `citena.ledger`-evaluated ablation entry against `thresholds` and `opts`.

  Returns the enriched entry map with `:metrics` and `:ablation_flags`."
  [evaluated-entry thresholds opts]
  (let [details (:details evaluated-entry)
        expected-profile (or (:profile opts) (:expected-profile opts))]
    (if-not (map? details)
      (assoc evaluated-entry
             :metrics nil
             :ablation_flags [:missing_ablation_details])
      (let [with-skill (:with_skill details)
            without-skill (:without_skill details)
            pass-at-k-lift (- (double (:pass_at_k with-skill))
                              (double (:pass_at_k without-skill)))
            pass-pow-k-lift (- (double (:pass_pow_k with-skill))
                               (double (:pass_pow_k without-skill)))
            token-delta (:token_delta details)
            trials-k (:trials_k details)
            min-trials (:min_trials_k thresholds 5)
            min-lift (double (:min_pass_pow_k_lift thresholds 0.0))
            max-tokens (:max_token_delta thresholds)
            profile-mismatch? (and (some? expected-profile)
                                   (not= expected-profile (:profile details)))
            regressed? (< pass-pow-k-lift 0.0)
            zero-lift? (and (not regressed?) (== 0.0 pass-pow-k-lift))
            below-min-lift? (and (not regressed?)
                                 (not zero-lift?)
                                 (< pass-pow-k-lift min-lift))
            low-trials? (< trials-k min-trials)
            excessive-tokens? (and (some? max-tokens) (> token-delta max-tokens))
            negative-efficiency? (and (<= pass-pow-k-lift 0.0) (pos? token-delta))
            ablation-flags (vec
                            (sort
                             (cond-> []
                               regressed? (conj :pass_pow_k_regression)
                               zero-lift? (conj :zero_pass_pow_k_lift)
                               below-min-lift? (conj :insufficient_pass_pow_k_lift)
                               low-trials? (conj :insufficient_trials)
                               excessive-tokens? (conj :excessive_token_delta)
                               negative-efficiency? (conj :negative_efficiency)
                               profile-mismatch? (conj :profile_mismatch))))
            all-flags (vec (sort (distinct (concat (:flags evaluated-entry) ablation-flags))))]
        (assoc evaluated-entry
               :metrics {:profile (:profile details)
                         :model_id (:model_id details)
                         :trials_k trials-k
                         :pass_at_k_lift pass-at-k-lift
                         :pass_pow_k_lift pass-pow-k-lift
                         :token_delta token-delta
                         :grader_kind (:grader_kind details)}
               :ablation_flags ablation-flags
               :flags all-flags)))))

(defn evaluate-ledger
  "Validates and evaluates a single ablation observation ledger strictly
  offline using `citena.ledger/evaluate-ledger`, `agent-skills-citena.schema`,
  deterministic `:as-of` clock injection, top-level `artifact_hashes`
  comparison, and reliability/cost threshold checks.

  Returns a `citena.result` envelope."
  ([raw-ledger]
   (evaluate-ledger raw-ledger {}))
  ([raw-ledger opts]
   (result/let-ok [thresholds (resolve-thresholds opts)]
     (let [registry (or (:registry opts) (schema/build-registry opts))
           target-hashes (compute-target-hashes (assoc opts :skill-filename (:skill_filename thresholds)))
           decoded (decode-ablation-ledger raw-ledger registry (:max_age_days thresholds))
           eval-opts (medley/assoc-some
                      {}
                      :as-of (:as-of opts)
                      :target-hashes target-hashes
                      :target-release (:target-release opts)
                      :ledger-detail-schemas (ablation-detail-schemas
                                              {:include-default? true
                                               :extra-schemas (:ledger-detail-schemas opts)})
                      :registry registry)]
       (result/map-ok
        (ledger/evaluate-ledger decoded eval-opts)
        (fn [evaluated]
          (let [enriched-entries (mapv #(evaluate-ablation-entry % thresholds opts)
                                       (:entries evaluated))
                ablation-counts
                {:regressed (count (filter #(some #{:pass_pow_k_regression} (:ablation_flags %))
                                           enriched-entries))
                 :zero_lift (count (filter #(some #{:zero_pass_pow_k_lift} (:ablation_flags %))
                                           enriched-entries))
                 :insufficient_lift (count (filter #(some #{:insufficient_pass_pow_k_lift} (:ablation_flags %))
                                                   enriched-entries))
                 :insufficient_trials (count (filter #(some #{:insufficient_trials} (:ablation_flags %))
                                                     enriched-entries))
                 :excessive_token_delta (count (filter #(some #{:excessive_token_delta} (:ablation_flags %))
                                                       enriched-entries))
                 :negative_efficiency (count (filter #(some #{:negative_efficiency} (:ablation_flags %))
                                                     enriched-entries))
                 :profile_mismatch (count (filter #(some #{:profile_mismatch} (:ablation_flags %))
                                                  enriched-entries))}]
            (-> evaluated
                (assoc :entries enriched-entries)
                (update :summary merge ablation-counts)))))))))

(defn- diagnostic
  [code severity message path extra]
  (merge {:code code
          :severity severity
          :message message
          :path (vec path)}
         extra))

(defn- entry-diagnostics
  [ledger-idx ledger-id entry severity expected-profile]
  (let [entry-idx (:index entry)
        base-path [:ablation :ledgers ledger-idx :entries entry-idx]
        entry-ref (medley/assoc-some {:ledger_index ledger-idx
                                      :entry_index entry-idx}
                                     :ledger_id ledger-id
                                     :entry_id (:id entry))
        outcome (:outcome entry)
        age-status (:age_status entry)
        hash-status (:hash_status entry)
        rel-status (get-in entry [:release :status])
        ab-flags (set (:ablation_flags entry))
        metrics (:metrics entry)]
    (cond-> []
      (= :changed outcome)
      (conj (diagnostic :ablation/outcome-changed severity
                        "Ablation ledger entry recorded outcome :changed"
                        (conj base-path :outcome) entry-ref))

      (= :inconclusive outcome)
      (conj (diagnostic :ablation/outcome-inconclusive severity
                        "Ablation ledger entry recorded outcome :inconclusive"
                        (conj base-path :outcome) entry-ref))

      (= :expired age-status)
      (conj (diagnostic :ablation/expired severity
                        (str "Ablation ledger entry expired (" (:age_days entry)
                             " days old; max_age_days=" (:max_age_days entry) ")")
                        (conj base-path :observed_at)
                        (assoc entry-ref :age_days (:age_days entry)
                               :max_age_days (:max_age_days entry))))

      (= :future age-status)
      (conj (diagnostic :ablation/future-observation severity
                        "Ablation ledger observed_at is after :as-of"
                        (conj base-path :observed_at) entry-ref))

      (= :drifted hash-status)
      (conj (diagnostic :ablation/hash-stale severity
                        (str "Ablation ledger artifact_hashes do not match compiled output: "
                             (string/join ", " (keys (:mismatched_hashes entry))))
                        (conj base-path :artifact_hashes)
                        (assoc entry-ref :mismatched_hashes (:mismatched_hashes entry))))

      (= :missing hash-status)
      (conj (diagnostic :ablation/missing-artifact severity
                        (str "Compiled target artifact missing for ablation ledger entry: "
                             (string/join ", " (:missing_artifacts entry)))
                        (conj base-path :artifact_hashes)
                        (assoc entry-ref :missing_artifacts (:missing_artifacts entry))))

      (contains? release-failing-statuses rel-status)
      (conj (diagnostic :ablation/release-range-triggered severity
                        (str "Ablation ledger entry triggered release_range status " (name rel-status))
                        (conj base-path :release_range)
                        (assoc entry-ref :release (:release entry))))

      (contains? ab-flags :pass_pow_k_regression)
      (conj (diagnostic :ablation/pass-pow-k-regression severity
                        (str "Skill regressed pass_pow_k (lift=" (:pass_pow_k_lift metrics) ")")
                        (conj base-path :details :with_skill :pass_pow_k)
                        (assoc entry-ref :pass_pow_k_lift (:pass_pow_k_lift metrics))))

      (contains? ab-flags :zero_pass_pow_k_lift)
      (conj (diagnostic :ablation/zero-pass-pow-k-lift severity
                        "Skill showed zero measured pass_pow_k lift"
                        (conj base-path :details :with_skill :pass_pow_k)
                        (assoc entry-ref :pass_pow_k_lift (:pass_pow_k_lift metrics))))

      (contains? ab-flags :insufficient_pass_pow_k_lift)
      (conj (diagnostic :ablation/insufficient-pass-pow-k-lift severity
                        (str "Skill pass_pow_k lift (" (:pass_pow_k_lift metrics)
                             ") is below configured minimum")
                        (conj base-path :details :with_skill :pass_pow_k)
                        (assoc entry-ref :pass_pow_k_lift (:pass_pow_k_lift metrics))))

      (contains? ab-flags :insufficient_trials)
      (conj (diagnostic :ablation/insufficient-trials severity
                        (str "Ablation trials_k (" (:trials_k metrics)
                             ") is below configured minimum")
                        (conj base-path :details :trials_k)
                        (assoc entry-ref :trials_k (:trials_k metrics))))

      (contains? ab-flags :excessive_token_delta)
      (conj (diagnostic :ablation/excessive-token-delta severity
                        (str "Ablation token_delta (" (:token_delta metrics)
                             ") exceeds configured maximum")
                        (conj base-path :details :token_delta)
                        (assoc entry-ref :token_delta (:token_delta metrics))))

      (contains? ab-flags :profile_mismatch)
      (conj (diagnostic :ablation/profile-mismatch severity
                        (str "Ablation entry profile " (pr-str (:profile metrics))
                             " does not match expected profile " (pr-str expected-profile))
                        (conj base-path :details :profile)
                        (assoc entry-ref :profile (:profile metrics)))))))

(defn- aggregate-summary
  [evaluated-ledgers warnings failures]
  (let [summaries (map :summary evaluated-ledgers)
        sum-key (fn [k] (reduce + 0 (map #(get % k 0) summaries)))]
    {:ledgers_checked (count evaluated-ledgers)
     :entries_total (sum-key :total)
     :confirmed (sum-key :confirmed)
     :changed (sum-key :changed)
     :inconclusive (sum-key :inconclusive)
     :expired (sum-key :expired)
     :hash_drifted (sum-key :hash_drifted)
     :hash_missing (sum-key :hash_missing)
     :regressed (sum-key :regressed)
     :zero_lift (sum-key :zero_lift)
     :insufficient_lift (sum-key :insufficient_lift)
     :insufficient_trials (sum-key :insufficient_trials)
     :excessive_token_delta (sum-key :excessive_token_delta)
     :negative_efficiency (sum-key :negative_efficiency)
     :profile_mismatch (sum-key :profile_mismatch)
     :release_triggered (sum-key :release_triggered)
     :warnings (count warnings)
     :failures (count failures)}))

(defn verify-ablation
  "Verifies zero, one, or more ablation observation `ledgers` strictly offline
  according to `ablation_policy` (`:warn` | `:strict` | `:off`).

  - `:off` — skips ablation gating and succeeds immediately.
  - `:warn` — emits structured warnings for missing, hash-stale, expired,
    changed, inconclusive, or low-lift ledgers without failing (`:passed? true`).
  - `:strict` — fails (`:passed? false`) on any missing, hash-stale, expired,
    changed, inconclusive, regressed, zero-lift, or threshold-violating ledger.

  Returns a `citena.result` envelope."
  ([ledgers]
   (verify-ablation ledgers {}))
  ([ledgers opts]
   (result/let-ok [policy (resolve-policy opts)
                   thresholds (resolve-thresholds opts)]
     (let [target-hashes (compute-target-hashes (assoc opts :skill-filename (:skill_filename thresholds)))]
       (if (= :off policy)
         (result/ok {:policy :off
                     :passed? true
                     :skipped? true
                     :status :skipped
                     :as_of (:as-of opts)
                     :target_hashes target-hashes
                     :target_release (:target-release opts)
                     :thresholds thresholds
                     :ledgers []
                     :warnings []
                     :failures []
                     :summary (aggregate-summary [] [] [])})
         (let [ledger-vec (cond
                            (nil? ledgers) []
                            (map? ledgers) [ledgers]
                            (sequential? ledgers) (vec ledgers)
                            :else [ledgers])
               severity (if (= :strict policy) :error :warning)]
           (if (empty? ledger-vec)
             (let [missing-diag (diagnostic :ablation/missing-ledger severity
                                            "No ablation observation ledger found for skill"
                                            [:ablation :ledgers] {})
                   warnings (if (= :warn policy) [missing-diag] [])
                   failures (if (= :strict policy) [missing-diag] [])
                   passed? (empty? failures)]
               (result/ok {:policy policy
                           :passed? passed?
                           :skipped? false
                           :status (cond
                                     (seq failures) :failed
                                     (seq warnings) :warn
                                     :else :passed)
                           :as_of (:as-of opts)
                           :target_hashes target-hashes
                           :target_release (:target-release opts)
                           :thresholds thresholds
                           :ledgers []
                           :warnings warnings
                           :failures failures
                           :summary (aggregate-summary [] warnings failures)}))
             (result/let-ok [evaluated
                             (result/collect
                              (map-indexed (fn [idx l]
                                             (result/map-error-path
                                              (evaluate-ledger l opts)
                                              [:ablation :ledgers idx]))
                                           ledger-vec))]
               (let [diags (into []
                                 (mapcat (fn [[idx eval-ledger]]
                                           (let [lid (:ledger_id eval-ledger)]
                                             (if (empty? (:entries eval-ledger))
                                               [(diagnostic :ablation/empty-ledger severity
                                                            "Ablation observation ledger has no entries"
                                                            [:ablation :ledgers idx :entries]
                                                            (medley/assoc-some {:ledger_index idx}
                                                                               :ledger_id lid))]
                                               (mapcat #(entry-diagnostics idx lid % severity
                                                                           (or (:profile opts) (:expected-profile opts)))
                                                       (:entries eval-ledger))))))
                                 (map-indexed vector evaluated))
                     warnings (if (= :warn policy) diags [])
                     failures (if (= :strict policy) diags [])
                     passed? (empty? failures)]
                 (result/ok {:policy policy
                             :passed? passed?
                             :skipped? false
                             :status (cond
                                       (seq failures) :failed
                                       (seq warnings) :warn
                                       :else :passed)
                             :as_of (:as-of opts)
                             :target_hashes target-hashes
                             :target_release (:target-release opts)
                             :thresholds thresholds
                             :ledgers evaluated
                             :warnings warnings
                             :failures failures
                             :summary (aggregate-summary evaluated warnings failures)}))))))))))

(defn- index-evaluated-entries
  [evaluated-ledgers]
  (reduce (fn [acc eval-ledger]
            (let [lid (:ledger_id eval-ledger)]
              (reduce (fn [m entry]
                        (let [eid (:id entry)
                              subj (:subject entry)]
                          (cond-> m
                            (and lid eid) (assoc [:by-ledger-and-id lid eid] entry)
                            eid (update [:by-id eid] #(or % entry))
                            (and lid subj) (update [:by-ledger-and-subject lid subj] #(or % entry))
                            subj (update [:by-subject subj] #(or % entry)))))
                      acc
                      (:entries eval-ledger))))
          {}
          evaluated-ledgers))

(defn- lookup-observation-entry
  [entry-idx node]
  (let [lid (:ledger_id node)
        eid (:entry_id node)
        subj (:subject node)]
    (or (when (and lid eid) (get entry-idx [:by-ledger-and-id lid eid]))
        (when eid (get entry-idx [:by-id eid]))
        (when (and lid subj) (get entry-idx [:by-ledger-and-subject lid subj]))
        (when subj (get entry-idx [:by-subject subj])))))

(defn summarize-observations
  "Surfaces executable observation parity across an IR document (or skill
  manifest) and evaluated observation ledgers:
  - `:observation_nodes` — status of each `:observation` IR leaf linked to its
    evaluated ledger entry (outcome, flags, `release_range`).
  - `:verification_status_counts` — 4-state breakdown (`:verified`, `:partial`,
    `:unverified`, `:unsupported`) across IR nodes.
  - `:release_ranges` — unified `release_range` (`:since`, `:changed_in`,
    `:differs_in`, `:fails_in`) evaluations across all ledger entries."
  [ir-or-manifest evaluated-ledgers]
  (let [flat-nodes (if (and (map? ir-or-manifest) (vector? (:nodes ir-or-manifest)))
                     (map :node (ir/flatten-nodes ir-or-manifest))
                     [])
        status-freqs (frequencies (keep :verification_status flat-nodes))
        status-counts (into (array-map)
                            (map (fn [k] [k (get status-freqs k 0)]))
                            verification-statuses)
        entry-idx (index-evaluated-entries evaluated-ledgers)
        obs-nodes (into []
                        (keep (fn [node]
                                (when (= :observation (:kind node))
                                  (let [matched (lookup-observation-entry entry-idx node)]
                                    (medley/assoc-some
                                     {:id (:id node)
                                      :verification_status (:verification_status node)
                                      :matched? (some? matched)}
                                     :ledger_id (:ledger_id node)
                                     :entry_id (:entry_id node)
                                     :subject (:subject node)
                                     :outcome (:outcome matched)
                                     :age_status (:age_status matched)
                                     :hash_status (:hash_status matched)
                                     :flags (:flags matched)
                                     :release (:release matched))))))
                        flat-nodes)
        release-ranges (into []
                             (for [eval-ledger evaluated-ledgers
                                   entry (:entries eval-ledger)
                                   :let [rel (:release entry)]
                                   :when (some? (:release_range rel))]
                               (medley/assoc-some
                                {:entry_index (:index entry)
                                 :status (:status rel)
                                 :triggered (:triggered rel)
                                 :release_range (:release_range rel)}
                                :ledger_id (:ledger_id eval-ledger)
                                :entry_id (:id entry)
                                :subject (:subject entry)
                                :target_release (:target_release rel))))]
    {:observation_nodes obs-nodes
     :verification_status_counts status-counts
     :release_ranges release-ranges}))
