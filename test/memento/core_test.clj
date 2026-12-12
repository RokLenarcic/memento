(ns memento.core-test
  (:require [clojure.test :refer :all]
            [memento.base :as b]
            [memento.core :as m :refer :all]
            [memento.config :as mc]
            [memento.caffeine.config :as mcc])
  (:import (java.io IOException)
           (memento.base EntryMeta ICache)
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
      (is (= {:memoized [true false] :value 42 :populated true :cleared true :entries {}}
             {:memoized [(memoized? mine) (memoized? them)]
              :value (mine 42)
              :populated (boolean (seq (as-map mine)))
              :cleared (identical? mine (memo-clear! mine))
              :entries (as-map mine)}))))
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
      (is (= {:values [5 5] :calls 1}
             {:values (vec (pvalues (slow-identity 5) (slow-identity 5)))
              :calls @access-count}))))
  (testing "That exceptions are correctly unwrapped."
    (is (thrown? ClassNotFoundException ((factory (fn [] (throw (ClassNotFoundException.)))))))
    (is (thrown? IllegalArgumentException ((factory (fn [] (throw (IllegalArgumentException.))))))))
  (testing "Null return caching."
    (let [access-count (atom 0)
          mine (factory (fn [] (swap! access-count inc) nil))]
      (is (= [nil nil 1] [(mine) (mine) @access-count])))))

(deftest test-memo (check-core-features #(memo % inf)))

(deftest no-op-cache-test
  (let [cache (create {mc/type mc/none})
        calls (atom 0)
        f (bind (fn [& args] [(swap! calls inc) (vec args)]) {} cache)
        segment (.segment ^IMountPoint f)]
    (is (none-cache? cache))
    (is (= [[1 [:key]] [2 [:key]] :missing {} {} {mc/type mc/none}]
           [(f :key) (f :key) (if-cached [v (f :key)] v :missing)
            (as-map f) (b/as-map cache) (b/conf cache)]))
    (is (every? #(identical? cache %)
                [(b/invalidate cache segment)
                 (b/invalidate cache segment '(:key))
                 (memo-clear-cache! cache)
                 (b/put-all cache segment {[:key] :seeded})]))
    (is (= [[3 [:key]] {}] [(f :key) (as-map f)]))))

(deftest invalid-cache-arguments-test
  (are [form] (thrown-with-msg? IllegalArgumentException #"should implement memento.base.ICache" form)
    (bind identity {} {})
    (memo-clear-cache! nil))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"passing meta key :memento.core/cache"
                        (create {mc/cache (create inf)}))))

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

  ;; Check TTL-specific behavior deterministically with a ticker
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
            :after-expiry (as-map mine)}))))

(deftest test-memoization-utils
  (let [CACHE_IDENTITY (active-cache id)]
    (testing "that the stored cache is not null"
      (is (instance? IMountPoint id)))
    (testing "that a populated function looks correct at its inception"
      (is (= {:memoized true :icache true :as-map {}}
             {:memoized (memoized? id)
              :icache (instance? ICache (active-cache id))
              :as-map (as-map id)})))
    (testing "that a populated function looks correct after some interactions"
      (is (= [[42 {[42] 42}]
              [[] {[42] 42 [[]] []}]
              [[] {[42] 42 [[]] []}]
              [id {}]]
             [[(id 42) (as-map id)]
              [(id []) (as-map id)]
              [(id []) (as-map id)]
              [(memo-clear! id) (as-map id)]])))
    (testing "that after all manipulations, the cache maintains its identity"
      (is (identical? CACHE_IDENTITY (active-cache id))))
    (testing "that a cache can be seeded and used normally"
      (memo-clear! id)
      (is (= {:seeded [id 24 {[42] 24}]
              :computed [108 {[42] 24 [108] 108}]
              :with-nils [id 111 nil {[42] 24 [108] 108 [111] nil [nil] 111}]}
             {:seeded [(memo-add! id {[42] 24}) (id 42) (as-map id)]
              :computed [(id 108) (as-map id)]
              :with-nils [(memo-add! id {[111] nil [nil] 111}) (id nil) (id 111) (as-map id)]})))
    (testing "that we can get back the original function"
      (is (= {:cleared id :added id :cached 24 :unwrapped 42}
             {:cleared (memo-clear! id)
              :added (memo-add! id {[42] 24})
              :cached (id 42)
              :unwrapped ((memo-unwrap id) 42)})))))

(deftest memo-with-seed-cmemoize-18
  (let [mine (memo identity (assoc inf mc/seed {[42] 99}))]
    (testing "that a memo seed works"
      (is (= {:v41 41 :v42 99 :v43 43 :map {[41] 41 [42] 99 [43] 43}}
             {:v41 (mine 41) :v42 (mine 42) :v43 (mine 43) :map (as-map mine)})))))

(deftest sorted-map-entries-test
  (let [entries (sorted-map [1] :one [2] :two)]
    (are [f] (= [:one :two entries] [(f 1) (f 2) (as-map f)])
      (memo-add! (memo identity inf) entries)
      (memo identity (assoc inf mc/seed entries)))))

(deftest memo-with-dropped-args
  (let [mine (memo + (assoc inf mc/key-fn rest))]
    (testing "that key-fn collapses the cache key space"
      (is (= {:calls [13 13 13]
              :map {[2 10] 13 [2 1] 13}}
             {:calls [(mine 1 2 10) (mine 10 2 1) (mine 10 2 10)]
              :map (as-map mine)})))))

(def test-atom (atom 0))
(defn test-var-fn [x] (swap! test-atom inc) (* x 3))

(deftest add-memo-to-var
  (testing "that memoing a var works"
    (memo #'test-var-fn inf)
    (is (= {:calls [3 3 3] :invocations 1}
           {:calls [(test-var-fn 1) (test-var-fn 1) (test-var-fn 1)]
            :invocations @test-atom}))))

(def ^:private ^:dynamic *cache-utils-fn* identity)

(deftest cache-utilities-accept-vars-test
  (let [var-ref #'*cache-utils-fn*
        cache (create inf)
        cached (bind identity {mc/tags [::var-utils]
                               mc/evt-fn (evt-cache-add :seed identity)} cache)]
    (binding [*cache-utils-fn* cached]
      (let [added (memo-add! var-ref {[1] :added})
            _ (fire-event! var-ref [:seed {[2] :seeded}])
            entries (as-map var-ref)
            hit (if-cached [v (var-ref 2)] v ::miss)
            cleared-key (memo-clear! var-ref 1)
            remaining (as-map var-ref)
            cleared-all (memo-clear! var-ref)]
        (is (= {:cache cache :tags [::var-utils] :memoized? true :original identity
                :returned [var-ref var-ref var-ref]
                :entries {[1] :added [2] :seeded} :hit :seeded
                :remaining {[2] :seeded} :cleared {}}
               {:cache (active-cache var-ref) :tags (tags var-ref)
                :memoized? (memoized? var-ref) :original (memo-unwrap var-ref)
                :returned [added cleared-key cleared-all]
                :entries entries :hit hit :remaining remaining :cleared (as-map var-ref)}))))
    (is (= [false nil var-ref]
           [(memoized? var-ref) (active-cache var-ref) (memo-unwrap var-ref)]))))

(deftest seed-test
  (testing "that seeding a function works"
    (let [cached (memo + (assoc inf mc/seed {[3 5] 100 [4 5] 2000}))]
      (are [expected a b] (= expected (cached a b))
        50 20 30
        1 -1 2
        100 3 5
        2000 4 5))))

(deftest key-fn-test
  (testing "that key-fn works for direct cache"
    (let [cached (memo (fn [& ids] ids) (assoc inf mc/key-fn set))]
      (is (= [[3 2 1] [3 2 1] [3 2 1] [2 1]]
             [(cached 3 2 1)
              (cached 1 2 3)
              (cached 1 3 3 2 2 2)
              (cached 2 1)])))))

(deftest key-fn*-test
  (testing "that key-fn* works for direct cache"
    (let [cached (memo (fn [& ids] ids) (assoc inf mc/key-fn* hash-set))]
      (is (= [[3 2 1] [3 2 1] [3 2 1] [2 1]]
             [(cached 3 2 1)
              (cached 1 2 3)
              (cached 1 3 3 2 2 2)
              (cached 2 1)])))))

(deftest empty-args-key-fn*-test
  (are [key-fn] (let [^IMountPoint cached (memo (fn [] :zero) (assoc inf mc/key-fn* key-fn))]
                  (= [:zero :zero] [(cached) (.ifCached cached '())]))
    (fn [] :fixed)
    (fn [& xs] (vec xs))))

(deftest ret-fn-non-cached
  (testing "that ret-fn is run"
    (are [expected actual] (= expected actual)
      -4   ((memo + (ret-fn #(* -1 %2))) 2 2)
      true ((memo (constantly nil) (ret-fn #(nil? %2))) 1)
      nil  ((memo + (ret-fn (constantly nil))) 2 2)))
  (testing "that non-cached is respected"
    (let [access-nums (atom [])
          f (memo
              (fn [number]
                (swap! access-nums conj number)
                (if (zero? (mod number 3)) (do-not-cache number) number))
              (ret-fn #(if (and (number? %2) (zero? (mod %2 5))) (do-not-cache %2) %2)))]
      (is (= {:first (range 20)
              :second (range 20)
              :accesses (concat (range 20) [0 3 5 6 9 10 12 15 18])}
             {:first (doall (map f (range 20)))
              :second (doall (map f (range 20)))
              :accesses @access-nums})))))

(deftest get-tags-test
  (testing "tags get returned"
    (let [cached (memo identity :person)
          cached2 (memo identity [:actor :dog])
          cached3 (memo identity {mc/tags :x})]
       (is (= [[:person] [:actor :dog] [:x]]
              [(tags cached) (tags cached2) (tags cached3)])))))

(deftest mounts-by-tag-test
  (let [cached (memo identity ::known-tag)]
    (is (= [#{(.getMp ^memento.mount.Cached cached)} #{}]
           [(mounts-by-tag ::known-tag) (mounts-by-tag ::unknown-tag)]))))

(deftest caches-by-tag-test
  (let [tag ::caches-by-tag-distinct
        shared (create inf)
        separate (create inf)
        f1 (bind identity [tag] shared)
        f2 (bind identity [tag] shared)
        f3 (bind identity [tag] separate)
        caches (caches-by-tag tag)]
    (is (= {:vector? true
            :count 2
            :contains-shared true
            :contains-separate true
            :fns-alive 3}
           {:vector? (vector? caches)
            :count (count caches)
            :contains-shared (boolean (some #(identical? shared %) caches))
            :contains-separate (boolean (some #(identical? separate %) caches))
            :fns-alive (count [f1 f2 f3])}))))

(deftest with-caches-test
  (testing "a different cache is used within the block"
    (let [access-nums (atom [])
          f (memo (fn [number] (swap! access-nums conj number)) :person inf)]
      (is (= [[10] [10] [10 20] [10 20] [10 20]]
             [(f 10) (f 10) (f 20) (f 20) @access-nums]))
      (with-caches :person (constantly (create inf))
        (is (= [[10 20 10] [10 20 10] [10 20 10 30] [10 20 10 30]]
               [(f 10) (f 10) (f 30) @access-nums])))
      (is (= [[10] [10 20 10 30 30]]
             [(f 10) (f 30)])))))

(deftest scoped-segment-clear-test
  (let [calls (atom 0)
        f (memo #(swap! calls inc) ::scoped-clear inf)
        root (f)
        outer (with-caches ::scoped-clear (constantly (create inf))
                (let [before (f)
                      inner (with-caches ::scoped-clear (constantly (create inf))
                              (let [before (f)]
                                (memo-clear! f)
                                [before (f) (f)]))]
                  [before inner (f)]))]
    (is (= [1 [2 [3 4 4] 2] 1 4]
           [root outer (f) @calls]))))

(deftest update-tag-caches-test
  (testing "changes cache root binding and thread-local binding when inside with-caches"
    (let [access-nums (atom 0)
          f (memo (fn [number] (swap! access-nums + number)) :person inf)]
      (is (= [10 10 10] [(f 10) (f 10) @access-nums]))
      (update-tag-caches! :person (constantly (create inf)))
      (is (= [20 20] [(f 10) @access-nums]))
      (with-caches :person (constantly (create inf))
        (is (= [30 30 30] [(f 10) (f 10) @access-nums]))
        (update-tag-caches! :person (constantly (create inf)))
        (is (= [40 40] [(f 10) @access-nums])))
      (is (= [20 40] [(f 10) @access-nums]))
      (update-tag-caches! :person (constantly (create inf)))
      (is (= [50 50] [(f 10) @access-nums])))))

(deftest invalid-cache-replacement-test
  (let [tag ::invalid-replacement
        f (memo identity tag inf)
        root (active-cache f)
        invalid-update (constantly inf)
        scoped (create inf)]
    (are [operation] (thrown-with-msg? IllegalArgumentException #"must return a memento.base.ICache" operation)
      (with-caches tag invalid-update (f :should-not-run))
      (update-tag-caches! tag invalid-update))
    (is (identical? root (active-cache f)))
    (with-caches tag (constantly scoped)
      (is (thrown-with-msg? IllegalArgumentException #"must return a memento.base.ICache"
                            (update-tag-caches! tag (constantly nil))))
      (is (identical? scoped (active-cache f))))))

(deftest fire-event-test
  (testing "event is fired on referenced cache and evt-cache-add handles both arities"
    (let [access-nums (atom 0)
          fallback-events (atom [])
          inner-f (fn [x] (swap! access-nums inc) x)
          evt-f (fn [this evt]
                  (m/memo-add! this {[evt] (inc evt)}))
          x (m/memo inner-f {mc/type mc/caffeine mc/evt-fn evt-f mc/tags [:a]})
          y (m/memo inner-f {mc/type mc/caffeine mc/evt-fn evt-f})
          z (m/memo inner-f {mc/type mc/caffeine
                             mc/evt-fn (m/evt-cache-add
                                         (fn [_ evt] (swap! fallback-events conj evt))
                                         :seen
                                         (fn [{:keys [k v]}] {[k] v}))})
          w (m/memo inner-f {mc/type mc/caffeine
                             mc/evt-fn (m/evt-cache-add :seen (fn [{:keys [k v]}] {[k] v}))})]
      (is (= [1 1 1] [(x 1) (x 1) @access-nums]))
      (m/fire-event! x 4)
      (m/fire-event! :a 5)
      (m/fire-event! y 6)
      (m/fire-event! z [:seen {:k :a :v 10}])
      (m/fire-event! z [:other {:k :b :v 20}])
      (m/fire-event! w [:seen {:k :c :v 30}])
      (is (= {:x-map {[1] 1 [4] 5 [5] 6}
              :y-map {[6] 7}
              :z-map {[:a] 10}
              :w-map {[:c] 30}
              :fallback [[:seen {:k :a :v 10}] [:other {:k :b :v 20}]]
              :hits [5 6 7 10 30]
              :calls 1}
             {:x-map (m/as-map x)
              :y-map (m/as-map y)
              :z-map (m/as-map z)
              :w-map (m/as-map w)
              :fallback @fallback-events
              :hits [(x 4) (x 5) (y 6) (z :a) (w :c)]
              :calls @access-nums})))))

(deftest nested-tag-scopes-restore-event-target-after-an-exception-test
  (let [f (memo (fn [_] (throw (AssertionError. "Expected an event-seeded value")))
                {mc/type mc/caffeine
                 mc/tags [::batch-events ::request-events]
                 mc/evt-fn (evt-cache-add :set #(hash-map [:key] %))})]
    (fire-event! ::batch-events [:set :root])
    (is (= [[:batch {[:key] :request} :batch :batch-updated {[:key] :batch-updated}]
            :root {[:key] :root}]
           [(with-caches ::batch-events (constantly (create inf))
              (fire-event! ::batch-events [:set :batch])
              (let [before (f :key)
                    inner-entries (try
                                    (with-caches ::request-events (constantly (create inf))
                                      (fire-event! ::batch-events [:set :request])
                                      (throw (ex-info "End the request" (as-map f))))
                                    (catch clojure.lang.ExceptionInfo ex (ex-data ex)))
                    restored (f :key)]
                (fire-event! ::request-events [:set :batch-updated])
                [before inner-entries restored (f :key) (as-map f)]))
            (f :key) (as-map f)]))))

(defmacro ^:private if-cached-from-seq [binding-sym fn-sym arg]
  `(m/if-cached [~binding-sym ~(cons fn-sym (list arg))] ~binding-sym ::none))

(deftest if-cached-test
  (testing "invalid binding forms report syntax errors even with assertions disabled"
    (binding [*assert* false]
      (are [form message]
        (let [cause (try
                      (macroexpand form)
                      (catch clojure.lang.Compiler$CompilerException ex
                        (ex-cause ex)))]
          (and (instance? IllegalArgumentException cause)
               (= message (ex-message cause))))
        '(memento.core/if-cached (v (f)) v) "if-cached requires a binding vector with exactly two forms"
        '(memento.core/if-cached [v] v)     "if-cached requires a binding vector with exactly two forms"
        '(memento.core/if-cached [v :f] v)  "if-cached requires a function call as the second binding form"
        '(memento.core/if-cached [v ()] v)  "if-cached requires a function call as the second binding form")))
  (testing "if-cached evaluates arguments and handles 0-arg, expressions, non-symbol fn exprs, seq call forms, and cached nil"
    (let [x (m/memo (fn
                      ([] :zero)
                      ([a] (when-not (= a :nil) a))
                      ([a b] (+ a b)))
                    {mc/type mc/caffeine})
          deps {:f x}
          k 2]
      (x)
      (x 2)
      (x :nil)
      (x 3 4)
      (is (= {:zero :zero
              :literal 2
              :local 2
              :expr 7
              :fn-expr 2
              :seq-form 2
              :cached-nil nil
              :miss ::none}
             {:zero (m/if-cached [y (x)] y ::none)
              :literal (m/if-cached [y (x 2)] y ::none)
              :local (m/if-cached [y (x k)] y ::none)
              :expr (m/if-cached [y (x (+ 1 2) 4)] y ::none)
              :fn-expr (m/if-cached [y ((:f deps) 2)] y ::none)
              :seq-form (if-cached-from-seq y x 2)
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
      (is (= [4 6] [(fn2 5) (fn1 5)])))))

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

(deftest no-cache-concurrent-load-test
  (let [calls (atom 0)
        c (m/memo (fn []
                    (Thread/sleep 100)
                    (-> (swap! calls inc) do-not-cache))
                  inf)
        loads (doall (repeatedly 5 #(future (c))))]
    (is (= {:loads [1 1 1 1 1]
            :calls-after-loads 1
            :map-after-loads {}
            :next-call 2
            :calls-after-next 2
            :map-after-next {}}
           {:loads (mapv deref loads)
            :calls-after-loads @calls
            :map-after-loads (as-map c)
            :next-call (c)
            :calls-after-next @calls
            :map-after-next (as-map c)}))))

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
    (is (= {:threw-io true :absent-after true}
           {:threw-io (instance? IOException @loader)
            :absent-after (identical? EntryMeta/absent (b/if-cached (m/active-cache c) (.segment c) nil))}))))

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
