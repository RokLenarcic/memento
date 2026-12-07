package memento.mount;

import memento.base.ICache;
import memento.base.Segment;

/** Mount point operations shared by the cached function wrappers. */
public interface DelegatingMountPoint extends IMountPoint, Cached {
    @Override
    default Object getTags() {
        return getMp().getTags();
    }

    @Override
    default Object handleEvent(Object event) {
        return getMp().handleEvent(event);
    }

    @Override
    default ICache mountedCache() {
        return getMp().mountedCache();
    }

    @Override
    default Segment segment() {
        return getMp().segment();
    }
}
