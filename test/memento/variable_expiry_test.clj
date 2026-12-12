(ns memento.variable-expiry-test
  "Comprehensive tests for Caffeine variable per-entry expiry.

   Variable expiry allows each cached entry to have its own TTL and/or fade
   duration, controlled by an implementation of the memento.caffeine.Expiry
   interface."
  (:require [clojure.test :refer :all]
            [memento.caffeine :as caffeine]
            [memento.core :as m]
            [memento.config :as mc]
            [memento.caffeine.config :as mcc])
  (:import (memento.base CacheKey)
           (memento.caffeine Expiry)))

(def inf
  "Base caffeine cache config with no size or time limits."
  {mc/type mc/caffeine})

(def ^:private ms 1000000)

(defn- with-ticker
  "Returns [now-atom conf] with a deterministic nanosecond ticker."
  [conf]
  (let [now (atom 0)]
    [now (assoc conf mcc/ticker #(deref now))]))

(defn- advance-ms! [now millis]
  (swap! now + (* millis ms)))

;; ---------------------------------------------------------------------------
;; Custom Expiry: TTL per entry
;; ---------------------------------------------------------------------------

(deftest custom-expiry-ttl-test
  (testing "Each entry gets a TTL equal to its value (in seconds)"
    (let [[now conf] (with-ticker
                       (assoc inf mcc/expiry
                              (reify Expiry
                                (ttl [_ _ _k v] v)
                                (fade [_ _ _k _v]))))
          c (m/memo identity conf)]
      (c 1)
      (c 2)
      (c 3)
      (advance-ms! now 1100)
      (is (= [{[2] 2 [3] 3} {[3] 3}]
             [(m/as-map c)
              (do (advance-ms! now 1000) (m/as-map c))])))))

;; ---------------------------------------------------------------------------
;; Custom Expiry: fade (access-based) per entry
;; ---------------------------------------------------------------------------

(deftest custom-expiry-fade-test
  (testing "Each entry gets a fade duration equal to its value (in seconds)"
    (let [[now conf] (with-ticker
                       (assoc inf mcc/expiry
                              (reify Expiry
                                (ttl [_ _ _k _v])
                                (fade [_ _ _k v] v))))
          c (m/memo identity conf)]
      (c 1)
      (c 2)
      (c 3)
      (advance-ms! now 1100)
      (is (= {'(2) 2 '(3) 3} (m/as-map c)))))

  (testing "Accessing an entry resets its fade timer"
    (let [[now conf] (with-ticker
                       (assoc inf mcc/expiry
                              (reify Expiry
                                (ttl [_ _ _k _v])
                                (fade [_ _ _k v] v))))
          c (m/memo identity conf)]
      (c 1)
      (c 2)
      (advance-ms! now 400)
      (c 1)
      (advance-ms! now 400)
      (c 1)
      (advance-ms! now 400)
      (is (= {'(1) 1 '(2) 2} (m/as-map c)))
      (advance-ms! now 2100)
      (is (= {} (m/as-map c))))))

;; ---------------------------------------------------------------------------
;; Duration format: vector [amount :unit] vs plain number
;; ---------------------------------------------------------------------------

(deftest duration-format-test
  (testing "Expiry can return durations in [amount :unit] vector format"
    (let [[now conf] (with-ticker
                       (assoc inf mcc/expiry
                              (reify Expiry
                                (ttl [_ _ _k v] [(* v 1000) :ms])
                                (fade [_ _ _k _v]))))
          c (m/memo identity conf)]
      (c 1)
      (c 2)
      (advance-ms! now 1100)
      (is (= {'(2) 2} (m/as-map c))))))

;; ---------------------------------------------------------------------------
;; Fallback to cache-level defaults when Expiry returns nil
;; ---------------------------------------------------------------------------

(deftest fallback-to-cache-defaults-test
  (testing "When Expiry.ttl returns nil, cache-level TTL is used"
    (let [[now conf] (with-ticker
                       (assoc inf
                              mc/ttl 2
                              mcc/expiry
                              (reify Expiry
                                (ttl [_ _ _k _v] nil)
                                (fade [_ _ _k _v]))))
          c (m/memo identity conf)]
      (c :a)
      (advance-ms! now 1100)
      (is (= {'(:a) :a} (m/as-map c)))
      (advance-ms! now 1100)
      (is (= {} (m/as-map c))))))

;; ---------------------------------------------------------------------------
;; Mixed: some entries get custom TTL, others fall back to default
;; ---------------------------------------------------------------------------

(deftest mixed-custom-and-default-expiry-test
  (testing "Entries returning nil from ttl() use cache-level default"
    (let [[now conf] (with-ticker
                       (assoc inf
                              mc/ttl 3
                              mcc/expiry
                              (reify Expiry
                                (ttl [_ _ _k v] (when (= v 1) 1))
                                (fade [_ _ _k _v]))))
          c (m/memo identity conf)]
      (c 1)
      (c 2)
      (c 3)
      (advance-ms! now 1100)
      (is (= {'(2) 2 '(3) 3} (m/as-map c)))
      (advance-ms! now 2100)
      (is (= {} (m/as-map c))))))

;; ---------------------------------------------------------------------------
;; meta-expiry: TTL from Clojure metadata on return values
;; ---------------------------------------------------------------------------

(deftest meta-expiry-ttl-test
  (testing "TTL is read from :memento.core/ttl metadata on the return value"
    (let [[now conf] (with-ticker (assoc inf mcc/expiry mcc/meta-expiry))
          c (m/memo (fn [x] (with-meta {:val x} {mc/ttl (inc x)})) conf)]
      (c 1)
      (c 2)
      (c 3)
      (advance-ms! now 1100)
      (is (= {'(1) {:val 1} '(2) {:val 2} '(3) {:val 3}} (m/as-map c)))
      (advance-ms! now 1100)
      (is (= {'(2) {:val 2} '(3) {:val 3}} (m/as-map c)))
      (advance-ms! now 1100)
      (is (= {'(3) {:val 3}} (m/as-map c))))))

;; ---------------------------------------------------------------------------
;; meta-expiry: fade from Clojure metadata
;; ---------------------------------------------------------------------------

(deftest meta-expiry-fade-test
  (testing "Fade is read from :memento.core/fade metadata on the return value"
    (let [[now conf] (with-ticker (assoc inf mcc/expiry mcc/meta-expiry))
          c (m/memo (fn [x] (with-meta {:val x} {mc/fade (inc x)})) conf)]
      (c 1)
      (c 2)
      (advance-ms! now 1100)
      (c 1)
      (advance-ms! now 1100)
      (is (= {'(1) {:val 1} '(2) {:val 2}} (m/as-map c)))
      (advance-ms! now 2100)
      (is (= {} (m/as-map c))))))

;; ---------------------------------------------------------------------------
;; meta-expiry: both TTL and fade on same entry
;; ---------------------------------------------------------------------------

(deftest meta-expiry-ttl-and-fade-test
  (testing "Entry with both TTL and fade in metadata: TTL controls write expiry, fade controls read expiry"
    (let [[now conf] (with-ticker (assoc inf mcc/expiry mcc/meta-expiry))
          c (m/memo (fn [x] (with-meta {:val x} {mc/ttl 6 mc/fade 2})) conf)]
      (c 1)
      (advance-ms! now 400)
      (c 1)
      (advance-ms! now 400)
      (is (= {'(1) {:val 1}} (m/as-map c)))
      (advance-ms! now 2100)
      (is (= {} (m/as-map c))))))

(deftest unread-entry-uses-custom-ttl-before-fade-test
  (are [cache-options value-meta]
      (let [[now conf] (with-ticker (merge inf {mcc/expiry mcc/meta-expiry} cache-options))
            f (m/memo #(with-meta {:value %} (assoc value-meta mc/ttl 10)) conf)]
        (f :unread)
        (advance-ms! now 3000)
        (let [before-ttl (m/as-map f)]
          (advance-ms! now 7500)
          (= [{[:unread] {:value :unread}} {}]
             [before-ttl (m/as-map f)])))
    {}          {mc/fade 2}
    {mc/fade 2} {}))

(deftest custom-fade-can-extend-past-custom-ttl-test
  (let [[now conf] (with-ticker (assoc inf mcc/expiry mcc/meta-expiry))
        f (m/memo (fn [_] (with-meta {:loaded-at @now} {mc/ttl 10 mc/fade 4})) conf)
        initial (f :entry)]
    ;; Move the deadline from 10s to 13s, beyond Caffeine's expiry update tolerance.
    (advance-ms! now 9000)
    (let [hit (f :entry)]
      (advance-ms! now 2500)
      (let [after-ttl (m/as-map f)]
        (advance-ms! now 1600)
        (is (= [initial {[:entry] initial} {}]
               [hit after-ttl (m/as-map f)]))))))

;; ---------------------------------------------------------------------------
;; meta-expiry: fallback for non-IObj values and IObj values without metadata
;; ---------------------------------------------------------------------------

(deftest meta-expiry-non-iobj-fallback-test
  (testing "When value doesn't support metadata, meta-expiry returns nil and cache default applies"
    (let [[now conf] (with-ticker (assoc inf mc/ttl 1 mcc/expiry mcc/meta-expiry))
          c (m/memo identity conf)]
      (c 42)
      (advance-ms! now 600)
      (is (= {'(42) 42} (m/as-map c)))
      (advance-ms! now 600)
      (is (= {} (m/as-map c))))))

(deftest meta-expiry-iobj-without-meta-test
  (testing "IObj values without metadata fall back to cache default without NPE or hanging"
    (let [[now conf] (with-ticker (assoc inf mc/ttl 1 mcc/expiry mcc/meta-expiry))
          c (m/memo identity conf)]
      (is (= [{:val 1} [1 2] #{1}]
             [(c {:val 1}) (c [1 2]) (c #{1})]))
      (advance-ms! now 500)
      (is (= {'({:val 1}) {:val 1} '([1 2]) [1 2] '(#{1}) #{1}}
             (m/as-map c)))
      (advance-ms! now 600)
      (is (= {} (m/as-map c))))))

(deftest expiry-receives-cache-conf-test
  (let [seen-confs (atom [])
        conf (assoc inf
                    ::custom-opt :yes
                    mcc/expiry
                    (reify Expiry
                      (ttl [_ c _k _v]
                        (swap! seen-confs conj (:memento.variable-expiry-test/custom-opt c))
                        10)
                      (fade [_ c _k _v]
                        (swap! seen-confs conj (:memento.variable-expiry-test/custom-opt c))
                        nil)))
        f (m/memo identity conf)]
    (f 1)
    (f 1)
    (is (= [:yes :yes] @seen-confs))))

(deftest expiry-exception-propagates-to-loader-and-joiner-test
  (testing "an exception from Expiry during replace propagates instead of infinite-looping, and joiners wait for completion"
    (let [boom (RuntimeException. "expiry failure")
          started (promise)
          release (promise)
          in-expiry (promise)
          release-expiry (promise)
          c (m/memo
             (fn [x]
               (deliver started true)
               @release
               (m/with-sec-id {:val x} [:expiry-err x]))
             (assoc inf mcc/expiry
                    (reify Expiry
                      (ttl [_ _ _k _v]
                        (deliver in-expiry true)
                        @release-expiry
                        (throw boom))
                      (fade [_ _ _k _v] nil))))
          loader (future (try (c 1) (catch Throwable t t)))]
      @started
      (let [joiner (future (try (c 1) (catch Throwable t t)))]
        (Thread/sleep 50)
        (deliver release true)
        @in-expiry
        ;; While replace() is still executing Expiry.ttl (after deliver()), joiner must stay parked.
        (is (= :waiting (deref joiner 100 :waiting)))
        (deliver release-expiry true)
        (is (= {:loader true :joiner true :map {}}
               {:loader (identical? boom (deref loader 5000 :timeout))
                :joiner (identical? boom (deref joiner 5000 :timeout))
                :map (m/as-map c)}))))))

;; ---------------------------------------------------------------------------
;; Interaction with do-not-cache
;; ---------------------------------------------------------------------------

(deftest variable-expiry-with-do-not-cache-test
  (testing "do-not-cache prevents caching even when variable expiry is configured"
    (let [call-count (atom 0)
          c (m/memo
             (fn [x]
               (swap! call-count inc)
               (if (odd? x)
                 (m/do-not-cache x)
                 x))
             (assoc inf mcc/expiry
                    (reify Expiry
                      (ttl [_ _ _k _v] 10)
                      (fade [_ _ _k _v]))))]
      (c 1)
      (c 2)
      (is (= {:entries {[2] 2} :odd [1 3] :even [2 3]}
             {:entries (m/as-map c)
              :odd [(c 1) @call-count]
              :even [(c 2) @call-count]})))))

;; ---------------------------------------------------------------------------
;; Interaction with secondary index (with-sec-id)
;; ---------------------------------------------------------------------------

(deftest variable-expiry-with-sec-id-test
  (testing "with-sec-id works alongside variable expiry for secondary-ID invalidation"
    (let [c (m/memo
              (fn [x]
                (m/with-sec-id {:val x} [:my-tag x]))
              {}
             (assoc inf mcc/expiry
                    (reify Expiry
                      (ttl [_ _ _k _v] 30)
                      (fade [_ _ _k _v]))))]
      (c 1)
      (c 2)
      (c 3)
      (is (= {'(1) {:val 1} '(2) {:val 2} '(3) {:val 3}}
             (m/as-map c)))
      (m/memo-clear-sec-id! [:my-tag 2])
      (is (= {'(1) {:val 1} '(3) {:val 3}}
             (m/as-map c))))))

;; ---------------------------------------------------------------------------
;; Expiry receives the correct key (args)
;; ---------------------------------------------------------------------------

(deftest expiry-receives-correct-args-test
  (testing "Expiry interface receives the function args as the key"
    (let [seen-keys (atom [])
          c (m/memo
             (fn [x y] (+ x y))
             (assoc inf mcc/expiry
                    (reify Expiry
                      (ttl [_ _ k _v]
                        (swap! seen-keys conj (vec k))
                        10)
                      (fade [_ _ _k _v]))))]
      (c 1 2)
      (c 3 4)
      (is (= [[1 2] [3 4]] @seen-keys)))))

;; ---------------------------------------------------------------------------
;; Expiry with key-fn transformation
;; ---------------------------------------------------------------------------

(deftest expiry-with-key-fn-test
  (testing "Expiry sees the transformed key when key-fn is used"
    (let [seen-keys (atom [])
          c (m/memo
             (fn [x] (* x x))
             (assoc inf
                    mc/key-fn (fn [args] [(first args)])
                    mcc/expiry
                    (reify Expiry
                      (ttl [_ _ k _v]
                        (swap! seen-keys conj (vec k))
                        10)
                      (fade [_ _ _k _v]))))]
      (c 5)
      (is (= [[5]] @seen-keys)))))

;; ---------------------------------------------------------------------------
;; Regression: reading an entry during its per-entry TTL should not reset
;; the expiry to the cache-level default
;; ---------------------------------------------------------------------------

(deftest read-during-ttl-does-not-reset-expiry-test
  (testing "Cache read during per-entry TTL window does not extend expiry to cache-level default"
    (let [call-count (atom 0)
          [now conf] (with-ticker
                       (assoc inf
                              mc/ttl [1 :h]
                              mcc/expiry
                              (reify Expiry
                                (ttl [_ _ _k v] (when (= v :short) [1 :s]))
                                (fade [_ _ _k _v]))))
          c (m/memo (fn [x] (swap! call-count inc) x) conf)]
      (c :short)
      (c :long)
      (advance-ms! now 500)
      (c :short)
      (advance-ms! now 700)
      (is (= {'(:long) :long} (m/as-map c)))
      (reset! call-count 0)
      (c :short)
      (is (= 1 @call-count)))))

(deftest read-during-per-entry-ttl-does-not-extend-to-cache-fade-test
  (testing "Reading an entry with a short per-entry TTL does not extend its expiry to a longer cache-level fade"
    (let [[now conf] (with-ticker
                       (assoc inf
                              mc/fade [60 :s]
                              mcc/expiry
                              (reify Expiry
                                (ttl [_ _ _k v] (when (= v :short) [1 :s]))
                                (fade [_ _ _k _v] nil))))
          c (m/memo identity conf)]
      (c :short)
      (c :default-fade)
      (advance-ms! now 500)
      (c :short)
      (advance-ms! now 700)
      (is (= {'(:default-fade) :default-fade} (m/as-map c))))))

(deftest combined-default-ttl-and-fade-write-expiry-test
  (testing "When both cache-level ttl and fade are configured with variable expiry, unread entries expire at min(ttl, fade)"
    (let [[now conf] (with-ticker
                       (assoc inf
                              mc/ttl [10 :s]
                              mc/fade [2 :s]
                              mcc/expiry
                              (reify Expiry
                                (ttl [_ _ _k _v] nil)
                                (fade [_ _ _k _v] nil))))
          c (m/memo identity conf)]
      (c :a)
      (advance-ms! now 1500)
      (is (= {'(:a) :a} (m/as-map c)))
      (advance-ms! now 2100)
       (is (= {} (m/as-map c))))))

(deftest reading-an-entry-with-default-fade-refreshes-its-expiry-test
  (let [defaults (reify Expiry
                   (ttl [_ _ _ _] nil)
                   (fade [_ _ _ _] nil))
        [now conf] (with-ticker (assoc inf mc/ttl [2 :s] mc/fade [5 :s] mcc/expiry defaults))
        calls (atom 0)
        c (m/memo (fn [_] (swap! calls inc)) conf)]
    (c :refreshed)
    (c :untouched)
    (advance-ms! now 1500)
    (is (= 1 (c :refreshed)))
    (advance-ms! now 1000)
    (is (= [{[:refreshed] 1} 2] [(m/as-map c) @calls]))
    (advance-ms! now 4100)
    (is (= {} (m/as-map c)))))

(deftest create-expiry-without-conf-test
  (let [seen (atom nil)
        expiry (caffeine/create-expiry [2 :s] [5 :s]
                                       (reify Expiry
                                         (ttl [_ conf args value]
                                           (reset! seen [conf args value])
                                           nil)
                                         (fade [_ _ _ _] nil)))]
    (is (= [2000000000 [{} [:key] :value]]
           [(.expireAfterCreate ^com.github.benmanes.caffeine.cache.Expiry expiry
                                (CacheKey. ::expiry [:key]) :value 0)
            @seen]))))

(deftest expiry-and-ret-ex-fn-both-throw-does-not-leak-value-to-joiner-test
  (testing "When replace() throws from Expiry after deliver() and ret-ex-fn also throws, joiners retry instead of observing the uncached value"
    (let [calls (atom 0)
          expiry-boom (RuntimeException. "expiry failure")
          ret-ex-boom (RuntimeException. "ret-ex failure")
          started (promise)
          release (promise)
          in-expiry (promise)
          release-expiry (promise)
          cache (m/create
                  (assoc inf
                         mc/ret-ex-fn (fn [_ _] (throw ret-ex-boom))
                         mcc/expiry
                         (reify Expiry
                           (ttl [_ _ _k v]
                             (if (= v :first)
                               (do (deliver in-expiry true)
                                   @release-expiry
                                   (throw expiry-boom))
                               [10 :s]))
                           (fade [_ _ _k _v] nil))))
          c (m/bind (fn [_]
                      (if (= 1 (swap! calls inc))
                        (do (deliver started true)
                            @release
                            :first)
                        :recovered))
                    {}
                    cache)
          loader (future (try (c 1) (catch Throwable t t)))]
      @started
      (let [joiner (future (c 1))]
        (Thread/sleep 50)
        (deliver release true)
        @in-expiry
        (deliver release-expiry true)
        (is (= {:loader-boom true :joiner :recovered :calls 2 :map {'(1) :recovered}}
               {:loader-boom (identical? ret-ex-boom (deref loader 5000 :timeout))
                :joiner (deref joiner 5000 :timeout)
                :calls @calls
                :map (m/as-map c)}))))))
