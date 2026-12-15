(ns memento.multi-test
  (:require [memento.core :as m]
            [memento.base :as b]
            [memento.config :as mc]
            [memento.multi :as multi]
            [clojure.test :refer :all])
  (:import (memento.base CacheKey EntryMeta ICache Segment)))

(def inf-cache {mc/type mc/caffeine})

(defn as-map [cache] (reduce-kv #(assoc %1 (.getArgs ^CacheKey %2) %3) {} (b/as-map cache)))

(deftest multi-cache-storage-test
  (are [strategy local-entries upstream-entries local-loads upstream-loads]
    (let [loads (atom {})
          make-cache (fn [tier]
                       (m/create (assoc inf-cache mc/ret-fn
                                        (fn [_ result]
                                          (swap! loads update tier (fnil inc 0))
                                          result))))
          local (make-cache :local)
          upstream (make-cache :upstream)
          f (m/memo inc (strategy local upstream))]
      (m/memo-add! f {[2] 3})
      (= {:values [1 1 1 2 3]
          :function-entries local-entries
          :local-entries local-entries
          :upstream-entries upstream-entries
          :loads [local-loads upstream-loads]}
         {:values (mapv f [0 0 0 1 2])
          :function-entries (m/as-map f)
          :local-entries (as-map local)
          :upstream-entries (as-map upstream)
          :loads [(get @loads :local 0) (get @loads :upstream 0)]}))
    m/daisy      {[2] 3}             {[0] 1 [1] 2} 0 2
    m/tiered     {[0] 1 [1] 2 [2] 3} {[0] 1 [1] 2} 2 2
    m/consulting {[0] 1 [1] 2 [2] 3} {}            2 0))

(deftest multi-cache-probe-preserves-falsey-hits-without-promoting-test
  (are [strategy promotes?]
    (let [local (m/create inf-cache)
          upstream (m/create inf-cache)
          mount-conf {mc/id ::probe}
          f (m/memo (fn [& args] (throw (ex-info "Unexpected load" {:args args})))
                    mount-conf (strategy local upstream))
          upstream-fn (m/bind identity mount-conf upstream)
          local-entries {[:local-nil] nil [:local-false] false}
          upstream-only {[:upstream-nil] nil [:upstream-false] false}
          upstream-entries (assoc upstream-only [:local-nil] :shadowed [:local-false] :shadowed)
          keys-to-read [:local-nil :local-false :upstream-nil :upstream-false]
          probe (fn [key] (m/if-cached [value (f key)] value :missing))]
      (m/memo-add! f local-entries)
      (m/memo-add! upstream-fn upstream-entries)
      (= [[nil false nil false :missing]
          local-entries
          [nil false nil false]
          (if promotes? (merge local-entries upstream-only) local-entries)
          upstream-entries]
         [(mapv probe (conj keys-to-read :unknown))
          (as-map local)
          (mapv f keys-to-read)
          (as-map local)
          (as-map upstream)]))
    m/tiered     true
    m/consulting true
    m/daisy      false))

(deftest multi-cache-metadata-propagation-test
  (testing "tiered cache respects do-not-cache in both local and upstream caches"
    (let [calls (atom 0)
          local (m/create inf-cache)
          up (m/create inf-cache)
          f (m/memo (fn [x]
                      (let [n (swap! calls inc)]
                        (if (= x :skip) (m/do-not-cache n) n)))
                    (m/tiered local up))]
      (is (= {:first 1 :second 2 :local {} :up {}}
             {:first (f :skip)
              :second (f :skip)
              :local (as-map local)
              :up (as-map up)}))))
  (testing "tiered cache propagates secondary IDs to local cache on miss and on upstream hit"
    (let [calls (atom 0)
          local1 (m/create inf-cache)
          local2 (m/create inf-cache)
          up (m/create inf-cache)
          f1 (m/memo (fn [x] (m/with-sec-id [x (swap! calls inc)] [:tiered x]))
                     {mc/id :shared-tiered}
                     (m/tiered local1 up))
          f2 (m/memo (fn [x] (m/with-sec-id [x (swap! calls inc)] [:tiered x]))
                     {mc/id :shared-tiered}
                     (m/tiered local2 up))]
      (is (= [[1 1] [1 1]] [(f1 1) (f2 1)]))
      (m/memo-clear-sec-id! [:tiered 1])
      (is (= {:local1 {} :local2 {} :up {} :reloaded [1 2]}
             {:local1 (as-map local1)
              :local2 (as-map local2)
              :up (as-map up)
              :reloaded (f2 1)}))))
  (testing "consulting cache propagates secondary IDs when copying from upstream"
    (let [calls (atom 0)
          up (m/create inf-cache)
          local (m/create inf-cache)
          up-fn (m/bind (fn [x] (m/with-sec-id [x (swap! calls inc)] [:consult x]))
                        {mc/id :shared-consult}
                        up)
          consult-fn (m/bind (fn [x] (m/with-sec-id [x (swap! calls inc)] [:consult x]))
                             {mc/id :shared-consult}
                             (m/create (m/consulting local up)))]
      (is (= [1 1] (up-fn 1)))
      (is (= [1 1] (consult-fn 1)))
      (m/memo-clear-sec-id! [:consult 1])
      (is (= {:local {} :up {} :reloaded [1 2]}
             {:local (as-map local)
              :up (as-map up)
              :reloaded (consult-fn 1)}))))
  (testing "if-cached and no-cache unwrap metadata at the mount boundary"
    (let [f-sec (m/memo (fn [x] (m/with-sec-id {:x x} [:k x])) inf-cache)
          f-tiered (m/memo (fn [x] (m/with-sec-id {:x x} [:k x])) (m/tiered inf-cache inf-cache))
          f-none (m/memo (fn [x] (if (= x :skip) (m/do-not-cache :raw) (m/with-sec-id {:x x} [:k x])))
                         {mc/type mc/none})
          local (m/create inf-cache)
          f-tiered-none (m/memo (fn [x] (if (= x :skip) (m/do-not-cache :raw) (m/with-sec-id {:x x} [:none x])))
                                (m/tiered local b/no-cache))]
      (is (= {:sec {:x 1}
              :sec-if-cached {:x 1}
              :tiered {:x 2}
              :tiered-if-cached {:x 2}
              :none-skip :raw
              :none-sec {:x 3}
              :tiered-none-skip :raw
              :tiered-none-sec {:x 4}
              :local-before-clear {[4] {:x 4}}
              :local-after-clear {}}
             (let [sec (f-sec 1)
                   tiered (f-tiered 2)
                   tiered-none-skip (f-tiered-none :skip)
                   tiered-none-sec (f-tiered-none 4)
                   local-before (as-map local)]
               (m/memo-clear-sec-id! [:none 4])
               {:sec sec
                :sec-if-cached (m/if-cached [v (f-sec 1)] v :miss)
                :tiered tiered
                :tiered-if-cached (m/if-cached [v (f-tiered 2)] v :miss)
                :none-skip (f-none :skip)
                :none-sec (f-none 3)
                :tiered-none-skip tiered-none-skip
                :tiered-none-sec tiered-none-sec
                :local-before-clear local-before
                :local-after-clear (as-map local)})))))
  (testing "custom ICache composed in front of Caffeine observes EntryMeta on upstream hits"
    (let [seen (atom nil)
          up (m/create inf-cache)
          probe-cache (reify ICache
                        (conf [_] {})
                        (cached [_ segment args]
                          (let [res (apply (.getF segment) args)]
                            (reset! seen {:entry-meta? (instance? EntryMeta res)
                                          :no-cache? (when (instance? EntryMeta res) (.isNoCache ^EntryMeta res))
                                          :sec-ids (when (instance? EntryMeta res) (.getSecIds ^EntryMeta res))
                                          :val (EntryMeta/unwrap res)})
                            res))
                        (ifCached [_ _ _] b/absent)
                        (invalidate [this _] this)
                        (invalidate [this _ _] this)
                        (invalidateAll [this] this)
                        (addEntries [this _ _] this)
                        (asMap [_] {})
                        (asMap [_ _] {}))
          up-fn (m/bind (fn [x] (m/with-sec-id {:x x} [:probe x])) {mc/id :probe-id} up)
          tiered-fn (m/bind (fn [x] (m/with-sec-id {:x x} [:probe x]))
                            {mc/id :probe-id}
                            (m/create (m/tiered probe-cache up)))]
      (is (= {:x 7} (up-fn 7)))
      (is (= {:returned {:x 7}
              :seen {:entry-meta? true
                     :no-cache? false
                     :sec-ids #{[:probe 7]}
                     :val {:x 7}}}
             {:returned (tiered-fn 7)
              :seen @seen})))))

(deftest multi-cache-return-transform-test
  (doseq [[label strategy] [["tiered" m/tiered] ["consulting" m/consulting]]]
    (testing label
      (let [local (m/create (assoc inf-cache mc/ret-fn
                                   (fn [[id] response]
                                     (m/with-sec-id (:status response) [::local id]))))
            up (m/create inf-cache)
            mount-conf {mc/id ::transform}
            upstream-fn (m/bind (fn [id] (m/with-sec-id {:status 200} [::upstream id])) mount-conf up)
            f (m/memo (fn [_] (throw (AssertionError. "expected an upstream hit")))
                      mount-conf (strategy local up))]
        (upstream-fn 1)
        (is (= 200 (f 1)))
        (m/memo-clear-sec-id! [::local 1])
        (is (= [{} {[1] {:status 200}}] [(as-map local) (as-map up)]))
        (is (= 200 (f 1)))
        (m/memo-clear-sec-id! [::upstream 1])
        (is (= [{} {}] [(as-map local) (as-map up)])))))
  (testing "a transformed upstream do-not-cache result stays uncached"
    (let [calls (atom 0)
          local (m/create (assoc inf-cache mc/ret-fn (fn [_ response] (:status response))))
          up (m/create inf-cache)
          f (m/memo #(m/do-not-cache {:status (swap! calls inc)}) (m/tiered local up))]
      (is (= [1 2 {} {}] [(f) (f) (as-map local) (as-map up)]))))
  (testing "if-cached does not expose untransformed upstream values when local has a ret-fn"
    (are [strategy expected-before-call]
      (let [up (m/create inf-cache)
            local (m/create (assoc inf-cache mc/ret-fn (fn [_ response] (:status response))))
            mount-conf {mc/id ::probe-transform}
            f (m/memo (fn [_] (throw (AssertionError. "expected an upstream hit")))
                      mount-conf (strategy local up))
            up-fn (m/bind identity mount-conf up)]
        (m/memo-add! up-fn {[1] {:status 200 :body :raw}})
        (let [before (m/if-cached [v (f 1)] v :miss)
              loaded (f 1)
              after (m/if-cached [v (f 1)] v :miss)]
          (= [expected-before-call (if (= strategy m/daisy) {:status 200 :body :raw} 200)
              (if (= strategy m/daisy) {:status 200 :body :raw} 200)]
             [before loaded after])))
      m/tiered     :miss
      m/consulting :miss
      m/daisy      {:status 200 :body :raw})
    (let [up (m/create inf-cache)
          mount-conf {mc/id ::nested-probe-transform}
          up-fn (m/bind identity mount-conf up)
          make-transforming #(m/create (assoc inf-cache mc/ret-fn (fn [_ response] (:status response))))
          nested-tiered (m/create (m/tiered (m/create inf-cache) (make-transforming)))
          nested-consulting (m/create (m/consulting (m/create inf-cache) (make-transforming)))
          nested-daisy (m/create (m/daisy (m/create inf-cache) (make-transforming)))
          custom-local (reify ICache
                         (conf [_] {mc/ret-fn (fn [_ response] (:status response))})
                         (cached [_ segment args] (:status (apply (.getF segment) args)))
                         (ifCached [_ _ _] b/absent)
                         (invalidate [this _] this)
                         (invalidate [this _ _] this)
                         (invalidateAll [this] this)
                         (addEntries [this _ _] this)
                         (asMap [_] {})
                         (asMap [_ _] {}))
          f-nested-tiered (m/memo (fn [_] (throw (AssertionError. "expected an upstream hit")))
                                  mount-conf (m/tiered nested-tiered up))
          f-nested-consulting (m/memo (fn [_] (throw (AssertionError. "expected an upstream hit")))
                                      mount-conf (m/tiered nested-consulting up))
          f-nested-daisy (m/memo (fn [_] (throw (AssertionError. "expected an upstream hit")))
                                 mount-conf (m/tiered nested-daisy up))
          f-custom (m/memo (fn [_] (throw (AssertionError. "expected an upstream hit")))
                           mount-conf (m/tiered custom-local up))]
      (m/memo-add! up-fn {[1] {:status 200 :body :raw}})
      (is (= [[:miss 200 200]
              [{:status 200 :body :raw} {:status 200 :body :raw} {:status 200 :body :raw}]
              [:miss 200 200]
              [:miss 200 :miss]]
             [(let [before (m/if-cached [v (f-nested-tiered 1)] v :miss)
                    loaded (f-nested-tiered 1)
                    after (m/if-cached [v (f-nested-tiered 1)] v :miss)]
                [before loaded after])
              (let [before (m/if-cached [v (f-nested-consulting 1)] v :miss)
                    loaded (f-nested-consulting 1)
                    after (m/if-cached [v (f-nested-consulting 1)] v :miss)]
                [before loaded after])
              (let [before (m/if-cached [v (f-nested-daisy 1)] v :miss)
                    loaded (f-nested-daisy 1)
                    after (m/if-cached [v (f-nested-daisy 1)] v :miss)]
                [before loaded after])
              (let [before (m/if-cached [v (f-custom 1)] v :miss)
                    loaded (f-custom 1)
                    after (m/if-cached [v (f-custom 1)] v :miss)]
                [before loaded after])])))))

(deftest multi-cache-arity-test
  (let [tiered-f (m/memo (fn [& xs] (vec xs)) (m/tiered inf-cache inf-cache))
        consulting-f (m/memo (fn [& xs] (vec xs)) (m/consulting inf-cache inf-cache))]
    (are [f] (= [[] [1] [1 2 3]]
                [(f) (f 1) (f 1 2 3)])
      tiered-f
      consulting-f)))

(deftest multi-cache-invalidation-order-test
  (let [events (atom [])
        recording-cache (fn [label]
                          (reify ICache
                            (conf [_] {})
                            (cached [_ _ _] nil)
                            (ifCached [_ _ _] b/absent)
                            (invalidate [this _] (swap! events conj [label :segment]) this)
                            (invalidate [this _ _] (swap! events conj [label :key]) this)
                            (invalidateAll [this] (swap! events conj [label :all]) this)
                            (addEntries [this _ _] this)
                            (asMap [_] {})
                            (asMap [_ _] {})))
        cache (m/create (m/tiered (recording-cache :local) (recording-cache :upstream)))
        f (m/bind identity {} cache)]
    (m/memo-clear! f 1)
    (m/memo-clear! f)
    (m/memo-clear-cache! cache)
    (is (= [[:upstream :key] [:local :key]
            [:upstream :segment] [:local :segment]
            [:upstream :all] [:local :all]]
           @events))))

(deftest multi-cache-accessors-test
  (let [local (m/create inf-cache)
        up (m/create inf-cache)]
    (m/memo-add! (m/bind identity {mc/id ::local} local) {[1] :local})
    (m/memo-add! (m/bind identity {mc/id ::upstream} up) {[2] :upstream})
    (are [cfg] (let [mc-cache (m/create cfg)]
                 (= [true true cfg {[1] :local}]
                    [(identical? local (multi/delegate mc-cache))
                     (identical? up (multi/upstream mc-cache))
                     (b/conf mc-cache) (as-map mc-cache)]))
      (m/tiered local up)
      (m/consulting local up)
      (m/daisy local up))))

(deftest multi-cache-with-no-op-local-tier-test
  (are [strategy upstream-entries]
    (let [local (m/create {mc/type mc/none})
          upstream (m/create inf-cache)
          f (m/memo (fn [& xs] (vec xs)) {mc/id ::no-local} (strategy local upstream))]
      (m/memo-add! (m/bind identity {mc/id ::no-local} upstream) {[1] :upstream})
      (= [[] :upstream [2 3] {} upstream-entries]
         [(f) (f 1) (f 2 3) (m/as-map f) (as-map upstream)]))
    m/tiered {nil [] [1] :upstream [2 3] [2 3]}
    m/consulting {[1] :upstream}))

(deftest multi-cache-respects-a-segment-override-test
  (let [local (m/create inf-cache)
        upstream (m/create inf-cache)
        cache (m/create (m/tiered local upstream))
        calls (atom [])
        load-value (fn [x] (swap! calls conj x) (* 2 x))
        segment (proxy [Segment] [load-value identity ::custom-segment {}]
                  (withFn [loader]
                    (Segment. (fn [x] [:wrapped (loader x)]) identity ::custom-segment {})))]
    (is (= [[:wrapped 6] [:wrapped 6] [3] {'(3) [:wrapped 6]} {'(3) 6}]
           [(b/cached cache segment '(3)) (b/cached cache segment '(3)) @calls
            (b/as-map local segment) (b/as-map upstream segment)]))))
