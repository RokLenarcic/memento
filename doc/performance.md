# Performance

Measurements use Clojure 1.10.3, Criterium 0.4.6, Caffeine 3.3.1,
`clojure.core.memoize` 1.1.266, and `clj-memory-meter` 0.2.1 on an Apple M3 Max
with OpenJDK 25.0.5 (arm64). Each implementation ran in its own JVM (`-Xmx4g`).

The benchmarks call memoized versions of `identity` from one thread. The hit
workload repeatedly uses one preloaded key. Each miss batch creates a fresh cache
and calls it with one million distinct keys. The size-limited workload uses a limit
of 100 entries: LRU for `clojure.core.memoize` and adaptive eviction for Caffeine.
Criterium used 10 seconds of warm-up, 30 samples, and a target of 250 ms per sample.
The workloads do not attach secondary IDs, so the results do not measure indexing
or invalidation costs. The variable-expiry workload enables `mcc/meta-expiry`,
but the `Long` values carry no expiry metadata, so it measures the overhead of
the expiry callback without expiring entries.

## Summary

| Implementation | All hits | 1M misses (per miss) | 1M misses, size limit 100 (per miss) | Memory (1M `Long`s) |
|---|---:|---:|---:|---:|
| `clojure.core/memoize` | 7.4 ns | 396 ms (396 ns) | — | 116.5 MiB |
| `clojure.core.memoize` | 78.1 ns | 606 ms (606 ns) | 832 ms (832 ns) | 208.0 MiB |
| Memento (`mc/caffeine`) | 30.1 ns | 301 ms (301 ns) | 159 ms (159 ns) | 168.2 MiB |
| Memento Lite (`mc/lite`) | 29.5 ns | 308 ms (308 ns) | 155 ms (155 ns) | 168.2 MiB |
| Memento Variable Expiry | 67.2 ns | 446 ms (446 ns) | 184 ms (184 ns) | 206.4 MiB* |

Memory is the deep size of the memoized function after filling an unlimited
cache with one million `Long` keys and values. \* For variable expiry, the
measurement covers only the underlying `BoundedLocalCache.data` map.

## Reproducing the Benchmarks

Compile the Java classes once, then start a fresh REPL for each implementation:

```sh
clojure -T:build compile-java
clojure -J-Xmx4g -Sdeps '{:deps {criterium/criterium {:mvn/version "0.4.6"}}}' -M:dev
```

```clojure
(require '[criterium.core :as cc]
         '[clojure.core.memoize :as ccm]
         '[memento.core :as m]
         '[memento.config :as mc]
         '[memento.caffeine.config :as mcc])

(defmacro bench [expr]
  `(cc/report-result
     (cc/benchmark ~expr {:samples 30
                          :warmup-jit-period 10000000000
                          :target-execution-time 250000000})))

(defn run-misses [f]
  (reduce (fn [_ x] (f x)) nil (range 1000000)))

; clojure.core/memoize does not coordinate concurrent loads
(def f-memoize (memoize identity))
; clojure.core.memoize
(def f-core-memo (ccm/memo identity))
; memento
(def f-memento (m/memo identity {mc/type mc/caffeine}))
; memento caffeine variable expiry
(def f-memento-var (m/memo identity {mc/type mc/caffeine mcc/expiry mcc/meta-expiry}))
; memento lite caffeine (without secondary-index bookkeeping)
(def f-lite-memento (m/memo identity {mc/type mc/lite}))
```

Call the function once with `1` before running its hit benchmark.
To measure memory, start a fresh JVM with `-J-XX:+EnableDynamicAgentLoading`
added to the REPL command above. Bind `f` to the memoized function under test,
then fill the cache and measure it. Divide the byte count by 1,048,576 to get MiB.

```clojure
(require '[clj-memory-meter.core :as mm])
(run-misses f)
(mm/measure f :bytes true)
```

For the variable-expiry row, measure the entry map instead. Measuring the whole
function with `clj-memory-meter` 0.2.1 on this JDK fails while traversing a JVM
record reachable from the expiry callback.

```clojure
(run-misses f-memento-var)
(let [^memento.caffeine.CaffeineCache_ cache (m/active-cache f-memento-var)
      data (.getDeclaredField
             (Class/forName "com.github.benmanes.caffeine.cache.BoundedLocalCache")
             "data")]
  (.setAccessible data true)
  (mm/measure (.get data (.rawMap cache)) :bytes true))
```

<details>
<summary>Raw Criterium Output</summary>

## Memoize

#### All hits
```text
(bench (f-memoize 1))
Evaluation count : 891862050 in 30 samples of 29728735 calls.
             Execution time mean : 7,437364 ns
    Execution time std-deviation : 0,189777 ns
   Execution time lower quantile : 7,266590 ns ( 2,5%)
   Execution time upper quantile : 7,904293 ns (97,5%)
                   Overhead used : 1,142485 ns

Found 2 outliers in 30 samples (6,6667 %)
	low-severe	 2 (6,6667 %)
 Variance from outliers : 9,2001 % Variance is slightly inflated by outliers
```

#### 1M misses
```text
(bench (run-misses (memoize identity)))
Evaluation count : 30 in 30 samples of 1 calls.
             Execution time mean : 396,100977 ms
    Execution time std-deviation : 50,146906 ms
   Execution time lower quantile : 351,683416 ms ( 2,5%)
   Execution time upper quantile : 498,820059 ms (97,5%)
                   Overhead used : 1,142485 ns

Found 5 outliers in 30 samples (16,6667 %)
	low-severe	 3 (10,0000 %)
	low-mild	 2 (6,6667 %)
 Variance from outliers : 65,2224 % Variance is severely inflated by outliers
```

## Clojure Core Memoize

#### All hits

```text
(bench (f-core-memo 1))
Evaluation count : 94641210 in 30 samples of 3154707 calls.
             Execution time mean : 78,087707 ns
    Execution time std-deviation : 1,828311 ns
   Execution time lower quantile : 75,704367 ns ( 2,5%)
   Execution time upper quantile : 82,199847 ns (97,5%)
                   Overhead used : 1,154157 ns

Found 3 outliers in 30 samples (10,0000 %)
	low-severe	 1 (3,3333 %)
	low-mild	 2 (6,6667 %)
 Variance from outliers : 6,2444 % Variance is slightly inflated by outliers
```

#### 1M misses

```text
(bench (run-misses (ccm/memo identity)))
Evaluation count : 30 in 30 samples of 1 calls.
             Execution time mean : 606,446792 ms
    Execution time std-deviation : 60,588787 ms
   Execution time lower quantile : 517,167957 ms ( 2,5%)
   Execution time upper quantile : 756,403846 ms (97,5%)
                   Overhead used : 1,154157 ns

Found 2 outliers in 30 samples (6,6667 %)
	low-severe	 2 (6,6667 %)
 Variance from outliers : 54,9911 % Variance is severely inflated by outliers
```

#### 1M misses, size limit 100

```text
(bench (run-misses (ccm/lru identity :lru/threshold 100)))
Evaluation count : 30 in 30 samples of 1 calls.
             Execution time mean : 831,602145 ms
    Execution time std-deviation : 13,887176 ms
   Execution time lower quantile : 812,314791 ms ( 2,5%)
   Execution time upper quantile : 857,731322 ms (97,5%)
                   Overhead used : 1,154157 ns
```

## Memento

#### All hits

```text
(bench (f-memento 1))
Evaluation count : 247371870 in 30 samples of 8245729 calls.
             Execution time mean : 30,067396 ns
    Execution time std-deviation : 1,966153 ns
   Execution time lower quantile : 28,622386 ns ( 2,5%)
   Execution time upper quantile : 35,852885 ns (97,5%)
                   Overhead used : 1,212949 ns

Found 2 outliers in 30 samples (6,6667 %)
	low-severe	 1 (3,3333 %)
	low-mild	 1 (3,3333 %)
 Variance from outliers : 31,9800 % Variance is moderately inflated by outliers
```

#### 1M misses

```text
(bench (run-misses (m/memo identity {mc/type mc/caffeine})))
Evaluation count : 60 in 30 samples of 2 calls.
             Execution time mean : 301,429193 ms
    Execution time std-deviation : 35,572585 ms
   Execution time lower quantile : 251,725207 ms ( 2,5%)
   Execution time upper quantile : 370,360166 ms (97,5%)
                   Overhead used : 1,212949 ns

Found 1 outliers in 30 samples (3,3333 %)
	low-severe	 1 (3,3333 %)
 Variance from outliers : 61,8333 % Variance is severely inflated by outliers
```

#### 1M misses, size limit 100

```text
(bench (run-misses (m/memo identity {mc/type mc/caffeine mc/size< 100})))
Evaluation count : 60 in 30 samples of 2 calls.
             Execution time mean : 159,185480 ms
    Execution time std-deviation : 11,567539 ms
   Execution time lower quantile : 137,063770 ms ( 2,5%)
   Execution time upper quantile : 174,127698 ms (97,5%)
                   Overhead used : 1,212949 ns
```

## Memento Lite

The lite cache skips secondary-index bookkeeping. It is intended for workloads that
do not use secondary-ID invalidation.

#### All hits

```text
(bench (f-lite-memento 1))
Evaluation count : 247042350 in 30 samples of 8234745 calls.
             Execution time mean : 29,543232 ns
    Execution time std-deviation : 0,722587 ns
   Execution time lower quantile : 28,910425 ns ( 2,5%)
   Execution time upper quantile : 30,902843 ns (97,5%)
                   Overhead used : 1,170035 ns

Found 1 outliers in 30 samples (3,3333 %)
	low-severe	 1 (3,3333 %)
 Variance from outliers : 6,2797 % Variance is slightly inflated by outliers
```

#### 1M misses

```text
(bench (run-misses (m/memo identity {mc/type mc/lite})))
Evaluation count : 30 in 30 samples of 1 calls.
             Execution time mean : 307,817370 ms
    Execution time std-deviation : 46,777789 ms
   Execution time lower quantile : 235,905540 ms ( 2,5%)
   Execution time upper quantile : 411,027872 ms (97,5%)
                   Overhead used : 1,170035 ns

Found 3 outliers in 30 samples (10,0000 %)
	low-severe	 1 (3,3333 %)
	low-mild	 1 (3,3333 %)
	high-mild	 1 (3,3333 %)
 Variance from outliers : 72,1205 % Variance is severely inflated by outliers
```

#### 1M misses, size limit 100

```text
(bench (run-misses (m/memo identity {mc/type mc/lite mc/size< 100})))
Evaluation count : 60 in 30 samples of 2 calls.
             Execution time mean : 155,240002 ms
    Execution time std-deviation : 6,499050 ms
   Execution time lower quantile : 136,917832 ms ( 2,5%)
   Execution time upper quantile : 165,387161 ms (97,5%)
                   Overhead used : 1,170035 ns

Found 1 outliers in 30 samples (3,3333 %)
	low-severe	 1 (3,3333 %)
 Variance from outliers : 15,8412 % Variance is moderately inflated by outliers
```

## Memento Variable Expiry

#### All hits

```text
(bench (f-memento-var 1))
Evaluation count : 121424580 in 30 samples of 4047486 calls.
             Execution time mean : 67,181230 ns
    Execution time std-deviation : 3,478951 ns
   Execution time lower quantile : 61,430663 ns ( 2,5%)
   Execution time upper quantile : 72,795554 ns (97,5%)
                   Overhead used : 1,139432 ns
```

#### 1M misses

```text
(bench (run-misses (m/memo identity {mc/type mc/caffeine mcc/expiry mcc/meta-expiry})))
Evaluation count : 30 in 30 samples of 1 calls.
             Execution time mean : 445,993648 ms
    Execution time std-deviation : 51,319918 ms
   Execution time lower quantile : 385,548874 ms ( 2,5%)
   Execution time upper quantile : 536,536689 ms (97,5%)
                   Overhead used : 1,139432 ns

Found 1 outliers in 30 samples (3,3333 %)
	low-severe	 1 (3,3333 %)
 Variance from outliers : 61,7555 % Variance is severely inflated by outliers
```

#### 1M misses, size limit 100

```text
(bench (run-misses (m/memo identity {mc/type mc/caffeine mc/size< 100 mcc/expiry mcc/meta-expiry})))
Evaluation count : 60 in 30 samples of 2 calls.
             Execution time mean : 183,607667 ms
    Execution time std-deviation : 10,504153 ms
   Execution time lower quantile : 166,034124 ms ( 2,5%)
   Execution time upper quantile : 202,684459 ms (97,5%)
                   Overhead used : 1,139432 ns

Found 1 outliers in 30 samples (3,3333 %)
	low-severe	 1 (3,3333 %)
 Variance from outliers : 28,5678 % Variance is moderately inflated by outliers
```

</details>
