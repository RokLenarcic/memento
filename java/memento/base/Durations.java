package memento.base;

import clojure.lang.BigInt;
import clojure.lang.ISeq;
import clojure.lang.Keyword;
import clojure.lang.Seqable;

import java.math.BigInteger;
import java.util.Map;
import java.util.concurrent.TimeUnit;

public class Durations {
    private static final BigInteger MAX_AMOUNT = BigInteger.valueOf(Long.MAX_VALUE);

    private static final Map<Keyword, TimeUnit> timeunits = Map.of(
            Keyword.intern("ns"), TimeUnit.NANOSECONDS,
            Keyword.intern("us"), TimeUnit.MICROSECONDS,
            Keyword.intern("ms"), TimeUnit.MILLISECONDS,
            Keyword.intern("s"), TimeUnit.SECONDS,
            Keyword.intern("m"), TimeUnit.MINUTES,
            Keyword.intern("h"), TimeUnit.HOURS,
            Keyword.intern("d"), TimeUnit.DAYS);

    private static long parseBigAmount(BigInteger amount, Object original) {
        if (amount.signum() < 0) {
            throw new IllegalArgumentException("Duration cannot be negative: " + original);
        }
        if (amount.compareTo(MAX_AMOUNT) > 0) {
            throw new IllegalArgumentException("Duration amount exceeds Long.MAX_VALUE: " + original);
        }
        return amount.longValue();
    }

    private static boolean isFixedInteger(Object o) {
        if (o instanceof Long || o instanceof Integer) {
            return true;
        }
        return o instanceof Short || o instanceof Byte;
    }

    private static long parseAmount(Object amtObj, Object original) {
        if (amtObj instanceof BigInt) {
            return parseBigAmount(((BigInt) amtObj).toBigInteger(), original);
        }
        if (amtObj instanceof BigInteger) {
            return parseBigAmount((BigInteger) amtObj, original);
        }
        if (!isFixedInteger(amtObj)) {
            throw new IllegalArgumentException("Duration amount must be an integer, got: " + original);
        }
        long amt = ((Number) amtObj).longValue();
        if (amt < 0) {
            throw new IllegalArgumentException("Duration cannot be negative: " + original);
        }
        return amt;
    }

    private static TimeUnit parseTimeUnit(Object unitKey) {
        TimeUnit unit = unitKey == null ? null : timeunits.get(unitKey);
        if (unit == null) {
            throw new IllegalArgumentException(
                    "Unknown time unit: " + unitKey + ", expected one of " + timeunits.keySet());
        }
        return unit;
    }

    private static ISeq asSeqOrNull(Object o) {
        if (o instanceof ISeq) {
            return (ISeq) o;
        }
        return o instanceof Seqable ? ((Seqable) o).seq() : null;
    }

    private static boolean isPair(ISeq s) {
        if (s == null) {
            return false;
        }
        ISeq second = s.next();
        return second != null && second.next() == null;
    }

    private static long convert(Object o, boolean toNanos) {
        if (o instanceof Number) {
            long amt = parseAmount(o, o);
            return toNanos ? TimeUnit.SECONDS.toNanos(amt) : TimeUnit.SECONDS.toMillis(amt);
        }
        ISeq s = asSeqOrNull(o);
        if (isPair(s)) {
            long amt = parseAmount(s.first(), o);
            TimeUnit unit = parseTimeUnit(s.next().first());
            return toNanos ? unit.toNanos(amt) : unit.toMillis(amt);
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
