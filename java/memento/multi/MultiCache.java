package memento.multi;

import clojure.lang.AFn;
import clojure.lang.IFn;
import clojure.lang.IPersistentMap;
import clojure.lang.ISeq;
import clojure.lang.Keyword;
import clojure.lang.RT;
import clojure.lang.RestFn;
import memento.base.EntryMeta;
import memento.base.ICache;
import memento.base.Segment;
import memento.caffeine.CaffeineCache_;

import java.util.function.BiFunction;

public final class MultiCache implements ICache {
    private static final Keyword RET_FN = Keyword.intern("memento.core", "ret-fn");

    public enum Strategy { TIERED, CONSULTING, DAISY }

    private final ICache cache;
    private final ICache upstream;
    private final IPersistentMap conf;
    private final BiFunction<Segment, ISeq, Object> loader;
    private final boolean transformsOnLoad;
    private final boolean probeUpstream;

    public MultiCache(ICache cache, ICache upstream, IPersistentMap conf, Strategy strategy) {
        this.cache = cache;
        this.upstream = upstream;
        this.conf = conf;
        boolean localTransforms = transformsOnLoad(cache);
        boolean upstreamTransforms = transformsOnLoad(upstream);
        switch (strategy) {
            case TIERED:
                loader = upstream::cached;
                transformsOnLoad = localTransforms || upstreamTransforms;
                break;
            case CONSULTING:
                loader = this::consultUpstream;
                transformsOnLoad = localTransforms;
                break;
            case DAISY:
                loader = null; // Probe local without loading into it.
                transformsOnLoad = upstreamTransforms;
                break;
            default:
                throw new AssertionError(strategy);
        }
        // In tiered/consulting caches, local ret-fn transforms upstream values on promotion.
        // Do not expose raw untransformed upstream entries through ifCached.
        this.probeUpstream = strategy == Strategy.DAISY || !localTransforms;
    }

    private static boolean transformsOnLoad(ICache c) {
        if (c instanceof CaffeineCache_) {
            return ((CaffeineCache_) c).hasRetFn();
        }
        if (c instanceof MultiCache) {
            return ((MultiCache) c).transformsOnLoad;
        }
        return RT.get(c.conf(), RET_FN) != null;
    }

    @Override
    public IPersistentMap conf() {
        return conf;
    }

    @Override
    public Object cached(Segment segment, ISeq args) {
        if (loader == null) {
            Object value = cache.ifCached(segment, args);
            return value == EntryMeta.absent ? upstream.cached(segment, args) : value;
        }
        // Subclasses may override ICache.cached or Segment.withFn.
        if (cache.getClass() == CaffeineCache_.class && segment.getClass() == Segment.class) {
            return ((CaffeineCache_) cache).cached(segment, args, loader);
        }
        return cache.cached(segment.withFn(new RestFn() {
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
                return loader.apply(segment, arglist);
            }
        }), args);
    }

    private Object consultUpstream(Segment segment, ISeq args) {
        Object value = upstream.ifCached(segment, args);
        if (value != EntryMeta.absent) {
            return value;
        }
        IFn f = segment.getF();
        return f instanceof RestFn ? f.applyTo(args) : AFn.applyToHelper(f, args);
    }

    @Override
    public Object ifCached(Segment segment, ISeq args) {
        Object v = cache.ifCached(segment, args);
        return v == EntryMeta.absent && probeUpstream ? upstream.ifCached(segment, args) : v;
    }

    @Override
    public ICache invalidate(Segment segment) {
        upstream.invalidate(segment);
        cache.invalidate(segment);
        return this;
    }

    @Override
    public ICache invalidate(Segment segment, ISeq args) {
        upstream.invalidate(segment, args);
        cache.invalidate(segment, args);
        return this;
    }

    @Override
    public ICache invalidateAll() {
        upstream.invalidateAll();
        cache.invalidateAll();
        return this;
    }

    @Override
    public ICache addEntries(Segment segment, IPersistentMap argsToVals) {
        cache.addEntries(segment, argsToVals);
        return this;
    }

    @Override
    public IPersistentMap asMap() {
        return cache.asMap();
    }

    @Override
    public IPersistentMap asMap(Segment segment) {
        return cache.asMap(segment);
    }

    public ICache getDelegate() {
        return cache;
    }

    public ICache getUpstream() {
        return upstream;
    }
}
