package memento.caffeine;

import clojure.lang.IPersistentMap;
import memento.base.CacheKey;
import memento.base.Durations;
import memento.base.EntryMeta;

/** Caffeine {@link com.github.benmanes.caffeine.cache.Expiry} adapter for {@link Expiry}. */
public final class VariableExpiry implements com.github.benmanes.caffeine.cache.Expiry<CacheKey, Object> {

    private static final long NO_DEFAULT = -1L;

    private final IPersistentMap conf;
    private final Expiry cacheExpiry;
    private final long writeDefaultNanos;
    private final long readDefaultNanos;

    public VariableExpiry(IPersistentMap conf, Object ttl, Object fade, Expiry cacheExpiry) {
        this.conf = conf;
        this.cacheExpiry = cacheExpiry;
        long ttlNanos = ttl == null ? Long.MAX_VALUE : Durations.nanos(ttl);
        this.readDefaultNanos = fade == null ? NO_DEFAULT : Durations.nanos(fade);
        long fadeForWrite = readDefaultNanos == NO_DEFAULT ? Long.MAX_VALUE : readDefaultNanos;
        this.writeDefaultNanos = Math.min(ttlNanos, fadeForWrite);
    }

    @Override
    public long expireAfterCreate(CacheKey k, Object v, long currentTime) {
        if (v instanceof SpecialPromise) {
            return Long.MAX_VALUE;
        }
        return expireAfterUpdate(k, v, currentTime, Long.MAX_VALUE);
    }

    @Override
    public long expireAfterUpdate(CacheKey k, Object v, long currentTime, long currentDuration) {
        if (v instanceof SpecialPromise) {
            return Long.MAX_VALUE;
        }
        Object args = k.getArgs();
        Object val = EntryMeta.unwrap(v);
        Object custom = cacheExpiry.ttl(conf, args, val);
        if (custom == null) {
            custom = cacheExpiry.fade(conf, args, val);
        }
        return custom == null ? writeDefaultNanos : Durations.nanos(custom);
    }

    @Override
    public long expireAfterRead(CacheKey k, Object v, long currentTime, long currentDuration) {
        if (v instanceof SpecialPromise) {
            return currentDuration;
        }
        Object args = k.getArgs();
        Object val = EntryMeta.unwrap(v);
        Object customFade = cacheExpiry.fade(conf, args, val);
        if (customFade != null) {
            return Durations.nanos(customFade);
        }
        return fallbackReadDuration(args, val, currentDuration);
    }

    private long fallbackReadDuration(Object args, Object val, long currentDuration) {
        if (readDefaultNanos == NO_DEFAULT) {
            return currentDuration;
        }
        if (cacheExpiry.ttl(conf, args, val) != null) {
            // Entry has a custom TTL and no custom fade: do not extend past its TTL.
            return Math.min(readDefaultNanos, currentDuration);
        }
        // Variable expiry tracks one deadline per entry. Refreshing the default
        // fade can extend expiry past the original cache-level TTL.
        return readDefaultNanos;
    }
}
