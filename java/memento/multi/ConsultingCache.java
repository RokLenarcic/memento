package memento.multi;

import clojure.lang.AFn;
import clojure.lang.IFn;
import clojure.lang.IPersistentMap;
import clojure.lang.ISeq;
import clojure.lang.RestFn;
import memento.base.ICache;
import memento.base.Segment;

public class ConsultingCache extends MultiCache {
    public ConsultingCache(ICache cache, ICache upstream, IPersistentMap conf, Object absent) {
        super(cache, upstream, conf, absent);
    }

    @Override
    public Object cached(Segment segment, ISeq args) {
        return cache.cached(segment.withFn(new UpstreamOrCalc(segment)), args);
    }

    private final class UpstreamOrCalc extends RestFn {

        private final Segment segment;

        public UpstreamOrCalc(Segment segment) {
            this.segment = segment;
        }

        @Override
        public int getRequiredArity() {
            return 0;
        }

        @Override
        protected Object doInvoke(Object args) {
            return applyTo((ISeq) args);
        }

        @Override
        public Object applyTo(ISeq arglist) {
            Object up = upstream.ifCached(segment, arglist);
            if (up != absent) {
                return up;
            }
            IFn f = segment.getF();
            return f instanceof RestFn ? f.applyTo(arglist) : AFn.applyToHelper(f, arglist);
        }
    }
}
