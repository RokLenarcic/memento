(ns memento.caffeine
  "Caffeine cache implementation."
  {:author "Rok Lenarčič"}
  (:require [memento.base :as b])
  (:import (java.util.concurrent TimeUnit)
           (memento.base Durations CacheKey InvalidationTimeline$Invalidation)
           (com.github.benmanes.caffeine.cache Caffeine Weigher Ticker)
           (memento.caffeine CaffeineCache_ SecondaryIndex SpecialPromise Expiry)))

(defn create-expiry
  "Assumes variable expiry is needed. So either ttl or fade is a function."
  ([ttl fade ^Expiry cache-expiry]
   (create-expiry {} ttl fade cache-expiry))
  ([conf ttl fade ^Expiry cache-expiry]
   (let [read-default (some-> fade (Durations/nanos))
         write-default (Durations/nanos (or ttl fade [Long/MAX_VALUE :ns]))]
     (reify com.github.benmanes.caffeine.cache.Expiry
       (expireAfterCreate [this k v current-time]
         (if (instance? SpecialPromise v)
           Long/MAX_VALUE
           (.expireAfterUpdate this k v current-time Long/MAX_VALUE)))
       (expireAfterUpdate [this k v current-time current-duration]
         (if (instance? SpecialPromise v)
           Long/MAX_VALUE
           (if-let [ret (.ttl cache-expiry conf (.getArgs ^CacheKey k) (b/unwrap-meta v))]
             (Durations/nanos ret)
             (if-let [ret (.fade cache-expiry conf (.getArgs ^CacheKey k) (b/unwrap-meta v))]
               (Durations/nanos ret)
               write-default))))
       (expireAfterRead [this k v current-time current-duration]
         (if (instance? SpecialPromise v)
           current-duration
           ;; if fade is not specified, keep current validity (probably set by ttl)
           (if-let [ret (.fade cache-expiry conf (.getArgs ^CacheKey k) (b/unwrap-meta v))]
             (Durations/nanos ret)
             (or read-default current-duration))))))))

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
    ticker (.ticker (proxy [Ticker] [] (read [] (ticker))))))

(defn assoc-imm-val!
  "If cached value is a completable future with immediately available value, assoc it to transient."
  [transient-m k v xf]
  (let [cv (if (instance? SpecialPromise v)
             (.getNow ^SpecialPromise v)
             v)]
    (if (identical? cv b/absent)
      transient-m
      (assoc! transient-m k (xf cv)))))

(defmethod b/new-cache :memento.core/caffeine [conf]
  (CaffeineCache_.
    conf
    (conf->builder conf)
    (:memento.core/key-fn conf)
    (:memento.core/ret-fn conf)
    (:memento.core/ret-ex-fn conf)
    true))

(defmethod b/new-cache :memento.core/lite [conf]
  (CaffeineCache_.
    conf
    (conf->builder conf)
    (:memento.core/key-fn conf)
    (:memento.core/ret-fn conf)
    (:memento.core/ret-ex-fn conf)
    false))

(defmethod b/start-secondary-invalidation! :memento.core/caffeine [_ sec-ids]
  (.startInvalidation SecondaryIndex/INSTANCE sec-ids))

(defmethod b/finalize-invalidation! :memento.core/caffeine [_ _sec-ids ^InvalidationTimeline$Invalidation state invalidate?]
  (try
    (when invalidate?
      (.invalidate SecondaryIndex/INSTANCE state))
    (finally
      (.endInvalidation SecondaryIndex/INSTANCE state))))

(defn to-data [cache]
  (when (instance? CaffeineCache_ cache)
    (persistent!
      (reduce (fn [m [^CacheKey k v]]
                (assoc-imm-val! m [(.getId k) (.getArgs k)] v b/unwrap-meta))
              (transient {})
              (.rawMap ^CaffeineCache_ cache)))))

(defn load-data [cache data-map]
  (.loadData ^CaffeineCache_ cache data-map)
  cache)
