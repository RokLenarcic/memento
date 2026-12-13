(ns memento.secondary-index-test
  (:require [clojure.test :refer [deftest is testing]]
            [memento.base :as b]
            [memento.core :as m]
            [memento.config :as mc])
  (:import (clojure.lang ExceptionInfo MultiFn)
           (java.lang.ref ReferenceQueue WeakReference)
           (memento.base EntryMeta)
           (memento.caffeine SecondaryIndex)))

(def ^:private inf {mc/type mc/caffeine})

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
      (try
        (is (= [true true 3] [(deref ready-a 5000 :timeout) (deref ready-b 5000 :timeout) @calls]))
        (m/memo-clear-sec-id! [:user 1])
        (is (= [{} {} {}]
               [(b/as-map root-cache) (b/as-map scoped-a) (b/as-map scoped-b)]))
        (finally (deliver release true)))
      (is (= {:scoped-values #{4 5} :calls-after-scopes 5 :root-value 6 :calls-after-root 6}
             {:scoped-values (set [(deref result-a 5000 :timeout) (deref result-b 5000 :timeout)])
              :calls-after-scopes @calls
              :root-value (f)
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

(deftest nil-secondary-id-can-be-invalidated-test
  (let [calls (atom 0)
        f (m/memo (fn [x] (m/with-sec-id [x (swap! calls inc)] nil)) inf)]
    (is (= [1 1] (f 1)))
    (m/memo-clear-sec-id! nil)
    (is (= {:cleared {} :reloaded [1 2]}
           {:cleared (m/as-map f) :reloaded (f 1)}))
    (m/with-invalidation [nil] :updated)
    (is (= {:cleared {} :reloaded [1 3]}
           {:cleared (m/as-map f) :reloaded (f 1)}))))

(deftest with-invalidation-clears-only-after-success-test
  (let [f (m/memo (fn [value] (m/with-sec-id value [:with-invalidation value])) inf)]
    (f 1)
    (is (= [:updated {}]
           [(m/with-invalidation [[:with-invalidation 1]] :updated) (m/as-map f)]))
    (f 1)
    (is (thrown-with-msg? ExceptionInfo #"write failed"
                          (m/with-invalidation [[:with-invalidation 1]]
                            (throw (ex-info "write failed" {})))))
    (is (= {[1] 1} (m/as-map f)))))

(deftest with-invalidation-accepts-array-ids-and-a-leading-map-test
  (let [f (m/memo #(m/with-sec-id :cached ::array-id) inf)]
    (f)
    (is (= [:updated {}]
           [(m/with-invalidation (object-array [::array-id])
              {:pre [false]}
              :updated)
            (m/as-map f)]))))

(defn- with-invalidation-backends [backends run-test]
  (try
    (doseq [[cache-type start finalize] backends]
      (.addMethod ^MultiFn b/start-secondary-invalidation! cache-type start)
      (.addMethod ^MultiFn b/finalize-invalidation! cache-type finalize))
    (run-test)
    (finally
      (doseq [[cache-type] backends]
        (remove-method b/start-secondary-invalidation! cache-type)
        (remove-method b/finalize-invalidation! cache-type)))))

(deftest with-invalidation-preserves-body-failure-when-abort-fails-test
  (let [failure (ex-info "write failed" {})
        abort-failure (ex-info "abort failed" {})]
    (doseq [[label cleanup suppressed] [["shared failure" failure []]
                                        ["distinct failures" abort-failure [abort-failure]]]]
      (testing label
        (let [completions (atom [])
              finalize (fn [_ ids _ invalidate?]
                         (swap! completions conj [ids invalidate?])
                         (throw cleanup))]
          (with-invalidation-backends
            [[::abort (constantly nil) finalize]]
            (fn []
              (let [caught (try
                             (m/with-invalidation [::cleanup] (throw failure))
                             (catch ExceptionInfo e e))]
                (is (= [failure suppressed [[[::cleanup] false]]]
                       [caught (some-> ^Throwable caught .getSuppressed vec) @completions]))))))))))

(deftest secondary-invalidation-without-ids-skips-backends-test
  (let [events (atom [])]
    (with-invalidation-backends
      [[::empty (fn [& _] (swap! events conj :start))
        (fn [& _] (swap! events conj :finalize))]]
      (fn []
        (let [finish! (m/start-invalidation!)
              empty-ids []]
          (is (= [nil :ok []] [(finish! true) (m/with-invalidation empty-ids :ok) @events]))
          (is (thrown-with-msg? IllegalStateException #"already completed" (finish! false))))))))

(deftest secondary-invalidation-finalizes-all-started-backends-test
  (let [events (atom [])
        start (fn [cache-type ids]
                (swap! events conj [:start cache-type ids])
                {:started cache-type})
        finalize (fn [cache-type ids state invalidate?]
                   (swap! events conj [:finalize cache-type ids state invalidate?]))]
    (with-invalidation-backends
      [[::failing start (fn [& args]
                          (apply finalize args)
                          (throw (ex-info "backend failed" {})))]
       [::successful start finalize]]
      (fn []
        (is (thrown-with-msg? ExceptionInfo #"backend failed"
                              ((m/start-invalidation! [:dispatch 1]) true)))
        (is (= [#{[:start ::failing [[:dispatch 1]]]
                  [:start ::successful [[:dispatch 1]]]}
                #{[:finalize ::failing [[:dispatch 1]] {:started ::failing} true]
                  [:finalize ::successful [[:dispatch 1]] {:started ::successful} true]}]
               [(set (take 2 @events)) (set (drop 2 @events))]))))))

(deftest secondary-invalidation-start-failure-aborts-started-backends-test
  (let [events (atom [])]
    (with-invalidation-backends
      [[::good-start (fn [_ _] (swap! events conj :good-start) :state)
        (fn [_ _ state invalidate?] (swap! events conj [:good-finalize state invalidate?]))]
       [::bad-start (fn [_ _] (swap! events conj :bad-start) (throw (ex-info "start failed" {})))
        (fn [& _] (swap! events conj :bad-finalize))]]
      (fn []
        (is (thrown-with-msg? ExceptionInfo #"start failed"
                              (m/memo-clear-sec-id! [:start-failure 1])))
        (is (= [#{:good-start :bad-start} [[:good-finalize :state false]]]
               [(set (take 2 @events)) (drop 2 @events)]))))))

(deftest invalidation-backend-failures-test
  (let [failure-a (ex-info "backend A failed" {})
        failure-b (ex-info "backend B failed" {})]
    (doseq [[label errors suppressed-count]
            [["shared exception is not self-suppressed" [failure-a failure-a] 0]
             ["distinct exceptions are retained" [failure-a failure-b] 1]]]
      (testing label
        (let [failures (atom [])
              backends (mapv (fn [cache-type failure]
                               [cache-type (constantly :started)
                                (fn [& _] (swap! failures conj failure) (throw failure))])
                             [::failure-a ::failure-b] errors)]
          (with-invalidation-backends
            backends
            (fn []
              (let [caught (try ((m/start-invalidation! ::backend-failure) true)
                                (catch ExceptionInfo e e))]
                (is (= [(frequencies errors) (first @failures) (vec (take suppressed-count (rest @failures)))]
                       [(frequencies @failures) caught (some-> ^Throwable caught .getSuppressed vec)]))))))))))
