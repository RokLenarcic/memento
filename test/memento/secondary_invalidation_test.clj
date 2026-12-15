(ns memento.secondary-invalidation-test
  (:require [clojure.test :refer [deftest is testing]]
            [memento.core :as m]
            [memento.config :as mc]
            [memento.caffeine.config :as mcc]
            [memento.test-support :refer [await-load await-parked call-in-background]])
  (:import (java.lang Thread$State)
           (java.util.concurrent Semaphore)
           (memento.base InvalidationTimeline)
           (memento.caffeine Expiry)))

(def ^:private inf {mc/type mc/caffeine})

(defn- await-lockout [thread]
  (await-parked thread InvalidationTimeline "awaitQuiescent" Thread$State/TIMED_WAITING))

(deftest open-invalidation-window-does-not-spin-test
  (doseq [[label warm? invalidate? expected]
          [["a cold load waits instead of retrying" false true [2 2]]
           ["a cache hit waits without reloading" true true [2 2]]
           ["ending a window without invalidating preserves the entry" true false [1 1]]]]
    (testing label
      (let [calls (atom 0)
            f (m/memo #(m/with-sec-id (swap! calls inc) ::window) inf)]
        (when warm? (f))
        (let [finish! (m/start-invalidation! ::window)
              [thread result] (call-in-background f)]
          (try
            (is (= [true 1] [(await-lockout thread) @calls]))
            (finally (finish! invalidate?)))
          (is (= expected [(deref result 5000 :timeout) @calls])))))))

(deftest concurrent-joiners-wait-for-invalidation-without-redundant-loads-test
  (let [calls (atom 0)
        started (promise)
        release (promise)
        f (m/memo (fn [x]
                    (let [n (swap! calls inc)]
                      (when (= n 1)
                        (deliver started true)
                        @release)
                      (m/with-sec-id n [:window-joiners x])))
                  inf)
        results (m/with-invalidation [[:window-joiners 1]]
                  (let [[loader-thread loader] (call-in-background #(f 1))]
                    (try
                      (is (true? (deref started 5000 :timeout)))
                      (let [joiners (vec (repeatedly 4 #(call-in-background (fn [] (f 1)))))
                            threads (mapv first joiners)]
                        (is (every? await-load threads))
                        (deliver release true)
                        (is (= [true 1] [(every? await-lockout (conj threads loader-thread)) @calls]))
                        (into [loader] (map second) joiners))
                      (finally (deliver release true)))))]
    (is (= [[2 2 2 2 2] 2] [(mapv #(deref % 5000 :timeout) results) @calls]))))

(deftest open-window-does-not-block-unrelated-secondary-id-test
  (let [calls (atom 0)
        f (m/memo (fn [x] (m/with-sec-id (swap! calls inc) [:window-other x])) inf)]
    (m/with-invalidation [[:window-other 1]]
      (is (= {:result 1 :calls 1}
             {:result (deref (future (f 2)) 5000 :timeout)
              :calls @calls})))))

(deftest open-window-does-not-block-result-without-secondary-ids-test
  (let [f (m/memo (constantly :plain) inf)]
    (m/with-invalidation [[:window-plain 1]]
      (is (= :plain (deref (future (f 1)) 5000 :timeout))))))

(deftest entry-with-multiple-secondary-ids-waits-for-both-lockouts-test
  (let [calls (atom 0)
        f (m/memo #(-> (swap! calls inc)
                       (m/with-sec-id ::first-lockout)
                       (m/with-sec-id ::remaining-lockout))
                  inf)]
    (f)
    (let [finish! (m/start-invalidation! ::remaining-lockout)
          reader (try
                   (let [reader (m/with-invalidation [::first-lockout]
                                  (let [[thread reader] (call-in-background f)]
                                    (is (await-lockout thread))
                                    reader))]
                     (is (= [:waiting {} 1]
                            [(deref reader 100 :waiting) (m/as-map f) @calls]))
                     reader)
                   (finally (finish! false)))]
      (is (= [2 {nil 2} 2] [(deref reader 5000 :timeout) (m/as-map f) @calls])))))

(deftest secondary-clear-completed-during-load-discards-stale-result-test
  (let [started (promise)
        release (promise)
        calls (atom 0)
        c (m/memo (fn []
                    (let [n (swap! calls inc)]
                      (when (= n 1)
                        (deliver started true)
                        @release)
                      (m/with-sec-id n [:contained 1])))
                  inf)
        load (future (c))]
    (try
      (is (true? (deref started 5000 :timeout)))
      (m/memo-clear-sec-id! [:contained 1])
      (finally (deliver release true)))
    (is (= {:result 2 :calls 2 :map {nil 2}}
           {:result (deref load 5000 :timeout) :calls @calls :map (m/as-map c)}))))

(deftest secondary-clear-during-load-coordinates-across-caches-test
  (let [started (promise)
        release (promise)
        a-calls (atom 0)
        b-calls (atom 0)
        a (m/memo (fn []
                    (let [n (swap! a-calls inc)]
                      (when (= n 1)
                        (deliver started true)
                        @release)
                      (m/with-sec-id n [:zz 1])))
                  inf)
        b (m/memo (fn [] (m/with-sec-id (swap! b-calls inc) [:zz 1]))
                  inf)
        load (future (a))]
    (try
      (is (= [1 true] [(b) (deref started 5000 :timeout)]))
      (m/memo-clear-sec-id! [:zz 1])
      (finally (deliver release true)))
    (is (= {:a-load 2 :a-map {nil 2} :b-cleared {} :b-reload 2 :b-map {nil 2}}
           {:a-load (deref load 5000 :timeout)
            :a-map (m/as-map a)
            :b-cleared (m/as-map b)
            :b-reload (b)
            :b-map (m/as-map b)}))))

(deftest secondary-clear-rejects-load-after-segment-clear-test
  (let [started (promise)
        release (promise)
        calls (atom 0)
        c (m/memo (fn []
                    (let [n (swap! calls inc)]
                      (when (= n 2)
                        (deliver started true)
                        @release)
                      (m/with-sec-id n [:timeline-release 1])))
                  inf)]
    (is (= 1 (c)))
    ;; Any remaining index pointer has the old write epoch. The timeline rejects the new
    ;; load when its result reveals the invalidated ID.
    (m/memo-clear! c)
    (let [load (future (c))]
      (try
        (is (true? (deref started 5000 :timeout)))
        (m/memo-clear-sec-id! [:timeline-release 1])
        (finally (deliver release true)))
      (is (= {:result 3 :calls 3}
             {:result (deref load 5000 :timeout) :calls @calls})))))

(deftest timeline-only-retry-preserves-unrelated-interrupt-test
  (let [started (promise)
        release (Semaphore. 0)
        retry-interrupted? (atom nil)
        calls (atom 0)
        c (m/memo (fn []
                    (let [n (swap! calls inc)]
                      (if (= n 1)
                        (do
                          (deliver started true)
                          (.acquireUninterruptibly release))
                        (do
                          (reset! retry-interrupted? (.isInterrupted (Thread/currentThread)))
                          (Thread/interrupted)))
                      (m/with-sec-id n [:unrelated-interrupt 1])))
                  inf)
        [thread load] (call-in-background c)]
    (try
      (when (is (true? (deref started 5000 :timeout)))
        (m/memo-clear-sec-id! [:unrelated-interrupt 1])
        (.interrupt ^Thread @thread))
      (finally (.release release)))
    (is (= {:result 2 :retry-interrupted true}
           {:result (deref load 5000 :timeout) :retry-interrupted @retry-interrupted?}))))

(deftest secondary-invalidation-uses-clojure-equivalency-test
  (let [calls (atom 0)
        f (m/memo (fn [x] (m/with-sec-id [x (swap! calls inc)] [:equiv (int x)])) inf)]
    (is (= [1 1] (f 1)))
    ;; Invalidate with a Long inside a list (Clojure-equivalent to [:equiv (int 1)])
    (m/memo-clear-sec-id! (list :equiv (long 1)))
    (is (= {:cleared {} :reloaded [1 2]}
           {:cleared (m/as-map f) :reloaded (f 1)}))
    ;; Lockout with equivalent ID blocks concurrent reads until finished
    (let [result (m/with-invalidation [[:equiv (long 1)] :extra-1 :extra-2]
                   (let [[thread result] (call-in-background #(f 1))]
                     (is (await-lockout thread))
                     result))]
      (is (= [1 3] (deref result 5000 :timeout))))))

(deftest secondary-lockout-reader-is-interruptible-test
  (let [calls (atom 0)
        f (m/memo #(m/with-sec-id (swap! calls inc) ::interrupted-reader) inf)]
    (f)
    (let [finish! (m/start-invalidation! ::interrupted-reader)]
      (try
        (let [[thread reader] (call-in-background #(try (f) (catch InterruptedException _ :interrupted)))]
          (when (is (await-lockout thread))
            (.interrupt ^Thread @thread))
          (is (= :interrupted (deref reader 5000 :timeout))))
        (finally (finish! false))))
    (is (= [1 1 {nil 1}] [(f) @calls (m/as-map f)]))))

(deftest secondary-clear-cancels-the-indexed-promise-test
  (let [publishing (promise)
        release (promise)
        interrupted (promise)
        calls (atom 0)
        f (m/memo #(m/with-sec-id (swap! calls inc) ::indexed-promise)
                  (assoc inf mcc/weight< 100
                         mcc/kv-weight (fn [_ _ value]
                                         ;; Caffeine weighs the value after it is indexed,
                                         ;; but before it replaces the promise in the map.
                                         (when (= value 1)
                                           (deliver publishing true)
                                           (try
                                             @release
                                             (catch InterruptedException _ (deliver interrupted true))))
                                         1)))
        loader (future (f))]
    (try
      (is (true? (deref publishing 5000 :timeout)))
      (let [clear (future (m/memo-clear-sec-id! ::indexed-promise) :cleared)]
        (is (= [:cleared true 2 2 {nil 2}]
               [(deref clear 5000 :timeout) (deref interrupted 5000 :timeout)
                (deref loader 5000 :timeout) @calls (m/as-map f)])))
      (finally (deliver release true)))))

(deftest lookup-overlapping-completed-secondary-invalidation-never-returns-stale-entry-test
  (doseq [[mode timing invalidate? expected-result expected-calls expected-after]
          [[:read  :open-before true  :new  2 :new]
           [:probe :open-before true  :miss 1 :new]
           [:read  :contained   true  :new  2 :new]
           [:probe :contained   true  :miss 1 :new]
           [:read  :contained   false :old  1 :old]
           [:probe :contained   false :miss 1 :old]]]
    (testing (str (name mode) " with " (name timing) " invalidation (invalidate?=" invalidate? ")")
      (let [paused (promise)
            release (promise)
            pause? (atom false)
            calls (atom 0)
            data (atom :old)
            sec-id [::lookup-race mode timing invalidate?]
            expiry (reify Expiry
                     (ttl [_ _ _ _] 3600)
                     (fade [_ _ _ _]
                       (when (compare-and-set! pause? true false)
                         (deliver paused true)
                         (deref release 5000 nil))
                       nil))
            f (m/memo (fn []
                        (swap! calls inc)
                        (m/with-sec-id @data sec-id))
                      (assoc inf mcc/expiry expiry))]
        (is (= :old (f)))
        (let [open-finish! (when (= timing :open-before)
                             (m/start-invalidation! sec-id))]
          (try
            (reset! pause? true)
            (let [reader (future
                           (if (= mode :read)
                             (f)
                             (m/if-cached [v (f)] v :miss)))]
              (is (true? (deref paused 5000 :timeout)))
              (when invalidate?
                (reset! data :new))
              (if open-finish!
                (open-finish! invalidate?)
                (let [finish! (m/start-invalidation! sec-id)]
                  (finish! invalidate?)))
              (deliver release true)
              (is (= {:result expected-result
                      :calls-after-reader expected-calls
                      :next-call expected-after}
                     {:result (deref reader 5000 :timeout)
                      :calls-after-reader @calls
                      :next-call (f)})))
            (finally
              (deliver release true))))))))
