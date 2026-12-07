# Memento Repository Review

Reviewed commit `5c7d8ea`. The existing suite passed using the existing compiled Java classes: 117 tests, 509 assertions, zero failures or errors.

Retested with Caffeine 3.3.1 before the manual-write fix. `clojure -T:build test` recompiled the Java sources and passed all 117 tests and 509 assertions on Java 25. All seven original findings reproduced.

## Resolved

### Manual writes override loads consistently

An earlier manual batch used to override a newer load only while it was in flight. The batch now replaces the mapping whether the load is in flight or has published its value. This is the [documented behavior](doc/invalidation.md#manually-adding-cache-entries) for `memo-add!` and `load-data`; explicit invalidation checks still apply.

### `memo-add!` accepts Clojure sorted maps

[`addEntries`](java/memento/caffeine/CaffeineCache_.java#L445-L459) reads entries through `java.util.Map.Entry`. Previously, the cast to `clojure.lang.MapEntry` threw for sorted maps. Both `memo-add!` and `mc/seed` use this path and have regression coverage.

### Export and restore preserve secondary-ID invalidation

`to-data` exports the set of secondary IDs as a third key element for tagged entries. `load-data` restores those IDs through its existing indexing path. Untagged exports and older two-element keys remain compatible. The format uses plain Clojure data, and an EDN round-trip test verifies invalidation after restore, including for a cached `nil`.

### Migration example completes multi-ID invalidation

The [migration example](MIGRATION.md#L44-L48) now calls the completion function returned by `start-invalidation!` with `true`, making it an immediate multi-ID clear and releasing both lockouts.

## Intentional behavior

### Stacked bindings treat the older memoized function as opaque

With [`mc/bind-mode :stack`](src/memento/config.clj#L42-L50), the new binding caches whatever the older function returns to callers. The older binding's `do-not-cache` and secondary IDs apply to its own cache. Use `m/tiered` for cache layers that propagate result metadata.

### `if-cached` can return an upstream value before the local transform

[`MultiCache.ifCached`](java/memento/multi/MultiCache.java#L53-L57) returns the stored upstream value on a local miss. For tiered and consulting caches, this means a peek can return `{:status 200}` even when an ordinary call applies the local `ret-fn` and returns `200`. A consulting cache using this multi-cache as its upstream can also copy and store the untransformed value. This lookup behavior was kept intentionally.

### Segment clears retain IDs beyond the cache's size limit

Clearing 100 short-lived anonymous functions in a size-one shared cache left zero entries but 100 retained function IDs. The cache keeps one clear record per distinct ID to reject older work, including work from another binding with the same ID. The [invalidation guide](doc/invalidation.md#clear-all-entries-for-a-function) documents the retention and how stable, lightweight IDs avoid retaining closures and bound the number of records when the set of IDs is fixed.

## Deferred

### A failed secondary-ID clear can make retries silently ineffective

[`SecondaryIndex.invalidate`](java/memento/caffeine/SecondaryIndex.java#L75-L94) removes the whole ID bucket before clearing its entries. A one-time exception from a custom Caffeine ticker left matching values cached, with no pointers for a retry to find. The proposed fix was deferred because it adds a separate index deletion per pointer to every successful clear.
