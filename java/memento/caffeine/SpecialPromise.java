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
 * from other threads (via {@link #invalidate()}) is coordinated on {@code result}:
 * {@code deliver} CAS-es from {@code null} to the result (or {@code NIL}) and returns {@code true}
 * only if no overlapping invalidation was observed and it won the CAS. {@code deliverException}
 * CAS-es from any non-{@code absent} value to an exception wrapper, failing if {@code result} is
 * already {@code absent}. {@code invalidate} and {@code reject} unconditionally overwrite
 * {@code result} with {@link EntryMeta#absent} so invalidation or failed publication always wins
 * before {@link #releaseResult()} wakes joiners.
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
    private volatile int state = AVAILABLE;

    SpecialPromise(long epoch, InvalidationTimeline.Operation start) {
        this.epoch = epoch;
        this.thread = Thread.currentThread();
        this.timelineStart = start;
    }

    long getEpoch() {
        return epoch;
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

    private static Object unwrapResult(Object r) {
        if (r instanceof AltResult) {
            Throwable x = ((AltResult) r).value;
            if (x == null) {
                return null;
            }
            throw Util.sneakyThrow(x);
        }
        return r == null ? EntryMeta.absent : r;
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
        return unwrapResult(result);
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

    boolean canReturnAfterEviction(Object r, long latestInvalidation) {
        return !invalidatedSinceStart(r, latestInvalidation) && !isInvalid();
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
