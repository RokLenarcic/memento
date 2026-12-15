# Advanced Features

## Tiered Caching

Multi-caches combine a local cache with an upstream cache (such as Redis, a shared application cache, or a preloaded table). Both arguments to `m/tiered`, `m/consulting`, and `m/daisy` accept either an `ICache` instance or a cache configuration map.

| Constructor | Lookup on Miss | Stored After Miss | Typical Use Case |
|-------------|----------------|-------------------|------------------|
| `m/tiered` | Local, then upstream (loads on miss) | **Both** caches | Fast in-JVM L1 cache in front of Redis / L2 |
| `m/consulting` | Local, then upstream (`if-cached` only) | **Local** only | [Request cache consulting a long-term cache](scoped-caching.md#consulting-long-term-caches) |
| `m/daisy` | Local (`if-cached` only), else upstream | **Upstream** only | Fixed/preloaded overrides in front of dynamic cache |

```clojure
(def local-cache (m/create {mc/type mc/caffeine mc/size< 100 mc/ttl [1 :m]}))
(def shared-cache (m/create {mc/type mc/caffeine mc/size< 10000 mc/ttl [1 :h]}))

(m/defmemo get-user
  {mc/cache (m/tiered local-cache shared-cache)}
  [user-id]
  (db/fetch-user user-id))
```

- **Invalidation** (`memo-clear!`, `memo-clear-cache!`) clears **upstream first, then local**.
- **Inspection and manual writes** (`as-map`, `memo-add!`) operate on the local cache only.
- **Probing (`if-cached`)**: probes the local cache first, then upstream when the local cache does not transform upstream values with a cache-level `mc/ret-fn` (always probes upstream for `m/daisy`).
- **Metadata propagation**: `do-not-cache` and secondary IDs returned from upstream carry through to the local cache.
- **Inspecting components**: `memento.multi/delegate` and `memento.multi/upstream` return the local and upstream `ICache` instances of a `MultiCache`.

## Events

Events solve the **N+1 query problem**: when a bulk query fetches 100 entities, it can broadcast each entity to warm single-item caches (`get-user-email`, `get-user-name`, etc.) so subsequent single-ID calls hit memory instead of issuing 100 queries.

### Warming Caches with `evt-cache-add` and `fire-event!`

`m/evt-cache-add` matches `[event-type payload]` vectors and inserts the `[args] -> value` map returned by `(->entries payload)`:

```clojure
(m/defmemo get-user-email
  {mc/type mc/caffeine
   mc/tags [:user]
   mc/evt-fn (m/evt-cache-add :user-seen
               (fn [{:keys [id email]}] {[id] email}))}
  [user-id]
  (db/fetch-user-email user-id))

(m/defmemo get-user-role
  {mc/type mc/caffeine
   mc/tags [:user]
   mc/evt-fn (m/evt-cache-add :user-seen
               (fn [{:keys [id role]}] {[id] role}))}
  [user-id]
  (db/fetch-user-role user-id))

(defn get-all-users []
  (let [users (db/fetch-all-users)]
    (doseq [u users]
      (m/fire-event! :user [:user-seen u])) ; broadcasts to all :user mounts
    users))
```

`fire-event!` accepts either a tag (broadcasts to all mounts with that tag) or a single memoized function/Var. `evt-cache-add` also has a 3-arity `(m/evt-cache-add base-evt-fn :event-type ->entries)` for chaining multiple event types.

### Custom Event Handlers

For custom event shapes or conditional clearing, supply `(fn [mount-point event] ...)`:

```clojure
(defn user-evt-handler [mnt [evt-type user]]
  (case evt-type
    :user-seen    (m/memo-add! mnt {[(:id user)] (:email user)})
    :user-deleted (m/memo-clear! mnt (:id user))
    nil))
```

## Variable Expiry

Set per-entry expiration in Caffeine based on the key and cached value via `mcc/expiry`.

### Implementing `memento.caffeine.Expiry`

```clojure
(require '[memento.caffeine.config :as mcc])
(import '[memento.caffeine Expiry])

;; Cache 2xx responses for 1 hour, 5xx responses for 5 minutes
(def response-expiry
  (reify Expiry
    (ttl [_ conf key response]
      (if (>= (:status response) 500) [5 :m] [1 :h]))
    (fade [_ conf key response]
      nil)))

(m/defmemo call-service
  {mc/type mc/caffeine
   mcc/expiry response-expiry}
  [endpoint]
  (http/get endpoint))
```

`ttl` and `fade` receive `[this cache-conf transformed-args value]` and return a duration (`30`, `[5 :m]`, etc.) or `nil` to use cache defaults.

### Metadata-Driven Expiry (`mcc/meta-expiry`)

`mcc/meta-expiry` reads `mc/ttl` and `mc/fade` directly from the returned value's Clojure metadata:

```clojure
(m/defmemo get-access-token
  {mc/type mc/caffeine
   mcc/expiry mcc/meta-expiry}
  [client-id]
  (let [token (oauth/fetch-token client-id)]
    (with-meta token {mc/ttl [(- (:expires_in token) 60) :s]})))
```

### TTL and Fade Precedence

Caffeine tracks a single expiration deadline per entry:

- **On write/replace**: uses the first non-`nil` duration from `Expiry.ttl`, then `Expiry.fade`, then the cache-level `mc/ttl` / `mc/fade` (whichever is shorter if both are set).
- **On read**: a non-`nil` `Expiry.fade` sets the new remaining duration (and may extend past an initial `Expiry.ttl`). If `Expiry.fade` returns `nil`, a cache-level `mc/fade` applies — capped at the remaining deadline when `Expiry.ttl` returned a custom TTL, or uncapped (so reads can extend past cache-level `mc/ttl`) when both callbacks returned `nil`.

## Cache Serialization

`memento.caffeine/to-data` and `load-data` export and restore entries of a Caffeine or Lite cache as plain Clojure data:

```clojure
(require '[memento.caffeine :as mcaf])

;; Export map of [segment-id args] -> val, or [segment-id args #{sec-ids...}] -> val
(def snapshot (mcaf/to-data (m/active-cache get-user)))

;; Restore into a Caffeine or Lite cache (no-op on mc/none; nil data is ignored)
(mcaf/load-data (m/active-cache get-user) snapshot)
```

Secondary IDs included in 3-element keys are re-indexed when loaded into a `mc/caffeine` cache. Keys and secondary-ID sets are validated up front before any entries are written. Make sure functions use stable [`mc/id`](configuration.md#mcid) values (default for Vars) so restored keys match.

## Namespace Scanning

Attach caches across loaded namespaces to any Var whose metadata includes `mc/type`, `mc/cache`, or `mc/tags`:

```clojure
(defn get-user
  {mc/type mc/caffeine
   mc/ttl [5 :m]}
  [user-id]
  (db/fetch-user user-id))

(require '[memento.ns-scan :as ns-scan])

(ns-scan/attach-caches)
;; Or with custom namespace regexes to skip (default excludes #"^clojure\." and #"^nrepl\."):
(ns-scan/attach-caches [#"^clojure\." #"^nrepl\." #"^myapp\.internal\."])
```

Only already-loaded namespaces are scanned; require target namespaces before calling `attach-caches`.
