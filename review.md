# Memento Repository Review

Reviewed commit `8e02084`. The existing test suite passed: 101 tests, 446 assertions, zero failures or errors. Loading the Clojure namespaces with reflection warnings enabled produced no warnings.

The Java/Clojure split keeps the hot call path short, and `SpecialPromise`, `InvalidationTimeline`, and `SecondaryIndex` give the library a clear model for coordinating loads and invalidation. The main correctness issues are around publication of manual writes and a few public API edge cases.

## 1. Bugs and Concurrency Races

### 1.1. Empty invalidation threw `NullPointerException` — Addressed

[`start-secondary-invalidation-all!`](src/memento/base.clj#L88) skips backend dispatch for an empty set of IDs while preserving the single-use completion function. [`InvalidationTimeline.startInvalidation`](java/memento/base/InvalidationTimeline.java#L76) also accepts `null` as an empty iterable of IDs. An explicit `(m/start-invalidation! nil)` still invalidates the single secondary ID `nil`.

### 1.2. Manual writes can publish invalidated values or overwrite fresh entries

[`CaffeineCache_.putEntry`](java/memento/caffeine/CaffeineCache_.java#L420) serves `memo-add!`, cache warming through events, and `load-data`.

- **Secondary-ID invalidation:** The tagged write goes into the delegate before it is indexed and validated. If an invalidation window closes between `startOperation()` and `writeEntry()`, a reader can see the stale write before validation removes it. A rejected write can also replace an otherwise valid entry or supersede a load; this can happen even if the window ends with `finish! false`. Register the prospective entry in the secondary index before publication, validate it inside the per-key map update, and leave the existing mapping untouched on rejection. Remove rejected index pointers afterward.
- **Segment or whole-cache clear:** [`addEntries`](java/memento/caffeine/CaffeineCache_.java#L363) and [`loadData`](java/memento/caffeine/CaffeineCache_.java#L410) reserve write epochs up front. If a batch stalls while a clear and a fresh load complete, its older write can overwrite the fresh entry or supersede an in-flight load and then be rejected by the next read. Compare the write epoch with the last relevant clear inside the per-key update before touching the current mapping.

### 1.3. Cache inspection can expose values that are unavailable to normal reads

- [`asMap`](java/memento/caffeine/CaffeineCache_.java#L374) and [`caffeine/to-data`](src/memento/caffeine.clj#L116) do not apply the invalidation and lockout checks used by `cached` and `ifCached`. A write invalidated by a segment clear can appear in inspection or exported data while its mapping still exists, and a locked-out entry can appear while `if-cached` reports a miss. Define whether inspection should include locked-out entries and handle invalidated entries consistently.
- [`SpecialPromise.getNow()`](java/memento/caffeine/SpecialPromise.java#L154) can expose a `do-not-cache` result when an inspection call has obtained the promise just before it is removed and probes it just after it completes. Such a result should be absent to inspection callers.

### 1.4. `memo`, `bind`, and `ns-scan` accepted Vars with unsupported primitive hints — Addressed

[`mount/bind`](src/memento/mount.clj#L220) now rejects unsupported primitive Vars with `IllegalArgumentException` before changing the Var's root. The guard checks both Var metadata and the function's primitive `IFn` interfaces, so overriding `:arglists` cannot bypass it. `memo` and `ns-scan` use the same guard.

## 2. Behavioral Edge Cases and API Footguns

### 2.1. Mount-level `ttl` and `fade` depend on the backend — Documented

The [configuration guide](doc/configuration.md#mount-level-mcttl-and-mcfade) now distinguishes Redis's mount-level expiry policy from Caffeine's cache-level defaults and per-entry overrides via `mcc/expiry`. Mount-level settings remain valid for backends such as Memento Redis that read them from the segment.

### 2.2. Custom `ttl` takes precedence over `fade` at creation — Documented

The [variable expiry guide](doc/advanced.md#ttl-and-fade-precedence) and [`Expiry` Javadoc](java/memento/caffeine/Expiry.java) document the existing precedence on writes and reads. A custom TTL sets the initial deadline even when fade is shorter; a subsequent read can replace that deadline with a custom fade duration. [Ticker-based tests](test/memento/variable_expiry_test.clj) cover unread entries and reads that extend expiry past the initial TTL.

### 2.3. Scoped cache replacement accepted invalid return values — Addressed

[`with-caches` and `update-tag-caches!`](src/memento/mount.clj#L261) now require replacement functions to return an `ICache` instance. Invalid results such as configuration maps or `nil` raise an `IllegalArgumentException` before installation. Root caches are still updated individually.

### 2.4. Passing a Var to cache utilities silently did nothing — Addressed

[`mount-point`](src/memento/mount.clj#L255) now resolves a Var through its current binding, including thread-local bindings. This makes Vars work with `memo-clear!`, `memo-add!`, `as-map`, `active-cache`, `tags`, `if-cached`, and `fire-event!`. `memoized?` and `memo-unwrap` use the same resolution.

### 2.5. `key-fn*` could pass an unnormalized empty list to a zero-argument key function — Addressed

The [`key-fn*` wrapper](src/memento/mount.clj#L97) now calls `seq` unconditionally. An explicit `()` from a Java cache caller becomes `nil`, the zero-argument representation expected by both `RestFn.applyTo` and `AFn.applyToHelper`.

### 2.6. Cache-level `ret-fn` could receive an internal entry from an upstream tier — Addressed

[`CaffeineCache_`](java/memento/caffeine/CaffeineCache_.java#L117) now passes the underlying value to cache-level `ret-fn`, including for upstream hits in tiered and consulting caches. It combines secondary IDs from the original and transformed results and preserves `do-not-cache` if either result specifies it. The [configuration reference](doc/configuration.md#mcret-fn) documents this contract.

## 3. Performance and Debuggability — Addressed

1. **Tiered and consulting cache hits allocated wrappers.** [`MultiCache`](java/memento/multi/MultiCache.java#L30) now passes a reusable loader to built-in Caffeine local caches. Caffeine invokes it only when it owns a miss. Custom backends still receive the loader through a replacement segment, and [`Segment.withFn`](java/memento/base/Segment.java#L68) reuses the original ID hash. A warmed-up allocation check measured a drop from 160 to 104 bytes per hit for each strategy across five million hits.
2. **Retries took the global timeline monitor even with no active lockout.** [`awaitQuiescent`](java/memento/base/InvalidationTimeline.java#L123) now returns immediately when the current timeline shows no matching lockout. Waiters still recheck the condition under the monitor.
3. **`defmemo` produced anonymous function names in stack traces.** The compiled function name now includes the Var name. Recursive calls still go through the memoized Var, including with direct linking enabled.
4. **Small Clojure cleanups.** [`mounts-by-tag`](src/memento/core.clj#L175) now returns a set for every tag, and [`fire-event!`](src/memento/core.clj#L187) uses `run!` to broadcast to tagged mounts.

## 4. Build, Packaging, and Documentation — Addressed

1. **Stale Java classes in `clj -T:build test`.** Tests compiled into `target/classes` without cleaning up obsolete classes, such as `Segment$InvalidationState.class`. [`build.clj`](build.clj) now removes compiled Memento classes from the output directory before compiling for tests. Verified that the old class was removed and the existing release JAR was preserved.
2. **Unpinned Clojure dependency.** The generated POM could inherit its Clojure version from the build tool's dependency basis. [`deps.edn`](deps.edn) now explicitly declares Clojure 1.10.3, matching the previous release POM. Verified the version in the POM generated by `clj -T:build ci`.
3. **Outdated contributor guidance.** [`AGENTS.md`](AGENTS.md) now documents the `mc/none` default, `mc/lite`, secondary IDs, and the current source and test layout.
4. **Inconsistent examples and stale API docs.** [`doc/performance.md`](doc/performance.md) uses `memento.config` aliases. The `bind`, `mount-point`, and `assoc-imm-val!` docstrings and the Javadocs for `ICache` and `IMountPoint` now describe the current APIs.

After the section 4 changes, `clj -T:build test` and `clj -X:test` each passed 101 tests and 446 assertions. The CI package build and Javadoc validation also passed.
