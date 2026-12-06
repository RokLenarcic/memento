# Internals

This document describes Memento's internal architecture. It's intended for contributors and those who want to understand how the library works under the hood.

## Architecture Overview

Memento has a layered architecture:

```
┌─────────────────────────────────────────┐
│           memento.core (API)            │  ← User-facing functions
├─────────────────────────────────────────┤
│  memento.mount (MountPoint)             │  ← Function ↔ Cache binding
├─────────────────────────────────────────┤
│  memento.caffeine (CaffeineCache)       │  ← Cache implementation
├─────────────────────────────────────────┤
│  Java classes (performance-critical)    │  ← Low-level operations
└─────────────────────────────────────────┘
```

## Key Concepts

### Cache vs MountPoint

**Cache** (`ICache`): Stores key-value pairs. One cache can serve multiple functions.

**MountPoint** (`IMountPoint`): Connects a function to a cache. Contains:
- Reference to the cache (direct or via tag lookup)
- Segment information (function metadata)
- Event handler

This separation enables:
1. Shared size limits across functions (one cache, multiple mount points)
2. Dynamic cache replacement via tags (mount point looks up cache at runtime)

### Segment

A `Segment` contains metadata about a memoized function binding:

```java
public class Segment {
    private final IFn f;               // Original function
    private final IFn keyFn;           // Key transformation function
    private final Object id;           // Identifier (typically var name)
    private final IPersistentMap conf; // Mount configuration
    // Accessed via getF(), getKeyFn(), getId(), getConf()
}
```

### CacheKey

Cache entries are keyed by `CacheKey`, which combines the segment ID with transformed arguments:

```java
public class CacheKey {
    public final Object id;   // Segment identifier
    public final Object args; // Transformed function arguments
}
```

This allows multiple functions to share a cache while keeping their entries separate.

## Java vs Clojure Split

Performance-critical code is implemented in Java to:
1. **Reduce stack depth** for cached calls
2. **Minimize allocation** in hot paths
3. **Enable efficient concurrency primitives**

### Before Java Optimization (v1.0)
```
myns$myfn.invoke
clojure.lang.AFn.applyToHelper
clojure.lang.AFn.applyTo
clojure.core$apply.invokeStatic
clojure.core$apply.invoke
memento.caffeine.CaffeineCache$fn__2536.invoke
memento.caffeine.CaffeineCache.cached
memento.mount.UntaggedMountPoint.cached
memento.mount$bind$fn__2432.doInvoke
clojure.lang.RestFn.applyTo
clojure.lang.AFunction$1.doInvoke
clojure.lang.RestFn.invoke
```

### After Java Optimization
```
myns$myfn.invoke
clojure.lang.AFn.applyToHelper
memento.caffeine.CaffeineCache_.cached
memento.mount.CachedFn.invoke
```

From 11 stack frames down to 3.

## Java Classes

### `memento.base`

- **`ICache`**: Core cache interface with methods like `cached`, `invalidate`, `addEntries`
- **`Segment`**: Function binding metadata
- **`CacheKey`**: Composite key (id + args)
- **`EntryMeta`**: Wrapper for cached values with metadata (secondary IDs, no-cache flag)
- **`InvalidationTimeline`**: Reusable operation/invalidation coordination
- **`Durations`**: Time unit conversions

### `memento.mount`

- **`IMountPoint`**: Interface for mount points
- **`Cached`**: Marker interface for memoized functions
- **`CachedFn`**: IFn implementation that delegates to mount point
- **`CachedMultiFn`**: MultiFn wrapper for memoized multimethods
- **`WrappedFn`**: `RestFn` wrapper for mount-level `ret-fn` / `ret-ex-fn` with direct `applyTo`

### `memento.caffeine`

- **`CaffeineCache_`**: Core Caffeine `ICache` implementation
- **`SecondaryIndex`**: Maps secondary IDs to cache keys and coordinates Caffeine invalidation epochs
- **`Expiry`**: Interface for variable per-entry expiry
- **`SpecialPromise`**: Promise that tracks invalidation state during loads

### `memento.multi`

- **`MultiCache`**: Base class for tiered caches
- **`TieredCache`**: Both caches updated on miss
- **`ConsultingCache`**: Only local updated on miss
- **`DaisyChainCache`**: Local never updated

## Concurrency Handling

### Single Load Per Key

Caffeine ensures only one load happens per key. If multiple threads request the same uncached key simultaneously:
1. First thread starts the load
2. Other threads wait on the in-flight `SpecialPromise`
3. When load completes, all threads get the result

### Invalidation During Load

If a key is invalidated while being loaded:

1. **For single-key invalidation**: The `SpecialPromise` is marked invalid
2. Load completes but result is discarded
3. Cache retries the load with fresh data

### Secondary-Index Invalidation

Secondary-index invalidation is more complex because:
- Multiple keys may be affected
- Ongoing loads may produce stale data
- We need atomicity across multiple operations

#### Invalidation Sequence

1. Invoke every backend's lightweight `start-secondary-invalidation!` method.
2. Invoke every backend's `finalize-invalidation!` method, passing start state and
   whether matching entries should be invalidated.

Secondary-index invalidation is backend-owned and does not enumerate mount points. The
Caffeine backend uses one JVM-wide index containing weak references to caches and indexed
entries, plus a local invalidation timeline. Each indexed entry retains its lookup key even if
Caffeine kept an equivalent key object during replacement. Distributed backends can use native
indexes and backend-specific coordination. Starting
all backends before running any potentially slow invalidator gives their lockout windows the
widest practical overlap; cross-backend atomicity is not implied.

#### Load Sequence (with secondary-ID checking)

1. Publish a `SpecialPromise` for the key. If this thread published it, retain the current
    secondary-invalidation timeline node immediately before invoking the cached function.
2. Before publishing the result, compare the promise's scalar epoch with the latest clear
    for its segment ID and the latest whole-cache clear, both recorded by the cache instance.
    If the load predates either, discard it and retry. A whole-cache clear supersedes all
    earlier segment clears and drops their epoch map.
3. For a cacheable result with secondary IDs, add its secondary-index entries before calling
    `deliver`, so a subsequent secondary-ID invalidation can find the pending promise. `deliver`
    checks whether any result secondary ID was active at the load's start or began invalidation
    before its timeline snapshot.
4. CAS-publish the candidate value onto the `SpecialPromise`, then replace the promise with the
    canonical `CacheEntry`. Failed candidates remove their secondary-index entries and retry.
5. A `do-not-cache` result removes its promise from the map before delivery. It is still checked
    against result-derived secondary-ID invalidation, but is never retained as a `CacheEntry`.
6. Callers already waiting on a successfully published promise receive its result
    directly; later callers read the `CacheEntry` from the map.

#### Waiting Out a Lockout

Steps 4 and 5 above, and the cache-hit path, retry when the result's secondary IDs lost to an
invalidation. A lockout is held open for the whole duration of the invalidating caller's write, so
an immediate retry would lose again — and re-run the cached function — for that entire window.
Instead, a retry that was rejected by a secondary-ID lockout calls
`InvalidationTimeline.awaitQuiescent` on the offending IDs and parks until the last overlapping
lockout on any of them ends. When a `SpecialPromise` is rejected due to a secondary-ID lockout,
it also records the offending IDs so concurrent joiners awoken by the rejection park on the
same lockout rather than immediately starting redundant loads.

`awaitQuiescent` waits on the same monitor that serializes timeline appends, and end-of-invalidation
appends signal it. The wait uses a one-minute monotonic deadline. If the condition is still active
at that point, it throws `IllegalStateException` identifying the IDs and suggesting a leaked
completion or self-lockout. The long timeout is diagnostic rather than a normal duration target:
valid invalidations should finish quickly, while a production mistake does not produce rapid
retry/failure churn. The deadline is measured across the entire wait and is not reset by
spurious wakeups or notifications for unrelated IDs. Waiters are also interruptible.

A cache hit that is locked out parks *without* removing the entry. The lockout may still end with
`finish!(false)`, in which case the waiter re-reads and serves the untouched entry. No owner-thread
state is maintained, so timeline validation remains lock-free. A same-thread self-lockout is
reported by the one-minute wait timeout rather than detected in the publication path.

The timeline is a forward-linked chain with serialized transition appends and lock-free reads.
Each transition node contains the count of active invalidations per secondary ID after that transition.
A load's start node summarizes all earlier history, while start nodes appended through the finish
node record invalidations that began during the load. The `SpecialPromise` retains the start node,
so the JVM retains exactly the timeline suffix the load may need. Directly invalidating the promise
releases this reference immediately, even if user code ignores interruption and continues running.

For manual tagged insertion, the cache captures an operation boundary, writes the delegate entry,
adds the index entries, and validates the operation against the timeline. An invalidation before
or during index registration is detected by that validation and removes both registrations; one
after successful validation finds the fully registered index entry. Index entry write epochs are
generation identifiers that prevent stale index pointers from removing replacement values; they
do not order secondary invalidations.

There is a narrow publication-boundary gap: after the promise has been replaced by a
`CacheEntry`, an invalidation can remove that entry while a caller already holding the
detached, successfully delivered promise still returns its value. The loader can likewise
return its computed value after concurrent removal. Memento detects invalidations during
meaningful load execution through the timeline and promise invalidation, but does not attempt to
close this final handoff race. Closing it would require successful joiners to re-read the
map while still not providing an absolute guarantee for the loader itself.

`memento.core/start-invalidation!` orchestrates the two backend lifecycle phases and returns a
single-use completion function. `memo-clear-sec-id!` starts and immediately completes that lifecycle;
`with-invalidation` completes it after a successful body or ends it without invalidating when the
body throws. Core does not create or interpret the Caffeine timeline state.

#### Promise Result CAS

`SpecialPromise.result` is updated through an `AtomicReferenceFieldUpdater`.
The transitions are:

- `deliver`: CAS from `null` to a published value. Fails if another writer
  (typically `invalidate`) already moved the field.
- `deliverException`: CAS from any non-`absent` value to `AltResult(t)`.
  Fails if `invalidate` already set `EntryMeta.absent`.
- `invalidate`: unconditional volatile write of `EntryMeta.absent`. Always wins;
  interrupts the loader thread once via a `STATE` CAS (`AVAILABLE -> INTERRUPTING`).
- `reject`: unconditional volatile write of `EntryMeta.absent`. Used when
  validation or publication fails after `deliver`, preventing joiners (which
  wait on the completion latch before reading `result`) from observing a
  discarded result.

### Thread Interruption

When a secondary-ID invalidation finds a `SpecialPromise` through an existing secondary-index entry:
- The loading thread is interrupted
- This allows long-running loads to abort early
- The load will be retried after invalidation completes

Secondary-index pointers are removed lazily. If a stale pointer remains for a key that has since
started a different load, the promise has no write epoch or result secondary IDs yet, so the
invalidation conservatively interrupts that load. This can cause one unnecessary retry, but it
cannot return stale data or remove a later published entry.

For a first load whose result-derived secondary IDs are not known yet, the timeline detects the
overlap when the result completes; such a load cannot be interrupted through the index.

### Reusing the Timeline

`memento.base.InvalidationTimeline` is a public JVM utility for cache implementations with
the same coordination problem. It exposes opaque `Operation` and `Invalidation` handles:

```java
InvalidationTimeline timeline = new InvalidationTimeline();
InvalidationTimeline.Operation operation = timeline.startOperation();
InvalidationTimeline.Invalidation invalidation = timeline.startInvalidation(ids);
// invalidate indexed storage
timeline.endInvalidation(invalidation);
boolean retry = timeline.invalidated(operation, resultIds);
if (retry) {
    // Park until the lockout closes rather than spinning through it.
    timeline.awaitQuiescent(resultIds);
}
```

An operation handle is the timeline node itself, so capturing it does not allocate. Holding
the handle keeps subsequent history reachable; implementations should release references to
it as soon as the operation completes or is cancelled.

## Secondary Index

The `SecondaryIndex` maintains mappings from secondary IDs to cache keys:

```
[:user 123] -> #{CacheKey[get-user, [123]], CacheKey[get-orders, [123]]}
[:user 456] -> #{CacheKey[get-user, [456]]}
[:order 789] -> #{CacheKey[get-order, [789]], CacheKey[get-order-items, [789]]}
```

When `memo-clear-sec-id!` is called:
1. Look up all cache keys for the secondary ID
2. Invalidate each key in the cache
3. Remove the mapping from the index

### EntryMeta

Result metadata is carried by `EntryMeta` (and its subclasses `NoCacheEntryMeta` for `do-not-cache` and `CacheEntry` for stored entries):
- The actual value (`getV()`)
- Whether to cache (`isNoCache()`)
- Set of secondary IDs (`getSecIds()`)

`ICache.cached` and `ICache.ifCached` return raw values (preserving `EntryMeta` when present so multi-cache tiers propagate `do-not-cache` and secondary IDs), and mount points unwrap via `EntryMeta.unwrap` at the function boundary.

## Reload Guards

In development, namespaces are frequently reloaded. When a memoized function's var is redefined:
1. Old function still exists (with its mount point)
2. New function is created (with new mount point)
3. Tag mappings for old function become stale

Reload guards use `java.lang.ref.Cleaner` to clean up:
- When old memoized function is GCed
- Its mount point is removed from tag mappings
- This prevents memory leaks and stale references

Disable for production: `-Dmemento.reloadable=false`

## Cache Lifecycle

### Creation

```clojure
(m/create {mc/ttl [5 :m]})
```

1. `memento.base/new-cache` multimethod dispatches on `mc/type`
2. For Caffeine: builds `Caffeine` instance with configuration and instantiates `CaffeineCache_` (`ICache`)

### Binding

```clojure
(m/bind #'get-user {} my-cache)
```

1. Creates `Segment` with function, key-fn, id, config
2. Creates mount point (Tagged or Untagged based on tags)
3. Wraps original function in `CachedFn`
4. Alters var root to the wrapped function
5. Registers mount point with tag mappings (if tagged)

### Cache Hit

```clojure
(get-user 123)
```

1. `CachedFn.invoke` called with args
2. Resolves active cache via `IMountPoint.mountedCache` (may involve tag lookup)
3. Creates `CacheKey` from segment ID + transformed args
4. Caffeine lookup (hit) - returns unwrapped value from `CacheEntry`
5. Returns to caller

### Cache Miss

1. Steps 1-3 same as hit
2. Caffeine lookup (miss) - installs `SpecialPromise` and invokes original function with args
3. Applies `ret-fn` if configured, extracts `noCache` flag and secondary IDs from `EntryMeta` if present
4. If `noCache` flag set, removes promise and returns without caching
5. Otherwise stores `CacheEntry` in cache, updates secondary index if secondary IDs are present
6. Returns unwrapped value to caller

## Extending Memento

### Custom Cache Implementation

Implement `memento.base/ICache`:

```clojure
(defrecord MyCache [...]
  ICache
  (conf [this] ...)
  (cached [this segment args] ...)
  (ifCached [this segment args] ...)
  (invalidate [this segment] ...)
  (invalidate [this segment args] ...)
  (invalidateAll [this] ...)
  (addEntries [this segment args-to-vals] ...)
  (asMap [this] ...)
  (asMap [this segment] ...))
```

Register with multimethod:

```clojure
(defmethod memento.base/new-cache :my-cache-type
  [conf]
  (->MyCache ...))

(defmethod memento.base/start-secondary-invalidation! :my-cache-type
   [_ sec-ids]
  ;; Establish a lightweight lockout and return backend-specific state.
  ...)

(defmethod memento.base/finalize-invalidation! :my-cache-type
   [_ sec-ids state invalidate?]
   ;; Invalidate active storage domains when invalidate? is true, then release the lockout.
   nil)
```

If your custom backend defines configuration keys outside `memento.*` namespaces and you want
users to place them directly at the root of function metadata (in `defmemo`, 1-arg `memo`, or
`ns-scan`), derive those keys from `:memento.config/conf`:

```clojure
(derive :my.cache/host :memento.config/conf)
```

Otherwise, users can still pass them inside the `:memento.core/cache` map or in 2-arg/3-arg `memo`.

Use:

```clojure
(m/memo my-fn {mc/type :my-cache-type ...})
```
