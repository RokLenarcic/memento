# Memento - Caching Library Analysis

This document provides an analysis of the Memento caching library for AI assistants working on this codebase.

## Project Overview

**Memento** is a Clojure function memoization library with advanced features beyond basic caching. It provides:
- Request/scoped caching (temporarily replace caches within a scope)
- Secondary-index invalidation across caches using arbitrary hashable IDs
- Selective caching (prevent caching of specific return values)
- Tiered/multi-cache support (combine local + upstream caches)
- Shared size-based eviction across multiple functions
- Cache events system
- Variable per-entry expiry

- **Minimum Java**: 11+
- **Clojure dependency**: 1.10.3
- **Caffeine dependency**: 3.3.1

## Directory Structure

```
memento/
├── src/memento/           # Clojure source files
│   ├── core.clj           # Main public API
│   ├── base.clj           # Cache wrappers and backend extension points
│   ├── config.clj         # Configuration constants
│   ├── mount.clj          # Mount point implementations and binding
│   ├── caffeine.clj       # Caffeine builder and backend lifecycle
│   ├── caffeine/config.clj # Caffeine-specific config keys
│   ├── multi.clj          # Registers multi-cache backends
│   └── ns_scan.clj        # Namespace scanning utility
│
├── java/memento/          # Java source files (performance-critical code)
│   ├── base/              # Shared cache abstractions
│   │   ├── ICache.java    # Main cache interface
│   │   ├── Segment.java   # Function binding info
│   │   ├── CacheKey.java  # Composite key (id + args)
│   │   ├── EntryMeta.java # Return value metadata (secondary IDs and do-not-cache)
│   │   ├── CacheEntry.java # Stored value with a write epoch
│   │   ├── InvalidationTimeline.java # Active secondary-ID invalidation tracking
│   │   ├── InvalidationClock.java # Global monotonic epoch source
│   │   └── Durations.java
│   ├── mount/             # Mount point implementations
│   │   ├── IMountPoint.java
│   │   ├── DelegatingMountPoint.java
│   │   ├── Cached.java    # Marker interface for cached fns
│   │   ├── CachedFn.java
│   │   └── CachedMultiFn.java
│   ├── caffeine/          # Caffeine implementation
│   │   ├── CaffeineCache_.java
│   │   ├── Expiry.java
│   │   ├── IndexedCacheEntry.java
│   │   ├── SecondaryIndex.java
│   │   └── SpecialPromise.java
│   └── multi/             # Multi-cache implementations
│       └── MultiCache.java
│
├── test/memento/          # Test files
│   ├── caffeine_test.clj  # Cache builder, storage, and eviction
│   ├── core_test.clj      # Main API
│   ├── defmemo_test.clj   # Macro metadata and direct linking
│   ├── invalidation_timeline_test.clj # Invalidation timeline and wait behavior
│   ├── mount_test.clj     # Binding, scoped caches, and multimethods
│   ├── multi_test.clj     # Multi-cache composition
│   ├── ns_scan_test.clj   # Namespace scanning
│   ├── secondary_index_test.clj # Secondary-ID invalidation
│   └── variable_expiry_test.clj  # Per-entry TTL and fade
│
├── doc/                   # Documentation markdown files
├── build.clj               # Compiles Java, runs tests, and packages releases
└── deps.edn               # Project dependencies
```

## Architecture

### Key Concepts

1. **Cache**: An instance of `ICache` that stores key-value pairs. One cache can back multiple functions.

2. **MountPoint**: Connects a function to a cache. Contains:
   - Reference to the cache, with thread-local overrides for tagged mounts
   - Segment information (function, key-fn, id, config)
   - Event handler

3. **Segment**: Metadata about a memoized function binding:
   - `f` - The original function
   - `keyFn` - Key transformation function
   - `id` - Identifier (typically var name)
   - `conf` - Mount configuration

4. **CacheKey**: Composite key used in cache storage:
   - `id` - Segment identifier
   - `args` - Transformed function arguments

5. **Mount tags**: Enable scoped caching and event broadcast:
    - Functions can have multiple tags
    - `with-caches` temporarily replaces cache for a tag

6. **Secondary IDs**: Identify returned cache entries for cross-function invalidation:
    - Any hashable value can be a secondary ID
    - `with-sec-id` adds an ID to a result
    - `start-invalidation!` and `with-invalidation` invalidate IDs around writes

### Namespace Responsibilities

| Namespace | Purpose |
|-----------|---------|
| `memento.core` | Public API - all user-facing functions |
| `memento.base` | Core abstractions, `ICache` wrapper fns, `no-cache`, `new-cache` multimethod |
| `memento.config` | Configuration key constants and time units |
| `memento.mount` | `TaggedMountPoint` and `UntaggedMountPoint` types, tag management |
| `memento.caffeine` | Caffeine builder, `new-cache` / invalidation multimethods, and serialization helpers |
| `memento.multi` | Registers tiered/consulting/daisy cache types |
| `memento.ns-scan` | Auto-attach caches to annotated vars |

### Java vs Clojure Split

Java is used for performance-critical paths:
- Reduces stack depth for cached calls
- Implements `ICache` and `IMountPoint` interfaces
- Handles concurrent load coordination (`SpecialPromise` and secondary-ID invalidation tracking)
- Secondary index for targeted eviction

Clojure is used for:
- Public API (`memento.core`)
- Configuration and records
- Multimethod dispatch for cache types

## Cache Types

### Caffeine (`:memento.core/caffeine`)
- High-performance Java caching library
- Supports size limits, TTL, fade (access-based), soft references, and secondary-ID invalidation

### Lite (`:memento.core/lite`)
- Caffeine cache without secondary-index tracking or secondary-ID invalidation

### None (`:memento.core/none`)
- No-op cache, doesn't cache anything
- Default cache type when `mc/type` is omitted, unless `mc/*default-type*` is overridden
- Used when caching is globally disabled

### Multi-Cache Types

| Type | Behavior |
|------|----------|
| `:memento.core/tiered` | Fetches from local, delegates to upstream. After: entry in BOTH caches |
| `:memento.core/consulting` | Fetches from local, consults upstream. After: entry only in LOCAL cache |
| `:memento.core/daisy` | Returns from local IF PRESENT, else upstream. Entry NOT added to local |

## Configuration Keys

### Core (`memento.config` / `mc`)
- `mc/type` - Cache implementation type
- `mc/size<` - Max entries
- `mc/ttl` - Time-to-live
- `mc/fade` - Access-based expiration
- `mc/key-fn` / `mc/key-fn*` - Key transformation
- `mc/ret-fn` - Return value transformation
- `mc/ret-ex-fn` - Exception transformation
- `mc/seed` - Initial entries
- `mc/tags` - Mount point tags
- `mc/id` - Custom identifier
- `mc/evt-fn` - Event handler

### Caffeine-specific (`memento.caffeine.config` / `mcc`)
- `mcc/removal-listener` - Eviction callback
- `mcc/weight<` / `mcc/kv-weight` - Weight-based eviction
- `mcc/soft-values` - Soft value references
- `mcc/ticker` - Custom time source
- `mcc/expiry` - Variable expiry

## Main Public API (`memento.core`)

### Memoization
```clojure
(m/memo fn-or-var)                    ; Memoize using metadata and defaults
(m/memo fn-or-var conf)               ; Memoize with config
(m/memo fn-or-var mount-conf cache)   ; Memoize with separate configs
(m/defmemo name [args] body)          ; Define memoized function
```

### Cache Management
```clojure
(m/create cache-conf)                 ; Create a cache
(m/bind fn-or-var mount-conf cache)   ; Bind cache to function
(m/as-map cached-fn)                  ; Get cache contents
(m/memoized? f)                       ; Check if memoized
(m/memo-unwrap cached-fn)             ; Get original function
(m/active-cache cached-fn)            ; Get underlying cache
```

### Invalidation
```clojure
(m/memo-clear! cached-fn)             ; Clear all entries
(m/memo-clear! cached-fn & args)      ; Clear specific entry
(m/memo-clear-cache! cache)           ; Clear entire cache
(m/memo-clear-sec-id! sec-id)         ; Clear by secondary ID
(m/start-invalidation! sec-id ...)    ; Start invalidation around a write
(m/with-invalidation [sec-id ...] body) ; Run a write within an invalidation
```

### Return Value Control
```clojure
(m/do-not-cache value)                ; Prevent caching this value
(m/with-sec-id value sec-id)          ; Index value by secondary ID
```

### Scoped Caching
```clojure
(m/with-caches tag cache-fn & body)   ; Temporary cache replacement
(m/update-tag-caches! tag cache-fn)   ; Permanent cache update
```

### Events
```clojure
(m/fire-event! f-or-tag event)        ; Fire event to populate caches
(m/evt-cache-add evt-type ->entries)  ; Create event handler
```

### Multi-Cache
```clojure
(m/tiered local upstream)             ; Both caches updated
(m/consulting local upstream)         ; Only local updated
(m/daisy local upstream)              ; No local update
```

## Important Implementation Details

### Concurrency
- Concurrent calls join one load per key while its `SpecialPromise` remains in the cache.
- Caffeine `memo-add!` and `load-data` intentionally override in-flight and completed loads, even loads that started after the manual batch. Write epochs still enforce clears; see [Manually Adding Cache Entries](doc/invalidation.md#manually-adding-cache-entries).
- Invalidation can discard an overlapping load and make callers retry.
- `InvalidationTimeline` tracks secondary-ID lockouts, including those that start and finish during a load.
- Invalidation interrupts an in-flight loader when it finds its promise. For a first load with result-derived IDs, the timeline detects the overlap when the result is ready.

### Secondary Index
- Entries can carry arbitrary secondary IDs via `with-sec-id`
- `SecondaryIndex` (Java) maintains a JVM-wide mapping from secondary IDs to weak references to indexed entries and their caches
- Enables efficient targeted invalidation

### Reload Guards
- Special objects clean up tag mappings when memoized functions are GCed
- Important for namespace reloading in development
- Can be disabled via `-Dmemento.reloadable=false`

## Testing

Run tests with:
```bash
clj -T:build test     # Clears stale compiled Memento classes, recompiles Java, and runs tests
clj -X:test           # Runs tests (assumes Java is already compiled)
```

Run `clj -T:build coverage` for Java and Clojure coverage reports, or use
`coverage-java` or `coverage-clj` with the same build alias for a single report.
See [Test Coverage](README.md#test-coverage) for report paths.

Test coverage includes:
- Basic memoization parity with `clojure.core/memoize`
- Exception handling and retries
- Thread safety
- Size-based eviction (LRU)
- TTL expiration
- Key/return transformation
- Tagged caching and scoped caches
- Events
- Multi-cache types
- Multimethod support

## Build

```bash
clj -T:build ci       # Run tests and build JAR
clj -T:build deploy   # Deploy to Clojars
```

## Potential Simplification Areas

1. **Java code**: Some simpler classes might be convertible to Clojure records/protocols if stack depth isn't critical

2. **Configuration**: Many configuration keys - could potentially reduce or group

3. **Multi-cache types**: Three similar implementations (tiered/consulting/daisy) with subtle differences

4. **Mount point types**: Tagged vs Untagged have significant overlap

5. **Test organization**: Tests are comprehensive but could be better organized by feature
