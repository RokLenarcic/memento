(ns memento.caffeine-test
  (:require [clojure.test :refer :all]
            [memento.base :as b]
            [memento.core :as m]
            [memento.config :as mc]
            [memento.caffeine :refer :all]
            [memento.caffeine.config :as mcc])
  (:import (com.github.benmanes.caffeine.cache RemovalCause)
           (memento.base CacheKey)))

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
