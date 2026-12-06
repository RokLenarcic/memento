package memento.caffeine;

import clojure.lang.ISeq;
import clojure.lang.IPersistentSet;
import clojure.lang.Util;
import memento.base.EntryMeta;
import memento.base.InvalidationTimeline;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** JVM-wide secondary index for Caffeine cache instances. */
public final class SecondaryIndex {

    public static final SecondaryIndex INSTANCE = new SecondaryIndex();

    private final ConcurrentHashMap<EquivKey, Set<IndexEntry>> lookup = new ConcurrentHashMap<>();
    private final ReferenceQueue<Object> evicted = new ReferenceQueue<>();
    private final InvalidationTimeline timeline = new InvalidationTimeline();

    private SecondaryIndex() {}

    private static EquivKey lookupKey(Object id) {
        return new EquivKey(id);
    }

    private static final class EquivKey {
        private final Object id;
        private final int hash;

        private EquivKey(Object id) {
            this.id = id;
            this.hash = Util.hasheq(id);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object other) {
            return this == other || (other instanceof EquivKey && Util.equiv(id, ((EquivKey) other).id));
        }
    }

    void add(CaffeineCache_ cache, IndexedCacheEntry entry) {
        ensureCleanerStarted();
        ISeq ids = entry.getSecIds().seq();
        while (ids != null) {
            EquivKey id = lookupKey(ids.first());
            lookup.compute(id, (ignored, current) -> {
                Set<IndexEntry> entries = current == null ? ConcurrentHashMap.newKeySet() : current;
                entries.add(new IndexEntry(id, entries, cache, entry, evicted));
                return entries;
            });
            ids = ids.next();
        }
    }

    public InvalidationTimeline.Operation startOperation() {
        return timeline.startOperation();
    }

    public boolean isInvalid(InvalidationTimeline.Operation start, EntryMeta object) {
        return timeline.invalidated(start, (Set<?>) object.getSecIds());
    }

    public InvalidationTimeline.Invalidation startInvalidation(Iterable<?> ids) {
        return timeline.startInvalidation(ids);
    }

    public void invalidate(InvalidationTimeline.Invalidation invalidation) {
        for (Object id : invalidation.ids()) {
            Set<IndexEntry> entries = lookup.remove(lookupKey(id));
            if (entries != null) {
                for (IndexEntry pointer : entries) {
                    CaffeineCache_ cache = pointer.cache.get();
                    IndexedCacheEntry entry = pointer.entry.get();
                    if (cache != null && entry != null) {
                        cache.invalidateIndexed(entry.getKey(), entry.getWriteEpoch());
                    }
                }
            }
        }
    }

    public void endInvalidation(InvalidationTimeline.Invalidation invalidation) {
        timeline.endInvalidation(invalidation);
    }

    public boolean hasActiveInvalidation(IPersistentSet ids) {
        return timeline.hasActiveInvalidation((Set<?>) ids);
    }

    /**
     * Block until no supplied secondary ID is being invalidated.
     *
     * @throws InterruptedException if the waiting thread is interrupted
     */
    void awaitQuiescent(IPersistentSet ids) throws InterruptedException {
        timeline.awaitQuiescent((Set<?>) ids);
    }

    void removeKeys(CaffeineCache_ cache, IndexedCacheEntry entry) {
        ISeq ids = entry.getSecIds().seq();
        while (ids != null) {
            EquivKey id = lookupKey(ids.first());
            lookup.computeIfPresent(id, (ignored, entries) -> {
                    entries.remove(new IndexEntry(id, entries, cache, entry, null));
                    return entries.isEmpty() ? null : entries;
                });
            ids = ids.next();
        }
    }

    private final class IndexEntry {
        private final EquivKey id;
        private final Set<IndexEntry> home;
        private final WeakReference<CaffeineCache_> cache;
        private final WeakReference<IndexedCacheEntry> entry;
        private final int hash;

        private IndexEntry(EquivKey id, Set<IndexEntry> home, CaffeineCache_ cache, IndexedCacheEntry entry,
                           ReferenceQueue<Object> queue) {
            this.id = id;
            this.home = home;
            this.cache = tracked(cache, queue, this);
            this.entry = tracked(entry, queue, this);
            this.hash = 31 * System.identityHashCode(cache) + System.identityHashCode(entry);
        }

        private void delete() {
            home.remove(this);
            if (home.isEmpty()) {
                lookup.computeIfPresent(id, (ignored, entries) ->
                        entries == home && entries.isEmpty() ? null : entries);
            }
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof SecondaryIndex.IndexEntry)) {
                return false;
            }
            IndexEntry that = (IndexEntry) other;
            CaffeineCache_ liveCache = cache.get();
            IndexedCacheEntry liveEntry = entry.get();
            return liveCache != null && liveCache == that.cache.get()
                   && liveEntry != null && liveEntry == that.entry.get();
        }
    }

    private static volatile boolean cleanerStarted;

    private static <T> WeakReference<T> tracked(T value, ReferenceQueue<Object> queue, IndexEntry owner) {
        if (queue == null) {
            return new WeakReference<>(value);
        }
        return new TrackedReference<>(value, queue, owner);
    }

    private static final class TrackedReference<T> extends WeakReference<T> {
        private final IndexEntry owner;

        private TrackedReference(T value, ReferenceQueue<Object> queue, IndexEntry owner) {
            super(value, queue);
            this.owner = owner;
        }

        private void delete() {
            owner.delete();
        }
    }

    private static void ensureCleanerStarted() {
        if (!cleanerStarted) {
            synchronized (SecondaryIndex.class) {
                if (!cleanerStarted) {
                    cleanerStarted = true;
                    Thread cleaner = new Thread(INSTANCE::clean, "Memento Caffeine Sec Idx Cleaner");
                    cleaner.setDaemon(true);
                    cleaner.start();
                }
            }
        }
    }

    private void clean() {
        while (true) {
            try {
                ((TrackedReference<?>) evicted.remove()).delete();
            } catch (InterruptedException ignored) {
                // Keep the process-wide cleaner alive.
            } catch (Throwable ignored) {
                // Keep the process-wide cleaner alive even if an individual entry cleanup fails.
            }
        }
    }
}
