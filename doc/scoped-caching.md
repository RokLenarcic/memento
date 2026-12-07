# Scoped Caching Guide

Traditional TTL and size-bounded caches force an awkward tradeoff for request handling: short TTLs miss constantly, long TTLs serve stale data, and size limits only bound memory. For bounded units of work — HTTP requests, background jobs, batch items, or test fixtures — you usually want a fresh cache on entry, hits within the scope, and automatic cleanup on exit.

## Using `with-caches`

`with-caches` temporarily overrides the cache for every function carrying the given mount tag:

```clojure
(m/with-caches :request cache-factory-fn
  body...)
```

`cache-factory-fn` is called once per tagged mount point with its current active cache and must return an `ICache`:

```clojure
;; Share a single fresh cache across all :request functions
(m/with-caches :request
  (constantly (m/create {mc/type mc/caffeine}))
  (handle-request request))

;; Give each :request function its own bounded cache
(m/with-caches :request
  (fn [_existing] (m/create {mc/type mc/caffeine mc/size< 100}))
  (handle-request request))
```

## Two Base Patterns

```clojure
(require '[memento.core :as m]
         '[memento.config :as mc])

;; Pattern 1: Tags only (no mc/type) -> uncached outside a scope, cached inside
(m/defmemo get-user
  {mc/tags [:request]}
  [user-id]
  (db/fetch-user user-id))

;; Pattern 2: Long-term cache outside scope, fresh isolated cache inside
(m/defmemo get-user-orders
  {mc/type mc/caffeine
   mc/ttl [1 :h]
   mc/tags [:request]}
  [user-id]
  (db/fetch-orders user-id))
```

## Consulting Long-Term Caches

To avoid repeating work within a request *and* reuse entries already present in a long-term cache without mutating it during the request, wrap the existing cache with `m/consulting`:

```clojure
(def user-cache (m/create {mc/type mc/caffeine mc/ttl [1 :h] mc/size< 10000}))

(m/defmemo get-user
  {mc/tags [:request]
   mc/cache user-cache}
  [user-id]
  (db/fetch-user user-id))

(defn wrap-request-cache [handler]
  (fn [request]
    (m/with-caches :request
      (fn [existing]
        (m/create (m/consulting {mc/type mc/caffeine} existing)))
      (handler request))))
```

Inside `wrap-request-cache`:
- Reads check the request cache first, then `user-cache` if present.
- Misses compute the value and store it **only** in the request cache.
- When the request finishes, the request cache is discarded.

See [Tiered Caching](advanced.md#tiered-caching) for `m/tiered` and `m/daisy` when upstream caches should also be populated.

## Nested Scopes

Scopes can nest freely; the innermost `with-caches` for a tag wins. Functions can carry multiple tags to participate in outer and inner scopes:

```clojure
(m/defmemo get-user
  {mc/tags [:batch :request]}
  [user-id]
  (db/fetch-user user-id))

(m/with-caches :batch
  (constantly (m/create {mc/type mc/caffeine mc/size< 10000}))
  (doseq [item items]
    (m/with-caches :request
      (constantly (m/create {mc/type mc/caffeine}))
      (process-item item))))
```

## Permanently Updating & Inspecting Tagged Caches

```clojure
;; Replace caches permanently (or update the current thread's scope if inside with-caches)
(m/update-tag-caches! :request (constantly (m/create {mc/type mc/caffeine})))

;; Inspect tags, mount points, and active caches
(m/tags get-user)            ; => [:batch :request]
(m/mounts-by-tag :request)   ; => #{#memento.mount.TaggedMountPoint{...} ...}
(m/caches-by-tag :request)   ; => distinct active ICache instances
```

## How It Works

- `with-caches` binds a thread-local map from each matching mount point to its replacement cache (safe across concurrent request threads).
- Exiting the block restores the prior binding so temporary caches can be garbage-collected.
- If multiple functions share one underlying cache and your `cache-factory-fn` should transform each underlying `ICache` only once, wrap `cache-factory-fn` with `clojure.core/memoize`.
- Secondary-index invalidation (`memo-clear-sec-id!`, `with-invalidation`) tracks indexed entries per cache backend, so invalidations from any thread also clear matching entries inside live scoped caches.
