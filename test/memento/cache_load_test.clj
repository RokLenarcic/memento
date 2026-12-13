(ns memento.cache-load-test
  (:require [clojure.test :refer [deftest is testing]]
            [memento.base :as b]
            [memento.core :as m]
            [memento.config :as mc]
            [memento.test-support :refer [await-load call-in-background]])
  (:import (java.io IOException)
           (memento.base EntryMeta)))

(def ^:private inf {mc/type mc/caffeine})

(defn- pause-first-load [calls [started release] first-load retry-load]
  (fn []
    (let [n (swap! calls inc)]
      (if (= n 1)
        (do
          (deliver started true)
          @release
          (first-load n))
        (retry-load n)))))

(defn- run-overlapping-loads [load [started release] joiner-count]
  (let [loader (future (load))]
    (try
      (let [started? (deref started 5000 :timeout)
            joiners (vec (repeatedly joiner-count #(call-in-background load)))
            joined? (every? await-load (map first joiners))]
        (deliver release true)
        {:started? started?
         :joined? joined?
         :results (mapv #(deref % 5000 :timeout) (cons loader (map second joiners)))})
      (finally (deliver release true)))))

(deftest concurrent-loads-share-a-result-test
  (doseq [[label wrap expected-cache next-value expected-calls]
          [["cached result" identity {nil 1} 1 1]
           ["do-not-cache result" m/do-not-cache {} 2 2]]]
    (testing label
      (let [calls (atom 0)
            gate [(promise) (promise)]
            f (m/memo (pause-first-load calls gate wrap wrap) inf)]
        (is (= {:overlap {:started? true :joined? true :results [1 1 1 1 1]}
                :calls-after-overlap 1
                :cache-after-overlap expected-cache
                :next-value next-value
                :calls-after-next expected-calls
                :cache-after-next expected-cache}
               {:overlap (run-overlapping-loads f gate 4)
                :calls-after-overlap @calls
                :cache-after-overlap (m/as-map f)
                :next-value (f)
                :calls-after-next @calls
                :cache-after-next (m/as-map f)}))))))

(deftest if-cached-failed-load-is-absent-test
  (let [started (promise)
        release (promise)
        c (m/memo (fn []
                    (deliver started true)
                    @release
                    (throw (IOException.)))
                  inf)
        loader (future (try (c) (catch IOException e e)))]
    (try
      (is (= [true true]
             [(deref started 5000 :timeout)
              (identical? EntryMeta/absent (b/if-cached (m/active-cache c) (.segment c) nil))]))
      (deliver release true)
      (is (= [true true]
             [(instance? IOException (deref loader 5000 :timeout))
              (identical? EntryMeta/absent (b/if-cached (m/active-cache c) (.segment c) nil))]))
      (finally (deliver release true)))))

(defn- failing-load [failure]
  (fn [_] (throw failure)))

(deftest concurrent-joiners-observe-load-outcomes-test
  (let [failure (ex-info "loader failure" {})
        io-failure (IOException. "loader I/O failure")
        original (IllegalStateException. "original loader failure")
        mapped (ex-info "mapped failure" {})
        mount-mapped (RuntimeException. "mount mapped failure")
        throwing-load (failing-load failure)
        map-io (fn [_ ex] (when (identical? io-failure ex) mount-mapped))]
    (doseq [[label first-load mount-conf cache-conf results cached next-value calls]
            [["nil is cached" (constantly nil) {} inf
              [nil nil] {nil nil} nil 1]
             ["loader exception is shared" throwing-load {} inf
              [failure failure] {} :recovered 2]
             ["mount handler maps the exception" (failing-load io-failure) {mc/ret-ex-fn map-io} inf
              [mount-mapped mount-mapped] {} :recovered 2]
             ["cache handler maps the exception" throwing-load {} (assoc inf mc/ret-ex-fn (constantly mapped))
              [mapped mapped] {} :recovered 2]
             ["nil from the cache handler preserves the exception" (failing-load original) {}
              (assoc inf mc/ret-ex-fn (constantly nil))
              [original original] {} :recovered 2]
             ["throwing cache handler lets the joiner retry" throwing-load {}
              (assoc inf mc/ret-ex-fn (fn [_ _] (throw mapped)))
              [mapped :recovered] {nil :recovered} :recovered 2]]]
      (testing label
        (let [loads (atom 0)
              gate [(promise) (promise)]
              f (m/memo (pause-first-load loads gate first-load (constantly :recovered))
                        mount-conf cache-conf)
              read-result #(try (f) (catch Exception e e))]
          (is (= {:overlap {:started? true :joined? true :results results}
                  :cached cached :next-value next-value :calls calls}
                 {:overlap (run-overlapping-loads read-result gate 1)
                  :cached (m/as-map f) :next-value (f) :calls @loads})))))))

(deftest interrupting-joiner-keeps-loader-result-test
  (let [started (promise)
        release (promise)
        f (m/memo #(do (deliver started true) @release :loaded) inf)
        loader (future (f))]
    (try
      (is (true? (deref started 5000 :timeout)))
      (let [[thread joiner] (call-in-background #(try (f) (catch InterruptedException _ :interrupted)))]
        (when (is (await-load thread))
          (.interrupt ^Thread @thread))
        (is (= :interrupted (deref joiner 5000 :timeout))))
      (finally (deliver release true)))
    (is (= [:loaded {nil :loaded}] [(deref loader 5000 :timeout) (m/as-map f)]))))

(defn- invocation-frames [wrap]
  (let [frames (atom nil)
        user-fn (fn [x]
                  (reset! frames (mapv (fn [^StackTraceElement e]
                                         (str (.getClassName e) "." (.getMethodName e)))
                                       (.getStackTrace (Thread/currentThread))))
                  x)
        f (wrap user-fn)]
    (f 1)
    (let [fs @frames
          start (first (keep-indexed (fn [i s] (when (= "clojure.lang.AFn.applyToHelper" s) i)) fs))
          end (first (keep-indexed (fn [i s] (when (= "memento.mount.CachedFn.invoke" s) i)) fs))]
      (count (subvec fs start (inc end))))))

(deftest cached-invocation-stack-depth-test
  (let [pass-ret (fn [_ v] v)
        pass-ex (fn [_ e] e)]
    (is (= {:caffeine 4
            :lite 4
            :none 3
            :ret-fn 8
            :ret-ex-fn 8
            :ret-fn+ret-ex-fn 8
            :tiered 6
            :consulting 5
            :daisy 5}
           {:caffeine (invocation-frames #(m/memo % inf))
            :lite (invocation-frames #(m/memo % {mc/type mc/lite}))
            :none (invocation-frames #(m/memo % {mc/type mc/none}))
            :ret-fn (invocation-frames #(m/memo % (assoc inf mc/ret-fn pass-ret)))
            :ret-ex-fn (invocation-frames #(m/memo % (assoc inf mc/ret-ex-fn pass-ex)))
            :ret-fn+ret-ex-fn (invocation-frames #(m/memo % (assoc inf mc/ret-fn pass-ret mc/ret-ex-fn pass-ex)))
            :tiered (invocation-frames #(m/memo % {} (m/tiered inf inf)))
            :consulting (invocation-frames #(m/memo % {} (m/consulting inf inf)))
            :daisy (invocation-frames #(m/memo % {} (m/daisy inf inf)))}))))
