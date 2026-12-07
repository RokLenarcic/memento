(ns memento.secondary-index-test
  (:require [clojure.test :refer :all]
            [memento.base :as b]
            [memento.core :as m]
            [memento.config :as mc])
  (:import (java.lang Thread$State)
           (java.lang.ref ReferenceQueue WeakReference)
           (memento.base EntryMeta InvalidationTimeline)
           (memento.caffeine SecondaryIndex SpecialPromise)))

(def inf {mc/type mc/caffeine})

(deftest secondary-index-eviction-test
  (testing "adding secondary IDs and do-not-cache preserves immutability"
    (let [base (m/with-sec-id 1 [:person 55])
          extra-sec (m/with-sec-id base [:account 6])
          no-cache (m/do-not-cache base)]
      (is (= {:base (EntryMeta/of 1 false #{[:person 55]})
              :extra (EntryMeta/of 1 false #{[:person 55] [:account 6]})
              :no-cache (EntryMeta/of 1 true #{[:person 55]})
              :chained (EntryMeta/of 1 true #{[:person 55] [:account 6]})}
             {:base base
              :extra extra-sec
              :no-cache no-cache
              :chained (-> 1 (m/with-sec-id [:person 55]) (m/with-sec-id [:account 6]) m/do-not-cache)}))))
  (testing "secondary-ID eviction"
    (let [f (m/memo (fn [x] (m/with-sec-id x [:entity x])) :tag inf)]
      (is (= {:initial {}
              :after-1 {[1] 1}
              :after-2 {[1] 1 [2] 2}
              :after-clear-1 {[2] 2}}
             {:initial (m/as-map f)
              :after-1 (do (f 1) (m/as-map f))
              :after-2 (do (f 2) (m/as-map f))
              :after-clear-1 (do (m/memo-clear-sec-id! [:entity 1]) (m/as-map f))})))))

(deftest lite-cache-ignores-secondary-ids-test
  (let [calls (atom 0)
        f (m/memo (fn [x] (m/with-sec-id [x (swap! calls inc)] [:entity x]))
                  {mc/type mc/lite})
        v1 (f 1)
        _ (m/memo-clear-sec-id! [:entity 1])
        v2 (f 1)
        _ (m/with-invalidation [[:entity 1]] nil)
        v3 (f 1)
        calls-before-clear @calls
        _ (m/memo-clear! f 1)
        v4 (f 1)]
    (is (= {:v1 [1 1] :v2 [1 1] :v3 [1 1] :calls-before-clear 1 :v4 [1 2]}
           {:v1 v1 :v2 v2 :v3 v3 :calls-before-clear calls-before-clear :v4 v4}))))

(deftest stale-secondary-index-does-not-remove-replaced-entry
  (let [f (m/memo (fn [x] (m/with-sec-id x :old)) :tag inf)]
    (is (= 1 (f 1)))
    (is (= f (m/memo-add! f {[1] (m/with-sec-id 10 :new)})))
    (is (= {:replaced 10
            :after-old {[1] 10}
            :after-new {}}
           {:replaced (f 1)
             :after-old (do (m/memo-clear-sec-id! :old) (m/as-map f))
             :after-new (do (m/memo-clear-sec-id! :new) (m/as-map f))}))))

(deftest replacement-remains-indexed-after-gc-test
  (let [f (m/memo (constantly :original) inf)
        queue (ReferenceQueue.)]
    (f 1)
    (m/memo-add! f {[1] (m/with-sec-id :replacement ::replacement)})
    ;; Wait for a collection after the replacement instead of guessing with a sleep.
    (let [marker (WeakReference. (Object.) queue)]
      (System/gc)
      (is (identical? marker (.remove queue 5000))))
    (is (= [:replacement :missing]
           [(f 1)
            (do (m/memo-clear-sec-id! ::replacement)
                (m/if-cached [value (f 1)] value :missing))]))))

(deftest batch-write-epochs-distinguish-collapsed-keys
  (let [f (m/memo identity (assoc inf mc/key-fn (constantly [])))]
    (m/memo-add! f (array-map [1] (m/with-sec-id :old :old)
                              [2] (m/with-sec-id :new :new)))
    (is (= {:initial :new
            :after-old :new
            :after-new {}}
           {:initial (f 1)
            :after-old (do (m/memo-clear-sec-id! :old) (f 1))
            :after-new (do (m/memo-clear-sec-id! :new) (m/as-map f))}))))

(deftest overlapping-secondary-invalidations-test
  (let [secondary-index SecondaryIndex/INSTANCE
        sec-ids #{[:entity 1]}
        older (.startInvalidation secondary-index sec-ids)
        newer (.startInvalidation secondary-index sec-ids)]
    (is (.hasActiveInvalidation secondary-index sec-ids))
    (.endInvalidation secondary-index older)
    (is (.hasActiveInvalidation secondary-index sec-ids))
    (.endInvalidation secondary-index newer)
    (is (= [false false false]
           [(.hasActiveInvalidation secondary-index sec-ids)
            (.hasActiveInvalidation secondary-index nil)
            (.hasActiveInvalidation secondary-index #{})])))
  (testing "older invalidation remains visible when a newer one finishes first"
    (let [secondary-index SecondaryIndex/INSTANCE
          sec-ids #{[:entity 1]}
          older (.startInvalidation secondary-index sec-ids)
          newer (.startInvalidation secondary-index sec-ids)]
      (.endInvalidation secondary-index newer)
      (is (.hasActiveInvalidation secondary-index sec-ids))
      (.endInvalidation secondary-index older)
      (is (not (.hasActiveInvalidation secondary-index sec-ids))))))

(deftest concurrent-secondary-invalidation-timeline-test
  (let [secondary-index SecondaryIndex/INSTANCE
        ids (mapv #(vector :concurrent-timeline %) (range 100))
        invalidations (doall (map deref
                                  (map #(future [% (.startInvalidation secondary-index [%])]) ids)))
        ended? (atom false)]
    (try
      (is (every? #(.hasActiveInvalidation secondary-index #{%}) ids))
      (dorun (map deref
                  (map (fn [[_ invalidation]]
                         (future (.endInvalidation secondary-index invalidation)))
                       invalidations)))
      (reset! ended? true)
      (is (not-any? #(.hasActiveInvalidation secondary-index #{%}) ids))
      (finally
        (when-not @ended?
          (run! (fn [[_ invalidation]]
                  (.endInvalidation secondary-index invalidation))
                invalidations))))))

(deftest secondary-invalidation-across-caches-test
  (testing "secondary-ID invalidation clears matching entries across cache instances"
    (let [calls-a (atom 0)
          calls-b (atom 0)
          a (m/memo (fn [] (m/with-sec-id (swap! calls-a inc) [:shared 1])) inf)
          b (m/memo (fn [] (m/with-sec-id (swap! calls-b inc) [:shared 1])) inf)]
      (is (= {:first [1 1] :maps [{nil 1} {nil 1}]}
             {:first [(a) (b)] :maps [(m/as-map a) (m/as-map b)]}))
      (m/memo-clear-sec-id! [:shared 1])
      (is (= {:cleared [{} {}]
              :reloaded [2 2]
              :maps [{nil 2} {nil 2}]}
             {:cleared [(m/as-map a) (m/as-map b)]
              :reloaded [(a) (b)]
              :maps [(m/as-map a) (m/as-map b)]})))))

(deftest secondary-invalidation-across-scoped-caches-test
  (let [calls (atom 0)
        root-cache (m/create inf)
        scoped-a (m/create inf)
        scoped-b (m/create inf)
        f (m/bind (fn [] (m/with-sec-id (swap! calls inc) [:user 1]))
                  {mc/tags :scoped}
                  root-cache)
        ready-a (promise)
        ready-b (promise)
        release (promise)
        run-in-scope (fn [cache ready]
                       (future
                         (m/with-caches :scoped (constantly cache)
                           (f)
                           (deliver ready true)
                           @release
                           (f))))]
    (is (= 1 (f)))
    (let [result-a (run-in-scope scoped-a ready-a)
          result-b (run-in-scope scoped-b ready-b)]
      @ready-a
      @ready-b
      (is (= 3 @calls))
      (m/memo-clear-sec-id! [:user 1])
      (is (= [{} {} {}]
             [(b/as-map root-cache) (b/as-map scoped-a) (b/as-map scoped-b)]))
      (deliver release true)
      (is (= {:a-num true :b-num true :calls-after-scopes 5 :root-num true :calls-after-root 6}
             {:a-num (number? @result-a)
              :b-num (number? @result-b)
              :calls-after-scopes @calls
              :root-num (number? (f))
              :calls-after-root @calls})))))

(deftest secondary-index-does-not-require-mount-tag-test
  (let [sec-id :unmounted-secondary-key
        cache (m/create inf)
        seed (m/bind (fn [] (m/with-sec-id :stale sec-id)) {} cache)]
    (seed)
    (is (= 1 (count (b/as-map cache))))
    (m/memo-clear-sec-id! sec-id)
    (is (empty? (b/as-map cache)))))

(deftest public-invalidation-lifecycle-test
  (let [cache (m/create inf)
        f (m/bind (fn [value] (m/with-sec-id value [:lifecycle value])) {} cache)]
    (f 1)
    (let [finish! (m/start-invalidation! [:lifecycle 1])]
      (is (= 1 (count (b/as-map cache))))
      (finish! true)
      (is (empty? (b/as-map cache)))
      (is (thrown-with-msg? IllegalStateException #"already completed"
                            (finish! true))))))

(defn- call-in-background [f]
  (let [thread (promise)]
    [thread (future (deliver thread (Thread/currentThread)) (f))]))

(defn- await-parked [thread-promise ^Class owner method state]
  (let [^Thread thread (deref thread-promise 5000 nil)
        class-name (.getName owner)
        deadline (+ (System/nanoTime) 5000000000)]
    (when thread
      (loop []
        (cond
          (and (= state (.getState thread))
               (some (fn [^StackTraceElement frame]
                       (and (= class-name (.getClassName frame))
                            (= method (.getMethodName frame))))
                     (.getStackTrace thread))) true
          (< (System/nanoTime) deadline) (do (Thread/sleep 1) (recur))
          :else false)))))

(defn- await-lockout [thread]
  (await-parked thread InvalidationTimeline "awaitQuiescent" Thread$State/TIMED_WAITING))

(defn- await-load [thread]
  (await-parked thread SpecialPromise "await" Thread$State/WAITING))

(deftest open-invalidation-window-does-not-spin-test
  (doseq [[label warm? invalidate?] [["a cold load waits instead of retrying" false true]
                                    ["a cache hit waits without reloading" true true]
                                    ["ending a window without invalidating preserves the entry" true false]]]
    (testing label
      (let [calls (atom 0)
            f (m/memo #(m/with-sec-id (swap! calls inc) ::window) inf)]
        (when warm? (f))
        (let [finish! (m/start-invalidation! ::window)
              [thread result] (call-in-background f)
              expected (if invalidate? 2 1)]
          (try
            (is (= [true 1] [(await-lockout thread) @calls]))
            (finally (finish! invalidate?)))
          (is (= [expected expected] [(deref result 5000 :timeout) @calls]))))))
  (testing "concurrent joiners on a cold load during an open window park without triggering redundant loads"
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
                        (finally
                          (deliver release true)))))]
      (is (= [[2 2 2 2 2] 2] [(mapv #(deref % 5000 :timeout) results) @calls]))))
  (testing "an unrelated secondary ID is not locked out"
    (let [calls (atom 0)
          f (m/memo (fn [x] (m/with-sec-id (swap! calls inc) [:window-other x])) inf)
          finish! (m/start-invalidation! [:window-other 1])]
      (is (= {:result 1 :calls 1}
             {:result (deref (future (f 2)) 5000 :timeout)
              :calls @calls}))
      (finish! true)))
  (testing "a load whose result carries no secondary IDs is never locked out"
    (let [f (m/memo (fn [_] :plain) inf)
          finish! (m/start-invalidation! [:window-plain 1])]
      (is (= :plain (deref (future (f 1)) 5000 :timeout)))
      (finish! true))))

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

(deftest with-invalidation-test
  (let [cache (m/create inf)
        f (m/bind (fn [value] (m/with-sec-id value [:with-invalidation value])) {} cache)]
    (f 1)
    (m/with-invalidation [[:with-invalidation 1]]
      :updated)
    (is (empty? (b/as-map cache)))
    (f 1)
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"write failed"
                          (m/with-invalidation [[:with-invalidation 1]]
                            (throw (ex-info "write failed" {})))))
    (is (= 1 (count (b/as-map cache)))))
  (testing "accepts seqable IDs and treats a leading map as part of the body"
    (let [id ::array-id
          f (m/memo #(m/with-sec-id :cached id) inf)]
      (f)
      (is (= [:updated {}]
             [(m/with-invalidation (object-array [id])
                {:pre [false]}
                :updated)
              (m/as-map f)]))))
  (testing "body failure remains primary when aborting the lockout also fails"
    (are [same-failure?]
      (let [failure (ex-info "write failed" {})
            cleanup (if same-failure? failure (ex-info "abort failed" {}))
            completions (atom [])]
        (with-redefs [b/start-secondary-invalidation-all!
                      (fn [ids]
                        (fn [invalidate?]
                          (swap! completions conj [ids invalidate?])
                          (throw cleanup)))]
          (let [caught (try
                         (m/with-invalidation [::cleanup] (throw failure))
                         (catch Throwable t t))]
            (= [true (if same-failure? [] [cleanup]) [[[::cleanup] false]]]
               [(identical? failure caught) (vec (.getSuppressed ^Throwable caught)) @completions]))))
      true
      false)))

(deftest secondary-invalidation-dispatch-test
  (let [events (atom [])
        ids [[:dispatch 1]]
        first-type ::first-invalidator
        second-type ::second-invalidator]
    (try
      (.addMethod ^clojure.lang.MultiFn b/start-secondary-invalidation! first-type
                  (fn [_ actual-ids]
                    (swap! events conj [:start first-type actual-ids])
                    :first-started))
      (.addMethod ^clojure.lang.MultiFn b/start-secondary-invalidation! second-type
                  (fn [_ actual-ids]
                    (swap! events conj [:start second-type actual-ids])
                    :second-started))
      (.addMethod ^clojure.lang.MultiFn b/finalize-invalidation! first-type
                  (fn [_ actual-ids state invalidate?]
                    (swap! events conj [:finalize first-type actual-ids state invalidate?])
                    (throw (ex-info "first backend failed" {}))))
       (.addMethod ^clojure.lang.MultiFn b/finalize-invalidation! second-type
                   (fn [_ actual-ids state invalidate?]
                     (swap! events conj [:finalize second-type actual-ids state invalidate?])))
       (testing "no IDs skips backend dispatch and preserves single-use completion"
         (let [finish! (m/start-invalidation!)
               empty-ids []]
           (is (= [nil :ok []]
                  [(finish! true) (m/with-invalidation empty-ids :ok) @events]))
           (is (thrown-with-msg? IllegalStateException #"already completed" (finish! false)))))
       (is (thrown-with-msg? clojure.lang.ExceptionInfo #"first backend failed"
                            ((apply m/start-invalidation! ids) true)))
      (is (= {:phases [:start :start :finalize :finalize]
              :all-ids-match true
              :finalized #{[first-type :first-started] [second-type :second-started]}
              :all-invalidated true}
             {:phases (mapv first @events)
              :all-ids-match (every? #(= ids (nth % 2)) @events)
              :finalized (set (map (juxt second #(nth % 3))
                                   (filter #(= :finalize (first %)) @events)))
              :all-invalidated (every? #(true? (nth % 4))
                                       (filter #(= :finalize (first %)) @events))}))
      (finally
        (remove-method b/start-secondary-invalidation! first-type)
        (remove-method b/start-secondary-invalidation! second-type)
        (remove-method b/finalize-invalidation! first-type)
        (remove-method b/finalize-invalidation! second-type)))))

(deftest secondary-invalidation-start-failure-skips-invalidators-test
  (let [events (atom [])
        good ::good-start
        bad ::bad-start]
    (try
      (.addMethod ^clojure.lang.MultiFn b/start-secondary-invalidation! good
                  (fn [_ _] (swap! events conj :good-start) :state))
      (.addMethod ^clojure.lang.MultiFn b/finalize-invalidation! good
                  (fn [_ _ state invalidate?] (swap! events conj [:good-finalize state invalidate?])))
      (.addMethod ^clojure.lang.MultiFn b/start-secondary-invalidation! bad
                  (fn [_ _] (swap! events conj :bad-start) (throw (ex-info "start failed" {}))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"start failed"
                            (m/memo-clear-sec-id! [:start-failure 1])))
      (is (some #{[:good-finalize :state false]} @events))
      (finally
        (run! (fn [multifn]
                (run! #(remove-method multifn %) [good bad]))
              [b/start-secondary-invalidation!
               b/finalize-invalidation!])))))

(deftest repeated-invalidation-failure-instance-test
  (let [failure (ex-info "shared failure" {})
        first-type ::shared-failure-first
        second-type ::shared-failure-second]
    (try
      (doseq [cache-type [first-type second-type]]
        (.addMethod ^clojure.lang.MultiFn b/start-secondary-invalidation! cache-type
                    (fn [_ _] :started))
        (.addMethod ^clojure.lang.MultiFn b/finalize-invalidation! cache-type
                    (fn [_ _ _ _] (throw failure))))
      (is (= {:same true :suppressed []}
             {:same (identical? failure
                                (try
                                  ((m/start-invalidation! :shared-failure) true)
                                  (catch Throwable t t)))
              :suppressed (vec (.getSuppressed failure))}))
      (finally
        (run! (fn [multifn]
                (run! #(remove-method multifn %) [first-type second-type]))
              [b/start-secondary-invalidation!
               b/finalize-invalidation!])))))

(deftest invalidation-during-load-test
  (testing "secondary-ID invalidation during load does not store stale result"
    (let [started (promise)
          release? (atom false)
          a (atom 0)
          c (m/memo (fn []
                      (deliver started true)
                      (while (not @release?)
                        (Thread/onSpinWait))
                      (m/with-sec-id (swap! a inc) [:yy 1]))
                    inf)
          load (future (c))]
      @started
      (m/memo-clear-sec-id! [:yy 1])
      (reset! release? true)
      (is (= {:result 2 :map {nil 2}}
             {:result @load :map (m/as-map c)}))))
  (testing "secondary-ID invalidation fully contained within a load retries"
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
      @started
      (m/memo-clear-sec-id! [:contained 1])
      (deliver release true)
      (is (= {:result 2 :calls 2 :map {nil 2}}
             {:result @load :calls @calls :map (m/as-map c)}))))
  (testing "secondary-ID invalidation during load coordinates across caches"
    (let [started (promise)
          release? (atom false)
          a-calls (atom 0)
          b-calls (atom 0)
          a (m/memo (fn []
                      (deliver started true)
                      (while (not @release?)
                        (Thread/onSpinWait))
                      (m/with-sec-id (swap! a-calls inc) [:zz 1]))
                    inf)
          b (m/memo (fn [] (m/with-sec-id (swap! b-calls inc) [:zz 1]))
                    inf)
          load (future (a))]
      (is (= 1 (b)))
      @started
      (m/memo-clear-sec-id! [:zz 1])
      (reset! release? true)
      (is (= {:a-load 2 :a-map {nil 2} :b-cleared {} :b-reload 2 :b-map {nil 2}}
             {:a-load @load
              :a-map (m/as-map a)
              :b-cleared (m/as-map b)
              :b-reload (b)
              :b-map (m/as-map b)}))))
  (testing "segment invalidation retries an active load and stores only the retried result"
    (let [started (promise)
          release? (atom false)
          calls (atom 0)
          c (m/memo (fn []
                      (let [n (swap! calls inc)]
                        (when (= n 1)
                          (deliver started true)
                          (while (not @release?)
                            (Thread/onSpinWait)))
                        n))
                    inf)
          load (future (c))]
      @started
      (m/memo-clear! c)
      (reset! release? true)
      (is (= [2 2 {nil 2}]
             [@load @calls (m/as-map c)]))))
  (testing "secondary invalidation rejects and retries an active load"
    (let [started (promise)
          release? (atom false)
          calls (atom 0)
          c (m/memo (fn []
                      (let [n (swap! calls inc)]
                        (when (= n 2)
                          (deliver started true)
                          (while (not @release?)
                            (Thread/onSpinWait)))
                        (m/with-sec-id n [:timeline-release 1])))
                    inf)]
      (is (= 1 (c)))
       ;; Any remaining index pointer has the old write epoch. The timeline rejects the new
       ;; load when its result reveals the invalidated ID.
      (m/memo-clear! c)
      (let [load (future (c))]
        @started
        (m/memo-clear-sec-id! [:timeline-release 1])
        (reset! release? true)
        (is (= {:result 3 :calls 3}
               {:result @load :calls @calls})))))
  (testing "cache invalidation during load does not store stale result"
    (let [started (promise)
          release? (atom false)
          a (atom 0)
          c (m/memo (fn []
                      (deliver started true)
                      (while (not @release?)
                        (Thread/onSpinWait))
                      (swap! a inc))
                    inf)
          load (future (c))]
      @started
      (m/memo-clear-cache! (m/active-cache c))
      (reset! release? true)
      (is (= {:result 2 :map {nil 2}}
             {:result @load :map (m/as-map c)}))))
  (testing "direct invalidation clears its interrupt before retry"
    (let [started (promise)
          release? (atom false)
          retry-interrupted? (atom nil)
          calls (atom 0)
          c (m/memo (fn []
                      (let [n (swap! calls inc)]
                        (if (= n 1)
                          (do
                            (deliver started true)
                            (while (not @release?)
                              (Thread/onSpinWait)))
                          (reset! retry-interrupted? (.isInterrupted (Thread/currentThread))))
                        n))
                    inf)
          load (future (c))]
      @started
      (m/memo-clear! c)
      (reset! release? true)
      (is (= {:result 2 :retry-interrupted false}
             {:result @load :retry-interrupted @retry-interrupted?}))))
  (testing "timeline-only retry preserves an unrelated interrupt"
    (let [started (promise)
          release? (atom false)
          loader-thread (promise)
          retry-interrupted? (atom nil)
          calls (atom 0)
          c (m/memo (fn []
                      (let [n (swap! calls inc)]
                        (if (= n 1)
                          (do
                            (deliver loader-thread (Thread/currentThread))
                            (deliver started true)
                            (while (not @release?)
                              (Thread/onSpinWait)))
                          (do
                            (reset! retry-interrupted? (.isInterrupted (Thread/currentThread)))
                            (Thread/interrupted)))
                        (m/with-sec-id n [:unrelated-interrupt 1])))
                    inf)
          load (future (c))]
      @started
      (m/memo-clear-sec-id! [:unrelated-interrupt 1])
      (.interrupt ^Thread @loader-thread)
      (reset! release? true)
      (is (= {:result 2 :retry-interrupted true}
             {:result @load :retry-interrupted @retry-interrupted?}))))
  (doseq [[scope clear!] [["segment" m/memo-clear!]
                          ["cache" #(m/memo-clear-cache! (m/active-cache %))]]]
    (testing (str scope " invalidation interrupts an in-flight load and clears the interrupt before retry")
      (let [started (promise)
            release (promise)
            interrupted? (promise)
            retry-interrupted? (atom nil)
            calls (atom 0)
            c (m/memo (fn []
                        (let [n (swap! calls inc)]
                          (if (= n 1)
                            (do
                              (deliver started true)
                              (try
                                @release
                                (deliver interrupted? false)
                                (catch InterruptedException _
                                  (deliver interrupted? true)
                                  (.interrupt (Thread/currentThread)))))
                            (reset! retry-interrupted? (.isInterrupted (Thread/currentThread))))
                          n))
                      inf)
            load (future (c))]
        (try
          (is (true? (deref started 5000 :timeout)))
          (clear! c)
          (is (= {:result 2 :interrupted true :retry-interrupted false :map {nil 2}}
                 {:result (deref load 5000 :timeout)
                  :interrupted (deref interrupted? 5000 :timeout)
                  :retry-interrupted @retry-interrupted?
                  :map (m/as-map c)}))
          (finally (deliver release true))))))
  (testing "secondary-ID invalidation uses Clojure equivalency"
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
  (testing "nil secondary ID works across indexing, invalidation, and with-invalidation"
    (let [calls (atom 0)
          f (m/memo (fn [x] (m/with-sec-id [x (swap! calls inc)] nil)) inf)]
      (is (= [1 1] (f 1)))
      (m/memo-clear-sec-id! nil)
      (is (= {:cleared {} :reloaded [1 2]}
             {:cleared (m/as-map f) :reloaded (f 1)}))
      (m/with-invalidation [nil] :updated)
      (is (= {:cleared {} :reloaded [1 3]}
             {:cleared (m/as-map f) :reloaded (f 1)}))))
  (testing "load started after invalidation can publish result"
    (let [a (atom 0)
          c (m/memo (fn [] (swap! a inc)) inf)]
      (m/memo-clear! c)
      (is (= {:result 1 :map {nil 1}}
             {:result (c) :map (m/as-map c)})))))

(deftest joiner-sees-retried-value-after-invalidate-during-load-test
  (doseq [[scope clear!] [["key" #(m/memo-clear! % :key)]
                          ["segment" m/memo-clear!]
                          ["cache" #(m/memo-clear-cache! (m/active-cache %))]]]
    (testing (str scope " clear makes both the loader and joiner observe the retried value")
      (let [calls (atom 0)
            started (promise)
            release (promise)
            c (m/memo (fn [_]
                        (let [n (swap! calls inc)]
                          (when (= n 1)
                            (deliver started true)
                            @release)
                          n))
                      inf)
            loader (future (c :key))]
        (try
          (is (true? (deref started 5000 :timeout)))
          (let [[thread joiner] (call-in-background #(c :key))]
            (is (await-load thread))
            (clear! c)
            (deliver release true)
            (is (= {:loader 2 :joiner 2 :map {[:key] 2} :calls 2}
                   {:loader (deref loader 5000 :timeout)
                    :joiner (deref joiner 5000 :timeout)
                    :map (m/as-map c)
                    :calls @calls})))
          (finally (deliver release true)))))))
