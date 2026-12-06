package memento.base;

import clojure.lang.BigInt;
import clojure.lang.ISeq;
import clojure.lang.Keyword;
import clojure.lang.Seqable;

import java.math.BigInteger;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

public class Durations {
    private static final BigInteger MAX_AMOUNT = BigInteger.valueOf(Long.MAX_VALUE);

    /**
     * (def timeunits
     *   "Timeunits keywords"
     *   {:ns TimeUnit/NANOSECONDS
     *    :us TimeUnit/MICROSECONDS
     *    :ms TimeUnit/MILLISECONDS
     *    :s TimeUnit/SECONDS
     *    :m TimeUnit/MINUTES
     *    :h TimeUnit/HOURS
     *    :d TimeUnit/DAYS})
     */
    private static final Map<Object, TimeUnit> timeunits = init();

    private static Map<Object, TimeUnit> init() {
        Map<Object, TimeUnit> m = new HashMap<>();
        m.put(Keyword.intern("ns"), TimeUnit.NANOSECONDS);
        m.put(Keyword.intern("us"), TimeUnit.MICROSECONDS);
        m.put(Keyword.intern("ms"), TimeUnit.MILLISECONDS);
        m.put(Keyword.intern("s"), TimeUnit.SECONDS);
        m.put(Keyword.intern("m"), TimeUnit.MINUTES);
        m.put(Keyword.intern("h"), TimeUnit.HOURS);
        m.put(Keyword.intern("d"), TimeUnit.DAYS);
        return m;
    }

    private static long parseAmount(Object amtObj, Object original) {
        if (amtObj instanceof BigInt || amtObj instanceof BigInteger) {
            BigInteger amount = amtObj instanceof BigInt
                    ? ((BigInt) amtObj).toBigInteger()
                    : (BigInteger) amtObj;
            if (amount.signum() < 0) {
                throw new IllegalArgumentException("Duration cannot be negative: " + original);
            }
            if (amount.compareTo(MAX_AMOUNT) > 0) {
                throw new IllegalArgumentException("Duration amount exceeds Long.MAX_VALUE: " + original);
            }
            return amount.longValue();
        }
        if (!(amtObj instanceof Long
                || amtObj instanceof Integer
                || amtObj instanceof Short
                || amtObj instanceof Byte)) {
            throw new IllegalArgumentException("Duration amount must be an integer, got: " + original);
        }
        long amt = ((Number) amtObj).longValue();
        if (amt < 0) {
            throw new IllegalArgumentException("Duration cannot be negative: " + original);
        }
        return amt;
    }

    private static long convert(Object o, boolean toNanos) {
        if (o instanceof Number) {
            long amt = parseAmount(o, o);
            return toNanos ? TimeUnit.SECONDS.toNanos(amt) : TimeUnit.SECONDS.toMillis(amt);
        }
        if (o instanceof ISeq || o instanceof Seqable) {
            ISeq s = o instanceof ISeq ? (ISeq) o : ((Seqable) o).seq();
            if (s != null && s.next() != null && s.next().next() == null) {
                long amt = parseAmount(s.first(), o);
                Object unitKey = s.next().first();
                TimeUnit unit = timeunits.get(unitKey);
                if (unit == null) {
                    throw new IllegalArgumentException(
                            "Unknown time unit: " + unitKey + ", expected one of " + timeunits.keySet());
                }
                return toNanos ? unit.toNanos(amt) : unit.toMillis(amt);
            }
        }
        throw new IllegalArgumentException(
                "Invalid duration: " + o + ", expected a non-negative integer (seconds) or [amount unit]");
    }

    public static long nanos(Object o) {
        return convert(o, true);
    }

    public static long millis(Object o) {
        return convert(o, false);
    }

    public static final Keyword fadeKw = Keyword.intern("memento.core", "fade");
    public static final Keyword ttlKw = Keyword.intern("memento.core", "ttl");

}
