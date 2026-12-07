package memento.mount;

import clojure.lang.IPersistentMap;
import clojure.lang.ISeq;
import memento.base.ICache;
import memento.base.Segment;

/** Mount point operations shared by the cached function wrappers. */
public interface DelegatingMountPoint extends IMountPoint, Cached {
    @Override
    default IPersistentMap asMap() {
        return getMp().asMap();
    }

    @Override
    default Object cached(ISeq args) {
        return getMp().cached(args);
    }

    @Override
    default Object ifCached(ISeq args) {
        return getMp().ifCached(args);
    }

    @Override
    default Object getTags() {
        return getMp().getTags();
    }

    @Override
    default Object handleEvent(Object event) {
        return getMp().handleEvent(event);
    }

    @Override
    default ICache invalidate(ISeq args) {
        return getMp().invalidate(args);
    }

    @Override
    default ICache invalidateAll() {
        return getMp().invalidateAll();
    }

    @Override
    default ICache mountedCache() {
        return getMp().mountedCache();
    }

    @Override
    default Segment segment() {
        return getMp().segment();
    }

    @Override
    default ICache addEntries(IPersistentMap argsToVals) {
        return getMp().addEntries(argsToVals);
    }
}
