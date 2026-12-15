# Invalidation Guide

Memento supports three ways to keep cached data fresh:

1. **Manual clearing** - Clear a single key, a function, or an entire cache
2. **Secondary-index invalidation** - Clear related entries across functions by entity ID, including write-lockout coordination
3. **Time-based expiration** - `mc/ttl`, `mc/fade`, and [variable expiry](advanced.md#variable-expiry)

## Manual Cache Clearing

### Clear All Entries for a Function

```clojure
(m/memo-clear! get-user)  ; Clears get-user entries in its active cache
```

*Note on anonymous functions*: A Caffeine cache retains one lightweight clear epoch per cleared `mc/id` until `memo-clear-cache!` is called. Because an anonymous function defaults `mc/id` to the function object itself, calling `(m/memo-clear! anon-fn)` on many short-lived closures in a long-lived shared cache retains those closures unless you set an explicit [`mc/id`](configuration.md#mcid).

### Clear a Specific Entry

Pass the same arguments used to call the function:

```clojure
(m/memo-clear! get-user 123)
(m/memo-clear! get-user-orders 123 :pending)
```

### Clear an Entire Cache

Atomically clear entries for all functions sharing a cache instance:

```clojure
(m/memo-clear-cache! shared-cache)
```

### Clear Results After Changing a Multimethod

Redefining methods (`defmethod`, `remove-method`), preferences (`prefer-method`), or hierarchies (`derive`) on a memoized multimethod does not automatically clear already-cached results. Call `(m/memo-clear! my-multimethod)` after changing dispatch rules.

## Secondary-Index Invalidation

Without secondary indexing, **M** write functions must know about and clear all **N** cached read functions (`get-user`, `get-user-orders`, `get-user-preferences`, etc.) — an N×M maintenance trap where forgetting one leaves stale data.

Secondary IDs decouple readers from writers. Cached functions attach any hashable ID (commonly a tuple like `[:user user-id]`) to their return values via `m/with-sec-id`, and writers invalidate that ID across all Caffeine caches at once. Secondary IDs are independent of mount tags (`mc/tags`).

```clojure
;; Readers attach secondary IDs to cached results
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

;; Writers invalidate around the mutation
(defn update-user! [user-id data]
  (m/with-invalidation [[:user user-id]]
    (db/update-user! user-id data)))

;; Or clear immediately when there is no surrounding write
(m/memo-clear-sec-id! [:user 123])
```

To keep domain functions free of caching calls, attach secondary IDs in `mc/ret-fn`:

```clojure
(m/defmemo get-user
  {mc/type mc/caffeine
   mc/ret-fn (fn [[user-id] user] (m/with-sec-id user [:user user-id]))}
  [user-id]
  (db/fetch-user user-id))
```

### Multiple Secondary IDs per Entry

Chain `with-sec-id` when a cached result depends on multiple entities — such as an order belonging to a user, or a dashboard aggregating several users:

```clojure
(m/defmemo get-order
  {mc/type mc/caffeine}
  [order-id]
  (let [order (db/fetch-order order-id)]
    (-> order
        (m/with-sec-id [:order order-id])
        (m/with-sec-id [:user (:user-id order)]))))

(m/defmemo get-recent-users-dashboard
  {mc/type mc/caffeine}
  []
  (let [users (db/fetch-recent-users 10)]
    (reduce #(m/with-sec-id %1 [:user (:id %2)])
            {:users users}
            users)))
```

Invalidating `[:user 123]` clears `get-order` for user 123's orders and clears `get-recent-users-dashboard` only if user 123 was one of the 10 displayed users.

### Invalidation Around a Write

Clearing a cache *after* a database write leaves a window where a concurrent miss can read old data during the write and publish it right after your clear. `with-invalidation` opens a lockout *before* the write, invalidates matching entries if the body succeeds, and releases the lockout without clearing if the body throws:

```clojure
(m/with-invalidation [[:user from-id] [:user to-id]]
  (db/merge-users! from-id to-id))
```

For manual lifecycle control, `start-invalidation!` returns a single-use completion function (`true` to invalidate and end the lockout, `false` to abort without clearing):

```clojure
(let [finish! (m/start-invalidation! [:user user-id])
      result  (try
                (db/update-user! user-id data)
                (catch Throwable t
                  (finish! false)
                  (throw t)))]
  (finish! true)
  result)
```

While a lockout is open, callers of memoized functions whose result carries a locked-out ID **park** until the lockout ends (existing cached entries stay intact if it aborts with `false`). Keep the block limited to the write and follow two rules:

- **Always call `finish!`** when using `start-invalidation!` directly (prefer `with-invalidation`).
- **Do not read a locked-out ID from inside its own `with-invalidation` block** — the call would wait on its own thread.

In both error cases, blocked callers are interruptible and fail after one minute with a diagnostic `IllegalStateException` naming the locked-out IDs.

## Manually Adding Cache Entries

Pre-warm or write-through entries with a map of `[args] -> value`:

```clojure
(m/memo-add! get-user {[123] {:id 123 :name "Alice"}
                       [456] {:id 456 :name "Bob"}})
```

In Caffeine, `memo-add!` and `memento.caffeine/load-data` replace the current mapping for each key, taking precedence over in-flight or later-started loads (callers already waiting on a replaced load may still receive its computed value). Segment/cache clears and overlapping secondary-ID lockouts still reject stale manual writes.

## Conditional Caching & Probing

### Prevent Caching Specific Values

Wrap uncacheable results (such as `nil` or HTTP errors) in `m/do-not-cache`, either in the function body or in `mc/ret-fn`:

```clojure
(m/defmemo get-user
  {mc/type mc/caffeine}
  [user-id]
  (or (db/fetch-user user-id)
      (m/do-not-cache nil)))
```

### Check if a Value is Cached

`if-cached` probes the cache without starting or waiting on a load:

```clojure
(m/if-cached [user (get-user 123)]
  (:name user)
  :not-cached)
```

## Additional Patterns

```clojure
;; Event/queue consumer invalidating multiple IDs at once
(defn handle-event [{:keys [type user-id order-id]}]
  (case type
    :user-updated    (m/memo-clear-sec-id! [:user user-id])
    :order-completed ((m/start-invalidation! [:order order-id] [:user user-id]) true)
    nil))

;; Clear active caches for every function with a mount tag
(run! m/memo-clear! (m/mounts-by-tag :user))
```

## Concurrency & Call Trees

### Single-Flight Loads and Overlapping Clears

- **Single load per key**: Concurrent misses for the same key share one in-flight load. If size/TTL policy evicts the in-flight load early, the loader and current waiters still receive its uncached result.
- **Invalidation during load**: Unlike `Delay`-based memoizers where in-flight callers still receive pre-clear data, segment, whole-cache, and secondary-ID invalidations discard overlapping loads even if size/TTL policy already evicted the in-flight promise, so both the loader and waiting callers retry with fresh data (parking first if a secondary-ID lockout is open). Per-key invalidation (`(memo-clear! f args...)`) cancels and retries a resident in-flight load without maintaining a separate per-key tracking table; if policy eviction already removed the promise before the key clear runs, that uncached load is not retried. Resident in-flight loaders are interrupted so they can abort early.
- **Post-publication boundary**: If an entry is invalidated immediately after publication, the loader or joiners already returning from that load may still observe the value; subsequent calls miss and reload.

See [Internals](internals.md#concurrency-handling) for the epoch and timeline design.

### Invalidating Call Trees

When cached `get-user-summary` calls cached `get-user-details`, clearing them one by one is racy: a concurrent call to `get-user-summary` can miss and re-cache stale data from `get-user-details` before the second clear runs.

Three ways to avoid stale call trees:

1. **Secondary IDs with `with-invalidation` / `memo-clear-sec-id!`**: Attach `[:user user-id]` to both functions; the lockout coordinates across all functions and caches.
2. **Request-scoped caches**: Inside `with-caches`, clear the whole request cache after any write (`(run! m/memo-clear! (m/mounts-by-tag :request))`).
3. **Shared cache full clear**: Bind related functions to one cache and call `(m/memo-clear-cache! shared-cache)` when a full reset is acceptable.
