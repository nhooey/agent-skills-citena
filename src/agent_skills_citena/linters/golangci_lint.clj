(ns agent-skills-citena.linters.golangci-lint
  "Pure golangci-lint v2 fragment merger and deterministic `.golangci.yaml`
  emitter."
  (:require
   [citena.result :as result]
   [citena.yaml :as yaml]))

(defn- key->str
  [k]
  (if (keyword? k) (name k) (str k)))

(defn- canonicalize-data
  [v]
  (cond
    (map? v)
    (into (sorted-map)
          (map (fn [[k val]] [(key->str k) (canonicalize-data val)]))
          v)

    (set? v)
    (vec (sort-by pr-str (map canonicalize-data v)))

    (sequential? v)
    (mapv canonicalize-data v)

    (keyword? v)
    (name v)

    :else v))

(defn- merge-recursive-map
  [base incoming path label]
  (reduce-kv
   (fn [acc k v]
     (let [ks (key->str k)
           cv (canonicalize-data v)]
       (if (contains? (:map acc) ks)
         (let [existing (get-in acc [:map ks])]
           (cond
             (= existing cv) acc

             (and (map? existing) (map? cv))
             (let [sub (merge-recursive-map {:map existing :errors []}
                                            cv
                                            (conj path ks)
                                            label)]
               (-> acc
                   (assoc-in [:map ks] (:map sub))
                   (update :errors into (:errors sub))))

             :else
             (update acc :errors conj
                     (result/error :linters/conflict
                                   (str "Conflicting golangci-lint " label " " (pr-str ks)
                                        ": " (pr-str existing) " vs " (pr-str cv))
                                   (conj path ks)))))
         (assoc-in acc [:map ks] cv))))
   base
   incoming))

(defn- merge-scalar-default
  [existing incoming]
  (cond
    (nil? incoming) {:value existing :error nil}
    (nil? existing) {:value incoming :error nil}
    (= existing incoming) {:value existing :error nil}
    :else
    {:value existing
     :error (result/error :linters/conflict
                          (str "Conflicting golangci-lint default: "
                               (pr-str existing) " vs " (pr-str incoming))
                          [:golangci-lint :default])}))

(defn- merge-rules
  [rules]
  (let [init {:default nil
              :enable #{}
              :disable #{}
              :settings (sorted-map)
              :exclusions-presets #{}
              :formatters-enable #{}
              :formatters-settings (sorted-map)
              :errors []}
        merged
        (reduce
         (fn [acc rule]
           (let [frag (:fragment rule)
                 def-val (some-> (:default frag) key->str)
                 def-res (merge-scalar-default (:default acc) def-val)
                 settings-res (merge-recursive-map {:map (:settings acc) :errors []}
                                                   (or (:settings frag) {})
                                                   [:golangci-lint :settings]
                                                   "setting")
                 fmt-settings-res (merge-recursive-map {:map (:formatters-settings acc) :errors []}
                                                       (or (:formatters_settings frag) {})
                                                       [:golangci-lint :formatters_settings]
                                                       "formatter setting")]
             (-> acc
                 (assoc :default (:value def-res))
                 (update :enable into (map key->str (or (:enable frag) [])))
                 (update :disable into (map key->str (or (:disable frag) [])))
                 (assoc :settings (:map settings-res))
                 (update :exclusions-presets into (map key->str (or (:exclusions_presets frag) [])))
                 (update :formatters-enable into (map key->str (or (:formatters_enable frag) [])))
                 (assoc :formatters-settings (:map fmt-settings-res))
                 (cond-> (:error def-res) (update :errors conj (:error def-res)))
                 (update :errors into (:errors settings-res))
                 (update :errors into (:errors fmt-settings-res)))))
         init
         rules)
        overlap (sort (filter (:disable merged) (:enable merged)))
        overlap-errs (mapv (fn [linter-name]
                             (result/error :linters/conflict
                                           (str "Conflicting golangci-lint linter " (pr-str linter-name)
                                                " present in both enable and disable")
                                           [:golangci-lint :linters linter-name]))
                           overlap)
        all-errs (into (:errors merged) overlap-errs)]
    (if (seq all-errs)
      (result/errors all-errs)
      (result/ok {:default (:default merged)
                  :enable (vec (sort (:enable merged)))
                  :disable (vec (sort (:disable merged)))
                  :settings (:settings merged)
                  :exclusions-presets (vec (sort (:exclusions-presets merged)))
                  :formatters-enable (vec (sort (:formatters-enable merged)))
                  :formatters-settings (:formatters-settings merged)}))))

(defn- build-config-map
  [{:keys [default enable disable settings exclusions-presets
           formatters-enable formatters-settings]}]
  (let [linters-map (cond-> (sorted-map)
                      (some? default) (assoc "default" default)
                      (seq enable) (assoc "enable" enable)
                      (seq disable) (assoc "disable" disable)
                      (seq exclusions-presets)
                      (assoc "exclusions" (sorted-map "presets" exclusions-presets))
                      (seq settings) (assoc "settings" settings))
        formatters-map (cond-> (sorted-map)
                         (seq formatters-enable) (assoc "enable" formatters-enable)
                         (seq formatters-settings) (assoc "settings" formatters-settings))]
    (cond-> (sorted-map "version" "2")
      (seq linters-map) (assoc "linters" linters-map)
      (seq formatters-map) (assoc "formatters" formatters-map))))

(defn emit-files
  "Merges active `:golangci-lint` `linter_rule` nodes deterministically and
  returns a `citena.result` holding `{\".golangci.yaml\" yaml-str}`."
  [rules _opts]
  (result/let-ok [merged (merge-rules rules)
                  yaml-str (yaml/emit-string (build-config-map merged))]
    (result/ok (sorted-map ".golangci.yaml" yaml-str))))

(def target-spec
  "Data-driven target registry specification for `:golangci-lint`."
  {:target :golangci-lint
   :emit emit-files})
