# Performance

Performance is not a dedicated goal of this library, but here's some numbers.
Measurements below were rerun with Criterium 0.4.6, Caffeine 3.2.4, `clojure.core.memoize` 1.1.266, `clj-memory-meter` 0.2.1, and OpenJDK 25.0.5 (arm64), running each implementation in its own JVM (`-Xmx4g`).

## Summary

| Implementation | All hits | 1M misses (per miss) | 1M misses, size 100 LRU (per miss) | Memory (1M `Long`s) |
|---|---:|---:|---:|---:|
| `clojure.core/memoize` | 8.0 ns | 347 ms (347 ns) | — | 116.5 MiB |
| `clojure.core.memoize` | 83.5 ns | 541 ms (541 ns) | 878 ms (878 ns) | 208.0 MiB |
| Memento (`mc/caffeine`) | 32.5 ns | 276 ms (276 ns) | 166 ms (166 ns) | 168.2 MiB |
| Memento Lite (`mc/lite`) | 29.9 ns | 287 ms (287 ns) | 166 ms (166 ns) | 168.2 MiB |
| Memento Variable Expiry | 68.0 ns | 440 ms (440 ns) | 231 ms (231 ns) | 206.4 MiB* |

\* Measured on the underlying Caffeine `BoundedLocalCache` map (`data`).

```clojure
(require '[criterium.core :as cc]
         '[clojure.core.memoize :as ccm]
         '[memento.core :as m]
         '[memento.config :as mc]
         '[memento.caffeine.config :as mcc])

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

## Memoize

#### All hits
```text
(cc/bench (f-memoize 1))
Evaluation count : 6561569640 in 60 samples of 109359494 calls.
             Execution time mean : 7,970589 ns
    Execution time std-deviation : 0,201734 ns
   Execution time lower quantile : 7,747659 ns ( 2,5%)
   Execution time upper quantile : 8,478972 ns (97,5%)
                   Overhead used : 1,383041 ns

Found 4 outliers in 60 samples (6,6667 %)
	low-severe	 3 (5,0000 %)
	low-mild	 1 (1,6667 %)
 Variance from outliers : 12,6106 % Variance is moderately inflated by outliers
```

#### 1M misses (347 ns per miss)
```text
(cc/bench (let [f-memoize (memoize identity)]
            (reduce #(f-memoize %2) (range 1000000))))
Evaluation count : 180 in 60 samples of 3 calls.
             Execution time mean : 347,497295 ms
    Execution time std-deviation : 27,615029 ms
   Execution time lower quantile : 318,052651 ms ( 2,5%)
   Execution time upper quantile : 410,147211 ms (97,5%)
                   Overhead used : 1,383041 ns
```

## Clojure Core Memoize

#### All hits

```text
(cc/bench (f-core-memo 1))
Evaluation count : 720420420 in 60 samples of 12007007 calls.
             Execution time mean : 83,450566 ns
    Execution time std-deviation : 1,270050 ns
   Execution time lower quantile : 81,695105 ns ( 2,5%)
   Execution time upper quantile : 86,661559 ns (97,5%)
                   Overhead used : 1,375740 ns

Found 3 outliers in 60 samples (5,0000 %)
	low-severe	 3 (5,0000 %)
 Variance from outliers : 1,6389 % Variance is slightly inflated by outliers
```

#### 1M misses (541 ns per miss)

```text
(cc/bench (let [f-core-memo (ccm/memo identity)]
            (reduce #(f-core-memo %2) (range 1000000))))
Evaluation count : 120 in 60 samples of 2 calls.
             Execution time mean : 541,403434 ms
    Execution time std-deviation : 29,652553 ms
   Execution time lower quantile : 473,598416 ms ( 2,5%)
   Execution time upper quantile : 615,510958 ms (97,5%)
                   Overhead used : 1,375740 ns

Found 7 outliers in 60 samples (11,6667 %)
	low-severe	 2 (3,3333 %)
	low-mild	 5 (8,3333 %)
 Variance from outliers : 40,1595 % Variance is moderately inflated by outliers
```

#### 1M misses for size 100 LRU cache (878 ns per miss)

```text
(cc/bench (let [f-core-memo (ccm/lru identity :lru/threshold 100)]
            (reduce #(f-core-memo %2) (range 1000000))))
Evaluation count : 120 in 60 samples of 2 calls.
             Execution time mean : 877,913976 ms
    Execution time std-deviation : 6,471880 ms
   Execution time lower quantile : 868,787291 ms ( 2,5%)
   Execution time upper quantile : 890,849242 ms (97,5%)
                   Overhead used : 1,375740 ns
```

## Memento

#### All hits

```text
(cc/bench (f-memento 1))
Evaluation count : 1802017800 in 60 samples of 30033630 calls.
             Execution time mean : 32,454947 ns
    Execution time std-deviation : 0,196106 ns
   Execution time lower quantile : 32,150869 ns ( 2,5%)
   Execution time upper quantile : 32,940126 ns (97,5%)
                   Overhead used : 1,149688 ns

Found 2 outliers in 60 samples (3,3333 %)
	low-severe	 2 (3,3333 %)
 Variance from outliers : 1,6389 % Variance is slightly inflated by outliers
```

#### 1M misses (276 ns per miss)

```text
(cc/bench (let [f-memento (m/memo identity {mc/type mc/caffeine})]
            (reduce #(f-memento %2) (range 1000000))))
Evaluation count : 240 in 60 samples of 4 calls.
             Execution time mean : 275,825551 ms
    Execution time std-deviation : 15,579533 ms
   Execution time lower quantile : 251,661171 ms ( 2,5%)
   Execution time upper quantile : 302,846109 ms (97,5%)
                   Overhead used : 1,149688 ns
```

#### 1M misses for size 100 LRU cache (166 ns per miss)

```text
(cc/bench (let [f-memento (m/memo identity {mc/size< 100 mc/type mc/caffeine})]
            (reduce #(f-memento %2) (range 1000000))))
Evaluation count : 360 in 60 samples of 6 calls.
             Execution time mean : 166,111984 ms
    Execution time std-deviation : 5,932726 ms
   Execution time lower quantile : 153,114839 ms ( 2,5%)
   Execution time upper quantile : 177,964392 ms (97,5%)
                   Overhead used : 1,149688 ns

Found 1 outliers in 60 samples (1,6667 %)
	low-severe	 1 (1,6667 %)
 Variance from outliers : 22,2218 % Variance is moderately inflated by outliers
```

## Memento Lite

The lite cache skips secondary-index bookkeeping. It is intended for workloads that
do not use secondary-ID invalidation.

#### All hits

```text
(cc/bench (f-lite-memento 1))
Evaluation count : 1936306980 in 60 samples of 32271783 calls.
             Execution time mean : 29,913675 ns
    Execution time std-deviation : 0,401458 ns
   Execution time lower quantile : 29,438657 ns ( 2,5%)
   Execution time upper quantile : 30,996399 ns (97,5%)
                   Overhead used : 1,382296 ns

Found 3 outliers in 60 samples (5,0000 %)
	low-severe	 1 (1,6667 %)
	low-mild	 2 (3,3333 %)
 Variance from outliers : 1,6389 % Variance is slightly inflated by outliers
```

#### 1M misses (287 ns per miss)

```text
(cc/bench (let [f-lite-memento (m/memo identity {mc/type mc/lite})]
            (reduce #(f-lite-memento %2) (range 1000000))))
Evaluation count : 240 in 60 samples of 4 calls.
             Execution time mean : 287,193747 ms
    Execution time std-deviation : 17,628913 ms
   Execution time lower quantile : 249,537030 ms ( 2,5%)
   Execution time upper quantile : 314,093582 ms (97,5%)
                   Overhead used : 1,382296 ns

Found 1 outliers in 60 samples (1,6667 %)
	low-severe	 1 (1,6667 %)
 Variance from outliers : 46,7187 % Variance is moderately inflated by outliers
```

#### 1M misses for size 100 LRU cache (166 ns per miss)

```text
(cc/bench (let [f-lite-memento (m/memo identity {mc/size< 100 mc/type mc/lite})]
            (reduce #(f-lite-memento %2) (range 1000000))))
Evaluation count : 360 in 60 samples of 6 calls.
             Execution time mean : 165,742142 ms
    Execution time std-deviation : 5,967059 ms
   Execution time lower quantile : 152,882228 ms ( 2,5%)
   Execution time upper quantile : 177,628510 ms (97,5%)
                   Overhead used : 1,382296 ns

Found 1 outliers in 60 samples (1,6667 %)
	low-severe	 1 (1,6667 %)
 Variance from outliers : 22,2395 % Variance is moderately inflated by outliers
```

## Memento Variable Expiry

#### All hits

```text
(cc/bench (f-memento-var 1))
Evaluation count : 895869360 in 60 samples of 14931156 calls.
             Execution time mean : 67,972609 ns
    Execution time std-deviation : 3,584524 ns
   Execution time lower quantile : 64,291444 ns ( 2,5%)
   Execution time upper quantile : 76,238440 ns (97,5%)
                   Overhead used : 1,373724 ns

Found 3 outliers in 60 samples (5,0000 %)
	low-severe	 3 (5,0000 %)
 Variance from outliers : 38,5017 % Variance is moderately inflated by outliers
```

#### 1M misses (440 ns per miss)

```text
(cc/bench (let [f-memento-var (m/memo identity {mc/type mc/caffeine mcc/expiry mcc/meta-expiry})]
            (reduce #(f-memento-var %2) (range 1000000))))
Evaluation count : 180 in 60 samples of 3 calls.
             Execution time mean : 439,946460 ms
    Execution time std-deviation : 22,694506 ms
   Execution time lower quantile : 403,727276 ms ( 2,5%)
   Execution time upper quantile : 490,031205 ms (97,5%)
                   Overhead used : 1,373724 ns

Found 2 outliers in 60 samples (3,3333 %)
	low-severe	 2 (3,3333 %)
 Variance from outliers : 36,8953 % Variance is moderately inflated by outliers
```

#### 1M misses for size 100 LRU cache (231 ns per miss)

```text
(cc/bench (let [f-memento-var (m/memo identity {mc/size< 100 mc/type mc/caffeine mcc/expiry mcc/meta-expiry})]
            (reduce #(f-memento-var %2) (range 1000000))))
Evaluation count : 300 in 60 samples of 5 calls.
             Execution time mean : 231,420629 ms
    Execution time std-deviation : 6,476087 ms
   Execution time lower quantile : 225,690741 ms ( 2,5%)
   Execution time upper quantile : 244,900657 ms (97,5%)
                   Overhead used : 1,373724 ns

Found 2 outliers in 60 samples (3,3333 %)
	low-severe	 2 (3,3333 %)
 Variance from outliers : 15,7429 % Variance is moderately inflated by outliers
```
