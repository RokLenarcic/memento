(ns memento.cache-clear-test
  (:require [clojure.test :refer [deftest is testing]]
            [memento.caffeine :as caffeine]
            [memento.core :as m]
            [memento.config :as mc]
            [memento.caffeine.config :as mcc]
            [memento.test-support :refer [await-load await-parked call-in-background]])
  (:import (java.lang Thread$State)
           (java.util.concurrent Executor Semaphore)
           (memento.base CacheKey)
           (memento.caffeine CaffeineCache_ Expiry)))

(def ^:private inf {mc/type mc/caffeine})

(def ^:private segment-and-cache-clears
  [["segment" m/memo-clear!]
   ["cache" #(m/memo-clear-cache! (m/active-cache %))]])

(deftest direct-clear-discards-result-even-if-loader-keeps-running-test
  (doseq [[scope clear!] segment-and-cache-clears]
    (testing scope
      (let [started (promise)
            release (Semaphore. 0)
            calls (atom 0)
            retry-interrupted? (atom nil)
            f (m/memo (fn []
                        (let [n (swap! calls inc)]
                          (if (= n 1)
                            (do
                              (deliver started true)
                              ;; Return a stale value even when the clear interrupts this load.
                              (.acquireUninterruptibly release))
                            (reset! retry-interrupted? (.isInterrupted (Thread/currentThread))))
                          n))
                      inf)
            load (future (f))]
        (try
          (is (true? (deref started 5000 :timeout)))
          (clear! f)
          (finally (.release release)))
        (is (= {:result 2 :calls 2 :cached {nil 2} :retry-interrupted? false}
               {:result (deref load 5000 :timeout) :calls @calls
                :cached (m/as-map f) :retry-interrupted? @retry-interrupted?}))))))

(deftest direct-clear-interrupts-loader-but-not-retry-test
  (doseq [[scope clear!] segment-and-cache-clears]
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
          (finally (deliver release true)))))))

(deftest load-started-after-clear-can-publish-test
  (let [a (atom 0)
        c (m/memo (fn [] (swap! a inc)) inf)]
    (m/memo-clear! c)
    (is (= {:result 1 :map {nil 1}}
           {:result (c) :map (m/as-map c)}))))

(deftest joiner-sees-retried-value-after-invalidate-during-load-test
  (doseq [[scope clear!] (cons ["key" #(m/memo-clear! % :key)] segment-and-cache-clears)]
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

(defn- start-paused-publication [cache-config]
  (let [calls (atom 0)
        publishing (promise)
        release (promise)
        pause-first-result (fn [value]
                             (when (= value 1)
                               (deliver publishing true)
                               @release))
        f (m/memo #(swap! calls inc) (assoc (cache-config pause-first-result) mc/id ::publishing))]
    {:f f :calls calls :publishing publishing :release release :loader (future (f))}))

(deftest segment-clear-retries-a-load-publishing-through-the-sweep-test
  (let [{:keys [f calls publishing release loader]}
        (start-paused-publication
          (fn [pause]
            (assoc inf mcc/expiry
                   (reify Expiry
                     (ttl [_ _ _ value] (pause value) [60 :s])
                     (fade [_ _ _ _] nil)))))]
    (try
      (is (true? (deref publishing 5000 :timeout)))
      (let [[thread clearing] (call-in-background #(do (m/memo-clear! f) :cleared))]
        ;; The clear has recorded its epoch and is waiting on the replacement.
        (is (await-parked thread CaffeineCache_ "invalidateObservedEntry" Thread$State/BLOCKED))
        (deliver release true)
        (is (= [2 :cleared 2 {nil 2}]
               [(deref loader 5000 :timeout) (deref clearing 5000 :timeout) @calls (m/as-map f)])))
      (finally (deliver release true)))))

(deftest segment-clear-retries-a-publishing-load-with-an-expired-promise-test
  (let [now (atom 0)
        {:keys [f calls publishing release loader]}
        (start-paused-publication
          (fn [pause]
            (assoc inf mc/ttl [1 :s] mcc/ticker #(deref now) mcc/weight< 100
                   mcc/kv-weight (fn [_ _ value] (pause value) 1))))
        ^CaffeineCache_ cache (m/active-cache f)]
    (try
      (is (true? (deref publishing 5000 :timeout)))
      (reset! now 2000000000)
      (is (nil? (.get (.rawMap cache) (CacheKey. ::publishing nil))))
      (let [clearing (future (m/memo-clear! f) :cleared)]
        (is (= :cleared (deref clearing 5000 :timeout)))
        (deliver release true)
        (is (= [2 :cleared 2 {nil 2}]
               [(deref loader 5000 :timeout) (deref clearing 5000 :timeout) @calls (m/as-map f)])))
      (finally (deliver release true)))))

(defn- pause-first-executor-task [calling-thread reached resume]
  (reify Executor
    (execute [_ task]
      (when (and (identical? (Thread/currentThread) (deref calling-thread 0 nil))
                 (not (realized? reached)))
        (deliver reached true)
        @resume)
      (.run ^Runnable task))))

(deftest segment-clear-retries-uncached-loads-test
  (doseq [cache-type [mc/caffeine mc/lite]]
    (testing (str cache-type)
      (let [calls (atom 0)
            removing (promise)
            resume (promise)
            first-load (promise)
            conf {mc/type cache-type mc/ttl 60}
            ;; Removal has updated storage, but has not returned to the loader.
            builder (doto (caffeine/conf->builder conf)
                      (.executor (pause-first-executor-task first-load removing resume)))
            cache (CaffeineCache_. conf builder (= cache-type mc/caffeine))
            f (m/bind (fn []
                        (let [value (swap! calls inc)]
                          (when (= value 1) (deliver first-load (Thread/currentThread)))
                          (m/do-not-cache value)))
                      {} cache)
            loader (future (f))]
        (try
          (is (true? (deref removing 5000 :timeout)))
          (m/memo-clear! f)
          (deliver resume true)
          (is (= [2 2 {}] [(deref loader 5000 :timeout) @calls (m/as-map f)]))
          (finally (deliver resume true)))))))

(deftest segment-clear-retries-when-an-exception-is-being-transformed-test
  (let [calls (atom 0)
        loading (promise)
        fail-load (promise)
        clear-thread (promise)
        removed (promise)
        finish-clear (promise)
        mapping (promise)
        finish-mapping (promise)
        failure (ex-info "stale failure" {})
        conf (assoc inf mc/ttl 60
                    mc/ret-ex-fn (fn [_ error]
                                   (deliver mapping error)
                                   (try @finish-mapping (catch InterruptedException _ nil))
                                   failure))
        ;; The clear has removed the promise but has not invalidated it yet.
        builder (doto (caffeine/conf->builder conf)
                  (.executor (pause-first-executor-task clear-thread removed finish-clear)))
        f (m/bind (fn []
                    (if (= 1 (swap! calls inc))
                      (do (deliver loading true) @fail-load (throw failure))
                      :fresh))
                  {} (CaffeineCache_. conf builder true))
        loader (future (f))]
    (try
      (is (true? (deref loading 5000 :timeout)))
      (let [clearing (future
                       (deliver clear-thread (Thread/currentThread))
                       (m/memo-clear! f)
                       :cleared)]
        (is (true? (deref removed 5000 :timeout)))
        (deliver fail-load true)
        (is (identical? failure (deref mapping 5000 :timeout)))
        (deliver finish-clear true)
        (is (= :cleared (deref clearing 5000 :timeout)))
        (deliver finish-mapping true)
        (is (= [:fresh 2 {nil :fresh}] [(deref loader 5000 :timeout) @calls (m/as-map f)])))
      (finally
        (deliver fail-load true)
        (deliver finish-clear true)
        (deliver finish-mapping true)))))

(deftest segment-clear-discards-an-overlapping-indexed-manual-write-test
  (let [publishing (promise)
        resume (promise)
        expiry (reify Expiry
                 (ttl [_ _ _ value]
                   (when (= value :rejected)
                     (deliver publishing true)
                     @resume)
                   [60 :s])
                 (fade [_ _ _ _] nil))
        ^CaffeineCache_ cache (m/create (assoc inf mcc/expiry expiry))
        f (m/bind identity {mc/id ::rejected-manual} cache)
        sibling (m/bind identity {mc/id ::retained-manual} cache)
        sec-id ::shared-manual]
    (m/memo-add! sibling {[:key] (m/with-sec-id :retained sec-id)})
    (let [writer (future (m/memo-add! f {[:key] (m/with-sec-id :rejected sec-id)}) :done)]
      (try
        (is (true? (deref publishing 5000 :timeout)))
        ;; The entry is not yet visible to the segment clear's sweep.
        (m/memo-clear! f)
        (deliver resume true)
        (is (= [:done nil {} {[:key] :retained}]
               [(deref writer 5000 :timeout)
                (.get (.rawMap cache) (CacheKey. ::rejected-manual [:key]))
                (m/as-map f) (m/as-map sibling)]))
        (m/memo-clear-sec-id! sec-id)
        (is (= {} (m/as-map sibling)))
        (finally (deliver resume true))))))

(defn- start-paused-segment-clear [load now]
  (let [clear-thread (promise)
        reached-sweep (promise)
        resume-sweep (promise)
        conf (assoc inf mc/ttl 1
                    mcc/ticker (fn []
                                 (when (and (identical? (Thread/currentThread) (deref clear-thread 0 nil))
                                            (not (realized? reached-sweep)))
                                   ;; The clear has taken its epoch and is about to read the first entry.
                                   (deliver reached-sweep true)
                                   @resume-sweep)
                                 @now))
        builder (doto (caffeine/conf->builder conf)
                  (.executor (reify Executor (execute [_ task] (.run ^Runnable task)))))
        f (m/bind load {} (CaffeineCache_. conf builder true))]
    (m/memo-add! f {[] :old})
    {:f f :reached-sweep reached-sweep :resume-sweep resume-sweep
     :clearing (future
                 (deliver clear-thread (Thread/currentThread))
                 (m/memo-clear! f)
                 :cleared)}))

(deftest segment-clear-preserves-entry-written-after-its-epoch-test
  (let [{:keys [f clearing reached-sweep resume-sweep]}
        (start-paused-segment-clear (constantly :unexpected-load) (atom 0))]
    (try
      (is (true? (deref reached-sweep 5000 :timeout)))
      (m/memo-add! f {[] :new})
      (deliver resume-sweep true)
      (is (= [:cleared :new] [(deref clearing 5000 :timeout)
                              (m/if-cached [value (f)] value :missing)]))
      (finally (deliver resume-sweep true)))))

(deftest segment-clear-preserves-load-started-after-its-epoch-test
  (let [loading (promise)
        finish-load (promise)
        calls (atom 0)
        now (atom 0)
        {:keys [f clearing reached-sweep resume-sweep]}
        (start-paused-segment-clear #(do (swap! calls inc) (deliver loading true) @finish-load :loaded) now)]
    (try
      (is (true? (deref reached-sweep 5000 :timeout)))
      ;; Expire the original entry to start a new load before the clear can sweep.
      (reset! now 2000000000)
      (let [loader (future (try (f) (catch InterruptedException _ :interrupted)))]
        (is (true? (deref loading 5000 :timeout)))
        (deliver resume-sweep true)
        (is (= :cleared (deref clearing 5000 :timeout)))
        (deliver finish-load true)
        (is (= [:loaded 1 {nil :loaded}]
               [(deref loader 5000 :timeout) @calls (m/as-map f)])))
      (finally
        (deliver resume-sweep true)
        (deliver finish-load true)))))
