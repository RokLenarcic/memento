# Memento Repository Review

Reviewed commit `8e02084`. The existing test suite passed: 101 tests, 446 assertions, zero failures or errors. Loading the Clojure namespaces with reflection warnings enabled produced no warnings.

The Java/Clojure split keeps the hot call path short, and `SpecialPromise`, `InvalidationTimeline`, and `SecondaryIndex` give the library a clear model for coordinating loads and invalidation. The main correctness issues are around publication of manual writes and a few public API edge cases.

## 1. Bugs and Concurrency Races

### 1.1. Empty invalidation throws `NullPointerException`

In [`src/memento/core.clj:227–228, 244`](src/memento/core.clj#L227), `(m/start-invalidation!)` and `(m/with-invalidation [] :ok)` pass `nil` as the variadic sequence of IDs. [`InvalidationTimeline.toImmutableSet`](java/memento/base/InvalidationTimeline.java#L203) then calls `ids.iterator()` on `null`. This also affects dynamic ID collections that happen to be empty. The timeline already accepts an empty iterable as a no-op.

Normalize the empty argument sequence before dispatch, and consider making the Java utility accept `null` as empty. Preserve `(m/start-invalidation! nil)` as an invalidation for the single valid secondary ID `nil`.

### 1.2. Manual writes can publish invalidated values or overwrite fresh entries

[`CaffeineCache_.putEntry`](java/memento/caffeine/CaffeineCache_.java#L420) serves `memo-add!`, cache warming through events, and `load-data`.

- **Secondary-ID invalidation:** The tagged write goes into the delegate before it is indexed and validated. If an invalidation window closes between `startOperation()` and `writeEntry()`, a reader can see the stale write before validation removes it. A rejected write can also replace an otherwise valid entry or supersede a load; this can happen even if the window ends with `finish! false`. Register the prospective entry in the secondary index before publication, validate it inside the per-key map update, and leave the existing mapping untouched on rejection. Remove rejected index pointers afterward.
- **Segment or whole-cache clear:** [`addEntries`](java/memento/caffeine/CaffeineCache_.java#L363) and [`loadData`](java/memento/caffeine/CaffeineCache_.java#L410) reserve write epochs up front. If a batch stalls while a clear and a fresh load complete, its older write can overwrite the fresh entry or supersede an in-flight load and then be rejected by the next read. Compare the write epoch with the last relevant clear inside the per-key update before touching the current mapping.

### 1.3. Cache inspection can expose values that are unavailable to normal reads

- [`asMap`](java/memento/caffeine/CaffeineCache_.java#L374) and [`caffeine/to-data`](src/memento/caffeine.clj#L116) do not apply the invalidation and lockout checks used by `cached` and `ifCached`. A write invalidated by a segment clear can appear in inspection or exported data while its mapping still exists, and a locked-out entry can appear while `if-cached` reports a miss. Define whether inspection should include locked-out entries and handle invalidated entries consistently.
- [`SpecialPromise.getNow()`](java/memento/caffeine/SpecialPromise.java#L154) can expose a `do-not-cache` result when an inspection call has obtained the promise just before it is removed and probes it just after it completes. Such a result should be absent to inspection callers.

### 1.4. `memo`, `bind`, and `ns-scan` accept Vars with unsupported primitive hints

[`defmemo`](src/memento/core.clj#L89) rejects primitive hints, but [`mount/bind`](src/memento/mount.clj#L217) does not check them when wrapping a Var. Binding a function such as `(defn f ^long [^long x] x)` succeeds; a compiled caller then tries to cast the wrapper to `IFn$LL` and gets a `ClassCastException`. Reuse `prim-hinted?` to reject unsupported Var bindings up front.

## 2. Behavioral Edge Cases and API Footguns

### 2.1. Mount-level `ttl` and `fade` do not affect an existing Caffeine cache

[`meta-confs`](src/memento/mount.clj#L174) allows `mc/ttl` and `mc/fade` alongside an existing cache in `mc/cache`, and [`defmemo_test.clj`](test/memento/defmemo_test.clj#L58) checks that they reach the segment. Caffeine never reads the segment configuration, so expiration is governed by the existing cache's settings. Clarify this in the configuration reference, or reject settings at bind time when the backend cannot honor them.

### 2.2. Custom `ttl` takes precedence over `fade` at creation

[`create-expiry`](src/memento/caffeine.clj#L15) uses the shorter of the cache-level TTL and fade defaults on writes. But when a custom `Expiry.ttl` returns a value, the write uses that duration without checking custom or default fade. An unread value with a 10-second custom TTL and 2-second fade can live for 10 seconds, even though reading it can shorten its life. Define and document precedence when both policies are set, and test the unread case.

### 2.3. Scoped cache replacement accepts invalid return values

[`with-caches` and `update-tag-caches!`](src/memento/mount.clj#L255) trust the value returned by the replacement function. Passing `(constantly {mc/type mc/caffeine})` instead of a cache instance installs the map and leads to a `ClassCastException` on a later call. Validate the replacement where it is applied, as `bind` does.

### 2.4. Passing a Var to cache utilities silently does nothing

[`mount-point`](src/memento/mount.clj#L250) only recognizes `IMountPoint` instances. `memo` and `bind` accept `#'get-user`, but `memo-clear!`, `memo-add!`, `as-map`, `active-cache`, and `tags` do not resolve it. [`fire-event!`](src/memento/core.clj#L187) treats the Var as a tag. Either support Vars consistently or make it clear that these APIs take the memoized function value.

### 2.5. `key-fn*` can pass an unnormalized empty list to a zero-argument key function

The [`key-fn*` wrapper](src/memento/mount.clj#L97) only calls `seq` on inputs that do not implement `ISeq`. An explicit `()` passed through the Java cache interface already implements `ISeq`, but `RestFn.applyTo` and `AFn.applyToHelper` expect `nil` for zero arguments and can treat that empty list as one argument. Calling `(seq args)` unconditionally handles the empty list as well as ordinary argument sequences.

### 2.6. Cache-level `ret-fn` can receive an internal entry from an upstream tier

[`CaffeineCache_`](java/memento/caffeine/CaffeineCache_.java#L113) returns plain values for unindexed hits and `EntryMeta` wrappers for indexed hits so tiers can preserve secondary IDs. A local cache-level `ret-fn` in a tiered or consulting cache receives that internal wrapper instead of the wrapped value when the upstream result carries IDs. A transformer that reads fields such as `(:status response)` can therefore behave differently for tagged results. Clarify the transformer contract and preserve the metadata when passing the underlying value to a transformer.

## 3. Performance and Debuggability

1. **Tiered and consulting cache hits allocate wrappers.** [`TieredCache.cached`](java/memento/multi/TieredCache.java#L14) and [`ConsultingCache.cached`](java/memento/multi/ConsultingCache.java#L16) build a loader function and call [`Segment.withFn`](java/memento/base/Segment.java#L64) on every hit, even though hits do not invoke the loader. `withFn` also recomputes `idHash` for an unchanged ID. Reuse the existing hash and measure the allocation cost before changing how loaders are created.
2. **Retries take the global timeline monitor even when there is no active lockout.** [`awaitQuiescent`](java/memento/base/InvalidationTimeline.java#L123) can first read the volatile tail and return immediately when none of the requested IDs is active, leaving the existing synchronized recheck for actual waiters. This avoids monitor contention when an indexed load was rejected for another reason, or when the lockout has already ended.
3. **`defmemo` produces anonymous function names in stack traces.** The `defn` initializer is nested inside [`mount/bind-var-fn`](src/memento/core.clj#L119), so compiled names look like `user$eval588$fn__589` rather than including the function name. Give the generated function a distinct name based on the Var, keeping recursive references routed through the Var and its cache.
4. **Small Clojure cleanups.** [`mounts-by-tag`](src/memento/core.clj#L175) returns a set for a known tag and `[]` for an unknown tag; an empty set would make those shapes consistent. [`fire-event!`](src/memento/core.clj#L187) can use `run!` for broadcast instead of constructing an eduction that is only consumed for side effects.

## 4. Build, Packaging, and Documentation — Addressed

1. **Stale Java classes in `clj -T:build test`.** Tests compiled into `target/classes` without cleaning up obsolete classes, such as `Segment$InvalidationState.class`. [`build.clj`](build.clj) now removes compiled Memento classes from the output directory before compiling for tests. Verified that the old class was removed and the existing release JAR was preserved.
2. **Unpinned Clojure dependency.** The generated POM could inherit its Clojure version from the build tool's dependency basis. [`deps.edn`](deps.edn) now explicitly declares Clojure 1.10.3, matching the previous release POM. Verified the version in the POM generated by `clj -T:build ci`.
3. **Outdated contributor guidance.** [`AGENTS.md`](AGENTS.md) now documents the `mc/none` default, `mc/lite`, secondary IDs, and the current source and test layout.
4. **Inconsistent examples and stale API docs.** [`doc/performance.md`](doc/performance.md) uses `memento.config` aliases. The `bind`, `mount-point`, and `assoc-imm-val!` docstrings and the Javadocs for `ICache` and `IMountPoint` now describe the current APIs.

After the section 4 changes, `clj -T:build test` and `clj -X:test` each passed 101 tests and 446 assertions. The CI package build and Javadoc validation also passed.
