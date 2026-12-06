(ns memento.ns-scan
  "Scan loaded namespaces for vars that have meta that
  specifies a cache, and attach cache to those vars."
  {:author "Rok Lenarčič"}
  (:require [memento.config :as config]
            [memento.core :as core]))

(def default-blacklist [#"^clojure\." #"^nrepl\."])

(defn not-blacklisted?
  "Returns true if namespace is not blacklisted."
  [black-list n]
  (let [ns-str (str (ns-name n))]
    (not-any? #(re-find % ns-str) black-list)))

(defn memoize-if-configured
  "If var metadata contains :memento.core/type, :memento.core/cache, or
  :memento.core/tags, memoize the var using its metadata configuration.
  Returns the var or nil if not memoized."
  [v]
  (let [m (meta v)]
    (when (or (config/type m) (config/cache m) (config/tags m))
      (core/memo v)
      v)))

(defn vars
  [black-list]
  (for [n (all-ns)
        :when (not-blacklisted? black-list n)
        v (vals (ns-interns n))]
    v))

(defn attach-caches
  "Scans loaded namespaces and attaches new caches to all vars whose metadata
  contains :memento.core/type, :memento.core/cache, or :memento.core/tags.
  Returns coll of affected vars.

   Memento config keys at the root of var metadata are split into mount and cache
   configuration, and an optional :memento.core/cache key may supply an ICache
   instance or a cache-only configuration map. A configured Var with primitive
   type hints (long, double) is rejected with IllegalArgumentException.

  Note that ONLY the loaded namespaces are considered.

  You can specify a namespace black-list. It's a list of regexes,
  which are applied to namespace name with re-find (so you only need to match
  part of the name). The value defaults to default-blacklist, which
  blacklists clojure.* and nrepl.*"
  ([]
   (attach-caches default-blacklist))
  ([ns-black-list]
   (filterv
     memoize-if-configured
     (vars ns-black-list))))
