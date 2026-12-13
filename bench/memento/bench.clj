(ns memento.bench
  "Isolated-JVM Criterium benchmark runner and baseline comparator for Memento."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [criterium.core :as cc]
            [memento.bench-cases :as cases]))

(def ^:private result-prefix "BENCH_RESULT ")

(defn- format-ns [ns-val]
  (cond
    (>= ns-val 1e6) (format "%.3f ms" (/ ns-val 1e6))
    (>= ns-val 1e3) (format "%.3f us" (/ ns-val 1e3))
    :else (format "%.2f ns" ns-val)))

(defn- extract-stats [id res]
  (let [[mean] (:mean res)
        [variance] (:variance res)
        [lower-q] (:lower-q res)
        [upper-q] (:upper-q res)]
    {:id id
     :mean-ns (* 1e9 mean)
     :std-dev-ns (* 1e9 (Math/sqrt variance))
     :lower-q-ns (* 1e9 lower-q)
     :upper-q-ns (* 1e9 upper-q)
     :samples (:sample-count res)}))

(defn run-one
  [id {:keys [samples warmup-ms target-ms]
       :or {samples 20 warmup-ms 3000 target-ms 150}}]
  (let [spec (or (cases/case-by-id id)
                 (throw (ex-info (str "Unknown benchmark: " id) {:id id})))
        {:keys [setup cleanup run]} ((:build spec))]
    (when setup (setup))
    (try
      (let [opts {:samples samples
                  :warmup-jit-period (* (long warmup-ms) 1000000)
                  :target-execution-time (* (long target-ms) 1000000)}]
        (extract-stats id (cc/benchmark* run opts)))
      (finally
        (when cleanup (cleanup))))))

(defn- parse-result-line [id output]
  (or (some #(when (str/starts-with? % result-prefix)
               (edn/read-string (subs % (count result-prefix))))
            (str/split-lines output))
      (throw (ex-info (str "No result line found for " id) {:id id :output output}))))

(defn- spawn-one [id {:keys [samples warmup-ms target-ms]}]
  (let [java-bin (str (io/file (System/getProperty "java.home") "bin" "java"))
        cmd [java-bin "-Xmx4g" "-XX:-UsePerfData"
             "-cp" (System/getProperty "java.class.path")
             "clojure.main" "-m" "memento.bench"
             "--run" id
             "--samples" (str samples)
             "--warmup-ms" (str warmup-ms)
             "--target-ms" (str target-ms)]
        proc (.start (doto (ProcessBuilder. ^java.util.List cmd)
                       (.redirectErrorStream true)))
        output (slurp (.getInputStream proc))
        exit (.waitFor proc)]
    (when-not (zero? exit)
      (throw (ex-info (str "Benchmark JVM failed for " id) {:id id :exit exit :output output})))
    (parse-result-line id output)))

(defn- select-cases [filter-re]
  (if filter-re
    (let [pattern (re-pattern filter-re)]
      (filterv #(re-find pattern (:id %)) cases/cases))
    cases/cases))

(defn- run-suite [{:keys [filter-re out] :as opts}]
  (let [selected (select-cases filter-re)
        results (mapv (fn [{:keys [id]}]
                        (let [res (spawn-one id opts)]
                          (printf "%-44s %12s (± %s)%n"
                                  id
                                  (format-ns (:mean-ns res))
                                  (format-ns (:std-dev-ns res)))
                          (flush)
                          res))
                      selected)]
    (when out
      (io/make-parents out)
      (spit out (pr-str {:meta (select-keys opts [:samples :warmup-ms :target-ms])
                         :results results})))
    results))

(defn- compare-entry [threshold base cand]
  (let [b-mean (:mean-ns base)
        c-mean (:mean-ns cand)
        pct (* 100.0 (/ (- c-mean b-mean) b-mean))
        quantiles-disjoint? (> (:lower-q-ns cand) (:upper-q-ns base))
        regressed? (or (and (> pct threshold) quantiles-disjoint?)
                       (> pct (* 2.0 threshold)))
        improved? (and (< pct (- threshold)) (< (:upper-q-ns cand) (:lower-q-ns base)))]
    {:id (:id base)
     :base-ns b-mean
     :cand-ns c-mean
     :pct pct
     :status (cond regressed? :REGRESSED
                   improved? :IMPROVED
                   :else :OK)}))

(defn- compare-files [base-path cand-path threshold]
  (let [base-map (into {} (map (juxt :id identity)) (:results (edn/read-string (slurp base-path))))
        cand-results (:results (edn/read-string (slurp cand-path)))
        rows (keep #(when-let [base (get base-map (:id %))]
                      (compare-entry threshold base %))
                   cand-results)
        regressions (filterv #(= :REGRESSED (:status %)) rows)]
    (printf "%-44s %12s %12s %9s  %s%n" "Benchmark" "Baseline" "Candidate" "Delta" "Status")
    (println (apply str (repeat 90 "-")))
    (doseq [{:keys [id base-ns cand-ns pct status]} rows]
      (printf "%-44s %12s %12s %+8.2f%%  %s%n"
              id (format-ns base-ns) (format-ns cand-ns) pct (name status)))
    (println)
    (printf "Compared %d benchmarks: %d regressed, %d improved.%n"
            (count rows)
            (count regressions)
            (count (filter #(= :IMPROVED (:status %)) rows)))
    (when (seq regressions)
      (System/exit 1))))

(def ^:private flag-specs
  {"--list"      [0 (fn [opts _] (assoc opts :mode :list))]
   "--all"       [0 (fn [opts _] (assoc opts :mode :all))]
   "--run"       [1 (fn [opts [id]] (assoc opts :mode :run :id id))]
   "--filter"    [1 (fn [opts [re]] (assoc opts :filter-re re))]
   "--out"       [1 (fn [opts [path]] (assoc opts :out path))]
   "--compare"   [2 (fn [opts [b c]] (assoc opts :mode :compare :base b :cand c))]
   "--samples"   [1 (fn [opts [n]] (assoc opts :samples (Long/parseLong n)))]
   "--warmup-ms" [1 (fn [opts [n]] (assoc opts :warmup-ms (Long/parseLong n)))]
   "--target-ms" [1 (fn [opts [n]] (assoc opts :target-ms (Long/parseLong n)))]
   "--threshold" [1 (fn [opts [n]] (assoc opts :threshold (Double/parseDouble n)))]})

(defn- apply-flag [opts flag more]
  (if-let [[arity update-fn] (get flag-specs flag)]
    [(update-fn opts (subvec (vec more) 0 arity)) (drop arity more)]
    (throw (ex-info (str "Unknown flag: " flag) {:flag flag}))))

(defn- parse-args [args]
  (loop [opts {:samples 20 :warmup-ms 3000 :target-ms 150 :threshold 3.0}
         remaining args]
    (if-let [[flag & more] (seq remaining)]
      (let [[next-opts next-remaining] (apply-flag opts flag more)]
        (recur next-opts next-remaining))
      opts)))

(defn -main [& args]
  (let [{:keys [mode id base cand threshold] :as opts} (parse-args args)]
    (case mode
      :list (doseq [{:keys [id]} cases/cases] (println id))
      :run (println (str result-prefix (pr-str (run-one id opts))))
      :all (run-suite opts)
      :compare (compare-files base cand threshold)
      (println "Usage: --list | --all [--filter re] [--out path] | --run id | --compare base cand")))
  (shutdown-agents))
