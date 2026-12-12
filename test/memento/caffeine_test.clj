(ns memento.caffeine-test
  (:require [clojure.edn :as edn]
            [clojure.test :refer :all]
            [memento.base :as b]
            [memento.core :as m]
            [memento.config :as mc]
            [memento.caffeine :refer :all]
            [memento.caffeine.config :as mcc])
  (:import (com.github.benmanes.caffeine.cache RemovalCause)
           (java.lang.ref Reference)
           (java.util AbstractMap ArrayList HashSet)
           (java.util.concurrent Executor)
            (memento.base CacheEntry CacheKey Durations EntryMeta Segment)
           (memento.caffeine CaffeineCache_ Expiry)))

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

(deftest manual-write-wins-over-later-load-test
  (doseq [operation [:memo-add :load-data]
          load-state [:in-flight :published]]
    (testing (str operation " with a later " load-state " load")
      (let [cache (m/create {mc/type mc/caffeine})
            write-started (promise)
            release-write (promise)
            load-started (promise)
            release-load (promise)
            pause-write! (fn [] (deliver write-started true) (deref release-write 5000 :timeout))
            writer (m/bind identity {mc/id ::manual-write
                                     mc/key-fn (fn [args] (pause-write!) args)} cache)
            f (m/bind (fn [_]
                        (deliver load-started true)
                        (deref release-load 5000 :timeout)
                        :computed)
                      {mc/id ::manual-write} cache)
            writing (future
                      (case operation
                        :memo-add (m/memo-add! writer {[1] :manual})
                        :load-data (let [data {[::manual-write [1]] :manual}]
                                     (load-data cache
                                                (proxy [AbstractMap] []
                                                  (size [] (count data))
                                                  (entrySet [] (pause-write!) (.entrySet ^java.util.Map data))))))
                      :done)]
        (try
          (is (true? (deref write-started 5000 :timeout)))
          (let [loading (future (f 1))]
            (is (true? (deref load-started 5000 :timeout)))
            (when (= :published load-state)
              (deliver release-load true)
              (is (= :computed (deref loading 5000 :timeout))))
            (deliver release-write true)
            (is (= :done (deref writing 5000 :timeout)))
            (deliver release-load true)
            (is (= [(if (= :published load-state) :computed :manual) :manual {[1] :manual}]
                   [(deref loading 5000 :timeout) (f 1) (m/as-map f)])))
          (finally
            (deliver release-write true)
            (deliver release-load true)))))))

(deftest failed-manual-write-leaves-in-flight-load-intact-test
  (doseq [operation [:memo-add :load-data]]
    (testing (name operation)
      (let [started (promise)
            release (promise)
            calls (atom 0)
            failure (ex-info "Weigher rejected manual value" {})
            f (m/memo (fn [_]
                        (when (= 1 (swap! calls inc))
                          (deliver started true)
                          @release)
                        :computed)
                      {mc/type mc/caffeine mc/id ::failed-write mcc/weight< 10
                       mcc/kv-weight (fn [_ _ value]
                                       (if (= value :manual) (throw failure) 1))})
            cache (m/active-cache f)
            loader (future (f 1))]
        (try
          (is (true? (deref started 5000 :timeout)))
          (is (identical? failure
                          (try
                            (case operation
                              :memo-add (m/memo-add! f {[1] (m/with-sec-id :manual ::failed-write-id)})
                              :load-data (load-data cache {[::failed-write [1] #{::failed-write-id}] :manual}))
                            (catch clojure.lang.ExceptionInfo e e))))
          (m/memo-clear-sec-id! ::failed-write-id)
          (deliver release true)
          (is (= [:computed {[1] :computed} 1]
                 [(deref loader 5000 :timeout) (m/as-map f) @calls]))
          (finally
            (deliver release true)))))))

(deftest data-loading-unloading
  (testing "Serializes"
    (let [c (m/memo identity {mc/type mc/caffeine mc/id "A"})]
      (c 1)
      (is (= (to-data (m/active-cache c)) {["A" '(1)] 1}))))
  (testing "Deserializes"
    (let [cache (m/create {mc/type mc/caffeine})]
      (load-data cache {["X" '(4)] 5})
      (is (identical? cache (load-data cache nil)))
      (is (= {(CacheKey. "X" [4]) 5} (b/as-map cache))))))

(deftest load-data-into-no-op-cache-test
  (let [disabled-cache (with-redefs [mc/enabled? false]
                         (m/create {mc/type mc/caffeine}))]
    (doseq [cache [(m/create {mc/type mc/none}) disabled-cache]]
      (is (nil? (to-data cache)))
      (are [data] (identical? cache (load-data cache data))
        (to-data cache)
        {[::export [1]] :value}))))

(deftest empty-batches-preserve-existing-entries-test
  (doseq [cache-type [mc/caffeine mc/lite]]
    (let [conf {mc/type cache-type}
          f (m/memo identity {mc/id ::empty-batches} conf)
          cache (m/active-cache f)]
      (f :key)
      (is (= [true true true conf {[:key] :key}]
             [(identical? f (m/memo-add! f {}))
              (identical? cache (load-data cache {}))
              (identical? cache (load-data cache nil))
              (b/conf cache) (m/as-map f)])))))

(deftest lite-cache-imports-and-adds-entries-without-indexing-test
  (let [cache (m/create {mc/type mc/lite})
        f (m/bind identity {mc/id ::lite-writes} cache)]
    (m/memo-add! f {[:added] (m/with-sec-id :manual ::lite-writes)})
    (load-data cache {[::lite-writes [:imported] #{::lite-writes}] :imported})
    (m/memo-clear-sec-id! ::lite-writes)
    (is (= [[:manual :imported] {[:added] :manual [:imported] :imported}
            {[::lite-writes [:added] #{::lite-writes}] :manual
             [::lite-writes [:imported] #{::lite-writes}] :imported}]
           [[(f :added) (f :imported)] (m/as-map f) (to-data cache)]))))

(deftest caffeine-constructor-without-configuration-test
  (let [cache (CaffeineCache_. nil (conf->builder {}) true)
        f (m/bind inc {} cache)]
    (is (= [{} 2 {[1] 2}] [(b/conf cache) (f 1) (m/as-map f)]))))

(deftest load-data-rejects-unsupported-caches-test
  (are [cache] (thrown-with-msg? IllegalArgumentException #"expects a Caffeine, Lite, or no-op cache"
                                 (load-data cache {}))
    nil
    (m/create (m/tiered {mc/type mc/caffeine} {mc/type mc/caffeine}))))

(deftest do-not-cache-transformation-preserves-secondary-ids-test
  (let [cache (m/create {mc/type mc/caffeine
                         mc/ret-fn (fn [_ value] (m/do-not-cache (inc value)))})
        f (m/bind #(m/with-sec-id % ::original) {} cache)
        segment (.segment ^memento.mount.IMountPoint f)
        ^EntryMeta result (b/cached cache segment '(1))]
    (is (= [2 true #{::original} {}]
           [(.getV result) (.isNoCache result) (.getSecIds result) (m/as-map f)]))
    (is (thrown-with-msg? IllegalArgumentException #"No-cache results are not stored cache entries"
                          (CacheEntry/fromResult result 0)))))

(deftest load-data-with-java-secondary-ids-test
  (let [cache (m/create {mc/type mc/caffeine})
        java-key (ArrayList. [::java-export [1] (HashSet. [::java-secondary-id])])]
    (load-data cache {java-key nil [::java-export [2] #{}] :plain})
    (is (= [{[::java-export [1] #{::java-secondary-id}] nil
             [::java-export [2]] :plain}
            {[::java-export [2]] :plain}]
           [(to-data cache)
            (do (m/memo-clear-sec-id! ::java-secondary-id) (to-data cache))]))))

(deftest load-data-rejects-malformed-data-before-writing-test
  (let [cache (m/create {mc/type mc/caffeine})
        original {[::export [0]] :original}]
    (load-data cache original)
    (is (thrown-with-msg? IllegalArgumentException #"expects a map or nil"
                          (load-data cache [])))
    (are [bad-key message]
      (thrown-with-msg? IllegalArgumentException message
                        (load-data cache (array-map [::export [1]] :valid-before-error
                                                    bad-key :invalid)))
      ::export               #"must be lists"
      [::export]             #"must have two or three elements"
      [::export [2] #{} nil]  #"must have two or three elements"
      [::export [2] []]       #"secondary IDs must be a Clojure or Java set"
      [::export [2] nil]      #"secondary IDs must be a Clojure or Java set")
    (is (= original (to-data cache)))))

(deftest exported-secondary-ids-survive-edn-round-trip-test
  (let [conf {mc/type mc/caffeine mc/id ::export}
        source (m/memo (fn [x]
                         (case x
                           :tagged-nil (-> nil (m/with-sec-id ::shared) (m/with-sec-id ::specific))
                           :tagged (m/with-sec-id :value ::shared)
                           :plain :plain))
                       conf)
        restored (m/memo (constantly :recomputed) conf)]
    (run! source [:tagged-nil :tagged :plain])
    (load-data (m/active-cache restored)
               (edn/read-string (pr-str (to-data (m/active-cache source)))))
    (is (= [{[:tagged-nil] nil [:tagged] :value [:plain] :plain}
            {[:tagged] :value [:plain] :plain}
            {[:plain] :plain}]
           [(m/as-map restored)
            (do (m/memo-clear-sec-id! ::specific) (m/as-map restored))
            (do (m/memo-clear-sec-id! ::shared) (m/as-map restored))]))))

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

(deftest stalled-manual-write-preserves-post-clear-load-test
  (doseq [operation [:memo-add :load-data]
          clear [:segment :cache]]
    (testing (str operation " racing with " clear " clear")
      (let [cache (m/create {mc/type mc/caffeine})
            started (promise)
            release (promise)
            pause! (fn [] (deliver started true) (deref release 5000 :timeout))
            writer (m/bind identity {mc/id (int 7) mc/key-fn (fn [args] (pause!) args)} cache)
            f (m/bind (constantly :fresh) {mc/id (long 7)} cache)
            loading (future
                      (case operation
                        :memo-add (m/memo-add! writer {[1] :stale [2] (m/do-not-cache nil)})
                        :load-data (let [data {[7 [1]] :stale [7 [2]] (m/do-not-cache nil)}]
                                     (load-data cache
                                                (proxy [AbstractMap] []
                                                  (size [] (count data))
                                                  (entrySet [] (pause!) (.entrySet ^java.util.Map data))))))
                       :done)]
        (try
          (is (true? (deref started 5000 :timeout)))
          (case clear
            :segment (m/memo-clear! f)
            :cache (m/memo-clear-cache! cache))
          (f 1)
          (f 2)
          (deliver release true)
          (is (= [:done {[1] :fresh [2] :fresh}]
                 [(deref loading 5000 :timeout) (m/as-map f)]))
          (finally
            (deliver release true)))))))

(deftest manual-write-overlapping-an-aborted-secondary-lockout-preserves-existing-entry-test
  (let [cache (m/create {mc/type mc/caffeine})
        started (promise)
        release (promise)
        f (m/bind identity {mc/id ::aborted-write} cache)
        writer (m/bind identity {mc/id ::aborted-write
                                 mc/key-fn (fn [args]
                                             (deliver started true)
                                             (deref release 5000 :timeout)
                                             args)} cache)]
    (f 1)
    (let [writing (future
                    (m/memo-add! writer {[1] (m/with-sec-id :stale ::aborted-write)})
                    :done)]
      (try
        (is (true? (deref started 5000 :timeout)))
        ((m/start-invalidation! ::aborted-write) false)
        (deliver release true)
        (is (= [:done {[1] 1}] [(deref writing 5000 :timeout) (m/as-map f)]))
        (finally
          (deliver release true))))))

(deftest secondary-clear-filters-only-matching-entries-in-a-manual-batch-test
  (let [started (promise)
        release (promise)
        f (m/memo identity {mc/type mc/caffeine
                            mc/key-fn (fn [args]
                                        (when (= args [:paused])
                                          (deliver started true)
                                          @release)
                                        args)})
        tagged #(m/with-sec-id % ::batch-invalidation)]
    (m/memo-add! f {[:preserved] :original})
    (let [writer (future
                   (m/memo-add! f (array-map [:before] (tagged :before)
                                            [:paused] (tagged :stale)
                                            [:preserved] (tagged :stale-replacement)
                                            [:unrelated] :unrelated)))]
      (try
        (is (true? (deref started 5000 :timeout)))
        (is (= {[:before] :before [:preserved] :original} (m/as-map f)))
        (m/memo-clear-sec-id! ::batch-invalidation)
        (deliver release true)
        (is (identical? f (deref writer 5000 :timeout)))
        (is (= {[:preserved] :original [:unrelated] :unrelated} (m/as-map f)))
        (m/memo-add! f {[:paused] (tagged :fresh)})
        (is (= :fresh (m/if-cached [value (f :paused)] value :missing)))
        (finally
          (deliver release true))))))

(deftest secondary-invalidation-waits-for-an-unpublished-manual-write-test
  (let [started (promise)
        release (promise)
        expiry (reify Expiry
                 (ttl [_ _ _ value]
                   (when (= value :manual)
                     (deliver started true)
                     (deref release 5000 :timeout))
                   nil)
                 (fade [_ _ _ _] nil))
        f (m/memo identity {mc/type mc/caffeine mcc/expiry expiry})
        writer (future (m/memo-add! f {[1] (m/with-sec-id :manual ::pending-write)}) :done)]
    (try
      (is (true? (deref started 5000 :timeout)))
      (let [finish! (m/start-invalidation! ::pending-write)
            clearing (future (finish! true) :cleared)]
        (is (= :waiting (deref clearing 100 :waiting)))
        (deliver release true)
        (is (= [:done :cleared :missing {}]
               [(deref writer 5000 :timeout) (deref clearing 5000 :timeout)
                (m/if-cached [value (f 1)] value :missing) (m/as-map f)])))
      (finally
        (deliver release true)))))

(deftest indexed-manual-write-rejected-inside-compute-does-not-cancel-active-load-test
  (let [load-started (promise)
        release-load (promise)
        write-started (promise)
        release-write (promise)
        calls (atom 0)
        writer-thread (promise)
        ^CaffeineCache_ cache (m/create {mc/type mc/caffeine mc/ttl 10
                                        mcc/ticker (fn []
                                                     (when (and (identical? (Thread/currentThread) (deref writer-thread 0 nil))
                                                                (not (realized? write-started)))
                                                       (deliver write-started true)
                                                       (deref release-write 5000 :timeout))
                                                     0)})
        f (m/bind (fn [x]
                    (swap! calls inc)
                    (deliver load-started true)
                    (deref release-load 5000 :timeout)
                    x)
                  {mc/id ::rejected-write} cache)
        loading (future (f 1))]
    (try
      (is (true? (deref load-started 5000 :timeout)))
      (let [writing (future
                      (deliver writer-thread (Thread/currentThread))
                      (m/memo-add! f {[1] (m/with-sec-id :rejected ::rejected-write)})
                      :done)]
        (is (true? (deref write-started 5000 :timeout)))
        (m/memo-clear-sec-id! ::rejected-write)
        (deliver release-write true)
        (is (= :done (deref writing 5000 :timeout)))
        (deliver release-load true)
         (is (= [1 1 {[1] 1}] [(deref loading 5000 :timeout) @calls (m/as-map f)])))
      (finally
        (deliver release-write true)
        (deliver release-load true)))))

(deftest inspection-includes-locked-out-stored-entries-until-invalidation-test
  (let [f (m/memo (fn [_] (m/with-sec-id nil ::inspection)) {mc/type mc/caffeine mc/id ::inspection})
        cache (m/active-cache f)
        inspect (fn [] [(m/as-map f) (b/as-map cache) (to-data cache)
                        (m/if-cached [value (f 1)] value :missing)])]
    (f 1)
    (let [finish! (m/start-invalidation! ::inspection)]
      (try
        (is (= [{[1] nil} {(CacheKey. ::inspection [1]) nil} {[::inspection [1] #{::inspection}] nil} :missing]
               (inspect)))
        (finally (finish! false))))
    (is (= [{[1] nil} {(CacheKey. ::inspection [1]) nil} {[::inspection [1] #{::inspection}] nil} nil]
           (inspect)))
    (m/memo-clear-sec-id! ::inspection)
    (is (= [{} {} {} :missing] (inspect)))))

(deftest inspection-skips-a-cleared-entry-still-in-the-storage-map-test
  (let [calls (atom 0)
        f (m/memo (fn [_] (swap! calls inc)) {mc/type mc/caffeine mc/id ::stale-inspection})
        ^CaffeineCache_ cache (m/active-cache f)
        key (CacheKey. ::stale-inspection [1])]
    (f 1)
    (let [old-entry (.get (.rawMap cache) key)]
      (m/memo-clear! f)
      ;; Model a value installed before its racing clear's sweep could see it.
      (.put (.rawMap cache) key old-entry)
      (is (= [{} {} {} :missing]
             [(m/as-map f) (b/as-map cache) (to-data cache)
              (m/if-cached [value (f 1)] value :missing)]))
      ;; The probe removes the stale entry; reinsert it to exercise a normal read.
      (.put (.rawMap cache) key old-entry)
      (is (= [2 {[1] 2} false]
             [(f 1) (m/as-map f) (identical? old-entry (.get (.rawMap cache) key))])))))

(deftest inspection-skips-a-do-not-cache-load-test
  (let [started (promise)
        release (promise)
        f (m/memo (fn [_]
                    (deliver started true)
                    (deref release 5000 :timeout)
                    (m/do-not-cache :uncached))
                  {mc/type mc/caffeine})
        cache (m/active-cache f)
        inspect (fn [] [(m/as-map f) (to-data cache) (m/if-cached [value (f 1)] value :missing)])
        loader (future (f 1))]
    (try
      (is (true? (deref started 5000 :timeout)))
      (let [pending (inspect)]
        (deliver release true)
        (is (= [[{} {} :missing] :uncached [{} {} :missing]]
               [pending (deref loader 5000 :timeout) (inspect)])))
      (finally
        (deliver release true)))))

(deftest inspection-skips-a-load-during-publication-test
  (let [publishing (promise)
        release (promise)
        expiry (reify Expiry
                 (ttl [_ _ _ _]
                   (deliver publishing true)
                   @release
                   nil)
                 (fade [_ _ _ _] nil))
        f (m/memo (fn [_] (m/with-sec-id false ::publishing-entry))
                  {mc/type mc/caffeine mc/id ::publishing-entry mcc/expiry expiry})
        cache (m/active-cache f)
        inspect #(vector (m/as-map f) (to-data cache)
                         (m/if-cached [value (f 1)] value :missing))
        loader (future (f 1))]
    (try
      (is (true? (deref publishing 5000 :timeout)))
      (is (= [{} {} :missing] (deref (future (inspect)) 5000 :timeout)))
      (deliver release true)
      (is (= [false [{[1] false} {[::publishing-entry [1] #{::publishing-entry}] false} false]]
             [(deref loader 5000 :timeout) (inspect)]))
      (finally
        (deliver release true)))))

(deftest stale-secondary-index-does-not-refresh-replacement-expiry-test
  (let [now (atom 0)
        expiry (reify Expiry
                 (ttl [_ _ _ _] [10 :ms])
                 (fade [_ _ _ _] nil))
        f (m/memo (fn [_] (m/with-sec-id :old ::stale-expiry))
                  {mc/type mc/caffeine mc/id ::stale-expiry
                   mcc/expiry expiry mcc/ticker #(deref now)})
        ^CaffeineCache_ cache (m/active-cache f)]
    (f 1)
    (let [old-entry (.get (.rawMap cache) (CacheKey. ::stale-expiry [1]))]
      (try
        (m/memo-add! f {[1] :replacement})
        (reset! now 8000000)
        (m/memo-clear-sec-id! ::stale-expiry)
        (is (= [{[1] :replacement} {}]
               [(m/as-map f)
                (do (reset! now 11000000) (m/as-map f))]))
        (finally
          ;; The index holds the old entry weakly; keep it live through the clear.
          (Reference/reachabilityFence old-entry))))))

(deftest durations-validation-test
  (are [expected input] (= expected (Durations/nanos input))
    0 0
    2000000000 2
    5000000 [5 :ms]
    5000000 (list (int 5) :ms)
    5000000 [(short 5) :ms]
    5000000 [(byte 5) :ms]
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
    [5 nil]
    [5 :min]
    [5]
    [5 :s :extra]
    []
    nil
    "5s"))

(deftest cache-key-equality-test
  (let [key (CacheKey. "Aa" [(int 1)])
        equivalent (CacheKey. "Aa" (list (long 1)))
        collision (CacheKey. "BB" [1])]
    (is (= (.hashCode key) (.hashCode equivalent) (.hashCode collision)))
    (are [other] (.equals key other)
      key
      equivalent)
    (are [other] (not (.equals key other))
      nil
      "Aa"
      collision
      (CacheKey. "Aa" [2]))))

(deftest entry-meta-equality-and-storage-identity-test
  (let [^EntryMeta result (m/with-sec-id :value :id)
        equivalent (EntryMeta/of :value false #{:id})
        stored (CacheEntry/fromResult result 1)
        other-stored (CacheEntry/fromResult result 1)]
    (is (= (.hashCode result) (.hashCode equivalent)))
    (are [other] (.equals result other)
      result
      equivalent)
    (are [other] (not (.equals result other))
      nil
      stored
      (m/do-not-cache result)
      (m/with-sec-id :other-value :id)
      (m/with-sec-id :value :other-id))
    (is (= [true false false] [(.equals stored stored) (.equals stored result) (.equals stored other-stored)]))))

(deftest merging-entry-metadata-test
  (let [^EntryMeta uncached (m/do-not-cache :original)
        tagged (m/with-sec-id :original :old)
        new-tagged (EntryMeta/of :transformed false (sorted-set :new))]
    (is (identical? uncached (m/do-not-cache uncached)))
    (are [expected original transformed]
      (let [^EntryMeta result (EntryMeta/merge original transformed)]
        (= expected [(.getV result) (.isNoCache result) (.getSecIds result)]))
      [:transformed true #{:new}] uncached new-tagged
      [:transformed false #{:old :new}] tagged new-tagged
      [:transformed false #{:old}] tagged (EntryMeta/of :transformed false nil))))
