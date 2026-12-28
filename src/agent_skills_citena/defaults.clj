(ns agent-skills-citena.defaults
  "Loads shipped defaults from `resources/agent_skills_citena/defaults.yaml`
  via `citena.yaml`, validates sparse caller or project overrides against a
  closed Malli schema, and delegates core defaults to `citena.defaults`."
  (:require
   [citena.defaults :as citena-defaults]
   [citena.result :as result]
   [citena.yaml :as yaml]
   [clojure.java.io :as io]
   [malli.core :as m]
   [malli.error :as me]
   [malli.transform :as mt]
   [medley.core :as medley]))

(def ^:private defaults-resource "agent_skills_citena/defaults.yaml")

(def ^:private non-empty-string
  [:string {:min 1}])

(def ^:private pos-int-schema
  [:int {:min 1}])

(def ^:private fidelity-mode-enum
  [:enum "full" "cue" "omit" :full :cue :omit])

(def ^:private skill-projection-enum
  [:enum "omit" "rule_name" "agent_reason" :omit :rule_name :agent_reason])

(def ^:private ablation-policy-enum
  [:enum "warn" "strict" "off" :warn :strict :off])

(def ^:private profile-def-schema
  [:map {:closed true}
   [:description {:optional true} :string]
   [:default_mode {:optional true} fidelity-mode-enum]
   [:model_tier {:optional true} non-empty-string]])

(def ^:private config-schema
  "Compiled closed Malli schema mirroring
  `resources/agent_skills_citena/defaults.yaml`."
  (m/schema
   [:map {:closed true}
    [:ablation {:optional true}
     [:map {:closed true}
      [:max_age_days {:optional true} pos-int-schema]
      [:min_trials_k {:optional true} pos-int-schema]
      [:policy {:optional true} ablation-policy-enum]]]
    [:emit {:optional true}
     [:map {:closed true}
      [:handbook_filename {:optional true} non-empty-string]
      [:provenance_filename {:optional true} non-empty-string]
      [:rationale_filename {:optional true} non-empty-string]
      [:schemas_dir {:optional true} non-empty-string]
      [:skill_filename {:optional true} non-empty-string]]]
    [:linter {:optional true}
     [:map {:closed true}
      [:check_fragments_filename {:optional true} non-empty-string]
      [:default_skill_projection {:optional true} skill-projection-enum]
      [:output_dir {:optional true} non-empty-string]
      [:targets {:optional true} [:vector non-empty-string]]]]
    [:profiles {:optional true}
     [:map {:closed true}
      [:default_fidelity {:optional true} fidelity-mode-enum]
      [:definitions {:optional true} [:map-of :keyword profile-def-schema]]]]
    [:schema {:optional true}
     [:map {:closed true}
      [:definitions_path {:optional true} non-empty-string]
      [:draft {:optional true} non-empty-string]
      [:exported_schemas {:optional true} [:vector non-empty-string]]]]]))

(defn- normalize-key
  [k]
  (if (and (string? k) (pos? (count k)))
    (keyword k)
    k))

(def ^:private key-transformer
  "Normalizes valid non-empty string keys to keywords across `:map` and
  `:map-of` nodes without mutating enum string or keyword values."
  (mt/transformer
   (mt/key-transformer {:decode normalize-key})
   {:decoders {:map-of {:enter (fn [x] (if (map? x) (update-keys x normalize-key) x))}}}))

(defn validate-override
  "Validates and normalizes a sparse configuration override map against the
  closed `resources/agent_skills_citena/defaults.yaml` schema, rejecting
  unknown sections, unknown fields, and malformed values."
  [overrides]
  (cond
    (nil? overrides)
    (result/ok nil)

    (not (map? overrides))
    (result/err :defaults/invalid-override
                "Configuration overrides must be a map")

    :else
    (let [normalized (m/decode config-schema overrides key-transformer)]
      (if-let [explanation (m/explain config-schema normalized)]
        (let [with-msgs (me/with-error-messages explanation)]
          (result/errors
           (mapv (fn [{:keys [in type message]}]
                   (let [path (vec in)
                         unknown? (= ::m/extra-key type)]
                     (result/error (if unknown? :defaults/unknown-key :defaults/invalid-value)
                                   (if unknown?
                                     (str "Unknown configuration key " (pr-str path))
                                     (str "Invalid configuration value"
                                          (when (seq path) (str " at " (pr-str path)))
                                          ": " message))
                                   path)))
                 (:errors with-msgs))))
        (result/ok normalized)))))

(defn deep-merge
  "Recursively merges maps while replacing non-map values (including vectors)
  whole."
  [base override]
  (if (and (map? base) (map? override))
    (medley/deep-merge base override)
    override))

(defn load-defaults
  "Reads and parses `resources/agent_skills_citena/defaults.yaml` into a
  `citena.result`."
  []
  (if-let [url (io/resource defaults-resource)]
    (yaml/parse-string (slurp url :encoding "UTF-8") {:key-fn keyword})
    (result/err :defaults/missing-resource
                (str "Missing shipped defaults resource: " defaults-resource))))

(def ^:private cached-defaults
  (delay (load-defaults)))

(defn shipped-defaults
  "Returns the parsed shipped skill defaults result envelope (cached per
  process)."
  []
  @cached-defaults)

(defn resolve-config
  "Validates and merges sparse map `overrides` onto `base` (or shipped skill
  defaults when called with one argument), returning a `citena.result`."
  ([overrides]
   (result/bind (shipped-defaults) #(resolve-config % overrides)))
  ([base overrides]
   (result/bind (validate-override overrides)
                (fn [normalized]
                  (if (nil? normalized)
                    (result/ok base)
                    (result/ok (deep-merge base normalized)))))))

(defn citena-defaults
  "Delegates to `citena.defaults/shipped-defaults` for core citena defaults."
  []
  (citena-defaults/shipped-defaults))

(defn resolve-citena-config
  "Delegates to `citena.defaults/resolve-config` for core citena overrides."
  ([overrides]
   (citena-defaults/resolve-config overrides))
  ([base overrides]
   (citena-defaults/resolve-config base overrides)))

(defn section
  "Returns a top-level section map from shipped skill defaults, throwing if the
  bundled resource itself is invalid."
  [section-key]
  (let [res (shipped-defaults)]
    (if (result/ok? res)
      (get (:value res) section-key)
      (throw (ex-info "Invalid shipped skill defaults resource"
                      {:errors (:errors res)})))))
