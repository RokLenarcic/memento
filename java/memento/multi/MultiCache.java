package memento.multi;

import clojure.lang.IPersistentMap;
import clojure.lang.ISeq;
import clojure.lang.RestFn;
import memento.base.ICache;
import memento.base.Segment;
import memento.caffeine.CaffeineCache_;

import java.util.function.BiFunction;

public abstract class MultiCache implements ICache {
    protected final ICache cache;
    protected final ICache upstream;
    private final IPersistentMap conf;
    protected final Object absent;

    public MultiCache(ICache cache, ICache upstream, IPersistentMap conf, Object absent) {
        this.cache = cache;
        this.upstream = upstream;
        this.conf = conf;
        this.absent = absent;
    }

    @Override
    public IPersistentMap conf() {
        return conf;
    }

    protected final Object cachedWithLoader(Segment segment, ISeq args, BiFunction<Segment, ISeq, Object> loader) {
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

    @Override
    public Object ifCached(Segment segment, ISeq args) {
        Object v = cache.ifCached(segment, args);
        return v == absent ? upstream.ifCached(segment, args) : v;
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
