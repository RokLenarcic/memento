(ns memento.bench-cases
  "Benchmark workloads covering Memento's user stories and core code paths."
  (:require [memento.caffeine :as caffeine]
            [memento.caffeine.config :as mcc]
            [memento.config :as mc]
            [memento.core :as m]
            [memento.mount :as mount]
            [memento.ns-scan :as ns-scan])
  (:import (java.io IOException)
           (java.util.concurrent CyclicBarrier ExecutorService Executors Future)
           (java.util.concurrent.atomic AtomicLong)
           (memento.base Durations)))

(def ^:private caf {mc/type mc/caffeine})
(def ^:private lite {mc/type mc/lite})

(defn- run-range-misses [f n]
  (loop [i 0 acc 0]
    (if (< i n)
      (recur (unchecked-inc i) (+ acc (long (f i))))
      acc)))

(defn- run-parallel [^ExecutorService pool tasks]
  (let [futures (mapv #(.submit pool ^Callable %) tasks)]
    (reduce (fn [acc ^Future fut] (+ acc (long (.get fut)))) 0 futures)))

(defn- build-meta-confs []
  (let [shared-cache (m/create caf)
        root-meta {mc/type mc/caffeine mc/ttl [5 :m] mc/tags [:req]}
        root-plus-cache {mc/tags [:req] mc/ttl [5 :m] mc/cache {mc/type mc/caffeine mc/size< 100}}
        root-plus-inst {mc/tags [:req] mc/ttl [5 :m] mc/cache shared-cache}
        legacy-meta {mc/cache {mc/type mc/caffeine mc/size< 100 mc/tags [:req]}}]
    {:run (fn []
            [(mount/meta-confs root-meta)
             (mount/meta-confs root-plus-cache)
             (mount/meta-confs root-plus-inst)
             (mount/meta-confs legacy-meta)])}))

(defn- build-bind-remount []
  (let [shared-cache (m/create caf)
        base-fn (m/memo identity caf)]
    {:run (fn []
            [(m/bind base-fn {mc/bind-mode :new} shared-cache)
             (m/bind base-fn {mc/bind-mode :keep} shared-cache)
             (m/bind base-fn {mc/bind-mode :stack} shared-cache)])}))

(defn- build-multimethod-hit []
  (let [mfn (clojure.lang.MultiFn. "bench-mm" identity :default #'clojure.core/global-hierarchy)
        _ (.addMethod mfn :a (fn [x] x))
        mm (m/memo mfn caf)]
    (mm :a)
    {:run (fn [] (mm :a))}))

(defn- build-ns-scan []
  (let [scan-var (intern (create-ns 'memento.bench-scan-target)
                         (with-meta 'target-fn {mc/type mc/caffeine mc/size< 10})
                         identity)]
    {:run (fn []
            (alter-var-root scan-var (constantly identity))
            (ns-scan/memoize-if-configured scan-var))}))

(defn- build-warm-hit [f conf args]
  (let [cached (m/memo f conf)]
    (apply cached args)
    {:run (case (count args)
            1 (let [[a] args] (fn [] (cached a)))
            2 (let [[a b] args] (fn [] (cached a b)))
            4 (let [[a b c d] args] (fn [] (cached a b c d))))}))

(defn- build-if-cached []
  (let [f (m/memo identity caf)]
    (f 1)
    {:run (fn []
            [(m/if-cached [v (f 1)] v :miss)
             (m/if-cached [v (f 2)] v :miss)])}))

(defn- build-key-fn-hits []
  (let [f-key (m/memo (fn [_ x] x) (assoc caf mc/key-fn rest))
        f-key* (m/memo (fn [_ x] x) (assoc caf mc/key-fn* (fn [_ x] x)))]
    (f-key :conn 1)
    (f-key* :conn 1)
    {:run (fn [] (+ (long (f-key :conn 1)) (long (f-key* :conn 1))))}))

(defn- build-ret-ex-fn []
  (let [io-ex (IOException. "bench")
        mapped-ex (RuntimeException. "mapped")
        f-cache (m/bind (fn [_] (throw io-ex))
                        {}
                        (m/create (assoc caf mc/ret-ex-fn (fn [_ _] mapped-ex))))
        f-mount (m/memo (fn [_] (throw io-ex))
                        (assoc caf mc/ret-ex-fn (fn [_ _] mapped-ex)))]
    {:run (fn []
            [(try (f-cache 1) (catch RuntimeException e e))
             (try (f-mount 1) (catch RuntimeException e e))])}))

(defn- build-parallel-hits []
  (let [pool (Executors/newFixedThreadPool 4)
        f (m/memo identity caf)]
    (dotimes [i 64] (f i))
    {:cleanup #(.shutdownNow pool)
     :run (fn []
            (run-parallel
              pool
              (repeat 4 (fn []
                          (loop [i 0 acc 0]
                            (if (< i 25000)
                              (recur (unchecked-inc i) (+ acc (long (f (bit-and i 63)))))
                              acc))))))}))

(defn- build-single-flight []
  (let [pool (Executors/newFixedThreadPool 4)
        barrier (CyclicBarrier. 4)]
    {:cleanup #(.shutdownNow pool)
     :run (fn []
            (let [f (m/memo identity caf)]
              (run-parallel
                pool
                (repeat 4 (fn []
                            (loop [k 0 acc 0]
                              (if (< k 200)
                                (do
                                  (.await barrier)
                                  (recur (unchecked-inc k) (+ acc (long (f k)))))
                                acc)))))))}))

(defn- build-mixed-read-clear []
  (let [pool (Executors/newFixedThreadPool 4)
        f (m/memo identity (assoc caf mc/size< 256))]
    {:cleanup #(.shutdownNow pool)
     :run (fn []
            (run-parallel
              pool
              (mapv (fn [tid]
                      (fn []
                        (loop [i 0 acc 0]
                          (if (< i 2000)
                            (let [k (bit-and (+ i (* tid 17)) 127)]
                              (when (zero? (bit-and i 63))
                                (m/memo-clear! f k))
                              (recur (unchecked-inc i) (+ acc (long (f k)))))
                            acc))))
                    (range 4))))}))

(defn- build-hit-during-unrelated-lockout []
  (let [f (m/memo #(m/with-sec-id % [:user %]) caf)
        finish! (atom nil)]
    (f 1)
    {:setup #(reset! finish! (m/start-invalidation! [:other 1] [:other 2] [:other 3] [:other 4]))
     :cleanup #(when-let [done! @finish!]
                 (reset! finish! nil)
                 (done! false))
     :run (fn [] (f 1))}))

(defn- build-hit-variable-expiry []
  (let [f (m/memo (fn [x]
                    (if (zero? (long x))
                      {:v x}
                      (with-meta {:v x} {mc/ttl [5 :m] mc/fade [2 :m]})))
                  (assoc caf mc/ttl [5 :m] mc/fade [2 :m] mcc/expiry mcc/meta-expiry))]
    (f 0)
    (f 1)
    {:run (fn [] [(f 0) (f 1)])}))

(defn- build-scoped-hit-and-enter []
  (let [f (m/memo identity {mc/tags [:bench-req] mc/type mc/caffeine})
        scoped-cache (m/create caf)]
    (m/with-caches :bench-req (constantly scoped-cache)
      (f 1))
    {:run (fn []
            (m/with-caches :bench-req (constantly scoped-cache)
              (f 1)))}))

(defn- build-scoped-hit-only []
  (let [f (m/memo identity {mc/tags [:bench-req-hit] mc/type mc/caffeine})
        scoped-cache (m/create caf)]
    (m/with-caches :bench-req-hit (constantly scoped-cache)
      (f 1))
    {:run (fn []
            (m/with-caches :bench-req-hit (constantly scoped-cache)
              (loop [i 0 acc 0]
                (if (< i 1000)
                  (recur (unchecked-inc i) (+ acc (long (f 1))))
                  acc))))}))

(defn- build-shared-cache-hits []
  (let [shared (m/create caf)
        f1 (m/bind identity {mc/id :s1} shared)
        f2 (m/bind identity {mc/id :s2} shared)]
    (f1 1)
    (f2 2)
    {:run (fn [] (+ (long (f1 1)) (long (f2 2))))}))

(defn- build-multi-cache-hits []
  (let [f-tiered (m/memo identity {} (m/tiered (m/create caf) (m/create caf)))
        f-consult (m/memo identity {} (m/consulting (m/create caf) (m/create caf)))
        f-daisy (m/memo identity {} (m/daisy (m/create caf) (m/create caf)))]
    (f-tiered 1)
    (f-consult 1)
    (f-daisy 1)
    {:run (fn [] (+ (long (f-tiered 1)) (long (f-consult 1)) (long (f-daisy 1))))}))

(defn- build-multi-cache-upstream-miss []
  (let [up (m/create caf)
        seed (m/bind identity {mc/id :multi-up} up)]
    (dotimes [i 100] (seed i))
    {:run (fn []
            (let [f-tiered (m/memo identity {mc/id :multi-up} (m/tiered (m/create caf) up))
                  f-consult (m/memo identity {mc/id :multi-up} (m/consulting (m/create caf) up))
                  f-daisy (m/memo identity {mc/id :multi-up} (m/daisy (m/create caf) up))]
              (loop [i 0 acc 0]
                (if (< i 100)
                  (recur (unchecked-inc i)
                         (+ acc (long (f-tiered i)) (long (f-consult i)) (long (f-daisy i))))
                  acc))))}))

(defn- build-events-warming []
  (let [evt-fn (m/evt-cache-add :seen (fn [[k v]] {[k] v}))
        f1 (m/memo identity {mc/tags [:bench-evt] mc/evt-fn evt-fn mc/type mc/caffeine})
        f2 (m/memo identity {mc/tags [:bench-evt] mc/evt-fn evt-fn mc/type mc/caffeine})]
    {:run (fn []
            (m/memo-clear! f1)
            (m/memo-clear! f2)
            (dotimes [i 250]
              (m/fire-event! :bench-evt [:seen [i i]])))}))

(defn- sample-entries [n]
  (into {} (map (fn [i]
                  [[i] (if (zero? (bit-and i 1)) i (m/with-sec-id i [:item i]))]))
        (range n)))

(defn- build-memo-add []
  (let [entries (sample-entries 1000)]
    {:run (fn []
            (let [f (m/memo identity {mc/id :add mc/type mc/caffeine})]
              (m/memo-add! f entries)))}))

(defn- build-to-and-load-data []
  (let [src (m/memo identity {mc/id :export mc/type mc/caffeine})
        _ (m/memo-add! src (sample-entries 1000))
        exported (caffeine/to-data (m/active-cache src))]
    {:run (fn []
            (let [dest (m/create caf)]
              (caffeine/load-data dest exported)
              (caffeine/to-data dest)))}))

(def cases
  [{:id "setup/memo-create-and-bind"
    :build (fn []
             {:run (fn []
                     (m/memo identity {mc/type mc/caffeine mc/size< 100 mc/ttl [5 :m]
                                       mc/key-fn rest mc/ret-fn (fn [_ v] v) mc/ret-ex-fn (fn [_ e] e)}))})}
   {:id "setup/meta-confs" :build build-meta-confs}
   {:id "setup/bind-remount-modes" :build build-bind-remount}
   {:id "setup/multimethod-hit" :build build-multimethod-hit}
   {:id "setup/ns-scan-memoize" :build build-ns-scan}
   {:id "lookup/hit-caffeine" :build #(build-warm-hit identity caf [1])}
   {:id "lookup/hit-lite" :build #(build-warm-hit identity lite [1])}
   {:id "lookup/hit-multi-arg"
    :build #(build-warm-hit (fn [a b c d] (+ (long a) (long b) (long c) (long d))) caf [1 2 3 4])}
   {:id "lookup/hit-cached-nil" :build #(build-warm-hit (constantly nil) caf [1])}
   {:id "lookup/hit-with-sec-id" :build #(build-warm-hit (fn [x] (m/with-sec-id x [:user x])) caf [1])}
   {:id "lookup/if-cached-hit-and-miss" :build build-if-cached}
   {:id "lookup/hit-key-fn-and-star" :build build-key-fn-hits}
   {:id "lookup/miss-caffeine-10k"
    :build (fn [] {:run (fn [] (run-range-misses (m/memo identity caf) 10000))})}
   {:id "lookup/miss-lite-10k"
    :build (fn [] {:run (fn [] (run-range-misses (m/memo identity lite) 10000))})}
   {:id "lookup/miss-size-limit-50k"
    :build (fn [] {:run (fn [] (run-range-misses (m/memo identity (assoc caf mc/size< 100)) 50000))})}
   {:id "lookup/miss-ret-fn-do-not-cache"
    :build (fn []
             (let [f (m/memo identity (assoc caf mc/ret-fn (fn [_ v] (m/do-not-cache v))))]
               {:run (fn [] (f 1))}))}
   {:id "lookup/miss-ret-ex-fn" :build build-ret-ex-fn}
   {:id "lookup/miss-with-sec-id-5k"
    :build (fn []
             {:run (fn [] (run-range-misses (m/memo #(m/with-sec-id % [:u %]) caf) 5000))})}
   {:id "concurrency/parallel-hits-4-threads" :build build-parallel-hits}
   {:id "concurrency/single-flight-joiners" :build build-single-flight}
   {:id "concurrency/mixed-read-clear-4-threads" :build build-mixed-read-clear}
   {:id "invalidation/clear-key-and-segment"
    :build (fn []
             {:run (fn []
                     (let [f (m/memo identity caf)]
                       (dotimes [i 500] (f i))
                       (dotimes [i 50] (m/memo-clear! f i))
                       (m/memo-clear! f)))})}
   {:id "invalidation/clear-sec-id-fanout"
    :build (fn []
             {:run (fn []
                     (let [f1 (m/memo #(m/with-sec-id % [:ent %]) caf)
                           f2 (m/memo #(m/with-sec-id % [:ent %]) caf)]
                       (dotimes [i 200] (f1 i) (f2 i))
                       (dotimes [i 200] (m/memo-clear-sec-id! [:ent i]))))})}
   {:id "invalidation/with-invalidation-cycle"
    :build (fn [] {:run (fn [] (m/with-invalidation [[:u 1] [:u 2] [:u 3]] :ok))})}
   {:id "invalidation/hit-during-unrelated-lockout" :build build-hit-during-unrelated-lockout}
   {:id "expiry/durations-parse"
    :build (fn []
             (let [big-val 10N]
               {:run (fn []
                       (+ (Durations/nanos 60)
                          (Durations/nanos [5 :m])
                          (Durations/millis [250 :ms])
                          (Durations/nanos big-val)
                          (Durations/millis [2 :s])))}))}
   {:id "expiry/hit-ttl-and-fade"
    :build #(build-warm-hit identity (assoc caf mc/ttl [5 :m] mc/fade [2 :m]) [1])}
   {:id "expiry/hit-variable-expiry-meta" :build build-hit-variable-expiry}
   {:id "expiry/miss-variable-expiry-5k"
    :build (fn []
             {:run (fn []
                     (let [f (m/memo (fn [x]
                                       (if (zero? (bit-and (long x) 1))
                                         x
                                         (with-meta {:v x} {mc/ttl [5 :m] mc/fade [2 :m]})))
                                     (assoc caf mc/ttl [5 :m] mc/fade [2 :m] mcc/expiry mcc/meta-expiry))]
                       (dotimes [i 5000] (f i))))})}
   {:id "expiry/miss-weight-and-listener-10k"
    :build (fn []
             (let [evicted (AtomicLong.)
                   next-key (AtomicLong.)
                   f (m/memo identity (assoc caf
                                             mcc/weight< 100
                                             mcc/kv-weight (fn [_ _ _] 1)
                                             mcc/removal-listener (fn [_ _ _ _] (.incrementAndGet evicted))))]
               {:run (fn []
                       (let [start (.getAndAdd next-key 10000)
                             end (+ start 10000)]
                         (loop [i start acc 0]
                           (if (< i end)
                             (recur (unchecked-inc i) (+ acc (long (f i))))
                             (+ acc (.get evicted))))))}))}
   {:id "expiry/hit-soft-values" :build #(build-warm-hit identity (assoc caf mcc/soft-values true) [1])}
   {:id "composition/scoped-cache-hit-and-enter" :build build-scoped-hit-and-enter}
   {:id "composition/scoped-cache-1k-hits" :build build-scoped-hit-only}
   {:id "composition/shared-cache-hits" :build build-shared-cache-hits}
   {:id "composition/multi-cache-hits" :build build-multi-cache-hits}
   {:id "composition/multi-cache-upstream-miss" :build build-multi-cache-upstream-miss}
   {:id "composition/events-warming-batch" :build build-events-warming}
   {:id "composition/memo-add-1k" :build build-memo-add}
   {:id "composition/to-data-and-load-data-1k" :build build-to-and-load-data}])

(defn case-by-id [id]
  (some #(when (= id (:id %)) %) cases))
