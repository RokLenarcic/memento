package memento.multi;

import clojure.lang.IPersistentMap;
import clojure.lang.ISeq;
import clojure.lang.RestFn;
import memento.base.ICache;
import memento.base.Segment;

public class TieredCache extends MultiCache {
    public TieredCache(ICache cache, ICache upstream, IPersistentMap conf, Object absent) {
        super(cache, upstream, conf, absent);
    }

    @Override
    public Object cached(Segment segment, ISeq args) {
        return cache.cached(segment.withFn(new AskUpstream(segment)), args);
    }

    private final class AskUpstream extends RestFn {

        private final Segment segment;

        public AskUpstream(Segment segment) {
            this.segment = segment;
        }

        @Override
        public int getRequiredArity() {
            return 0;
        }

        @Override
        protected Object doInvoke(Object args) {
            return upstream.cached(segment, (ISeq) args);
        }

        @Override
        public Object applyTo(ISeq arglist) {
            return upstream.cached(segment, arglist);
        }
    }
}
