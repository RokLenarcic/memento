package memento.multi;

import clojure.lang.AFn;
import clojure.lang.IFn;
import clojure.lang.IPersistentMap;
import clojure.lang.ISeq;
import clojure.lang.RestFn;
import memento.base.ICache;
import memento.base.Segment;

import java.util.function.BiFunction;

public class ConsultingCache extends MultiCache {
    private final BiFunction<Segment, ISeq, Object> loader = this::load;

    public ConsultingCache(ICache cache, ICache upstream, IPersistentMap conf, Object absent) {
        super(cache, upstream, conf, absent);
    }

    @Override
    public Object cached(Segment segment, ISeq args) {
        return cachedWithLoader(segment, args, loader);
    }

    private Object load(Segment segment, ISeq args) {
        Object up = upstream.ifCached(segment, args);
        if (up != absent) {
            return up;
        }
        IFn f = segment.getF();
        return f instanceof RestFn ? f.applyTo(args) : AFn.applyToHelper(f, args);
    }
}
