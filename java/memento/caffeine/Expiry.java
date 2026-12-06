package memento.caffeine;

import clojure.lang.IObj;
import clojure.lang.IPersistentMap;
import memento.base.Durations;

/**
 * Sets per-entry expiration in a Caffeine cache. Each entry has one expiration deadline.
 *
 * <p>On creation or replacement, the first non-null duration from {@link #ttl} and {@link #fade}
 * sets the deadline. If both return null, the cache uses its configured TTL or fade, whichever
 * is shorter if both are configured.</p>
 *
 * <p>On access, a non-null {@link #fade} supplies the new remaining duration and may extend expiry
 * past the deadline initially set by {@link #ttl}. If {@code fade} returns null, the cache-level
 * fade is used; it is capped at the remaining duration when {@code ttl} returns a custom TTL.
 * With no custom or cache-level fade, the deadline is unchanged. Caffeine can skip small
 * adjustments to the deadline on reads.</p>
 */
public interface Expiry {
    /**
     * Supply the write duration for an entry.
     * @param conf the cache configuration
     * @param k the transformed argument key
     * @param v the cached value
     * @return an integer in seconds, an {@code [amount unit]} pair, or null to use the fallback
     */
    Object ttl(IPersistentMap conf, Object k, Object v);
    /**
     * Supply the access duration for an entry, also used on write when {@code ttl} returns null.
     * @param conf the cache configuration
     * @param k the transformed argument key
     * @param v the cached value
     * @return an integer in seconds, an {@code [amount unit]} pair, or null to use the fallback
     */
    Object fade(IPersistentMap conf, Object k, Object v);

    Expiry META_VAL_EXP = new Expiry() {

        @Override
        public Object ttl(IPersistentMap conf, Object k, Object v) {
            if (v instanceof IObj) {
                IPersistentMap meta = ((IObj) v).meta();
                if (meta != null) {
                    Object ttl = meta.valAt(Durations.ttlKw);
                    if (ttl != null) {
                        return ttl;
                    }
                    return meta.valAt(Durations.fadeKw);
                }
            }
            return null;
        }

        @Override
        public Object fade(IPersistentMap conf, Object k, Object v) {
            if (v instanceof IObj) {
                IPersistentMap meta = ((IObj) v).meta();
                if (meta != null) {
                    return meta.valAt(Durations.fadeKw);
                }
            }
            return null;
        }
    };
}
