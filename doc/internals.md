# Internals

This document describes Memento's internal architecture for contributors and cache backend implementors.

## Architecture Overview

```
┌─────────────────────────────────────────┐
│           memento.core (API)            │  ← User-facing functions & macros
├─────────────────────────────────────────┤
│  memento.mount (MountPoint)             │  ← Function ↔ Cache binding & scopes
├─────────────────────────────────────────┤
│  memento.caffeine / memento.multi       │  ← Built-in cache backends
├─────────────────────────────────────────┤
│  Java classes (performance-critical)    │  ← Low-level call path & coordination
└─────────────────────────────────────────┘
```

## Core Abstractions

- **Cache (`ICache`)**: Stores entries keyed by `CacheKey(segmentId, transformedArgs)`. One cache can back multiple functions, sharing eviction budgets.
- **MountPoint (`IMountPoint`)**: Binds a function to a cache (`UntaggedMountPoint` directly, or `TaggedMountPoint` with `*caches*` thread-local scope overrides and an atom-backed root cache).
- **Segment**: Holds `f` (original function wrapped with mount `ret-fn`/`ret-ex-fn`), `keyFn`, `id` (defaults to Var name or fn object), `idHash`, and mount `conf`.
- **EntryMeta / CacheEntry**: `EntryMeta` wraps return values annotated with `do-not-cache` or `with-sec-id`. Stored cache entries use `CacheEntry` (or `IndexedCacheEntry`, which retains its `CacheKey` alongside a `writeEpoch`). `ICache.cached` and `ifCached` preserve `EntryMeta` across multi-cache tiers; mount points unwrap at the function boundary.

## Java vs Clojure Split

Hot-path invocation and concurrency primitives live in Java to minimize allocation and stack depth (reducing a recursive cached miss from 11 intermediate frames to 4: `CachedFn.invoke` → `CaffeineCache_.cached` → `AFn.applyToHelper` → `myfn.invoke`). Clojure handles the public API, configuration parsing, and backend multimethod dispatch.

### Java Packages

- **`memento.base`**: `ICache`, `Segment`, `CacheKey`, `EntryMeta`, `CacheEntry`, `InvalidationClock`, `InvalidationTimeline`, `Durations`
- **`memento.mount`**: `IMountPoint`, `DelegatingMountPoint`, `Cached`, `CachedFn`, `CachedMultiFn`
- **`memento.caffeine`**: `CaffeineCache_`, `SecondaryIndex`, `IndexedCacheEntry`, `SpecialPromise`, `Expiry`
- **`memento.multi`**: `MultiCache` (tiered, consulting, and daisy strategies)

## Concurrency Handling

### Single-Flight Loads and Promise CAS

On a miss, `CaffeineCache_` installs a `SpecialPromise` via `delegate.get(key, promiseFactory)`. The creator thread claims the load; concurrent callers wait on the promise's `CountDownLatch` (recursive same-thread calls throw `StackOverflowError`).

`SpecialPromise.result` transitions through an `AtomicReferenceFieldUpdater`:
- **`deliver`**: CAS from `null` to the result (or `NIL` sentinel) if no clear or secondary-ID invalidation overlapped the load.
- **`deliverException`**: CAS from any non-`absent` value to `AltResult(Throwable)`.
- **`invalidate`**: unconditional volatile write of `EntryMeta.absent`; interrupts the loader thread once via `STATE` CAS (`AVAILABLE -> INTERRUPTING`) and releases the retained timeline node.
- **`reject`**: unconditional volatile write of `EntryMeta.absent` (optionally recording `rejectedLockoutIds`) when post-`deliver` validation or map replacement fails, ensuring joiners retry instead of observing a discarded value.

### Segment and Whole-Cache Clears

Each `CaffeineCache_` tracks monotonic `InvalidationClock` epochs for whole-cache clears and per-segment clears (a whole-cache clear drops older segment epochs). Direct clears remove and `invalidate()` resident `SpecialPromise` entries, while epoch checks reject stale loads even if policy eviction already removed their promise from the map. Per-key clears (`invalidate(segment, args)`) intentionally act only on the resident map entry to avoid per-miss tracking overhead, so they cancel resident promises but do not retry a load whose promise was already evicted by size/TTL policy.

### Secondary-Index Invalidation and Lockouts

`memento.core/start-invalidation!` runs a two-phase lifecycle across all registered backends (`start-secondary-invalidation!` on every backend first, then `finalize-invalidation!` with `invalidate?` boolean). `memo-clear-sec-id!` runs both phases immediately; `with-invalidation` wraps a write and finalizes with `false` if the body throws.

For Caffeine, `SecondaryIndex.INSTANCE` combines:
1. **A JVM-wide weak index**:
   ```
   EquivKey(sec-id) -> Set<IndexEntry(WeakRef<CaffeineCache_>, WeakRef<IndexedCacheEntry>)>
   ```
   A daemon `ReferenceQueue` cleaner removes collected entries. `invalidateIndexed(key, epoch)` removes a resident `CacheEntry` or `SpecialPromise` only when its epoch matches `indexedEpoch`, so stale pointers never evict newer loads.
2. **A lock-free `InvalidationTimeline`**:
   - Forward-linked chain of transition nodes; appends are serialized on `appendLock`, reads are lock-free. Each node stores active invalidation counts per ID (`activeIds`) and IDs started at that transition (`startedIds`).
   - Lookups (`cached` and `ifCached`) capture a timeline `Operation` snapshot before reading from Caffeine and validate indexed hits with `timeline.invalidated(lookupStart, secIds)`, preventing a hit from returning a stale entry if a secondary-ID invalidation starts and finishes while the lookup is in progress.
   - Loads capture `tail` (`startOperation()`) in `SpecialPromise` before running `f`.
   - During publication, `publishLoad` registers `IndexedCacheEntry` in `SecondaryIndex` *before* calling `promise.deliver`, then replaces the promise in the map. `deliver` checks `timeline.invalidated(start, secIds)` to catch lockouts that were active at load start or began (even if already ended) during the load. Failed publications clean up their prospective index entries.

#### Waiting Out an Active Lockout

When a cache hit sees an overlapping secondary-ID invalidation (leaving the entry in place in case `finish!(false)` aborts) or a load/joiner is rejected due to secondary IDs, retrying immediately would spin and re-run `f` throughout the writer's transaction. Instead, `CaffeineCache_` calls `InvalidationTimeline.awaitQuiescent(ids)`, parking on `appendLock` until all active lockouts on those IDs end. Waiters are interruptible and enforce a single 1-minute monotonic deadline (unaffected by spurious wakeups) that throws a diagnostic `IllegalStateException` on leaked completions or same-thread self-lockouts.

#### Manual Writes and Handoff Boundary

- **Manual writes (`memo-add!`, `load-data`)**: capture a timeline operation and write epochs at batch start, register indexed entries before `map.compute`, and replace whatever mapping is currently at the key (even a load started after the batch), while still honoring segment/cache clears and overlapping secondary-ID invalidations.
- **Post-publication boundary**: once `map.replace(key, promise, entry)` succeeds, a racing invalidation can remove `entry` while the loader or joiners already holding the delivered promise return its value. Subsequent calls miss.

### Reusing `InvalidationTimeline`

Custom backends can use `memento.base.InvalidationTimeline` directly:

```java
InvalidationTimeline timeline = new InvalidationTimeline();
InvalidationTimeline.Operation op = timeline.startOperation();
InvalidationTimeline.Invalidation inv = timeline.startInvalidation(ids);
// clear backend storage...
timeline.endInvalidation(inv);
if (timeline.invalidated(op, resultIds)) {
    timeline.awaitQuiescent(resultIds);
}
```

Release `Operation` handles promptly once an operation finishes so subsequent timeline nodes can be garbage-collected.

## Reload Guards

Redefining a memoized Var in development leaves its old `TaggedMountPoint` in `@memento.mount/tags`. When `mc/reload-guards?` is enabled (default; disable via `-Dmemento.reloadable=false`), `bind` registers a guard object on `CachedFn` / `CachedMultiFn` with `java.lang.ref.Cleaner` to remove the orphaned mount point from `@tags` and reset its root cache to `no-cache` upon GC.

## Cache Lifecycle Summary

1. **Create** (`(m/create {mc/type mc/caffeine mc/ttl [5 :m]})`): dispatches `memento.base/new-cache` on `mc/type` (default `mc/*default-type*`, i.e. `mc/none`).
2. **Bind** (`(m/bind #'get-user {} cache)`): builds a `Segment`, creates a `TaggedMountPoint` or `UntaggedMountPoint`, wraps the function in `CachedFn` / `CachedMultiFn`, and updates the Var root (or returns the wrapped fn).
3. **Invoke** (`(get-user 123)`): `CachedFn.invoke` resolves `mp.mountedCache()`, looks up `CacheKey(id, keyFn(args))`, unwraps `EntryMeta` at the mount boundary, and returns the value.

## Extending Memento

Implement `memento.base.ICache` and register multimethods in `memento.base`:

```clojure
(defmethod memento.base/new-cache :my/cache [conf]
  (->MyCache conf))

(defmethod memento.base/start-secondary-invalidation! :my/cache [_ sec-ids]
  ;; Start lockout and return backend state
  ...)

(defmethod memento.base/finalize-invalidation! :my/cache [_ sec-ids state invalidate?]
  ;; Clear matching entries when invalidate? is true, then release lockout
  nil)
```

To allow custom config keys outside `memento.*` namespaces at the root of `defmemo` / `memo` metadata, derive them from `:memento.config/conf`:

```clojure
(derive :my.cache/host :memento.config/conf)
```
