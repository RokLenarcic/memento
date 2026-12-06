(ns memento.core-test
  (:require [clojure.test :refer :all]
            [memento.base :as b]
            [memento.core :as m :refer :all]
            [memento.config :as mc]
            [memento.caffeine.config :as mcc])
  (:import (java.io IOException)
           (memento.base EntryMeta ICache)
           (memento.caffeine Expiry SecondaryIndex)
           (memento.mount IMountPoint)))

(def inf {mc/type mc/caffeine})
(defn size< [max-size]
  (assoc inf mc/size< max-size))
(defn ret-fn [f]
  (assoc inf mc/ret-fn f))

(def id (memo identity inf))

(defn- check-core-features
  [factory]
  (let [mine (factory identity)
        them (memoize identity)]
    (testing "That the memo function works the same as core.memoize"
      (are [x y] (= x y)
                 (mine 42) (them 42)
                 (mine ()) (them ())
                 (mine []) (them [])
                 (mine #{}) (them #{})
                 (mine {}) (them {})
                 (mine nil) (them nil)))
    (testing "That the memo function has a proper cache"
      (is (memoized? mine))
      (is (not (memoized? them)))
      (is (= 42 (mine 42)))
      (is (not (empty? (into {} (as-map mine)))))
      (is (memo-clear! mine))
      (is (empty? (into {} (as-map mine))))))
  (testing "That the cache retries in case of exceptions"
    (let [access-count (atom 0)
          f (factory
              (fn []
                (swap! access-count inc)
                (throw (IllegalArgumentException.))))]
      (is (thrown? IllegalArgumentException (f)))
      (is (thrown? IllegalArgumentException (f)))
      (is (= 2 @access-count))))
  (testing "That the memo function does not have a race condition"
    (let [access-count (atom 0)
          slow-identity
          (factory (fn [x]
                     (swap! access-count inc)
                     (Thread/sleep 100)
                     x))]
      (every? identity (pvalues (slow-identity 5) (slow-identity 5)))
      (is (= @access-count 1))))
  (testing "That exceptions are correctly unwrapped."
    (is (thrown? ClassNotFoundException ((factory (fn [] (throw (ClassNotFoundException.)))))))
    (is (thrown? IllegalArgumentException ((factory (fn [] (throw (IllegalArgumentException.))))))))
  (testing "Null return caching."
    (let [access-count (atom 0)
          mine (factory (fn [] (swap! access-count inc) nil))]
      (is (nil? (mine)))
      (is (nil? (mine)))
      (is (= @access-count 1)))))

(deftest test-memo (check-core-features #(memo % inf)))

(deftest test-lru
  (let [mine (memo identity (size< 2))]
    ;; First check that the basic memo behavior holds
    (check-core-features #(memo % (size< 2)))

    (testing "when the limit threshold is not breached, entries remain cached"
      (are [expected actual] (= expected actual)
        42                 (mine 42)
        {[42] 42}          (as-map mine)
        43                 (mine 43)
        {[42] 42, [43] 43} (as-map mine)
        42                 (mine 42)
        {[42] 42, [43] 43} (as-map mine)))
    (testing "when the limit is breached, eviction reduces size to the limit"
      (is (= 44 (mine 44)))
      ;; Caffeine runs size eviction asynchronously; wait briefly for maintenance to complete.
      (let [deadline (+ (System/nanoTime) 2000000000)]
        (while (and (> (count (as-map mine)) 2)
                    (< (System/nanoTime) deadline))
          (Thread/sleep 5)))
      (is (<= (count (as-map mine)) 2)))))


(deftest test-ttl
  ;; First check that the basic memo behavior holds
  (check-core-features #(memo % (assoc inf mc/ttl 2)))

  ;; Now check TTL-specific behavior deterministically with a ticker
  (let [now (atom 0)
        mine (memo identity (assoc inf
                                   mc/ttl [2 :s]
                                   mcc/ticker #(deref now)))]
    (is (= {:first 42 :before-expiry {[42] 42}}
           {:first (mine 42)
            :before-expiry (as-map mine)}))
    (swap! now + 3000000000)
    (is (= {:second 43 :after-expiry {[43] 43}}
           {:second (mine 43)
            :after-expiry (as-map mine)})))

  (let [mine  (memo identity (assoc inf mc/ttl [5 :ms]))
        limit 2000000
        start (System/currentTimeMillis)]
    (loop [n 0]
      (if-not (mine 42)
        (do
          (is false (str  "Failure on call " n)))
        (if (< n limit)
          (recur (+ 1 n)))))
    (println "ttl test completed" limit "calls in"
             (- (System/currentTimeMillis) start) "ms")))

(deftest test-memoization-utils
  (let [CACHE_IDENTITY (active-cache id)]
    (testing "that the stored cache is not null"
      (is (instance? IMountPoint id)))
    (testing "that a populated function looks correct at its inception"
      (is (memoized? id))
      (is (instance? ICache (active-cache id)))
      (is (as-map id))
      (is (empty? (as-map id))))
    (testing "that a populated function looks correct after some interactions"
      ;; Memoize once
      (is (= 42 (id 42)))
      ;; Now check to see if it looks right.
      (is (find (as-map id) '(42)))
      (is (= 1 (count (as-map id))))
      ;; Memoize again
      (is (= [] (id [])))
      (is (find (as-map id) '([])))
      (is (= 2 (count (as-map id))))
      (testing "that upon memoizing again, the cache should not change"
        (is (= [] (id [])))
        (is (find (as-map id) '([])))
        (is (= 2 (count (as-map id)))))
      (testing "if clearing the cache works as expected"
        (is (memo-clear! id))
        (is (empty? (as-map id)))))
    (testing "that after all manipulations, the cache maintains its identity"
      (is (identical? CACHE_IDENTITY (active-cache id))))
    (testing "that a cache can be seeded and used normally"
      (memo-clear! id)
      (is (memo-add! id {[42] 42}))
      (is (= 42 (id 42)))
      (is (= {[42] 42} (as-map id)))
      (is (= 108 (id 108)))
      (is (= {[42] 42 [108] 108} (as-map id)))
      (is (memo-add! id {[111] nil [nil] 111}))
      (is (= 111 (id nil)))
      (is (= nil (id 111)))
      (is (= {[42] 42 [108] 108 [111] nil [nil] 111} (as-map id))))
    (testing "that we can get back the original function"
      (is (memo-clear! id))
      (is (memo-add! id {[42] 24}))
      (is (= 24 (id 42)))
      (is (= 42 ((memo-unwrap id) 42))))))

(deftest memo-with-seed-cmemoize-18
  (let [mine (memo identity (assoc inf mc/seed {[42] 99}))]
    (testing "that a memo seed works"
      (is (= 41 (mine 41)))
      (is (= 99 (mine 42)))
      (is (= 43 (mine 43)))
      (is (= {[41] 41, [42] 99, [43] 43} (as-map mine))))))

(deftest memo-with-dropped-args
  ;; must use var to preserve metadata
  (let [mine (memo + (assoc inf mc/key-fn rest))]
    (testing "that key-fnb collapses the cache key space"
      (is (= 13 (mine 1 2 10)))
      (is (= 13 (mine 10 2 1)))
      (is (= 13 (mine 10 2 10)))
      (is (= {[2 10] 13, [2 1] 13} (as-map mine))))))

(def test-atom (atom 0))
(defn test-var-fn [x] (swap! test-atom inc) (* x 3))

(deftest add-memo-to-var
  (testing "that memoing a var works"
    (memo #'test-var-fn inf)
    (is (= 3 (test-var-fn 1)))
    (is (= 3 (test-var-fn 1)))
    (is (= 3 (test-var-fn 1)))
    (is (= @test-atom 1))))

(defn- eval-in-temp-ns
  "Evaluates forms in a fresh namespace (with m and mc aliases) using the given
  compiler options, returns the last result. The namespace is removed afterwards, so
  vars with cache meta don't leak into other tests (e.g. ns-scan)."
  [compiler-options & forms]
  (let [ns-sym (gensym "memento.defmemo-test")]
    (try
      (binding [*ns* (create-ns ns-sym)
                *compiler-options* (merge *compiler-options* compiler-options)]
        (refer-clojure)
        (alias 'm 'memento.core)
        (alias 'mc 'memento.config)
        (reduce (fn [_ form] (eval form)) nil forms))
      (finally (remove-ns ns-sym)))))

(defn segment-id [f] (-> ^memento.mount.Cached f .getMp .segment .getId))

(deftest defmemo-test
  (testing "preserves defn metadata, evaluates root config once, binds memoized fn with var id"
    (let [[var-meta evals var-name id results]
          (eval-in-temp-ns
            {}
            '(def evals (atom 0))
            '(m/defmemo f
               "Docstring."
               {mc/type (do (swap! evals inc) mc/caffeine)
                mc/tags [:t]
                :custom :value}
               (^String [^Long x] (str x))
               ([x y] (str x y)))
            `[(meta (var ~'f)) @~'evals (str (var ~'f)) (segment-id ~'f)
              [(m/memoized? ~'f) (m/tags ~'f) (~'f 1) (~'f 1 2)]])
          [arity-1] (:arglists var-meta)]
      (is (= {:doc "Docstring."
              :custom :value
              :arglists '([x] [x y])
              mc/type mc/caffeine
              mc/tags [:t]
              :return-tag 'java.lang.String
              :arg-tag 'Long
              :evals 1
              :id var-name
              :results [true [:t] "1" "12"]}
             (-> (select-keys var-meta [:doc :custom :arglists mc/type mc/tags])
                 (assoc :return-tag (:tag (meta arity-1))
                        :arg-tag (:tag (meta (first arity-1)))
                        :evals evals
                        :id id
                        :results results))))))
  (testing "supports mc/cache as an ICache instance or cache-only config map alongside root mount settings"
    (let [result (eval-in-temp-ns
                   {}
                   '(def calls (atom 0))
                   '(def shared (m/create {mc/type mc/caffeine}))
                   '(m/defmemo f-shared
                      {mc/tags [:shared]
                       mc/cache shared}
                      [x]
                      (swap! calls inc)
                      x)
                   '(m/defmemo f-cache-map
                      {mc/tags [:mapped]
                       mc/key-fn rest
                       mc/cache {mc/type mc/caffeine
                                 mc/key-fn #(mapv inc %)}}
                      [_ignored x]
                      (swap! calls inc)
                      x)
                   '[(f-shared 1) (f-shared 1)
                     (identical? shared (m/active-cache f-shared))
                     (m/tags f-shared)
                     (f-cache-map :a 10) (f-cache-map :b 10)
                     (m/as-map f-cache-map)
                     @calls])]
      (is (= [1 1 true [:shared] 10 10 {[11] 10} 2]
             result))))
  (testing "primitive hints are rejected at macro expansion time"
    (are [form] (re-find #"primitive type hints"
                         (try (macroexpand-1 form) ""
                              (catch Exception e (ex-message (ex-cause e)))))
      '(memento.core/defmemo f [^long x] x)
      '(memento.core/defmemo f ^double [x] x)
      '(memento.core/defmemo f ([x] x) ([x ^double y] y))
      '(memento.core/defmemo ^long f [x] x))))

(deftest defmemo-mount-id-test
  (are [extra-meta expected-id]
    (let [[var-name id] (eval-in-temp-ns
                          {}
                          `(m/defmemo ~'f ~(merge inf extra-meta) [~'x] ~'x)
                          `[(str (var ~'f)) (segment-id ~'f)])]
      (= (or expected-id var-name) id))
    {} nil
    {mc/tags [:tag-a]} nil
    {mc/tags :tag-a} nil
    {mc/id :custom} :custom))

(deftest defmemo-direct-linking-test
  (testing "callers and recursive calls hit the cache with direct linking"
    (is (= [15 21 21 7 true]
           (eval-in-temp-ns
             {:direct-linking true}
             '(def calls (atom 0))
             '(m/defmemo f {mc/type mc/caffeine} [n]
                (swap! calls inc)
                (if (zero? n) 0 (+ n (f (dec n)))))
             '(defn g [n] (f n))
             '[(g 5) (g 6) (g 6) @calls (m/memoized? f)])))))

(deftest seed-test
  (testing "that seeding a function works"
    (let [cached (memo + (assoc inf mc/seed {[3 5] 100 [4 5] 2000}))]
      (is (= 50 (cached 20 30)))
      (is (= 1 (cached -1 2)))
      (is (= 100 (cached 3 5)))
      (is (= 2000 (cached 4 5))))))

(deftest key-fn-test
  (testing "that key-fn works for direct cache"
    (let [cached (memo (fn [& ids] ids) (assoc inf mc/key-fn set))]
      (is (= [3 2 1] (cached 3 2 1)))
      (is (= [3 2 1] (cached 1 2 3)))
      (is (= [3 2 1] (cached 1 3 3 2 2 2)))
      (is (= [2 1] (cached 2 1))))))

(deftest key-fn*-test
  (testing "that key-fn works for direct cache"
    (let [cached (memo (fn [& ids] ids) (assoc inf mc/key-fn* hash-set))]
      (is (= [3 2 1] (cached 3 2 1)))
      (is (= [3 2 1] (cached 1 2 3)))
      (is (= [3 2 1] (cached 1 3 3 2 2 2)))
      (is (= [2 1] (cached 2 1))))))

(deftest ret-fn-non-cached
  (testing "that ret-fn is ran"
    (is (= -4 ((memo + (ret-fn #(* -1 %2))) 2 2)))
    (is (= true ((memo (constantly nil) (ret-fn #(nil? %2))) 1)))
    (is (= nil ((memo + (ret-fn (constantly nil))) 2 2))))
  (testing "that non-cached is respected"
    (let [access-nums (atom [])
          f (memo
              (fn [number]
                (swap! access-nums conj number)
                (if (zero? (mod number 3)) (do-not-cache number) number))
              (ret-fn #(if (and (number? %2) (zero? (mod %2 5))) (do-not-cache %2) %2)))]
      (is (= (range 20) (map f (range 20))))
      (is (= (range 20) (map f (range 20))))
      (is (= (concat (range 20) [0 3 5 6 9 10 12 15 18]) @access-nums)))))

(deftest get-tags-test
  (testing "tags get returned"
    (let [cached (memo identity :person)
          cached2 (memo identity [:actor :dog])
          cached3 (memo identity {mc/tags :x})]
      (is (= [:person] (tags cached)))
      (is (= [:actor :dog] (tags cached2)))
      (is (= [:x] (tags cached3))))))

(deftest with-caches-test
  (testing "a different cache is used within the block"
    (let [access-nums (atom [])
          f (memo (fn [number] (swap! access-nums conj number)) :person inf)]
      (is (= [10] (f 10)))
      (is (= [10] (f 10)))
      (is (= [10 20] (f 20)))
      (is (= [10 20] (f 20)))
      (is (= [10 20] @access-nums))
      (with-caches :person (constantly (create inf))
        (is (= [10 20 10] (f 10)))
        (is (= [10 20 10] (f 10)))
        (is (= [10 20 10 30] (f 30)))
        (is (= [10 20 10 30] @access-nums)))
      (is (= [10] (f 10)))
      (is (= [10 20 10 30 30] (f 30))))))

(deftest update-tag-caches-test
  (testing "changes cache root binding"
    (let [access-nums (atom 0)
          f (memo (fn [number] (swap! access-nums + number)) :person inf)]
      (is (= 10 (f 10)))
      (is (= 10 (f 10)))
      (is (= 10 @access-nums))
      (update-tag-caches! :person (constantly (create inf)))
      (is (= 20 (f 10)))
      (is (= 20 @access-nums))
      (with-caches :person (constantly (create inf))
        (is (= 30 (f 10)))
        (is (= 30 (f 10)))
        (is (= 30 @access-nums))
        (update-tag-caches! :person (constantly (create inf)))
        (is (= 40 (f 10)))
        (is (= 40 @access-nums)))
      (is (= 20 (f 10)))
      (is (= 40 @access-nums))
      (update-tag-caches! :person (constantly (create inf)))
      (is (= 50 (f 10)))
      (is (= 50 @access-nums)))))

(deftest secondary-index-eviction-test
  (testing "adding secondary IDs and do-not-cache preserves immutability"
    (let [base (with-sec-id 1 [:person 55])
          extra-sec (with-sec-id base [:account 6])
          no-cache (do-not-cache base)]
      (is (= {:base (EntryMeta/of 1 false #{[:person 55]})
              :extra (EntryMeta/of 1 false #{[:person 55] [:account 6]})
              :no-cache (EntryMeta/of 1 true #{[:person 55]})
              :chained (EntryMeta/of 1 true #{[:person 55] [:account 6]})}
             {:base base
              :extra extra-sec
              :no-cache no-cache
              :chained (-> 1 (with-sec-id [:person 55]) (with-sec-id [:account 6]) do-not-cache)}))))
  (testing "secondary-ID eviction"
    (let [f (memo (fn [x] (with-sec-id x [:entity x])) :tag inf)]
      (is (= {} (as-map f)))
      (is (= {[1] 1} (do (f 1) (as-map f))))
      (is (= {[1] 1 [2] 2} (do (f 2) (as-map f))))
      (is (= {[2] 2} (do (memo-clear-sec-id! [:entity 1]) (as-map f)))))))

(deftest lite-cache-ignores-secondary-ids-test
  (let [calls (atom 0)
        f (memo (fn [x] (with-sec-id [x (swap! calls inc)] [:entity x]))
                {mc/type mc/lite})]
    (is (= [1 1] (f 1)))
    (memo-clear-sec-id! [:entity 1])
    (is (= [1 1] (f 1)))
    (with-invalidation [[:entity 1]] nil)
    (is (= [1 1] (f 1)))
    (is (= 1 @calls))
    (memo-clear! f 1)
    (is (= [1 2] (f 1)))))

(deftest stale-secondary-index-does-not-remove-replaced-entry
  (let [f (memo (fn [x] (with-sec-id x :old)) :tag inf)]
    (is (= 1 (f 1)))
    (is (= f (memo-add! f {[1] (with-sec-id 10 :new)})))
    (is (= 10 (f 1)))
    (is (= {[1] 10} (do (memo-clear-sec-id! :old) (as-map f))))
    (is (= {} (do (memo-clear-sec-id! :new) (as-map f))))))

(deftest batch-write-epochs-distinguish-collapsed-keys
  (let [f (memo identity (assoc inf mc/key-fn (constantly [])))]
    (memo-add! f (array-map [1] (with-sec-id :old :old)
                              [2] (with-sec-id :new :new)))
    (is (= :new (f 1)))
    (memo-clear-sec-id! :old)
    (is (= :new (f 1)))
    (memo-clear-sec-id! :new)
    (is (empty? (as-map f)))))

(deftest overlapping-secondary-invalidations-test
  (let [secondary-index SecondaryIndex/INSTANCE
        sec-ids #{[:entity 1]}
        older (.startInvalidation secondary-index sec-ids)
        newer (.startInvalidation secondary-index sec-ids)]
    (is (.hasActiveInvalidation secondary-index sec-ids))
    (.endInvalidation secondary-index older)
    (is (.hasActiveInvalidation secondary-index sec-ids))
    (.endInvalidation secondary-index newer)
    (is (not (.hasActiveInvalidation secondary-index sec-ids)))
    (is (not (.hasActiveInvalidation secondary-index nil)))
    (is (not (.hasActiveInvalidation secondary-index #{}))))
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
                  (map (fn [[id invalidation]]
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
          a (m/memo (fn [] (m/with-sec-id (swap! calls-a inc) [:shared 1]))
                    inf)
          b (m/memo (fn [] (m/with-sec-id (swap! calls-b inc) [:shared 1]))
                    inf)]
      (is (= [1 1] [(a) (b)]))
      (is (= {nil 1} (as-map a)))
      (is (= {nil 1} (as-map b)))
      (memo-clear-sec-id! [:shared 1])
      (is (= {} (as-map a)))
      (is (= {} (as-map b)))
      (is (= [2 2] [(a) (b)]))
      (is (= {nil 2} (as-map a)))
      (is (= {nil 2} (as-map b))))))

(deftest secondary-invalidation-across-scoped-caches-test
  (let [calls (atom 0)
        root-cache (create inf)
        scoped-a (create inf)
        scoped-b (create inf)
        f (m/bind (fn [] (m/with-sec-id (swap! calls inc) [:user 1]))
                  {mc/tags :scoped}
                  root-cache)
        ready-a (promise)
        ready-b (promise)
        release (promise)
        run-in-scope (fn [cache ready]
                       (future
                         (with-caches :scoped (constantly cache)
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
      (memo-clear-sec-id! [:user 1])
      (is (empty? (b/as-map root-cache)))
      (is (empty? (b/as-map scoped-a)))
      (is (empty? (b/as-map scoped-b)))
      (deliver release true)
      (is (number? @result-a))
      (is (number? @result-b))
      (is (= 5 @calls))
      (is (number? (f)))
      (is (= 6 @calls)))))

(deftest secondary-index-does-not-require-mount-tag-test
  (let [sec-id :unmounted-secondary-key
        cache (create inf)
        seed (m/bind (fn [] (m/with-sec-id :stale sec-id)) {} cache)]
    (seed)
    (is (= 1 (count (b/as-map cache))))
    (memo-clear-sec-id! sec-id)
    (is (empty? (b/as-map cache)))))

(deftest public-invalidation-lifecycle-test
  (let [cache (create inf)
        f (m/bind (fn [value] (m/with-sec-id value [:lifecycle value])) {} cache)]
    (f 1)
    (let [finish! (m/start-invalidation! [:lifecycle 1])]
      (is (= 1 (count (b/as-map cache))))
      (finish! true)
      (is (empty? (b/as-map cache)))
      (is (thrown-with-msg? IllegalStateException #"already completed"
                            (finish! true))))))

(deftest open-invalidation-window-does-not-spin-test
  (testing "a cold load locked out by an open window waits instead of retrying"
    (let [calls (atom 0)
          f (m/memo (fn [x] (m/with-sec-id (swap! calls inc) [:window x])) inf)
          finish! (m/start-invalidation! [:window 1])
          caller (future (f 1))]
      ;; The window is held open; the caller must park rather than recompute in a loop.
      (is (= :timeout (deref caller 500 :timeout)))
      (is (= 1 @calls) "the cached function is invoked at most once while locked out")
      (finish! true)
      (is (= 2 (deref caller 5000 :timeout)) "caller gets a value loaded after the window")
      (is (= 2 @calls))))
  (testing "a cache hit locked out by an open window waits without reloading"
    (let [calls (atom 0)
          f (m/memo (fn [x] (m/with-sec-id (swap! calls inc) [:window-hit x])) inf)]
      (is (= 1 (f 1)))
      (let [finish! (m/start-invalidation! [:window-hit 1])
            caller (future (f 1))]
        (is (= :timeout (deref caller 500 :timeout)))
        (is (= 1 @calls) "a published entry means the waiter never starts a load")
        (finish! true)
        (is (= 2 (deref caller 5000 :timeout)))
        (is (= 2 @calls)))))
  (testing "ending a window without invalidating preserves the entry"
    (let [calls (atom 0)
          f (m/memo (fn [x] (m/with-sec-id (swap! calls inc) [:window-keep x])) inf)]
      (is (= 1 (f 1)))
      (let [finish! (m/start-invalidation! [:window-keep 1])
            caller (future (f 1))]
        (is (= :timeout (deref caller 500 :timeout)))
        (finish! false)
        (is (= 1 (deref caller 5000 :timeout)))
        (is (= 1 @calls)))))
  (testing "an unrelated secondary ID is not locked out"
    (let [calls (atom 0)
          f (m/memo (fn [x] (m/with-sec-id (swap! calls inc) [:window-other x])) inf)
          finish! (m/start-invalidation! [:window-other 1])]
      (is (= 1 (deref (future (f 2)) 5000 :timeout)))
      (is (= 1 @calls))
      (finish! true)))
  (testing "a load whose result carries no secondary IDs is never locked out"
    (let [f (m/memo (fn [_] :plain) inf)
          finish! (m/start-invalidation! [:window-plain 1])]
      (is (= :plain (deref (future (f 1)) 5000 :timeout)))
      (finish! true))))

(deftest with-invalidation-test
  (let [cache (create inf)
        f (m/bind (fn [value] (m/with-sec-id value [:with-invalidation value])) {} cache)]
    (f 1)
    (m/with-invalidation [[:with-invalidation 1]]
      :updated)
    (is (empty? (b/as-map cache)))
    (f 1)
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"write failed"
                          (m/with-invalidation [[:with-invalidation 1]]
                            (throw (ex-info "write failed" {})))))
    (is (= 1 (count (b/as-map cache))))))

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
       (is (thrown-with-msg? clojure.lang.ExceptionInfo #"first backend failed"
                             ((apply start-invalidation! ids) true)))
      (is (= [:start :start :finalize :finalize]
              (mapv first @events)))
      (is (every? #(= ids (nth % 2)) @events))
      (is (= #{[first-type :first-started]
                [second-type :second-started]}
              (set (map (juxt second #(nth % 3))
                        (filter #(= :finalize (first %)) @events)))))
      (is (every? #(true? (nth % 4))
                  (filter #(= :finalize (first %)) @events)))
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
                             (memo-clear-sec-id! [:start-failure 1])))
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
      (is (identical? failure
                      (try
                        ((start-invalidation! :shared-failure) true)
                        (catch Throwable t t))))
      (is (empty? (.getSuppressed failure))
          "the same Throwable instance cannot suppress itself")
      (finally
        (run! (fn [multifn]
                (run! #(remove-method multifn %) [first-type second-type]))
              [b/start-secondary-invalidation!
               b/finalize-invalidation!])))))

(deftest fire-event-test
  (testing "event is fired on referenced cache"
    (let [access-nums (atom 0)
          inner-f (fn [x] (swap! access-nums inc) x)
          evt-f (fn [this evt]
                  (m/memo-add! this {[evt] (inc evt)}))
          x (m/memo inner-f {mc/type mc/caffeine mc/evt-fn evt-f mc/tags [:a]})
          y (m/memo inner-f {mc/type mc/caffeine mc/evt-fn evt-f})]
      (is (= 1 (x 1)))
      (is (= 1 (x 1)))
      (is (= 1 @access-nums))
      (m/fire-event! x 4)
      (m/fire-event! :a 5)
      (m/fire-event! y 6)
      (is (= {[1] 1
              [4] 5
              [5] 6} (m/as-map x)))
      (is (= {[6] 7} (m/as-map y)))
      (is (= 5 (x 4)))
      (is (= 6 (x 5)))
      (is (= 7 (y 6)))
      (is (= 1 @access-nums)))))

(deftest if-cached-test
  (testing "if-cached evaluates arguments and handles 0-arg, expressions, and cached nil"
    (let [x (m/memo (fn
                      ([] :zero)
                      ([a] (when-not (= a :nil) a))
                      ([a b] (+ a b)))
                    {mc/type mc/caffeine})
          k 2]
      (x)
      (x 2)
      (x :nil)
      (x 3 4)
      (is (= {:zero :zero
              :literal 2
              :local 2
              :expr 7
              :cached-nil nil
              :miss ::none}
             {:zero (m/if-cached [y (x)] y ::none)
              :literal (m/if-cached [y (x 2)] y ::none)
              :local (m/if-cached [y (x k)] y ::none)
              :expr (m/if-cached [y (x (+ 1 2) 4)] y ::none)
              :cached-nil (m/if-cached [y (x :nil)] y ::none)
              :miss (m/if-cached [y (x 99)] y ::none)}))))
  (testing "if-cached does not remove locked-out entries when invalidation aborts"
    (let [calls (atom 0)
          f (m/memo (fn [k] (m/with-sec-id (swap! calls inc) [:if-cached-lockout k])) inf)]
      (is (= 1 (f 1)))
      (let [finish! (m/start-invalidation! [:if-cached-lockout 1])]
        (is (= ::none (m/if-cached [v (f 1)] v ::none)))
        (finish! false))
      (is (= {:if-cached 1 :call 1 :calls 1}
             {:if-cached (m/if-cached [v (f 1)] v ::none)
              :call (f 1)
              :calls @calls})))))

(deftest put-during-load-test
  (testing "adding entries during load"
    (let [c (m/create inf)
          fn1 (m/memo identity {} c)
          fn2 (m/memo (fn [x] (m/memo-add! fn1 {[x] (inc x)})
                        (dec x)))]
      (is (= 4 (fn2 5)))
      (is (= 6 (fn1 5))))))

(defn fib [x] (if (<= x 1) 1 (+ (fib (- x 2)) (fib (dec x)))))

(memo #'fib inf)

(defn recursive [x] (recursive x))

(memo #'recursive inf)

(deftest recursive-test
  (testing "recursive loads"
    (is (= 20365011074 (fib 50)))
    (is (thrown? StackOverflowError (recursive 1)))))

(deftest concurrent-load
  (testing "concurrent test"
    (let [cnt (atom 0)
          f (m/memo (fn [x]
                      (Thread/sleep 100)
                      (swap! cnt inc) x)
                    inf)
          v (doall (repeatedly 5 #(future (f 1))))]
      (is (= {:values [1 1 1 1 1] :calls 1}
             {:values (mapv deref v) :calls @cnt})))))

(deftest vectors-key-fn*
  (testing "vectors don't throw exception when used with key-fn*"
    (let [c (m/memo identity (assoc inf mc/key-fn* identity))]
      (is (some? (m/memo-add! c {[1] 2}))))))

(deftest invalidation-during-load-test
  (testing "bulk invalidation test"
    (let [a (atom 0)
          c (m/memo (fn [] (Thread/sleep 300)
                       (m/with-sec-id (swap! a inc) [:xx 1]))
                    inf)]
      (future (Thread/sleep 15)
              (m/memo-clear-sec-id! [:xx 1]))
      (is (= 2 (c)))))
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
      (is (= 2 @load))
      (is (= {nil 2} (as-map c)))))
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
      (is (= 2 @load))
      (is (= 2 @calls))
      (is (= {nil 2} (as-map c)))))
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
      (is (= 2 @load))
      (is (= {nil 2} (as-map a)))
      (is (= {} (as-map b)))
      (is (= 2 (b)))
      (is (= {nil 2} (as-map b)))))
  (testing "segment invalidation during load does not store stale result"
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
      (m/memo-clear! c)
      (reset! release? true)
      (is (= 2 @load))
      (is (= {nil 2} (as-map c)))))
  (testing "direct invalidation rejects and retries an active load"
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
      (is (= 2 @load))
      (is (= 2 @calls))))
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
      ;; Leave the old secondary-index pointer behind, then let it encounter the new promise.
      (m/memo-clear! c)
      (let [load (future (c))]
        @started
        (m/memo-clear-sec-id! [:timeline-release 1])
        (reset! release? true)
        (is (= 3 @load))
        (is (= 3 @calls)))))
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
      (is (= 2 @load))
      (is (= {nil 2} (as-map c)))))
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
      (is (= 2 @load))
      (is (false? @retry-interrupted?))))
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
      (is (= 2 @load))
      (is (true? @retry-interrupted?))))
  (testing "cache invalidation interrupts an in-flight load and clears the interrupt before retry"
    (let [started (promise)
          interrupted? (promise)
          retry-interrupted? (atom nil)
          calls (atom 0)
          c (m/memo (fn []
                      (let [n (swap! calls inc)]
                        (if (= n 1)
                          (do
                            (deliver started true)
                            (try
                              (Thread/sleep 5000)
                              (deliver interrupted? false)
                              (catch InterruptedException _
                                (deliver interrupted? true)
                                (.interrupt (Thread/currentThread)))))
                          (reset! retry-interrupted? (.isInterrupted (Thread/currentThread))))
                        n))
                    inf)
          load (future (c))]
      @started
      (m/memo-clear-cache! (m/active-cache c))
      (is (= {:result 2 :interrupted true :retry-interrupted false :map {nil 2}}
             {:result (deref load 5000 :timeout)
              :interrupted (deref interrupted? 5000 :timeout)
              :retry-interrupted @retry-interrupted?
              :map (as-map c)}))))
  (testing "secondary-ID invalidation uses Clojure equivalency"
    (let [calls (atom 0)
          f (m/memo (fn [x] (m/with-sec-id [x (swap! calls inc)] [:equiv (int x)])) inf)]
      (is (= [1 1] (f 1)))
      ;; Invalidate with a Long inside a list (Clojure-equivalent to [:equiv (int 1)])
      (m/memo-clear-sec-id! (list :equiv (long 1)))
      (is (= {} (as-map f)))
      (is (= [1 2] (f 1)))
      ;; Lockout with equivalent ID blocks concurrent reads until finished
      (let [finish! (m/start-invalidation! [:equiv (long 1)] :extra-1 :extra-2)
            caller (future (f 1))]
        (is (= :timeout (deref caller 200 :timeout)))
        (finish! true)
        (is (= [1 3] (deref caller 5000 :timeout))))))
  (testing "nil secondary ID works across indexing, invalidation, and with-invalidation"
    (let [calls (atom 0)
          f (m/memo (fn [x] (m/with-sec-id [x (swap! calls inc)] nil)) inf)]
      (is (= [1 1] (f 1)))
      (m/memo-clear-sec-id! nil)
      (is (= {} (as-map f)))
      (is (= [1 2] (f 1)))
      (m/with-invalidation [nil] :updated)
      (is (= {} (as-map f)))
      (is (= [1 3] (f 1)))))
  (testing "load started after invalidation can publish result"
    (let [a (atom 0)
          c (m/memo (fn [] (swap! a inc)) inf)]
      (m/memo-clear! c)
      (is (= 1 (c)))
      (is (= {nil 1} (as-map c)))))
  (testing "Invalidation during load test"
    (let [a (atom 0)
          after (atom 0)
          c (m/memo (fn [] (let [r (swap! a inc)]
                             (Thread/sleep 300)
                             [r (swap! after inc)])) inf)]
      (future (Thread/sleep 10)
              (m/memo-clear! c))
      (is (= [2 1] (c))))))

(deftest joiner-sees-retried-value-after-invalidate-during-load-test
  (testing "joiner blocked on a load that gets invalidated mid-compute re-loops and observes the retried load's value, not the stale first value"
    (let [calls (atom 0)
          started (promise)
          release? (atom false)
          c (m/memo (fn []
                      (let [n (swap! calls inc)]
                        (when (= n 1)
                          (deliver started true)
                          (while (not @release?)
                            (Thread/onSpinWait)))
                        n))
                    inf)
          loader (future (c))
          ;; wait for the loader to enter its compute
          _ @started
          joiner (future (c))]
      ;; let the joiner block on the SpecialPromise
      (Thread/sleep 50)
      ;; invalidate while the loader is still computing; the loader's deliver
      ;; must observe result==absent and refuse to install the entry, forcing
      ;; a retry. The joiner must not return the discarded first value.
      (m/memo-clear! c)
      (reset! release? true)
      (is (= 2 @loader))
      (is (= 2 @joiner))
      (is (= {nil 2} (as-map c)))
      ;; loader's first compute (1) was discarded; retried compute produced 2
      (is (= 2 @calls)))))

(deftest no-cache-concurrent-load-test
  (let [calls (atom 0)
        c (m/memo (fn []
                    (Thread/sleep 100)
                    (-> (swap! calls inc) do-not-cache))
                  inf)
        loads (doall (repeatedly 5 #(future (c))))]
    (is (= [1 1 1 1 1] (mapv deref loads)))
    (is (= 1 @calls))
    (is (= {} (as-map c)))
    (is (= 2 (c)))
    (is (= 2 @calls))
    (is (= {} (as-map c)))))

(deftest if-cached-failed-load-is-absent-test
  (let [started (promise)
        release (promise)
        c (m/memo (fn []
                    (deliver started true)
                    @release
                    (throw (IOException.)))
                  inf)
        loader (future (try (c) (catch IOException e e)))]
    @started
    (is (identical? EntryMeta/absent (b/if-cached (m/active-cache c) (.segment c) nil)))
    (deliver release true)
    (is (instance? IOException @loader))
    (is (identical? EntryMeta/absent (b/if-cached (m/active-cache c) (.segment c) nil)))))

(deftest ret-ex-fn-test
  (testing "transformed exception is delivered to both owner and joiner"
    (let [transformed (RuntimeException.)
          started (promise)
          release (promise)
          c (m/memo (fn []
                      (deliver started true)
                      @release
                      (throw (IOException.)))
                    (assoc inf mc/ret-ex-fn
                           (fn [_ ex] (when (instance? IOException ex) transformed))))
          owner (future (try (c) (catch Exception ex ex)))]
      @started
      (let [joiner (future (try (c) (catch Exception ex ex)))]
        (deliver release true)
        (is (= [true true]
               [(identical? transformed @owner)
                (identical? transformed @joiner)])))))
  (testing "cache-level ret-ex-fn returning nil falls back to original throwable"
    (let [original (IllegalStateException. "boom")
          started (promise)
          release (promise)
          cache (m/create (assoc inf mc/ret-ex-fn (constantly nil)))
          c (m/bind (fn []
                      (deliver started true)
                      @release
                      (throw original))
                    {}
                    cache)
          owner (future (try (c) (catch Throwable ex ex)))]
      @started
      (let [joiner (future (try (c) (catch Throwable ex ex)))]
        (deliver release true)
        (is (= [true true]
               [(identical? original @owner)
                (identical? original @joiner)])))))
  (testing "cache-level ret-ex-fn throwing causes joiners to retry rather than observe nil"
    (let [calls (atom 0)
          started (promise)
          release (promise)
          ret-ex-boom (RuntimeException. "ret-ex boom")
          cache (m/create (assoc inf mc/ret-ex-fn (fn [_ _] (throw ret-ex-boom))))
          c (m/bind (fn []
                      (if (= 1 (swap! calls inc))
                        (do
                          (deliver started true)
                          @release
                          (throw (IOException.)))
                        :recovered))
                    {}
                    cache)
          owner (future (try (c) (catch Throwable ex ex)))]
      @started
      (let [joiner (future (c))]
        (Thread/sleep 50)
        (deliver release true)
        (is (= {:owner-same true :joiner :recovered :calls 2}
               {:owner-same (identical? ret-ex-boom @owner)
                :joiner (deref joiner 5000 :timeout)
                :calls @calls}))))))

(deftest variable-expiry-test
  (testing "Variable expiry"
    (let [now (atom 0)
          c (m/memo
              identity
              (assoc inf
                     mcc/ticker #(deref now)
                     mcc/expiry
                     (reify Expiry
                       (ttl [this _ k v] v)
                       (fade [this _ k v]))))]
      (c 1)
      (c 2)
      (c 3)
      (swap! now + 1100000000)
      (is (= {'(2) 2 '(3) 3} (m/as-map c)))))
  (testing "Variable expiry fade"
    (let [now (atom 0)
          c (m/memo
              identity
              (assoc inf
                     mcc/ticker #(deref now)
                     mcc/expiry
                     (reify Expiry
                       (ttl [this _ k v])
                       (fade [this _ k v] v))))]
      (c 1)
      (c 2)
      (c 3)
      (swap! now + 1100000000)
      (is (= {'(2) 2 '(3) 3} (m/as-map c)))))
  (testing "variable expiry via meta"
    (let [now (atom 0)
          c (m/memo
              #(with-meta {} {mc/ttl (long (+ 1 %))})
              (assoc inf
                     mcc/ticker #(deref now)
                     mcc/expiry mcc/meta-expiry))]
      (c 1)
      (c 2)
      (c 3)
      (swap! now + 1100000000)
      (is (= {'(1) {} '(2) {} '(3) {}} (m/as-map c)))
      (swap! now + 1000000000)
      (is (= {'(2) {} '(3) {}} (m/as-map c))))))
