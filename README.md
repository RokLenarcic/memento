# Memento

A Clojure memoization library with **scoped caching** and **smart invalidation**. Requires Java 11+.

[![Clojars Project](https://img.shields.io/clojars/v/org.clojars.roklenarcic/memento.svg)](https://clojars.org/org.clojars.roklenarcic/memento)

## Why Memento?

`clojure.core/memoize` and `clojure.core.memoize` cover basic caching, while Memento adds:

- **[Scoped caching](#scoped-caching)** - fresh cache per request, job, or test, discarded on exit (scopes can nest)
- **[Secondary-index invalidation](#invalidate-when-data-changes)** - clear related entries across functions with one call, coordinated around writes
- **[In-flight load invalidation](doc/invalidation.md#single-flight-loads-and-overlapping-clears)** - clears discard and retry overlapping loads instead of serving stale results to in-flight callers
- **[N+1 query prevention](#n1-query-prevention)** - populate single-item caches from bulk loads via events
- **[Variable per-entry expiry](doc/advanced.md#variable-expiry)** - set TTL or fade per cached value
- **[Caffeine-backed performance](doc/performance.md)** - fast concurrent hits, single-flight misses, and bounded memory

## Quick Start

`defmemo` works like `defn` with Memento settings in the function metadata:

```clojure
(require '[memento.core :as m]
         '[memento.config :as mc])

(m/defmemo get-user
  "Fetches user, cached for 5 minutes, up to 1000 entries."
  {mc/type mc/caffeine
   mc/size< 1000
   mc/ttl [5 :m]}
  [user-id]
  (db/fetch-user user-id))

(get-user 1)  ; fetches from DB
(get-user 1)  ; returns cached result
```

To wrap an existing function or Var directly, use `m/memo`:

```clojure
(def get-user (m/memo db/fetch-user {mc/type mc/caffeine mc/ttl [5 :m]}))
```

**Note**: Omit `mc/type` when a function should only cache inside a [`with-caches` scope](#scoped-caching).

## Feature Matrix

| Feature | memoize | core.memoize | memento/lite | memento/caffeine |
|---------|:-------:|:------------:|:------------:|:----------------:|
| Thread-safe cache access | No | Yes | Yes | Yes |
| Single-flight loading | No | Yes | Yes | Yes |
| [Size limit](#limit-cache-size) | No | Yes | Yes | Yes |
| [TTL expiry](#cache-with-time-expiration) | No | Yes | Yes | Yes |
| [Access-based expiry](#cache-with-time-expiration) | No | No | Yes | Yes |
| [Variable per-entry expiry](doc/advanced.md#variable-expiry) | No | No | Yes | Yes |
| [Explicit key invalidation](doc/invalidation.md#clear-a-specific-entry) | No | Yes | Yes | Yes |
| [Clear-all invalidation](doc/invalidation.md#clear-all-entries-for-a-function) | No | Yes | Yes | Yes |
| [Invalidations retry in-flight loads](doc/invalidation.md#single-flight-loads-and-overlapping-clears) | No | No | Yes | Yes |
| [Secondary-ID invalidation](doc/invalidation.md#secondary-index-invalidation) | No | No | No | Yes |
| [Write-lockout coordination](doc/invalidation.md#invalidation-around-a-write) | No | No | No | Yes |
| [Bulk cache warming / N+1 prevention](#n1-query-prevention) | No | No | Yes | Yes |
| [Selective non-caching](#transform-return-values) | No | No | Yes | Yes |
| [Custom key functions](#custom-cache-keys) | No | Yes | Yes | Yes |
| [Scoped/request caching](#scoped-caching) | No | No | Yes | Yes |
| [Tiered caches](doc/advanced.md#tiered-caching) | No | No | Yes | Yes |
| [Shared cache across functions](doc/configuration.md#sharing-caches-across-functions) | No | No | Yes | Yes |
| [Weight-based eviction](doc/configuration.md#weight-based-eviction) | No | No | Yes | Yes |
| [Soft values](doc/configuration.md#soft-values) | No | No | Yes | Yes |
| [Removal listeners](doc/configuration.md#removal-listener) | No | No | Yes | Yes |

For `core.memoize`, availability depends on the cache constructor (`memo`, `ttl`, `lru`, etc.).

## Common Use Cases

### Cache with Time Expiration

Use `mc/ttl` to expire entries after write, or `mc/fade` to expire after last access:

```clojure
(m/defmemo get-exchange-rate
  {mc/type mc/caffeine
   mc/ttl [1 :m]}     ; Also: 60, [30 :s], [2 :h], [1 :d]
  [currency]
  (api/fetch-rate currency))

(m/defmemo get-user-preferences
  {mc/type mc/caffeine
   mc/fade [10 :m]}
  [user-id]
  (db/fetch-preferences user-id))
```

### Limit Cache Size

Bound memory usage with adaptive size-based eviction:

```clojure
(m/defmemo get-product
  {mc/type mc/caffeine
   mc/size< 10000}
  [product-id]
  (db/fetch-product product-id))
```

### Scoped Caching

Fixed TTLs are a poor fit for request handling: too short yields few hits, too long serves stale data. `with-caches` gives a request (or job, batch, or test) a fresh cache for the duration of its scope and discards it when done:

```clojure
;; Option 1: No caching outside scope (tags only, no mc/type)
(m/defmemo get-user
  {mc/tags [:request]}
  [user-id]
  (db/fetch-user user-id))

;; Option 2: Long-term cache outside scope, fresh cache inside
(m/defmemo get-user-orders
  {mc/type mc/caffeine
   mc/ttl [1 :h]
   mc/tags [:request]}
  [user-id]
  (db/fetch-orders user-id))

(defn wrap-request-cache [handler]
  (fn [request]
    (m/with-caches :request
      (constantly (m/create {mc/type mc/caffeine}))
      (handler request))))
```

See the [Scoped Caching Guide](doc/scoped-caching.md) for nested scopes and consulting long-term caches.

### Custom Cache Keys

By default, the cache key is the argument list. Transform it with `mc/key-fn` (receives arg seq) or `mc/key-fn*` (receives positional args):

```clojure
;; Ignore db-conn in the cache key
(m/defmemo get-user
  {mc/type mc/caffeine
   mc/key-fn rest}
  [db-conn user-id]
  (db/fetch-user db-conn user-id))

;; Extract key directly from parameters
(m/defmemo get-current-user
  {mc/type mc/caffeine
   mc/key-fn* (fn [request] (-> request :session :user-id))}
  [request]
  (db/fetch-user (-> request :session :user-id)))
```

### Transform Return Values

Use `mc/ret-fn` to transform values before caching or skip caching specific results with `m/do-not-cache`:

```clojure
(m/defmemo fetch-api-data
  {mc/type mc/caffeine
   mc/ret-fn (fn [_args response]
               (if (>= (:status response 0) 400)
                 (m/do-not-cache response)
                 response))}
  [endpoint]
  (http/get endpoint))
```

### Invalidate When Data Changes

Without secondary indexing, **M** write functions must explicitly clear **N** cached read functions. Secondary IDs decouple them: readers attach arbitrary hashable IDs (such as `[:user user-id]`) with `with-sec-id`, and writers invalidate those IDs without knowing which functions cached them.

```clojure
(m/defmemo get-user
  {mc/type mc/caffeine}
  [user-id]
  (-> (db/fetch-user user-id)
      (m/with-sec-id [:user user-id])))

(m/defmemo get-user-orders
  {mc/type mc/caffeine}
  [user-id]
  (-> (db/fetch-orders user-id)
      (m/with-sec-id [:user user-id])))

(defn update-user! [user-id data]
  (m/with-invalidation [[:user user-id]]
    (db/update-user! user-id data)))
```

`with-invalidation` locks out matching secondary IDs before the write and clears them when it succeeds, so concurrent loads wait for the write instead of caching stale data. For standalone clears without a surrounding write:

```clojure
(m/memo-clear-sec-id! [:user 123])  ; Clear across all functions by secondary ID
(m/memo-clear! get-user 123)        ; Clear one entry for a function
(m/memo-clear! get-user)            ; Clear all entries for a function
```

Entries can carry multiple secondary IDs (e.g. for dashboards). See the [Invalidation Guide](doc/invalidation.md).

### N+1 Query Prevention

When a bulk query loads 100 users, broadcast events so single-item cached functions (`get-user-email`, `get-user-role`, etc.) warm their caches instead of issuing 100 follow-up queries:

```clojure
(doseq [user users]
  (m/fire-event! :user [:user-seen user]))
```

See [Events](doc/advanced.md#events) for the full pattern.

## Configuration Reference

Durations accept seconds as an integer or `[amount :unit]` pairs (`:ns`, `:us`, `:ms`, `:s`, `:m`, `:h`, `:d`):

| Setting | Description | Example |
|---------|-------------|---------|
| `mc/type` | Cache backend (`mc/caffeine`, `mc/lite`, or `mc/none`) | `mc/caffeine` |
| `mc/size<` | Max entries | `1000` |
| `mc/ttl` | Expire after write | `[5 :m]` |
| `mc/fade` | Expire after last access | `[10 :m]` |
| `mc/tags` | Mount tags for cache scoping and events | `[:request]` |
| `mc/key-fn` | Transform arg seq to cache key | `rest` |
| `mc/ret-fn` | Transform return value `(fn [args val] ...)` | `no-cache-errors` |

See the [Configuration Guide](doc/configuration.md) for all options.

## Further Documentation

- **[Configuration Guide](doc/configuration.md)** - Cache, mount, and Caffeine options, shared caches, utility fns
- **[Invalidation Guide](doc/invalidation.md)** - Manual clearing, secondary IDs, write lockouts, concurrency
- **[Scoped Caching Guide](doc/scoped-caching.md)** - `with-caches`, nested scopes, consulting long-term caches
- **[Advanced Features](doc/advanced.md)** - Tiered caches, events, variable expiry, serialization, namespace scan
- **[Performance](doc/performance.md)** - Latency and memory benchmarks
- **[Internals](doc/internals.md)** - Architecture and concurrency design
- **[Migration Guide](MIGRATION.md)** - Upgrading across major versions

## Disabling Caching

Disable all caching globally (for testing or debugging) via JVM property:

```bash
java -Dmemento.enabled=false ...
```

## Test Coverage

Run `clj -T:build coverage` to measure Java and Clojure coverage with the existing test suite. The task prints coverage summaries and writes source-level HTML reports:

- Java (JaCoCo): `target/coverage/java/index.html`
- Clojure (Cloverage): `target/coverage/clojure/index.html`

Use `clj -T:build coverage-java` or `clj -T:build coverage-clj` to generate just one report. Coverage does not enforce minimum percentages.

## License

Copyright 2020-2026 Rok Lenarcic. Licensed under the MIT License.
