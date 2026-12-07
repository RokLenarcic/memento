package memento.mount;

import clojure.lang.IPersistentMap;
import clojure.lang.ISeq;
import memento.base.EntryMeta;
import memento.base.ICache;
import memento.base.Segment;

import java.lang.ref.Cleaner;

/**
 * Interface for cache mount
 */
public interface IMountPoint {
    /**
     * Returns the cache as a map. This does not imply a snapshot,
     * as implementation might provide a weakly consistent view of the cache.
     *
     * @return a map of cache entries for this mount point
     */
    IPersistentMap asMap();

    /**
     * Return cached value, possibly invoking the function with the args to
     * obtain the value. This should be a thread-safe atomic operation.
     *
     * @param args the function arguments; {@code null} and empty sequences both mean zero arguments
     * @return the loaded or previously cached value
     */
    Object cached(ISeq args);

    /**
     * Look up a cached value without loading it.
     *
     * @param args the function arguments; {@code null} and empty sequences both mean zero arguments
     * @return the immediately available cached value, or {@link EntryMeta#absent}
     */
    Object ifCached(ISeq args);

    /**
     * @return the collection of tags for this mount point
     */
    Object getTags();

    /**
     * Deliver an event to this mount point's event handler.
     *
     * @param event the event payload
     * @return the result of the event handler, or {@code null} if no handler is configured
     */
    Object handleEvent(Object event);

    /**
     * Invalidate the cached entry for one argument list.
     *
     * @param args the function arguments; {@code null} and empty sequences both mean zero arguments
     * @return the cache used for the invalidation
     */
    ICache invalidate(ISeq args);

    /**
     * Invalidate all entries for this mount point in its active cache.
     *
     * @return the cache used for the invalidation
     */
    ICache invalidateAll();

    /**
     * @return the active cache, including any scoped override
     */
    ICache mountedCache();

    /**
     * @return the segment that describes this function binding
     */
    Segment segment();

    /**
     * Add entries for this mount point in its active cache.
     *
     * @param argsToVals a map from function argument lists to values to store
     * @return the cache used for the insertion
     */
    ICache addEntries(IPersistentMap argsToVals);

    // Keep wrapper defaults on DelegatingMountPoint so initializing a wrapper does not start this cleaner.
    Cleaner cleaner = Cleaner.create();

    static void register(Object guardObject, Runnable cleanupAction) {
        cleaner.register(guardObject, cleanupAction);
    }
}
