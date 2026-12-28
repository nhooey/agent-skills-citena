(ns agent-skills-citena.emit-test
  (:require
   [agent-skills-citena.emit :as emit]
   [agent-skills-citena.schema :as schema]
   [cheshire.core :as json]
   [citena.result :as result]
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
                   "small" {:description "Small model" :default_mode :full}
                   "legacy" {:description "Legacy model" :default_mode :full}}
    :hook_triggers [:clippy :ruff]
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
                        "small" :full
                        "legacy" :full}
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
        :target :clippy
        :rule "clippy::unwrap_used"
        :cost_class :fast
        :scope :project
        :autofixable false
        :skill_projection :agent_reason
        :reasons [{:audience :agent
                   :text "Avoid panicking on None or Err in library code."}
                  {:audience :maintainer
                   :text "Enforced by workspace clippy lint configuration."}]
        :fragment {:lint_levels {"unwrap_used" :deny}
                   :config {:cognitive-complexity-threshold 25}}
        :traces_to ["avoid-unwrap"]}]}
     {:kind :section
      :id "auto-formatted-section"
      :title "Auto-Formatted Style"
      :children
      [{:kind :linter_rule
        :id "ruff-sim108"
        :target :ruff
        :rule "SIM108"
        :cost_class :fast
        :scope :file
        :autofixable true
        :skill_projection :omit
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
          handbook-md (get files "handbook.md")
          rationale-md (get files "rationale.md")
          provenance-yaml (get files "provenance.yaml")
          check-frags-json (get files "linters/check-fragments.json")]
      (testing "emits expected single-profile layout"
        (is (= ["SKILL.md"
                "handbook.md"
                "linters/check-fragments.json"
                "linters/clippy-lints.toml"
                "linters/clippy.flags"
                "linters/clippy.toml"
                "linters/hook-triggers.json"
                "linters/ruff.toml"
                "provenance.yaml"
                "rationale.md"]
               (vec (keys files)))))

      (testing "SKILL.md has valid canonical YAML 1.2 frontmatter, cue text, empty-heading collapse, and zero leaks"
        (let [{:keys [frontmatter body]} (parse-frontmatter skill-md)]
          (is (= "rust-and-python-hygiene" (:name frontmatter)))
          (is (= ["rust" "python"] (:tags frontmatter)))
          (is (string/includes? body "Prefer Result propagation over unwrap()."))
          (is (not (string/includes? body "Return Result values instead of calling unwrap")))
          (is (string/includes? body "Avoid panicking on None or Err in library code."))
          ;; Empty section containing only :omit linter_rule collapsed cleanly.
          (is (not (string/includes? body "Auto-Formatted Style")))
          ;; Zero cryptic codes, maintainer reasons, model_absorbed, rejected, or private paths.
          (is (not (string/includes? skill-md "SIM108")))
          (is (not (string/includes? skill-md "clippy::unwrap_used")))
          (is (not (string/includes? skill-md "Enforced by workspace clippy")))
          (is (not (string/includes? skill-md "Satisfy the borrow checker")))
          (is (not (string/includes? skill-md "Call panic!()")))
          (is (not (string/includes? skill-md secret-local-path)))))

      (testing "handbook.md renders non-pruning complete view including model_absorbed and linter explanations"
        (is (string/includes? handbook-md "Return Result values instead of calling unwrap"))
        (is (string/includes? handbook-md "Satisfy the borrow checker"))
        (is (string/includes? handbook-md "clippy::unwrap_used"))
        (is (not (string/includes? handbook-md "Call panic!()")))
        (is (not (string/includes? handbook-md secret-local-path))))

      (testing "rationale.md includes Profile Coverage Matrix and redacts private paths"
        (is (string/includes? rationale-md "## Profile coverage matrix"))
        (is (string/includes? rationale-md "| `basic-borrow-checker` | full | omit (absorbed) | omit (absorbed) | omit (absorbed) | — |"))
        (is (not (string/includes? rationale-md secret-local-path))))

      (testing "provenance.yaml and check-fragments.json are valid YAML 1.2 / JSON and redacted"
        (is (string/includes? provenance-yaml "schema_version:"))
        (is (string/ends-with? provenance-yaml "\n"))
        (is (not (string/includes? provenance-yaml secret-local-path)))
        (let [cf (schema/decode :skill/CheckFragments (json/parse-string check-frags-json))]
          (is (result/ok? (schema/validate :skill/CheckFragments cf)))
          (is (= 2 (count (:fragments cf)))))))))

(deftest multi-profile-emission-and-divergence-guard-test
  (testing "emits profiles/<p>/SKILL.md alongside shared provenance, matrix rationale, handbook, and linters"
    (let [res1 (emit/emit-skill hybrid-b-project {:all-profiles true
                                                  :include-profile-metadata? true})
          res2 (emit/emit-skill hybrid-b-project {:all-profiles true
                                                  :include-profile-metadata? true})]
      (is (result/ok? res1) (pr-str res1))
      (is (= (:value res1) (:value res2)))
      (let [files (:value res1)]
        (is (not (contains? files "SKILL.md")))
        (is (contains? files "profiles/frontier/SKILL.md"))
        (is (contains? files "profiles/small/SKILL.md"))
        (is (contains? files "profiles/legacy/SKILL.md"))
        (is (contains? files "handbook.md"))
        (is (contains? files "rationale.md"))
        (is (contains? files "provenance.yaml"))
        (is (contains? files "linters/check-fragments.json"))
        (is (contains? files "linters/ruff.toml"))
        ;; Frontier uses cue; legacy uses full prose.
        (let [frontier-md (get files "profiles/frontier/SKILL.md")
              legacy-md (get files "profiles/legacy/SKILL.md")]
          (is (= "frontier" (get-in (parse-frontmatter frontier-md) [:frontmatter :profile])))
          (is (= "legacy" (get-in (parse-frontmatter legacy-md) [:frontmatter :profile])))
          (is (string/includes? frontier-md "Prefer Result propagation over unwrap()."))
          (is (string/includes? legacy-md "Return Result values instead of calling unwrap"))))))

  (testing "rejects unscoped profile-conditional linter_rule divergence in --all-profiles mode"
    (let [diverging (assoc-in hybrid-b-project
                              [:skill :nodes 1 :children 0 :profile_modes]
                              {"frontier" :omit
                               "small" :full
                               "legacy" :full})
          res (emit/emit-skill diverging {:all-profiles true})]
      (is (result/err? res))
      (is (= :emit/profile-conditional-linter-divergence (-> res :errors first :code))))))

(deftest enforcement-integration-in-emit-test
  (let [res (emit/emit-skill hybrid-b-project
                             {:profile "legacy"
                              :enforcement {"avoid-unwrap" :enforced}})]
    (is (result/ok? res) (pr-str res))
    ;; Inner-loop enforced rule auto-compresses to cue even on legacy profile.
    (is (string/includes? (get-in res [:value "SKILL.md"])
                          "Prefer Result propagation over unwrap()."))))
