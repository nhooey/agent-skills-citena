(ns agent-skills-citena.ablation-test
  (:require
   [agent-skills-citena.ablation :as ablation]
   [citena.hash :as hash]
   [citena.result :as result]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]))

(def ^:private sample-skill-md
  "# Rust Safety\n\nReturn Result instead of calling unwrap in production code.\n")

(def ^:private sample-skill-sha
  (hash/sha256-string sample-skill-md))

(defn- make-ablation-entry
  [overrides]
  (merge {:id "ablation-frontier-1"
          :subject "ablation"
          :observed_at "2026-03-01T12:00:00Z"
          :outcome :confirmed
          :max_age_days 90
          :artifact_hashes {"SKILL.md" sample-skill-sha}
          :details {:profile "frontier"
                    :model_id "claude-opus-4-6"
                    :trials_k 5
                    :with_skill {:pass_at_k 1.0 :pass_pow_k 0.8}
                    :without_skill {:pass_at_k 0.6 :pass_pow_k 0.2}
                    :token_delta 320
                    :grader_kind :deterministic}}
         overrides))

(defn- make-ablation-ledger
  [entries]
  {:schema_version 1
   :ledger_id "ablation"
   :entries (vec entries)})

(deftest fresh-ablation-ledger-test
  (let [ledger (make-ablation-ledger [(make-ablation-entry {})])]
    (testing "passes cleanly against compiled SKILL.md bytes under warn and strict"
      (doseq [policy [:warn :strict]]
        (let [res (ablation/verify-ablation
                   [ledger]
                   {:ablation-policy policy
                    :compiled-skill sample-skill-md
                    :as-of "2026-03-15T12:00:00Z"
                    :profile "frontier"})]
          (is (result/ok? res) (pr-str res))
          (let [val (:value res)]
            (is (true? (:passed? val)))
            (is (= :passed (:status val)))
            (is (empty? (:warnings val)))
            (is (empty? (:failures val)))
            (is (= 1 (get-in val [:summary :confirmed])))
            (is (= 0 (get-in val [:summary :hash_drifted])))
            (is (= 0 (get-in val [:summary :expired])))))))

    (testing "accepts explicit :target-hashes directly"
      (let [res (ablation/verify-ablation
                 [ledger]
                 {:ablation-policy :strict
                  :target-hashes {"SKILL.md" sample-skill-sha}})]
        (is (result/ok? res))
        (is (true? (get-in res [:value :passed?])))
        (is (= :matched (get-in res [:value :ledgers 0 :entries 0 :hash_status])))))))

(deftest missing-ledger-and-policy-modes-test
  (testing "defaults to warn policy from defaults.yaml when missing"
    (let [res (ablation/verify-ablation [] {:compiled-skill sample-skill-md})]
      (is (result/ok? res))
      (let [val (:value res)]
        (is (= :warn (:policy val)))
        (is (true? (:passed? val)))
        (is (= :warn (:status val)))
        (is (= [:ablation/missing-ledger] (mapv :code (:warnings val))))
        (is (empty? (:failures val))))))

  (testing "fails under strict policy (or :strict-ablation? true) when missing"
    (doseq [opts [{:ablation-policy :strict}
                  {:strict-ablation? true}]]
      (let [res (ablation/verify-ablation [] opts)]
        (is (result/ok? res))
        (let [val (:value res)]
          (is (= :strict (:policy val)))
          (is (false? (:passed? val)))
          (is (= :failed (:status val)))
          (is (= [:ablation/missing-ledger] (mapv :code (:failures val))))))))

  (testing "skips gating completely under off policy"
    (let [res (ablation/verify-ablation [] {:ablation-policy :off})]
      (is (result/ok? res))
      (let [val (:value res)]
        (is (= :off (:policy val)))
        (is (true? (:passed? val)))
        (is (true? (:skipped? val)))
        (is (= :skipped (:status val)))
        (is (empty? (:warnings val)))
        (is (empty? (:failures val))))))

  (testing "rejects invalid ablation_policy values"
    (let [res (ablation/verify-ablation [] {:ablation-policy :bogus})]
      (is (result/err? res))
      (is (= :ablation/invalid-policy (-> res :errors first :code))))))

(deftest hash-drifted-and-outcome-states-test
  (let [drifted-skill "# Rust Safety\n\nModified body that changes SHA-256.\n"
        fresh-ledger (make-ablation-ledger [(make-ablation-entry {})])
        changed-ledger (make-ablation-ledger [(make-ablation-entry {:outcome :changed})])
        inconclusive-ledger (make-ablation-ledger [(make-ablation-entry {:outcome :inconclusive})])]
    (testing "flags hash-drifted SKILL.md as warning in warn mode and failure in strict mode"
      (let [warn-res (ablation/verify-ablation [fresh-ledger]
                                               {:ablation-policy :warn
                                                :compiled-skill drifted-skill})
            strict-res (ablation/verify-ablation [fresh-ledger]
                                                 {:ablation-policy :strict
                                                  :compiled-skill drifted-skill})]
        (is (result/ok? warn-res))
        (is (true? (get-in warn-res [:value :passed?])))
        (is (= [:ablation/hash-stale] (mapv :code (get-in warn-res [:value :warnings]))))
        (is (= 1 (get-in warn-res [:value :summary :hash_drifted])))

        (is (result/ok? strict-res))
        (is (false? (get-in strict-res [:value :passed?])))
        (is (= [:ablation/hash-stale] (mapv :code (get-in strict-res [:value :failures]))))))

    (testing "handles :changed and :inconclusive outcomes across warn and strict"
      (let [warn-changed (ablation/verify-ablation [changed-ledger]
                                                   {:ablation-policy :warn
                                                    :compiled-skill sample-skill-md})
            strict-changed (ablation/verify-ablation [changed-ledger]
                                                     {:ablation-policy :strict
                                                      :compiled-skill sample-skill-md})
            warn-inc (ablation/verify-ablation [inconclusive-ledger]
                                               {:ablation-policy :warn
                                                :compiled-skill sample-skill-md})
            strict-inc (ablation/verify-ablation [inconclusive-ledger]
                                                 {:ablation-policy :strict
                                                  :compiled-skill sample-skill-md})]
        (is (true? (get-in warn-changed [:value :passed?])))
        (is (= [:ablation/outcome-changed] (mapv :code (get-in warn-changed [:value :warnings]))))
        (is (false? (get-in strict-changed [:value :passed?])))
        (is (= [:ablation/outcome-changed] (mapv :code (get-in strict-changed [:value :failures]))))

        (is (true? (get-in warn-inc [:value :passed?])))
        (is (= [:ablation/outcome-inconclusive] (mapv :code (get-in warn-inc [:value :warnings]))))
        (is (false? (get-in strict-inc [:value :passed?])))
        (is (= [:ablation/outcome-inconclusive] (mapv :code (get-in strict-inc [:value :failures]))))))))

(deftest deterministic-clock-and-expiration-test
  (let [old-ledger (make-ablation-ledger
                    [(dissoc (make-ablation-entry {:observed_at "2020-01-01T00:00:00Z"})
                             :max_age_days)])]
    (testing "nil :as-of skips expiration deterministically without reading wall clock"
      (let [res (ablation/verify-ablation [old-ledger]
                                          {:ablation-policy :strict
                                           :compiled-skill sample-skill-md
                                           :as-of nil})]
        (is (result/ok? res))
        (is (true? (get-in res [:value :passed?])))
        (is (= :not_checked (get-in res [:value :ledgers 0 :entries 0 :age_status])))
        (is (false? (get-in res [:value :ledgers 0 :entries 0 :expired?])))))

    (testing "explicit :as-of triggers expiration using defaults.yaml max_age_days (90)"
      (let [fresh-res (ablation/verify-ablation [old-ledger]
                                                {:ablation-policy :strict
                                                 :compiled-skill sample-skill-md
                                                 :as-of "2020-03-15T00:00:00Z"})
            expired-res (ablation/verify-ablation [old-ledger]
                                                  {:ablation-policy :strict
                                                   :compiled-skill sample-skill-md
                                                   :as-of "2020-05-01T00:00:00Z"})]
        (is (result/ok? fresh-res))
        (is (true? (get-in fresh-res [:value :passed?])))
        (is (= :fresh (get-in fresh-res [:value :ledgers 0 :entries 0 :age_status])))

        (is (result/ok? expired-res))
        (is (false? (get-in expired-res [:value :passed?])))
        (is (= :expired (get-in expired-res [:value :ledgers 0 :entries 0 :age_status])))
        (is (= [:ablation/expired] (mapv :code (get-in expired-res [:value :failures]))))))

    (testing "rejects invalid ISO-8601 calendar dates in :as-of"
      (let [res (ablation/verify-ablation [old-ledger] {:as-of "2026-02-30"})]
        (is (result/err? res))
        (is (= :ledger/invalid-as-of (-> res :errors first :code)))))))

(deftest reliability-cost-and-schema-checks-test
  (testing "flags zero pass_pow_k lift"
    (let [zero-lift-ledger
          (make-ablation-ledger
           [(make-ablation-entry
             {:details {:profile "frontier"
                        :model_id "claude-opus-4-6"
                        :trials_k 5
                        :with_skill {:pass_at_k 0.8 :pass_pow_k 0.5}
                        :without_skill {:pass_at_k 0.8 :pass_pow_k 0.5}
                        :token_delta 250
                        :grader_kind :deterministic}})])
          strict-res (ablation/verify-ablation [zero-lift-ledger]
                                               {:ablation-policy :strict
                                                :compiled-skill sample-skill-md})]
      (is (result/ok? strict-res))
      (is (false? (get-in strict-res [:value :passed?])))
      (is (= 1 (get-in strict-res [:value :summary :zero_lift])))
      (is (= 1 (get-in strict-res [:value :summary :negative_efficiency])))
      (is (= [:ablation/zero-pass-pow-k-lift]
             (mapv :code (get-in strict-res [:value :failures]))))))

  (testing "flags pass_pow_k regression, low trials_k, excessive token_delta, and profile mismatch"
    (let [regressed-ledger
          (make-ablation-ledger
           [(make-ablation-entry
             {:details {:profile "small"
                        :model_id "claude-haiku-4-5"
                        :trials_k 3
                        :with_skill {:pass_at_k 0.6 :pass_pow_k 0.2}
                        :without_skill {:pass_at_k 0.8 :pass_pow_k 0.5}
                        :token_delta 4000
                        :grader_kind :rubric}})])
          strict-res (ablation/verify-ablation [regressed-ledger]
                                               {:ablation-policy :strict
                                                :compiled-skill sample-skill-md
                                                :max-token-delta 2000
                                                :profile "frontier"})]
      (is (result/ok? strict-res))
      (is (false? (get-in strict-res [:value :passed?])))
      (is (= #{:ablation/pass-pow-k-regression
               :ablation/insufficient-trials
               :ablation/excessive-token-delta
               :ablation/profile-mismatch}
             (set (map :code (get-in strict-res [:value :failures])))))))

  (testing "rejects invalid :details schema via schema/ledger-detail-schemas"
    (let [bad-ledger (make-ablation-ledger
                      [(make-ablation-entry {:details {:profile "frontier"
                                                       :unexpected_key true}})])
          res (ablation/verify-ablation [bad-ledger] {:ablation-policy :warn})]
      (is (result/err? res)))))

(deftest executable-observation-parity-test
  (let [obs-ledger (make-ablation-ledger
                    [(make-ablation-entry
                      {:id "obs-clippy"
                       :release_range {:since "1.70.0"
                                       :changed_in "1.80.0"
                                       :fails_in "1.90.0"}})])
        eval-res (ablation/evaluate-ledger obs-ledger
                                           {:compiled-skill sample-skill-md
                                            :target-release "1.82.0"})
        ir-doc {:schema_version 1
                :nodes [{:kind :observation
                         :id "clippy-obs-node"
                         :ledger_id "ablation"
                         :entry_id "obs-clippy"
                         :verification_status :verified
                         :body "Observed clippy behavior."}
                        {:kind :prose
                         :id "partial-node"
                         :verification_status :partial
                         :body "Partial claim."}
                        {:kind :prose
                         :id "unverified-node"
                         :verification_status :unverified
                         :body "Unverified claim."}
                        {:kind :prose
                         :id "unsupported-node"
                         :verification_status :unsupported
                         :body "Unsupported claim."}]}]
    (is (result/ok? eval-res))
    (let [summary (ablation/summarize-observations ir-doc [(:value eval-res)])]
      (is (= {:verified 1 :partial 1 :unverified 1 :unsupported 1}
             (:verification_status_counts summary)))
      (is (= 1 (count (:observation_nodes summary))))
      (is (true? (get-in summary [:observation_nodes 0 :matched?])))
      (is (= :confirmed (get-in summary [:observation_nodes 0 :outcome])))
      (is (= :changed (get-in summary [:observation_nodes 0 :release :status])))
      (is (= 1 (count (:release_ranges summary))))
      (is (= [:changed_in] (get-in summary [:release_ranges 0 :triggered]))))))

(defspec policy-gating-property 30
  (prop/for-all [policy (gen/elements [:warn :strict :off])
                 outcome (gen/elements [:confirmed :changed :inconclusive])]
                (let [ledger (make-ablation-ledger [(make-ablation-entry {:outcome outcome})])
                      res (ablation/verify-ablation [ledger]
                                                    {:ablation-policy policy
                                                     :compiled-skill sample-skill-md})]
                  (and (result/ok? res)
                       (case policy
                         :off (and (true? (get-in res [:value :passed?]))
                                   (true? (get-in res [:value :skipped?])))
                         :warn (true? (get-in res [:value :passed?]))
                         :strict (= (= :confirmed outcome)
                                    (get-in res [:value :passed?])))))))
