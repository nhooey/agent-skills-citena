#!/usr/bin/env bb
(ns check-citena-pin-parity
  "Verifies three-way pin parity for `io.github.nhooey/citena` across
  `flake.lock`, `deps.edn`, and `deps-lock.json`."
  (:require
   [babashka.cli :as cli]
   [cheshire.core :as json]
   [clojure.edn :as edn]
   [clojure.string :as string]))

(def ^:private cli-spec
  {:flake-lock {:default "flake.lock"
                :desc "Path to root flake.lock"}
   :deps-edn {:default "deps.edn"
              :desc "Path to deps.edn"}
   :deps-lock {:default "deps-lock.json"
               :desc "Path to deps-lock.json"}
   :input {:default "citena"
           :desc "Flake input name in flake.lock"}
   :lib {:default "io.github.nhooey/citena"
         :desc "Clojure library symbol in deps.edn and deps-lock.json"}})

(defn- non-blank-str?
  [v]
  (and (string? v) (not (string/blank? v))))

(defn- extract-flake-pin
  [flake-lock input-name]
  (let [root-name (get flake-lock "root" "root")
        node-ref (get-in flake-lock ["nodes" root-name "inputs" input-name])
        node-key (if (string? node-ref) node-ref nil)
        locked (when node-key
                 (get-in flake-lock ["nodes" node-key "locked"]))]
    {:rev (get locked "rev")
     :nar-hash (get locked "narHash")}))

(defn- extract-deps-lock-pin
  [deps-lock lib-name]
  (let [matches (filterv #(= lib-name (get % "lib"))
                         (get deps-lock "git-deps"))]
    {:count (count matches)
     :rev (get (first matches) "rev")
     :hash (get (first matches) "hash")}))

(defn validate-pins
  "Pure three-way pin validator returning a vector of human-readable error
  strings (empty when all pins match)."
  [{:keys [flake-lock deps-edn deps-lock input-name lib-name]}]
  (let [{flake-rev :rev flake-hash :nar-hash} (extract-flake-pin flake-lock input-name)
        deps-sha (get-in deps-edn [:deps (symbol lib-name) :git/sha])
        {lock-count :count lock-rev :rev lock-hash :hash} (extract-deps-lock-pin deps-lock lib-name)]
    (cond-> []
      (not (non-blank-str? flake-rev))
      (conj (str "Missing or blank rev for flake.lock input " (pr-str input-name)))

      (not (non-blank-str? flake-hash))
      (conj (str "Missing or blank narHash for flake.lock input " (pr-str input-name)))

      (not (non-blank-str? deps-sha))
      (conj (str "Missing or blank :git/sha for deps.edn lib " lib-name))

      (not= 1 lock-count)
      (conj (str "Expected exactly 1 git-deps entry for " lib-name
                 " in deps-lock.json, found " lock-count))

      (and (= 1 lock-count) (not (non-blank-str? lock-rev)))
      (conj (str "Missing or blank rev for " lib-name " in deps-lock.json"))

      (and (= 1 lock-count) (not (non-blank-str? lock-hash)))
      (conj (str "Missing or blank hash for " lib-name " in deps-lock.json"))

      (and (non-blank-str? flake-rev)
           (non-blank-str? deps-sha)
           (not= flake-rev deps-sha))
      (conj (str "Pin mismatch: flake.lock " input-name ".rev=" flake-rev
                 " != deps.edn " lib-name " :git/sha=" deps-sha))

      (and (non-blank-str? flake-rev)
           (= 1 lock-count)
           (non-blank-str? lock-rev)
           (not= flake-rev lock-rev))
      (conj (str "Pin mismatch: flake.lock " input-name ".rev=" flake-rev
                 " != deps-lock.json " lib-name " rev=" lock-rev))

      (and (non-blank-str? flake-hash)
           (= 1 lock-count)
           (non-blank-str? lock-hash)
           (not= flake-hash lock-hash))
      (conj (str "Hash mismatch: flake.lock " input-name ".narHash=" flake-hash
                 " != deps-lock.json " lib-name " hash=" lock-hash)))))

(defn -main
  [& args]
  (let [{:keys [flake-lock deps-edn deps-lock input lib]}
        (cli/parse-opts args {:spec cli-spec})
        errors (validate-pins
                {:flake-lock (json/parse-string (slurp flake-lock))
                 :deps-edn (edn/read-string (slurp deps-edn))
                 :deps-lock (json/parse-string (slurp deps-lock))
                 :input-name input
                 :lib-name lib})]
    (when (seq errors)
      (binding [*out* *err*]
        (doseq [err errors]
          (println err)))
      (System/exit 1))))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
