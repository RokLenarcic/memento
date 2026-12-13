package memento.caffeine;

import clojure.lang.IPersistentSet;
import clojure.lang.PersistentHashSet;
import clojure.lang.RT;
import memento.base.CacheKey;
import memento.base.EntryMeta;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Parses and validates exported cache snapshots before {@link CaffeineCache_#loadData} writes them. */
final class CaffeineImport {

    private CaffeineImport() {}

    static List<Map.Entry<CacheKey, Object>> parseEntries(Map<?, ?> map) {
        List<Map.Entry<CacheKey, Object>> entries = new ArrayList<>(map.size());
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            entries.add(parseEntry(entry.getKey(), entry.getValue()));
        }
        return entries;
    }

    private static Map.Entry<CacheKey, Object> parseEntry(Object rawKey, Object rawValue) {
        if (!(rawKey instanceof List)) {
            throw new IllegalArgumentException("load-data keys must be lists of two or three elements");
        }
        @SuppressWarnings("rawtypes")
        List keyParts = (List) rawKey;
        int keySize = keyParts.size();
        if (keySize != 2 && keySize != 3) {
            throw new IllegalArgumentException("load-data keys must have two or three elements, got " + keySize);
        }
        Object value = keySize == 3
                ? EntryMeta.of(rawValue, false, importSecondaryIds(keyParts.get(2)))
                : rawValue;
        return new AbstractMap.SimpleImmutableEntry<>(new CacheKey(keyParts.get(0), keyParts.get(1)), value);
    }

    private static IPersistentSet importSecondaryIds(Object ids) {
        if (ids instanceof IPersistentSet) {
            return (IPersistentSet) ids;
        }
        if (ids instanceof Set) {
            return PersistentHashSet.create(RT.seq(ids));
        }
        throw new IllegalArgumentException("load-data secondary IDs must be a Clojure or Java set");
    }
}
