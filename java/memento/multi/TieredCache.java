package memento.multi;

import clojure.lang.IPersistentMap;
import clojure.lang.ISeq;
import memento.base.ICache;
import memento.base.Segment;

import java.util.function.BiFunction;

public class TieredCache extends MultiCache {
    private final BiFunction<Segment, ISeq, Object> loader = (segment, args) -> upstream.cached(segment, args);

    public TieredCache(ICache cache, ICache upstream, IPersistentMap conf, Object absent) {
        super(cache, upstream, conf, absent);
    }

    @Override
    public Object cached(Segment segment, ISeq args) {
        return cachedWithLoader(segment, args, loader);
    }
}
