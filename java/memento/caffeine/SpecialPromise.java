package memento.caffeine;

import clojure.lang.IPersistentSet;
import clojure.lang.Util;
import memento.base.EntryMeta;
import memento.base.InvalidationTimeline;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;

/**
 * Special promise for use in indirection in Caffeine cache. Do not use otherwise.
 * <p>
 * This class is intended to be created and delivered by a single loader thread, while other
 * threads await the result via {@link #await(Object)}. The loader is detected so that recursive
 * loads on the same key throw {@link StackOverflowError} instead of deadlocking.
 * <p>
 * The loader thread calls {@link #deliver(Object, long)} at most once. Concurrent invalidation
 * from other threads (via {@link #invalidate()}) is supported
 * and serialized through CAS on {@code result}: only one of {@code deliver}, {@code reject},
 * {@code deliverException}, or {@code invalidate} can publish a terminal value. Once
 * {@code result} has been CAS'd from {@code null} to a terminal value, all subsequent attempts
 * become no-ops. {@code deliver} returns {@code true} only if it actually published the value;
 * if a concurrent {@code invalidate} won the CAS first, {@code deliver} returns {@code false}
 * and the loader is expected to discard the entry.
 */
public class SpecialPromise {

    private static final int AVAILABLE = 0;
    private static final int INTERRUPTING = 1;
    private static final int COMPLETE = 2;
    private static final AltResult NIL = new AltResult(null);
    @SuppressWarnings("rawtypes")
    private static final AtomicReferenceFieldUpdater<SpecialPromise, Object> RESULT = AtomicReferenceFieldUpdater.newUpdater(SpecialPromise.class, Object.class, "result");
    private static final AtomicIntegerFieldUpdater<SpecialPromise> STATE = AtomicIntegerFieldUpdater.newUpdater(SpecialPromise.class, "state");
    private final CountDownLatch d = new CountDownLatch(1);
    private final Thread thread;
    private final long epoch;
    private boolean claimed;
    private volatile InvalidationTimeline.Operation timelineStart;
    private volatile Object result;
    private volatile IPersistentSet rejectedLockoutIds;
    private volatile boolean superseded;
    private volatile int state = AVAILABLE;

    SpecialPromise(long epoch, InvalidationTimeline.Operation start) {
        this.epoch = epoch;
        this.thread = Thread.currentThread();
        this.timelineStart = start;
    }

    /**
     * Claim ownership of the load. Returns true exactly once, on the thread that created
     * this promise. Subsequent calls on the same thread (recursive load) or other threads
     * (joiners) return false.
     */
    boolean claimLoad() {
        if (thread == Thread.currentThread() && !claimed) {
            claimed = true;
            return true;
        }
        return false;
    }

    Object await(Object stackOverflowContext) {
        if (thread == Thread.currentThread()) {
            throw new StackOverflowError("Recursive load on key: " + stackOverflowContext);
        }
        if (d.getCount() != 0) {
            try {
                d.await();
            } catch (InterruptedException e) {
                throw Util.sneakyThrow(e);
            }
        }
        Object r = result;
        if (r instanceof AltResult) {
            Throwable x = ((AltResult) r).value;
            if (x == null) {
                return null;
            } else {
                throw Util.sneakyThrow(x);
            }
        } else {
            return r == null ? EntryMeta.absent : r;
        }
    }

    // Returns true if no segment, cache, or result-derived secondary-ID invalidation
    // predates the load and this call won the result CAS.
    boolean deliver(Object r, long latestInvalidation) {
        if (invalidatedSinceStart(r, latestInvalidation)) {
            RESULT.compareAndSet(this, null, EntryMeta.absent);
            return false;
        }
        Object published = r == null ? NIL : r;
        // A concurrent invalidate() won the race and set result=absent.
        return RESULT.compareAndSet(this, null, published);
    }

    private boolean invalidatedSinceStart(Object r, long latestInvalidation) {
        InvalidationTimeline.Operation start = timelineStart;
        return epoch <= latestInvalidation || (start != null && r instanceof EntryMeta
                && SecondaryIndex.INSTANCE.isInvalid(start, (EntryMeta) r));
    }

    void supersede() {
        superseded = true;
    }

    boolean canReturnAfterEviction(Object r, long latestInvalidation) {
        return !superseded && !invalidatedSinceStart(r, latestInvalidation) && !isInvalid();
    }


    void reject() {
        // Force absent regardless of any previously-published value when publication
        // validation fails, so joiners cannot observe a discarded result.
        result = EntryMeta.absent;
    }

    void reject(IPersistentSet lockedOutIds) {
        // Record locked-out secondary IDs before publishing absent so joiners
        // woken by releaseResult() park on the lockout rather than immediately reloading.
        rejectedLockoutIds = lockedOutIds;
        result = EntryMeta.absent;
    }

    IPersistentSet getRejectedLockoutIds() {
        return rejectedLockoutIds;
    }

    boolean deliverException(Throwable t) {
        AltResult alt = new AltResult(t);
        Object current;
        do {
            current = result;
            if (current == EntryMeta.absent) {
                return false;
            }
        } while (!RESULT.compareAndSet(this, current, alt));
        return true;
    }

    /**
     * Non-blocking availability probe used by if-cached/as-map style callers.
     * <p>
     * Returns {@link EntryMeta#absent} when the promise is still pending, was
     * invalidated, has not published a result, or completed with an exception.
     * Unlike {@link #await(Object)}, this method never propagates loader
     * exceptions: callers are asking whether a usable cached value is available
     * right now, not joining the load.
     */
    public Object getNow() {
        Object r;
        if (d.getCount() != 0) {
            return EntryMeta.absent;
        }
        if ((r = result) instanceof AltResult) {
            Throwable x = ((AltResult) r).value;
            if (x == null) {
                return null;
            } else {
                return EntryMeta.absent;
            }
        } else {
            return r == null ? EntryMeta.absent : r;
        }
    }

    void invalidate() {
        // Invalidate always wins: clobber any prior value with absent so joiners blocked
        // in await() observe a miss and re-loop. The loader, if still running, will see
        // isInvalid()==true after its own deliver() and discard its entry. The caller of
        // invalidate is responsible for removing the entry from the delegate map.
        result = EntryMeta.absent;
        releaseTimeline();
        if (STATE.compareAndSet(this, AVAILABLE, INTERRUPTING)) {
            thread.interrupt();
            state = COMPLETE;
        }
    }

    boolean isInvalid() {
        return result == EntryMeta.absent;
    }

    void releaseResult() {
        RESULT.compareAndSet(this, null, EntryMeta.absent);
        if (!STATE.compareAndSet(this, AVAILABLE, COMPLETE)) {
            while (state == INTERRUPTING) {
                Thread.onSpinWait();
            }
            Thread.interrupted();
        }
        releaseTimeline();
        d.countDown();
    }

    void releaseTimeline() {
        timelineStart = null;
    }

    private static class AltResult {
        Throwable value;

        public AltResult(Throwable value) {
            this.value = value;
        }
    }
}
