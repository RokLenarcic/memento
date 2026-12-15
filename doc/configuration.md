# Configuration Guide

Memento separates settings into two layers:

1. **Cache configuration** - Controls storage and eviction (`mc/type`, `mc/size<`, `mc/ttl`, `mc/fade`, etc.)
2. **Mount configuration** - Controls how a function binds to a cache (`mc/tags`, `mc/key-fn`, `mc/ret-fn`, `mc/id`, etc.)

In `defmemo` and 2-argument `memo`, place both in a single map — Memento splits them automatically.

## Attaching Caches

### `defmemo`

Place Memento settings directly in the function's metadata map alongside standard Clojure metadata:

```clojure
(require '[memento.core :as m]
         '[memento.config :as mc])

;; Always-on caching
(m/defmemo get-user
  "Fetches a user by ID."
  {mc/type mc/caffeine
   mc/ttl [5 :m]
   mc/size< 1000
   :private true}
  [user-id]
  (db/fetch-user user-id))

;; Scoped caching only (no caching until with-caches enters :request scope)
(m/defmemo get-request-user
  {mc/tags [:request]}
  [user-id]
  (db/fetch-user user-id))
```

### Using `mc/cache`

Keep settings at the metadata root by default. Use `mc/cache` in two cases:

1. **Binding to an existing `ICache` instance** (e.g. a shared cache):
   ```clojure
   (m/defmemo get-user
     {mc/tags [:request]
      mc/cache shared-user-cache}
     [user-id]
     (db/fetch-user user-id))
   ```

2. **Passing a reusable cache map, or setting a dual-purpose option on the cache itself**:
   Options such as `mc/key-fn`, `mc/ret-fn`, and `mc/ret-ex-fn` apply to the mount when placed at the root. Place them inside `mc/cache` when they should belong to the cache instance instead:
   ```clojure
   (m/defmemo get-user
     {mc/tags [:request :user]
      mc/key-fn rest                             ; mount-level key-fn (runs first)
      mc/cache {mc/type mc/caffeine
                mc/ttl [5 :m]
                mc/ret-fn cache-level-transform}} ; cache-level ret-fn
     [db-conn user-id]
     (db/fetch-user db-conn user-id))
   ```

Root settings override matching keys in a `mc/cache` map. Mount-only settings (`mc/tags`, `mc/seed`, `mc/id`, `mc/evt-fn`, `mc/key-fn*`, `mc/bind-mode`) belong at the root.

Backend authors can classify custom settings using the configuration hierarchy. Deriving a
setting from `memento.mount/mount-conf` makes it a mount setting; deriving it from
`memento.mount/shared-conf` also allows it inside `mc/cache` when root settings are present:

```clojure
(require '[memento.mount :as mount]
         '[memento.redis :as redis])

(derive redis/ttl-fn mount/shared-conf)
```

`shared-conf` classifies where the setting is accepted; it does not copy the setting into both
the mount and cache configs.

### `memo`, `create`, and `bind`

```clojure
;; 1-arg memo: reads metadata on fn or Var (same rules as defmemo)
(m/memo #'get-user)

;; 2-arg memo: combined config map (or tag shorthand)
(def cached-fn (m/memo (fn [x] (* x x)) {mc/type mc/caffeine mc/size< 100}))
(m/memo #'get-user :request)             ; shorthand for {mc/tags [:request]}
(m/memo #'get-user [:request :user])     ; shorthand for {mc/tags [:request :user]}

;; 3-arg memo: explicit mount-conf and cache-conf
(m/memo #'get-user
        {mc/tags [:user]}
        {mc/type mc/caffeine mc/ttl [5 :m] mc/size< 100})

;; Explicit cache instance + bind
(def user-cache (m/create {mc/type mc/caffeine mc/ttl [5 :m] mc/size< 100}))
(m/bind #'get-user {mc/tags [:user]} user-cache)
```

Functions and Vars with primitive `long` or `double` type hints cannot be memoized and are rejected.

## Cache Options (`memento.config`)

| Option | Description | Example |
|--------|-------------|---------|
| `mc/type` | Backend: `mc/caffeine`, `mc/lite`, or `mc/none` | `{mc/type mc/caffeine}` |
| `mc/size<` | Max entries (adaptive W-TinyLFU eviction) | `{mc/size< 1000}` |
| `mc/ttl` | Expire after write | `{mc/ttl [5 :m]}` |
| `mc/fade` | Expire after last read or write | `{mc/fade [10 :m]}` |
| `mc/initial-capacity` | Initial internal table capacity | `{mc/initial-capacity 256}` |

- **Time units**: `:ns`, `:us`, `:ms`, `:s`, `:m`, `:h`, `:d`, or a plain integer for seconds.
- **Default type**: Omitting `mc/type` uses `mc/*default-type*` (default `mc/none`, a no-op cache).
- **`mc/lite`**: Caffeine cache without secondary-index tracking; ignores `m/with-sec-id` and secondary-ID invalidations.
- **Global properties**:
  - `mc/enabled?` (JVM property `-Dmemento.enabled=false`): when false, `m/create` always returns `no-cache`.
  - `mc/reload-guards?` (JVM property `-Dmemento.reloadable=false`): when true (default), cleans up tag registrations when tagged functions are GCed after namespace reloads.

## Mount Options (`memento.config`)

### `mc/tags`

Group functions for [scoped caching](scoped-caching.md) and [events](advanced.md#events). Accepts a tag or collection of tags:

```clojure
{mc/tags [:user :request]}
```

### `mc/id`

Partitions a function's entries within a cache. Defaults to:
- **Vars** (`#'get-user`, `defmemo`): the stringified Var name, so entries survive namespace reloads.
- **Anonymous functions**: the function instance itself.

Set `mc/id` explicitly when anonymous functions should share entries (e.g. `{mc/id :fetcher}` or `{mc/id [:tenant tenant-id]}`), or when using external caches that require stable string/keyword IDs. If you repeatedly clear short-lived anonymous functions in a shared Caffeine cache, see [Clear All Entries for a Function](invalidation.md#clear-all-entries-for-a-function).

### `mc/key-fn` and `mc/key-fn*`

Transform arguments into the cache key (`mc/key-fn` receives the argument seq; `mc/key-fn*` receives positional arguments; if both are set, `mc/key-fn` wins). If both mount and cache specify `mc/key-fn`, the mount's `key-fn` runs first.

```clojure
;; Sequence of args
(m/defmemo get-user
  {mc/type mc/caffeine
   mc/key-fn rest}
  [db-conn user-id]
  (db/fetch-user db-conn user-id))

;; Positional args
(m/defmemo get-user-by-req
  {mc/type mc/caffeine
   mc/key-fn* (fn [db-conn user-id] user-id)}
  [db-conn user-id]
  (db/fetch-user db-conn user-id))
```

### `mc/ret-fn`

Transform the return value before caching: `(fn [args value] transformed)`. Commonly used to attach `m/do-not-cache` or `m/with-sec-id`.

Both mount-level `mc/ret-fn` and cache-level `mc/ret-fn` on Caffeine-backed caches receive the unwrapped value even when the function or an upstream cache returned metadata; secondary IDs from both are merged, and `do-not-cache` from either prevents storage.

```clojure
(m/defmemo get-user
  {mc/type mc/caffeine
   mc/ret-fn (fn [[user-id] resp]
               (if (>= (:status resp) 400)
                 (m/do-not-cache resp)
                 (m/with-sec-id resp [:user user-id])))}
  [user-id]
  (api/fetch-user user-id))
```

### `mc/ret-ex-fn`

Transform thrown exceptions before rethrowing to both the loading thread and any waiting callers: `(fn [args throwable] throwable)`. Returning `nil` rethrows the original throwable. Exceptions are never cached.

```clojure
(m/defmemo get-user
  {mc/type mc/caffeine
   mc/ret-ex-fn (fn [[user-id] ex]
                  (ex-info "Failed to fetch user" {:user-id user-id} ex))}
  [user-id]
  (api/fetch-user user-id))
```

### `mc/seed`

Preload initial `[args] -> value` entries when binding:

```clojure
(m/defmemo get-config
  {mc/type mc/caffeine
   mc/seed {[:database-url] "jdbc:..."
            [:api-key] "secret"}}
  [k]
  (load-config k))
```

### `mc/evt-fn`

Receive events fired via `m/fire-event!`: `(fn [mount-point event] ...)`. See [Events](advanced.md#events).

### `mc/bind-mode`

Controls what happens when binding a cache to an already-memoized function or Var:
- `:new` (default) - replaces the old cache binding on the unwrapped function
- `:keep` - keeps the existing cache binding unchanged
- `:stack` - wraps the already-memoized function as-is in an outer cache (`do-not-cache` and secondary IDs from the inner function are already unwrapped and do not carry over)

### Mount-level `mc/ttl` and `mc/fade`

Caffeine caches take `mc/ttl` and `mc/fade` from the **cache** configuration (combined configs copy them to both). Mounting onto an existing shared Caffeine cache does not alter that cache's expiry policy — use [`mcc/expiry`](#variable-expiry) for per-entry expiry. External backends such as [Memento Redis](https://github.com/RokLenarcic/memento-redis#function-bind-expiry) can honor per-mount expiry.

## Caffeine Options (`memento.caffeine.config`)

Require `[memento.caffeine.config :as mcc]`.

### Removal Listener

Invoke `(fn [id key value cause] ...)` when an entry is removed, where `cause` is a `com.github.benmanes.caffeine.cache.RemovalCause` (`EXPLICIT`, `REPLACED`, `COLLECTED`, `EXPIRED`, `SIZE`):

```clojure
(m/defmemo get-resource
  {mc/type mc/caffeine
   mc/size< 100
   mcc/removal-listener (fn [id key value cause]
                          (println "Removed" id key cause))}
  [resource-id]
  (acquire-resource resource-id))
```

### Weight-Based Eviction

Evict by total weight instead of entry count using `mcc/weight<` (max weight) and `mcc/kv-weight` (`(fn [id key value] int-weight)`):

```clojure
(m/defmemo get-document
  {mc/type mc/caffeine
   mcc/weight< 100000000
   mcc/kv-weight (fn [_id _key doc] (count (:content doc)))}
  [doc-id]
  (db/fetch-document doc-id))
```

### Soft Values

Wrap cached values in soft references so the GC can reclaim them under memory pressure (bounded `mc/size<` is usually more predictable):

```clojure
{mc/type mc/caffeine
 mcc/soft-values true}
```

### Custom Ticker

Supply a zero-arg nanosecond clock `(fn [] long-nanos)` for deterministic testing or coarse-grained request timestamps:

```clojure
{mc/type mc/caffeine
 mc/ttl [5 :s]
 mcc/ticker #(System/nanoTime)}
```

### Variable Expiry

Use `mcc/expiry` (with a `memento.caffeine.Expiry` implementation or `mcc/meta-expiry`) to compute TTL/fade per entry. See [Variable Expiry](advanced.md#variable-expiry).

## Sharing & Reusing Configuration

### Reusable Cache Profiles

```clojure
(def long-ttl
  {mc/type mc/caffeine
   mc/ttl [1 :h]
   mc/size< 10000})

(m/defmemo get-user
  {mc/cache long-ttl
   mc/tags [:request :user]}
  [user-id]
  (db/fetch-user user-id))
```

### Sharing Caches Across Functions

Multiple functions can share a single `ICache` instance and its eviction budget:

```clojure
(def user-cache (m/create {mc/type mc/caffeine mc/size< 10000}))

(m/defmemo get-user {mc/cache user-cache} [id] (db/fetch-user id))
(m/defmemo get-prefs {mc/cache user-cache} [id] (db/fetch-prefs id))
```

## Utility Functions

```clojure
(m/memoized? get-user)                 ; => true
(m/memo-unwrap get-user)               ; => original uncached fn
(m/as-map get-user)                    ; => {[1] {:id 1 :name "Alice"}}
(m/active-cache get-user)              ; => active ICache (respects with-caches)
(m/none-cache? (m/active-cache f))     ; => true if backed by no-cache
(m/tags get-user)                      ; => [:request :user]
(m/mounts-by-tag :request)             ; => set of IMountPoint instances
(m/caches-by-tag :request)             ; => vector of distinct active caches
(m/if-cached [u (get-user 1)] u :miss) ; => probe cache without loading
```
