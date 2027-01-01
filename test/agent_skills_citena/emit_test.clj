(ns agent-skills-citena.emit-test
  (:require
   [agent-skills-citena.emit :as emit]
   [agent-skills-citena.schema :as schema]
   [cheshire.core :as json]
   [citena.result :as result]
   [citena.schema :as citena-schema]
   [citena.yaml :as yaml]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]))

(def ^:private secret-local-path "/Users/secret-dev/private/internal-style-notes.md")

(def ^:private hybrid-b-project
  {:sources
   {:schema_version 1
    :sources {"private-notes" {:witness {:witness_id "w-priv"
                                         :kind :local_file
                                         :path secret-local-path}
                               :path secret-local-path}}}
   :skill
   {:schema_version 1
    :frontmatter {:name "rust-and-python-hygiene"
                  :description "Enforce pure core, safe Rust error handling, and Ruff checks."
                  :tags ["rust" "python"]
                  :applies_to ["**/*.rs" "**/*.py"]}
    :profile_defs {"frontier" {:description "Frontier model" :default_mode :full}
                   "standard" {:description "Standard model" :default_mode :full}
                   "compact" {:description "Compact model" :default_mode :full}}
    :nodes
    [{:kind :section
      :id "error-handling"
      :title "Error Handling"
      :children
      [{:kind :prose
        :id "avoid-unwrap"
        :body "Return Result values instead of calling unwrap in production code."
        :cue "Prefer Result propagation over unwrap()."
        :profile_modes {"frontier" :cue
                        "standard" :full
                        "compact" :full}
        :reasons [{:audience :maintainer
                   :text (str "Derived from " secret-local-path " after outage.")}]
        :citations [{:source_id "private-notes"
                     :mode :cite}]}
       {:kind :prose
        :id "basic-borrow-checker"
        :body "Satisfy the borrow checker before cloning values."
        :model_absorbed true
        :reasons [{:audience :maintainer
                   :text "Absorbed into modern base models."}]}
       {:kind :prose
        :id "deprecated-panic"
        :body "Call panic!() on recoverable parse errors."
        :disposition :rejected
        :reasons [{:audience :maintainer
                   :text "Rejected in favor of typed Result errors."}]}
       {:kind :linter_rule
        :id "clippy-unwrap-used"
        :tool :clippy
        :rule_id "clippy.unwrap_used"
        :cost_class :fast
        :scope :package
        :autofix :none
        :skill_projection :agent_reason
        :reasons [{:audience :agent
                   :text "Avoid panicking on None or Err in library code."}
                  {:audience :maintainer
                   :text "Enforced by workspace clippy lint configuration."}]
        :fragment {:lints {"unwrap_used" :deny}
                   :config {:cognitive-complexity-threshold 25}}
        :traces_to ["avoid-unwrap"]}]}
     {:kind :section
      :id "auto-formatted-section"
      :title "Auto-Formatted Style"
      :children
      [{:kind :linter_rule
        :id "ruff-sim108"
        :tool :ruff
        :rule_id "ruff.sim108"
        :cost_class :fast
        :scope :file
        :autofix :safe
        :skill_projection :omit
        :universal_enforcement true
        :fragment {:select ["SIM108"]}}]}]}})

(defn- parse-frontmatter
  [skill-md]
  (let [[_ fm-yaml body] (re-matches #"(?s)^---\n(.*?)\n---\n?(.*)$" skill-md)]
    {:frontmatter (:value (yaml/parse-string fm-yaml {:key-fn keyword}))
     :body body}))

(deftest single-profile-emission-and-privacy-test
  (let [res1 (emit/emit-skill hybrid-b-project {:profile "frontier"})
        res2 (emit/emit-skill hybrid-b-project {:profile "frontier"})]
    (is (result/ok? res1) (pr-str res1))
    (testing "byte-identical determinism across repeated runs"
      (is (= (:value res1) (:value res2))))

    (let [files (:value res1)
          skill-md (get files "SKILL.md")
          citations-md (get files "CITATIONS.md")
          view-model-json (get files "view-model.json")
          handbook-md (get files "handbook.md")
          rationale-md (get files "rationale.md")
          provenance-yaml (get files "provenance.yaml")
          check-frags-yaml (get files "linters/check-fragments.yaml")]
      (testing "emits expected single-profile layout with CITATIONS.md, view-model.json, and norma v1.0 check-fragments.yaml"
        (is (= ["CITATIONS.md"
                "SKILL.md"
                "handbook.md"
                "linters/check-fragments.yaml"
                "provenance.yaml"
                "rationale.md"
                "view-model.json"]
               (vec (keys files)))))

      (testing "SKILL.md has valid canonical YAML 1.2 frontmatter, cue text, empty-heading collapse, and zero leaks"
        (let [{:keys [frontmatter body]} (parse-frontmatter skill-md)]
          (is (= "rust-and-python-hygiene" (:name frontmatter)))
          (is (= ["rust" "python"] (:tags frontmatter)))
          (is (string/includes? body "Prefer Result propagation over unwrap()."))
          (is (not (string/includes? body "Return Result values instead of calling unwrap")))
          (is (string/includes? body "Avoid panicking on None or Err in library code."))
          (is (not (string/includes? body "Auto-Formatted Style")))
          (is (not (string/includes? skill-md "ruff.sim108")))
          (is (not (string/includes? skill-md "clippy.unwrap_used")))
          (is (not (string/includes? skill-md "Enforced by workspace clippy")))
          (is (not (string/includes? skill-md "Satisfy the borrow checker")))
          (is (not (string/includes? skill-md "Call panic!()")))
          (is (not (string/includes? skill-md secret-local-path)))))

      (testing "handbook.md renders non-pruning complete view including model_absorbed and linter explanations"
        (is (string/includes? handbook-md "Return Result values instead of calling unwrap"))
        (is (string/includes? handbook-md "Satisfy the borrow checker"))
        (is (string/includes? handbook-md "clippy.unwrap_used"))
        (is (not (string/includes? handbook-md "Call panic!()")))
        (is (not (string/includes? handbook-md secret-local-path))))

      (testing "rationale.md includes Profile Coverage Matrix and redacts private paths"
        (is (string/includes? rationale-md "## Profile coverage matrix"))
        (is (string/includes? rationale-md "| `basic-borrow-checker` | full | omit (absorbed) | omit (absorbed) | omit (absorbed) | — |"))
        (is (not (string/includes? rationale-md secret-local-path))))

      (testing "view-model.json and CITATIONS.md validate, attach norma badges, and redact private paths"
        (let [parsed-vm (citena-schema/decode :citena/ViewModel (json/parse-string view-model-json))
              val-vm (citena-schema/validate :citena/ViewModel parsed-vm)
              items-by-id (into {} (map (juxt :id identity)) (:items parsed-vm))]
          (is (result/ok? val-vm) (pr-str val-vm))
          (is (string/ends-with? view-model-json "\n"))
          (is (not (string/includes? view-model-json secret-local-path)))
          (is (= :advisory (get-in items-by-id ["clippy-unwrap-used" :enforcement_badge :mode])))
          (is (= ["clippy.unwrap_used"] (get-in items-by-id ["clippy-unwrap-used" :enforcement_badge :rule_ids])))
          (is (= ["clippy"] (get-in items-by-id ["clippy-unwrap-used" :enforcement_badge :tools])))
          (is (= ["clippy.unwrap_used"] (get-in items-by-id ["avoid-unwrap" :enforcement_badge :rule_ids])))
          (is (= ["ruff.sim108"] (get-in items-by-id ["ruff-sim108" :enforcement_badge :rule_ids])))
          (is (string/includes? citations-md "# Citations — rust-and-python-hygiene"))
          (is (string/includes? citations-md "clippy.unwrap_used"))
          (is (string/includes? citations-md "ruff.sim108"))
          (is (not (string/includes? citations-md secret-local-path)))))

      (testing "provenance.yaml and check-fragments.yaml are valid YAML 1.2 and redacted"
        (is (string/includes? provenance-yaml "schema_version:"))
        (is (string/ends-with? provenance-yaml "\n"))
        (is (not (string/includes? provenance-yaml secret-local-path)))
        (let [cf (:value (yaml/parse-string check-frags-yaml))]
          (is (result/ok? (schema/validate-norma-check-fragments cf)))
          (is (= "1.0" (get cf "schema_version")))
          (is (= 2 (count (get cf "checks")))))))))

(deftest multi-profile-emission-and-divergence-guard-test
  (testing "emits SKILL.md (frontier) plus model-tiers/{standard,compact}.md alongside shared meta and check-fragments.yaml"
    (let [res1 (emit/emit-skill hybrid-b-project {:all-profiles true
                                                  :include-profile-metadata? true})
          res2 (emit/emit-skill hybrid-b-project {:all-profiles true
                                                  :include-profile-metadata? true})]
      (is (result/ok? res1) (pr-str res1))
      (is (= (:value res1) (:value res2)))
      (let [files (:value res1)]
        (is (contains? files "SKILL.md"))
        (is (contains? files "CITATIONS.md"))
        (is (contains? files "view-model.json"))
        (is (contains? files "model-tiers/standard.md"))
        (is (contains? files "model-tiers/compact.md"))
        (is (contains? files "handbook.md"))
        (is (contains? files "rationale.md"))
        (is (contains? files "provenance.yaml"))
        (is (contains? files "linters/check-fragments.yaml"))
        (let [frontier-md (get files "SKILL.md")
              compact-md (get files "model-tiers/compact.md")
              standard-md (get files "model-tiers/standard.md")]
          (is (= "frontier" (get-in (parse-frontmatter frontier-md) [:frontmatter :profile])))
          (is (string/starts-with? standard-md "<!-- tier: standard -->\n"))
          (is (string/starts-with? compact-md "<!-- tier: compact -->\n"))
          (is (string/includes? frontier-md "Prefer Result propagation over unwrap()."))
          (is (string/includes? compact-md "Return Result values instead of calling unwrap"))))))

  (testing "rejects unscoped profile-conditional linter_rule divergence in --all-profiles mode"
    (let [diverging (assoc-in hybrid-b-project
                              [:skill :nodes 1 :children 0 :profile_modes]
                              {"frontier" :omit
                               "standard" :full
                               "compact" :full})
          res (emit/emit-skill diverging {:all-profiles true})]
      (is (result/err? res))
      (is (= :emit/profile-conditional-linter-divergence (-> res :errors first :code))))))

(deftest enforcement-integration-in-emit-test
  (let [verified-enf {"schema_version" "1.0"
                      "targets" {}
                      "rule_summary" {"avoid-unwrap" {"highest_strength" "deterministic"
                                                      "enforced_buckets" ["in_loop"]
                                                      "advisory_buckets" []
                                                      "wiring_status" "verified"
                                                      "fail_policy" "fail_closed"
                                                      "has_non_bypassable_anchor" true
                                                      "capability_gaps" []
                                                      "bypass_surfaces" []}}
                      "capability_gaps" []
                      "bypass_surfaces" []}
        res (emit/emit-skill hybrid-b-project
                             {:profile "compact"
                              :enforcement verified-enf})]
    (is (result/ok? res) (pr-str res))
    (is (string/includes? (get-in res [:value "SKILL.md"])
                          "Prefer Result propagation over unwrap().")))

  (testing "fails closed on invalid enforcement map"
    (let [res (emit/emit-skill hybrid-b-project
                               {:profile "compact"
                                :enforcement {"avoid-unwrap" :enforced}})]
      (is (result/err? res)))))

(deftest skill-citation-leakage-guard-test
  (let [clean-project {:skill {:schema_version 1
                               :frontmatter {:name "clean-skill"
                                             :description "Clean skill for leakage tests."}
                               :profile_defs {"frontier" {:default_mode :full}
                                              "compact" {:default_mode :full}}
                               :nodes [{:kind :section
                                        :id "sec-1"
                                        :title "Rules"
                                        :children [{:kind :prose
                                                    :id "p-1"
                                                    :body "Prefer pure functions and match identifiers with `[^a-z]`.\n\n```regex\n[^0-9]+\n```"
                                                    :reasons [{:audience :maintainer
                                                               :text "Internal note referencing source_id: docs and sha256:0123456789abcdef."}]}
                                                   {:kind :prose
                                                    :id "p-rejected"
                                                    :disposition :rejected
                                                    :body "Rejected rule with source_id: legacy and [^1]."}]}]}}]
    (testing "passes on regex character classes in code and provenance tokens restricted to maintainer/rejected metadata"
      (let [res (emit/emit-skill clean-project {:all-profiles true})]
        (is (result/ok? res) (pr-str res))
        (is (empty? (emit/find-skill-citation-leakage (get-in res [:value "SKILL.md"]))))))

    (testing "fails closed with :emit/citation-leakage-in-skill on leaked provenance tokens in node bodies"
      (doseq [[label bad-body]
              [["inline footnote" "Prefer pure functions[^cit-1]."]
               ["footnote definition" "Prefer pure functions.\n\n[^1]: https://example.invalid/doc"]
               ["source_id tag" "See [source_id: docs-web] for details."]
               ["witness_id tag" "Backed by witness_id=w-docs-web."]
               ["sha256 digest" "Pinned at sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef."]
               ["anchor hash field" "Check quote_sha256 before editing."]
               ["Robust Links data-versionurl" "See <a href=\"https://example.invalid\" data-versionurl=\"https://archive.example.invalid\">docs</a>."]
               ["Robust Links data-versiondate" "See <a href=\"https://example.invalid\" data-versiondate=\"2026-04-01\">docs</a>."]]]
        (let [leaking (assoc-in clean-project [:skill :nodes 0 :children 0 :body] bad-body)
              res (emit/emit-skill leaking {:profile "frontier"})]
          (is (result/err? res) (str label " should fail closed"))
          (is (= :emit/citation-leakage-in-skill (-> res :errors first :code)) label))))

    (testing "fails closed when a custom :skill-transform injects provenance markup into SKILL.md"
      (let [res (emit/emit-skill
                 clean-project
                 {:profile "frontier"
                  :skill-transform (fn [md _ctx]
                                     (str md "\nSee <a data-versionurl=\"https://archive.example.invalid\">snap</a>.\n"))})]
        (is (result/err? res))
        (is (= :emit/citation-leakage-in-skill (-> res :errors first :code)))))))
