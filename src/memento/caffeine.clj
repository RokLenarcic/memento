(ns memento.caffeine
  "Caffeine cache implementation."
  {:author "Rok Lenarčič"}
  (:require [memento.base :as b])
  (:import (java.util.concurrent TimeUnit)
           (memento.base Durations CacheKey InvalidationTimeline$Invalidation)
           (com.github.benmanes.caffeine.cache Caffeine Weigher Ticker)
           (memento.caffeine CaffeineCache_ SecondaryIndex SpecialPromise Expiry VariableExpiry)))

(defn create-expiry
  "Creates a Caffeine variable Expiry delegating to a memento.caffeine.Expiry instance,
  falling back to cache-level ttl and fade defaults when nil is returned."
  ([ttl fade ^Expiry cache-expiry]
   (create-expiry {} ttl fade cache-expiry))
  ([conf ttl fade ^Expiry cache-expiry]
   (VariableExpiry. conf ttl fade cache-expiry)))

(defn ^Caffeine conf->builder
  "Creates and configures common parameters on the builder."
  [{:memento.core/keys [initial-capacity size< ttl fade]
    :memento.caffeine/keys [weight< removal-listener kv-weight soft-values ticker expiry]
    :as conf}]
  (cond-> (Caffeine/newBuilder)
    removal-listener (.removalListener (CaffeineCache_/listener removal-listener))
    initial-capacity (.initialCapacity initial-capacity)
    weight< (.maximumWeight weight<)
    size< (.maximumSize size<)
    kv-weight (.weigher
                (reify Weigher
                  (weigh [_this k v]
                    (if (instance? SpecialPromise v)
                      0
                      (int (kv-weight (.getId ^CacheKey k)
                                      (.getArgs ^CacheKey k)
                                      (b/unwrap-meta v)))))))
    soft-values (.softValues)
    expiry (.expireAfter (create-expiry conf ttl fade expiry))
    (and (not expiry) ttl) (.expireAfterWrite (Durations/nanos ttl) TimeUnit/NANOSECONDS)
    (and (not expiry) fade) (.expireAfterAccess (Durations/nanos fade) TimeUnit/NANOSECONDS)
    ticker (.ticker (reify Ticker (read [_] (long (ticker)))))))

(defmethod b/new-cache :memento.core/caffeine [conf]
  (CaffeineCache_. conf (conf->builder conf) true))

(defmethod b/new-cache :memento.core/lite [conf]
  (CaffeineCache_. conf (conf->builder conf) false))

(defmethod b/start-secondary-invalidation! :memento.core/caffeine [_ sec-ids]
  (.startInvalidation SecondaryIndex/INSTANCE sec-ids))

(defmethod b/finalize-invalidation! :memento.core/caffeine [_ _sec-ids ^InvalidationTimeline$Invalidation state invalidate?]
  (try
    (when invalidate?
      (.invalidate SecondaryIndex/INSTANCE state))
    (finally
      (.endInvalidation SecondaryIndex/INSTANCE state))))

(defn to-data
  "Export stored Caffeine values as a map keyed by [segment-id args], or by
   [segment-id args secondary-ids] when the entry has a set of secondary IDs.
   The format uses plain Clojure data; the serializer must support the IDs,
   arguments, and values in the cache.
   Entries under an active secondary-ID lockout are included until invalidated."
  [cache]
  (when (instance? CaffeineCache_ cache)
    (.toData ^CaffeineCache_ cache)))

(defn- load-into-caffeine! [^CaffeineCache_ cache data-map]
  (when (some? data-map)
    (when-not (instance? java.util.Map data-map)
      (throw (IllegalArgumentException. "load-data expects a map or nil")))
    (.loadData cache data-map))
  cache)

(defn load-data
  "Load a map of exported entries into a Caffeine or Lite cache and return the cache.
   Nil data is treated as empty. A no-op cache ignores the input.

   Keys must be lists of the form [segment-id args] or [segment-id args secondary-ids].
   Secondary IDs must be a Clojure or Java set and are indexed when the cache supports it.
   Malformed data throws IllegalArgumentException before any entries are written."
  [cache data-map]
  (cond
    (identical? cache b/no-cache) cache
    (instance? CaffeineCache_ cache) (load-into-caffeine! cache data-map)
    :else (throw (IllegalArgumentException. "load-data expects a Caffeine, Lite, or no-op cache"))))
