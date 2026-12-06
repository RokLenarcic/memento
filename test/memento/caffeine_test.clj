(ns memento.caffeine-test
  (:require [clojure.test :refer :all]
            [memento.base :as b]
            [memento.core :as m]
            [memento.config :as mc]
            [memento.caffeine :refer :all]
            [memento.caffeine.config :as mcc])
  (:import (com.github.benmanes.caffeine.cache RemovalCause)
           (java.util.concurrent Executor)
           (memento.base CacheKey Durations Segment)
           (memento.caffeine CaffeineCache_)))

(deftest cache-builder-options-test
  (testing "conf->builder configures Caffeine builder options"
    (are [expected props]
      (= expected (str (conf->builder props)))
      "Caffeine{initialCapacity=11}" {mc/initial-capacity 11}
      "Caffeine{maximumSize=29}" {mc/size< 29}
      "Caffeine{maximumWeight=30}" {mcc/weight< 30}
      "Caffeine{expireAfterWrite=35000000000ns}" {mc/ttl 35}
      "Caffeine{expireAfterWrite=2100000000000ns}" {mc/ttl [35 :m]}
      "Caffeine{expireAfterAccess=36000000000ns}" {mc/fade 36}
      "Caffeine{expireAfterAccess=36000000ns}" {mc/fade [36 :ms]}
      "Caffeine{valueStrength=soft}" {mcc/soft-values true}
      "Caffeine{initialCapacity=11, maximumWeight=30, expireAfterWrite=100000000000ns, expireAfterAccess=111000000000ns, valueStrength=soft}"
      {mc/initial-capacity 11
       mcc/weight< 30
       mc/ttl 100
       mc/fade 111
       mcc/soft-values true}))
  (testing "removal-listener receives [id key value RemovalCause] and skips SpecialPromise"
    (let [removals (atom [])
          done (promise)
          f (m/memo (fn [x] (* x 10))
                    {mc/type mc/caffeine
                     mc/id :rem-test
                     mcc/removal-listener (fn [id k v cause]
                                            (swap! removals conj [id k v cause])
                                            (deliver done true))})]
      (is (= 20 (f 2)))
      (m/memo-clear! f 2)
      (is (true? (deref done 5000 :timeout)))
      (is (= [[:rem-test '(2) 20 RemovalCause/EXPLICIT]] @removals))))
  (testing "ticker controls time-based eviction deterministically"
    (let [now (atom 0)
          f (m/memo identity {mc/type mc/caffeine
                              mc/fade [5 :s]
                              mcc/ticker #(deref now)})]
      (f :a)
      (swap! now + 3000000000)
      (f :a)
      (swap! now + 3000000000)
      (is (= {'(:a) :a} (m/as-map f)))
      (swap! now + 5000000001)
      (is (= {} (m/as-map f))))))

(deftest kv-weight-skips-special-promise-test
  (let [seen (atom [])
        f (m/memo (fn [x] {:content (str x)})
                  {mc/type mc/caffeine
                   mcc/weight< 100
                   mcc/kv-weight (fn [id k v]
                                   (swap! seen conj [k v])
                                   (count (:content v)))})]
    (is (= {:result {:content "hello"}
            :seen [['("hello") {:content "hello"}]]}
           {:result (f "hello")
            :seen @seen}))))

(deftest evicted-load-returns-without-retrying-test
  (testing "fixed TTL can expire a plain, indexed, or do-not-cache load before it finishes"
    (are [wrap-result] (let [now (atom 0)
                            calls (atom 0)
                            f (m/memo (fn []
                                        (when (> (swap! calls inc) 1)
                                          (throw (ex-info "Unexpected retry" {})))
                                        (reset! now 2)
                                        (wrap-result :value))
                                      {mc/type mc/caffeine mc/ttl [1 :ns] mcc/ticker #(deref now)})]
                        (= [:value 1 {}] [(f) @calls (m/as-map f)]))
      identity
      #(m/with-sec-id % ::expired-load)
      #(m/do-not-cache (m/with-sec-id % ::expired-load))))
  (testing "size-zero eviction runs synchronously and does not cause a retry"
    (let [builder (doto (conf->builder {mc/size< 0})
                    (.executor (reify Executor (execute [_ task] (.run ^Runnable task)))))
          cache (CaffeineCache_. builder nil nil nil)
          calls (atom 0)
          f (m/bind #(if (= 1 (swap! calls inc)) :value (throw (ex-info "Unexpected retry" {}))) {} cache)]
      (is (= [:value 1 {}] [(f) @calls (m/as-map f)])))))

(deftest joiner-receives-result-after-promise-expiry-test
  (let [now (atom 0)
        calls (atom 0)
        started (promise)
        release (promise)
        joiner-thread (promise)
        f (m/memo (fn []
                    (let [call (swap! calls inc)]
                      (when (= call 1)
                        (deliver started true)
                        @release)
                      call))
                  {mc/type mc/caffeine mc/ttl [1 :ns] mcc/ticker #(deref now)})
        loader (future (f))]
    (try
      (is (true? (deref started 5000 :timeout)))
      (let [joiner (future (deliver joiner-thread (Thread/currentThread)) (f))
            thread (deref joiner-thread 5000 nil)
            deadline (+ (System/nanoTime) 5000000000)
            awaiting? #(and thread (some (fn [^StackTraceElement frame]
                                           (and (= "memento.caffeine.SpecialPromise" (.getClassName frame))
                                                (= "await" (.getMethodName frame))))
                                         (.getStackTrace ^Thread thread)))]
        (while (and (not (awaiting?)) (< (System/nanoTime) deadline))
          (Thread/sleep 1))
        (is (some? (awaiting?)))
        (reset! now 2)
        (deliver release true)
        (is (= [1 1 1 {}] [(deref loader 5000 :timeout) (deref joiner 5000 :timeout) @calls (m/as-map f)])))
      (finally
        (deliver release true)))))

(deftest clear-retries-a-load-after-promise-expiry-test
  (doseq [clear-cache? [false true]]
    (testing (str "whole-cache clear after segment clear: " clear-cache?)
      (let [now (atom 0)
            calls (atom 0)
            started (promise)
            release (promise)
            f (m/memo (fn []
                        (let [call (swap! calls inc)]
                          (when (= call 1)
                            (deliver started true)
                            @release)
                          call))
                      {mc/type mc/caffeine mc/id ::expired-promise
                       mc/ttl [1 :ns] mcc/ticker #(deref now)})
            ^CaffeineCache_ cache (m/active-cache f)
            loader (future (f))]
        (try
          (is (true? (deref started 5000 :timeout)))
          (reset! now 2)
          (is (nil? (.get (.rawMap cache) (CacheKey. ::expired-promise nil))))
          (m/memo-clear! f)
          (when clear-cache?
            (m/memo-clear-cache! cache))
          (deliver release true)
          (is (= [2 2 2] [(deref loader 5000 :timeout) (f) @calls]))
          (finally
            (deliver release true)))))))

(deftest manual-write-supersedes-an-active-load-test
  (let [started (promise)
        release (promise)
        f (m/memo (fn [x]
                    (deliver started true)
                    @release
                    x)
                  {mc/type mc/caffeine})
        loader (future (f 1))]
    (try
      (is (true? (deref started 5000 :timeout)))
      (m/memo-add! f {[1] :replacement})
      (deliver release true)
      (is (= [:replacement {[1] :replacement}]
             [(deref loader 5000 :timeout) (m/as-map f)]))
      (finally
        (deliver release true)))))

(deftest data-loading-unloading
  (testing "Serializes"
    (let [c (m/memo identity {mc/type mc/caffeine mc/id "A"})]
      (c 1)
      (is (= (to-data (m/active-cache c)) {["A" '(1)] 1}))))
  (testing "Deserializes"
    (let [c (m/memo identity {mc/type mc/caffeine mc/id "A"})]
      (load-data (m/active-cache c) {["X" '(4)] 5})
      (is (= (b/as-map (m/active-cache c))
             {(CacheKey. "X" [4]) 5})))))

(deftest soft-values-test
  (let [calls (atom 0)
        f (m/memo (fn [x] (swap! calls inc) {:v x})
                  {mc/type mc/caffeine mcc/soft-values true})]
    (is (= {:first {:v 1} :second {:v 1} :calls 1}
           {:first (f 1) :second (f 1) :calls @calls}))
    (m/memo-clear! f 1)
    (is (= {:after-clear {:v 1} :calls 2}
           {:after-clear (f 1) :calls @calls}))))

(deftest segment-id-null-and-equiv-invalidation-test
  (let [cache (m/create {mc/type mc/caffeine})
        s-null (Segment. identity identity nil {})
        s-int (Segment. identity identity (int 7) {})
        s-long (Segment. identity identity (long 7) {})]
    (b/cached cache s-null '(1))
    (b/cached cache s-int '(2))
    (b/invalidate cache s-null)
    (is (= {:null-map {} :int-map {'(2) 2} :long-map {'(2) 2} :long-hit 2}
           {:null-map (b/as-map cache s-null)
            :int-map (b/as-map cache s-int)
            :long-map (b/as-map cache s-long)
            :long-hit (b/if-cached cache s-long '(2))}))
    (b/invalidate cache s-long)
    (is (= {} (b/as-map cache s-int)))))

(deftest segment-clear-rejects-an-overlapping-write-from-an-equivalent-id-test
  (let [cache (m/create {mc/type mc/caffeine})
        started (promise)
        release (promise)
        writer-segment (Segment. identity
                                 (fn [args]
                                   (deliver started true)
                                   @release
                                   args)
                                 (int 7) {})
        clear-segment (Segment. identity identity (long 7) {})
        writer (future (b/put-all cache writer-segment {'(1) :stale}) :done)]
    (try
      (is (true? (deref started 5000 :timeout)))
      (b/invalidate cache clear-segment)
      (deliver release true)
      (is (= [:done b/absent 1]
             [(deref writer 5000 :timeout)
              (b/if-cached cache writer-segment '(1))
              (b/cached cache clear-segment '(1))]))
      (finally
        (deliver release true)))))

(deftest durations-validation-test
  (are [expected input] (= expected (Durations/nanos input))
    0 0
    2000000000 2
    5000000 [5 :ms]
    120000000000 [2 :m]
    Long/MAX_VALUE [(bigint Long/MAX_VALUE) :ns]
    Long/MAX_VALUE [(biginteger Long/MAX_VALUE) :ns]
    Long/MAX_VALUE (bigint Long/MAX_VALUE))
  (are [expected input] (= expected (Durations/millis input))
    0 0
    2000 2
    5 [5 :ms]
    120000 [2 :m])
  (are [bad-input] (thrown? IllegalArgumentException (Durations/nanos bad-input))
    -1
    [-5 :s]
    9223372036854775808N
    18446744073709551616N
    -18446744073709551616N
    [(biginteger 18446744073709551616N) :ns]
    [(biginteger -18446744073709551616N) :ns]
    0.5
    [1.5 :s]
    1/2
    [5 :min]
    [5]
    [5 :s :extra]
    []
    nil
    "5s"))
