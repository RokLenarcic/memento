(ns memento.invalidation-timeline-test
  (:require [clojure.test :refer [are deftest is testing]])
  (:import (java.util HashSet List Set)
           (java.util.concurrent TimeUnit)
            (memento.base InvalidationClock InvalidationTimeline InvalidationTimeline$Operation)))

(defn- java-set [& values]
  (if (seq values) (HashSet. values) (HashSet.)))

(deftest foreign-epoch-only-advances-invalidation-clock-test
  (let [foreign-epoch (+ (InvalidationClock/current) 1000)]
    (InvalidationClock/foreignUpdate foreign-epoch)
    (let [advanced (InvalidationClock/current)]
      (InvalidationClock/foreignUpdate (dec foreign-epoch))
      (is (<= foreign-epoch advanced (InvalidationClock/current) (InvalidationClock/claimWriteEpoch))))))

(deftest invalid-quiescence-timeout-test
  (are [timeout] (thrown-with-msg? IllegalArgumentException #"must be positive"
                                   (InvalidationTimeline. timeout TimeUnit/NANOSECONDS))
    0
    -1))

(deftest invalidation-timeline-api-test
  (testing "detects invalidation active when an operation starts"
    (let [timeline (InvalidationTimeline.)
          invalidation (.startInvalidation timeline (List/of :a))
          operation (.startOperation timeline)]
      (is (.hasActiveInvalidation timeline (java-set :a)))
      (.endInvalidation timeline invalidation)
      (is (.invalidated timeline operation (java-set :a)))
      (is (not (.invalidated timeline operation (java-set :b))))))
  (testing "detects invalidation fully contained within an operation"
    (let [timeline (InvalidationTimeline.)
          operation (.startOperation timeline)
          invalidation (.startInvalidation timeline (List/of :a))]
       (.endInvalidation timeline invalidation)
       (is (.invalidated timeline operation (java-set :a)))
       (is (not (.hasActiveInvalidation timeline (java-set :a))))))
  (testing "tracks overlapping invalidations with counts"
    (let [timeline (InvalidationTimeline.)
          first-invalidation (.startInvalidation timeline (List/of :a))
          second-invalidation (.startInvalidation timeline (List/of :a))]
      (.endInvalidation timeline first-invalidation)
      (is (.hasActiveInvalidation timeline (java-set :a)))
      (.endInvalidation timeline second-invalidation)
      (is (not (.hasActiveInvalidation timeline (java-set :a))))))
   (testing "ignores empty invalidations"
     (are [ids] (let [timeline (InvalidationTimeline.)
                      operation (.startOperation timeline)
                      invalidation (.startInvalidation timeline ids)]
                  (.endInvalidation timeline invalidation)
                  (= [#{} true] [(.ids invalidation) (identical? operation (.startOperation timeline))]))
       nil
       (List/of)))
  (testing "matches identifiers using Clojure equivalency regardless of set sizes"
    (let [timeline (InvalidationTimeline.)
          op1 (.startOperation timeline)
          inv1 (.startInvalidation timeline (List/of [:u (int 1)] :other1 :other2))]
      (is (.hasActiveInvalidation timeline #{(list :u (long 1))}))
      (is (.hasActiveInvalidation timeline (java-set [:u (long 1)])))
      (.endInvalidation timeline inv1)
      ;; startedIds (size 3) > ids (size 1), both Clojure set and Java HashSet
      (is (.invalidated timeline op1 #{[:u (long 1)]}))
      (is (.invalidated timeline op1 (java-set (list :u (long 1))))))
    (let [timeline (InvalidationTimeline.)
          op2 (.startOperation timeline)
          inv2 (.startInvalidation timeline (List/of [:u (int 1)]))]
      (.endInvalidation timeline inv2)
      ;; startedIds (size 1) <= ids (size 3)
      (is (.invalidated timeline op2 #{(list :u (long 1)) :x :y}))
      (is (.invalidated timeline op2 (java-set [:u (long 1)] :x :y))))
    (let [timeline (InvalidationTimeline.)
          op3 (.startOperation timeline)
          inv-dup (.startInvalidation timeline [(int 1) (long 1)])]
      (.endInvalidation timeline inv-dup)
      (is (= {:dup-ids #{(long 1)}
              :dup-immutable true
              :dup-matched true}
             {:dup-ids (.ids inv-dup)
              :dup-immutable (try (.add ^Set (.ids inv-dup) :x) false (catch UnsupportedOperationException _ true))
              :dup-matched (.invalidated timeline op3 (java-set (long 1)))}))))
   (testing "does not invalidate disjoint IDs, regardless of the relative set sizes"
     (let [timeline (InvalidationTimeline.)
           operation (.startOperation timeline)
           invalidation (.startInvalidation timeline [:a :b])]
       (.endInvalidation timeline invalidation)
       (are [ids] (false? (.invalidated timeline operation ids))
         #{:x}
         #{:x :y :z}
         (java-set :x :y))))
   (testing "rejects ending the same invalidation twice without corrupting overlapping counts"
    (let [timeline (InvalidationTimeline.)
          older (.startInvalidation timeline (List/of :a))
          newer (.startInvalidation timeline (List/of :a))]
      (.endInvalidation timeline older)
      (is (thrown-with-msg? IllegalStateException #"already ended"
                            (.endInvalidation timeline older)))
      (is (.hasActiveInvalidation timeline (java-set :a)))
      (.endInvalidation timeline newer)
      (is (not (.hasActiveInvalidation timeline (java-set :a))))))
   (testing "rejects handles from another timeline"
    (let [first-timeline (InvalidationTimeline.)
          second-timeline (InvalidationTimeline.)
          operation (.startOperation first-timeline)
          invalidation (.startInvalidation first-timeline (List/of :a))]
      (is (thrown? IllegalArgumentException
                   (.invalidated second-timeline operation (java-set :a))))
      (is (thrown? IllegalArgumentException
                   (.endInvalidation second-timeline invalidation)))
       (.endInvalidation first-timeline invalidation)))
   (testing "ignores empty ID sets and rejects invalid handles"
     (let [timeline (InvalidationTimeline.)
           operation (.startOperation timeline)]
       (are [ids] (false? (.invalidated timeline operation ids))
         nil
         #{})
       (is (thrown-with-msg? IllegalArgumentException #"Operation belongs to a different timeline"
                             (.invalidated timeline (reify InvalidationTimeline$Operation) #{:id})))
       (is (thrown-with-msg? IllegalArgumentException #"Invalidation belongs to a different timeline"
                             (.endInvalidation timeline nil))))))

(deftest await-quiescent-test
  (testing "returns immediately when nothing is locked out"
    (let [timeline (InvalidationTimeline.)]
      (.awaitQuiescent timeline (java-set :a))
      (.awaitQuiescent timeline nil)
      (.awaitQuiescent timeline (java-set))))
  (testing "returns immediately for unrelated ids"
    (let [timeline (InvalidationTimeline.)
          invalidation (.startInvalidation timeline (List/of :a))]
      (.awaitQuiescent timeline (java-set :b))
      (.endInvalidation timeline invalidation)))
  (testing "blocks until the lockout ends"
    (let [timeline (InvalidationTimeline.)
          invalidation (.startInvalidation timeline (List/of :a))
          waiter (future (.awaitQuiescent timeline (java-set :a)) :released)]
      (is (= :timeout (deref waiter 200 :timeout)))
      (.endInvalidation timeline invalidation)
      (is (= :released (deref waiter 5000 :timeout)))))
  (testing "blocks until the last of several overlapping lockouts ends"
    (let [timeline (InvalidationTimeline.)
          older (.startInvalidation timeline (List/of :a))
          newer (.startInvalidation timeline (List/of :a))
          waiter (future (.awaitQuiescent timeline (java-set :a)) :released)]
      (.endInvalidation timeline newer)
      (is (= :timeout (deref waiter 200 :timeout)))
      (.endInvalidation timeline older)
      (is (= :released (deref waiter 5000 :timeout)))))
  (testing "a waiter can be interrupted"
    (let [timeline (InvalidationTimeline.)
          invalidation (.startInvalidation timeline (List/of :a))
          outcome (promise)
          waiter (Thread. ^Runnable
                          (fn []
                            (try
                              (.awaitQuiescent timeline (java-set :a))
                              (deliver outcome :released)
                              (catch InterruptedException _
                                (deliver outcome :interrupted)))))]
      (.start waiter)
      (Thread/sleep 100)
      (.interrupt waiter)
      (is (= :interrupted (deref outcome 5000 :timeout)))
      (.endInvalidation timeline invalidation)))
  (testing "times out with a diagnostic when a lockout remains open"
    (let [timeline (InvalidationTimeline. 20 TimeUnit/MILLISECONDS)
          invalidation (.startInvalidation timeline (List/of :a))]
      (is (thrown-with-msg? IllegalStateException
                            #"did not complete within 20 milliseconds.*leaked or waiting on its own lockout.*:a"
                            (.awaitQuiescent timeline (java-set :a))))
      (.endInvalidation timeline invalidation))))
