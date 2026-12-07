(ns memento.mount
  "Mount points, they serve as glue between a cache that can house entries from
  multiple functions and the individual functions."
  {:author "Rok Lenarčič"}
  (:require [memento.base :as base]
            [memento.config :as config])
  (:import (clojure.lang AFn IFn MultiFn RestFn)
           (memento.base EntryMeta ICache Segment)
           (memento.mount Cached CachedFn CachedMultiFn IMountPoint)))

(def ^:dynamic *caches* "Contains thread-local map of mount point to scoped cache override, or nil." nil)
(def tags "Map tag to mount-point" (atom {}))

(derive ::conf ::config/conf)
(derive config/bind-mode ::conf)
(derive config/key-fn ::conf)
(derive config/ret-fn ::conf)
(derive config/seed ::conf)
(derive config/tags ::conf)
(derive config/evt-fn ::conf)
(derive config/id ::conf)
(derive config/key-fn* ::conf)
(derive config/ret-ex-fn ::conf)
(derive config/ttl ::conf)
(derive config/fade ::conf)

(defn assoc-cache-tags
  "Add Mount Point ref to tag index"
  [index cache-tags ref]
  (reduce #(update %1 %2 (fnil conj #{}) ref) index cache-tags))

(defn dissoc-cache-tags
  "Remove Mount Point ref from tag index"
  [index ref]
  (reduce-kv (fn [acc k v]
               (let [v' (disj v ref)]
                 (if (empty? v') acc (assoc acc k v'))))
             {}
             index))

(defrecord UntaggedMountPoint [^ICache cache ^Segment segment evt-handler]
  IMountPoint
  (asMap [this] (.asMap cache segment))
  (cached [this args] (EntryMeta/unwrap (.cached cache segment (seq args))))
  (ifCached [this args] (EntryMeta/unwrap (.ifCached cache segment (seq args))))
  (getTags [this] [])
  (handleEvent [this evt] (evt-handler this evt))
  (invalidate [this args] (.invalidate cache segment (seq args)))
  (invalidateAll [this] (.invalidate cache segment))
  (mountedCache [this] cache)
  (addEntries [this args-to-vals] (.addEntries cache segment args-to-vals))
  (segment [this] segment))

(deftype TaggedMountPoint [tags ^Segment segment evt-handler ^clojure.lang.Atom root-cache-atom]
  IMountPoint
  (mountedCache [this]
    (if-let [overrides *caches*]
      (get overrides this @root-cache-atom)
      @root-cache-atom))
  (asMap [this] (.asMap ^ICache (.mountedCache this) segment))
  (cached [this args] (EntryMeta/unwrap (.cached ^ICache (.mountedCache this) segment (seq args))))
  (ifCached [this args] (EntryMeta/unwrap (.ifCached ^ICache (.mountedCache this) segment (seq args))))
  (getTags [this] tags)
  (handleEvent [this evt] (evt-handler this evt))
  (invalidate [this args] (.invalidate ^ICache (.mountedCache this) segment (seq args)))
  (invalidateAll [this] (.invalidate ^ICache (.mountedCache this) segment))
  (addEntries [this args-to-vals]
    (.addEntries ^ICache (.mountedCache this) segment args-to-vals))
  (segment [this] segment))

(deftype TagsUnloader [^TaggedMountPoint cache-mount]
  Runnable
  (run [this]
    (swap! tags dissoc-cache-tags cache-mount)
    (reset! (.-root-cache-atom cache-mount) base/no-cache)
    nil))

(defn mounted-cache [^IMountPoint mp] (.mountedCache mp))

(defn reify-mount-conf
  "Transform user given mount-conf to a canonical form of a map."
  [mount-conf]
  (cond
    (map? mount-conf) mount-conf
    (nil? mount-conf) {}
    :else {config/tags ((if (sequential? mount-conf) vec vector) mount-conf)}))

(defn- invoke-fn [f args]
  (if (instance? RestFn f)
    (.applyTo ^RestFn f args)
    (AFn/applyToHelper f args)))

(defn wrap-fn
  [f ret-fn ret-ex-fn]
  (cond
    (and ret-fn ret-ex-fn)
    (fn [& args]
      (try (ret-fn args (invoke-fn f args))
           (catch Throwable t (throw ^Throwable (or (ret-ex-fn args t) t)))))
    ret-fn
    (fn [& args] (ret-fn args (invoke-fn f args)))
    ret-ex-fn
    (fn [& args]
      (try (invoke-fn f args)
           (catch Throwable t (throw ^Throwable (or (ret-ex-fn args t) t)))))
    :else f))

(defn create-mount
  "Create mount record by specified map conf"
  [f cache mount-conf]
  (let [key-fn (or (config/key-fn mount-conf)
                   (when-let [base (config/key-fn* mount-conf)]
                     (if (instance? RestFn base)
                       (fn [args] (.applyTo ^RestFn base (seq args)))
                       (fn [args] (AFn/applyToHelper base (seq args)))))
                   identity)
        evt-fn (or (config/evt-fn mount-conf) (fn [_ _] nil))
        f* (wrap-fn f (config/ret-fn mount-conf) (config/ret-ex-fn mount-conf))
        segment (Segment. f* key-fn (or (config/id mount-conf) f) mount-conf)
        raw-tags (config/tags mount-conf)
        wrapped-t (cond
                    (nil? raw-tags) nil
                    (sequential? raw-tags) (when (seq raw-tags) (vec raw-tags))
                    :else [raw-tags])]
    (if wrapped-t
      (let [mp (->TaggedMountPoint wrapped-t segment evt-fn (atom cache))]
        (swap! tags assoc-cache-tags wrapped-t mp)
        mp)
      (->UntaggedMountPoint cache segment evt-fn))))

(defn var-mount-conf
  "Canonical mount conf for a function bound to var v, defaults id to the var's name."
  [v mount-conf]
  (-> mount-conf
      reify-mount-conf
      (update config/id #(or % (.intern (str v))))))

(defn split-conf
  "Splits combined conf into [mount-conf cache-conf]. Non-map conf is all mount-conf."
  [conf]
  (if (map? conf)
    (let [{mount-conf true
           cache-conf false}
          (reduce-kv (fn [acc k v]
                       (assoc-in acc [(isa? k ::conf) k] v))
                     {}
                     conf)]
      ;; ttl and fade are both mount and cache settings,
      ;; ensure they reach cache-conf too
      [mount-conf
       (cond-> cache-conf
         (contains? conf config/ttl) (assoc config/ttl (config/ttl conf))
         (contains? conf config/fade) (assoc config/fade (config/fade conf)))])
    [conf {}]))

(defn config-key?
  "True if k is a Memento configuration key (either derived from :memento.config/conf
  or a keyword in a memento.* namespace)."
  [k]
  (boolean
    (or (isa? k ::config/conf)
        (and (keyword? k)
             (when-let [ns-name (namespace k)]
               (or (= ns-name "memento")
                    (.startsWith ns-name "memento.")))))))

(def ^:private shared-conf-keys
  #{config/key-fn config/ret-fn config/ret-ex-fn config/ttl config/fade})

(defn meta-confs
  "Returns [mount-conf cache-conf] extracted from a metadata map (e.g. var meta).

  Root Memento settings override the corresponding settings in the deprecated
  :memento.core/mount and in :memento.core/cache. A cache map is split into
  mount and cache settings only in the legacy form without root settings or
  an explicit mount."
  [m]
  (let [root-conf (into {} (filter (comp config-key? key)) (dissoc m config/cache config/mount))
        root-config? (not (empty? root-conf))
        explicit-mount (config/mount m)
        explicit-cache (config/cache m)
        cache-instance? (instance? ICache explicit-cache)]
    (if (and (not root-config?) (not explicit-mount) (not cache-instance?))
      (let [[mount-conf cache-conf] (split-conf explicit-cache)]
        [(reify-mount-conf mount-conf) (or cache-conf {})])
      (let [[root-mount root-cache] (split-conf root-conf)
            mount-conf (merge (reify-mount-conf (or explicit-mount {})) root-mount)]
        (cond
          (or (not (contains? m config/cache))
              (and (not root-config?) (nil? explicit-cache)))
          [mount-conf (or root-cache {})]

          cache-instance?
          (let [cache-only-keys (dissoc root-cache config/ttl config/fade)]
            (when (seq cache-only-keys)
              (throw (ex-info "Cannot combine an ICache instance in :memento.core/cache with cache configuration keys at metadata root"
                              {:cache-keys (keys cache-only-keys)})))
            [mount-conf explicit-cache])

          (map? explicit-cache)
          (let [mount-only-keys (when root-config?
                                  (filterv #(or (= % config/mount)
                                                (and (isa? % ::conf) (not (shared-conf-keys %))))
                                           (keys explicit-cache)))]
            (when (seq mount-only-keys)
              (throw (ex-info (str "Move mount-only settings from :memento.core/cache to the metadata root: "
                                   (pr-str mount-only-keys))
                              {:mount-keys mount-only-keys})))
            [mount-conf (merge explicit-cache root-cache)])

          :else
          (throw (ex-info ":memento.core/cache must be an ICache instance or a cache configuration map"
                          {:value explicit-cache})))))))

(def prim-tags "Type hints that produce primitive invoke interfaces." '#{long double})

(defn- params-prim-hinted? [params]
  (let [prim? #(contains? prim-tags (:tag (meta %)))]
    (and (vector? params)
         (or (prim? params)
             (some #(and (symbol? %) (prim? %)) params)))))

(defn- init-fn-arglists [init-form]
  (when (and (seq? init-form) (#{'fn 'fn* 'clojure.core/fn} (first init-form)))
    (let [tail (next init-form)
          tail (if (symbol? (first tail)) (next tail) tail)]
      (cond
        (vector? (first tail)) [(first tail)]
        (seq? (first tail)) (map first tail)))))

(defn prim-hinted?
  "True if var meta (or expanded fn form) specifies primitive type hints in return tag or
  arglists, which produce IFn$LL style call sites that a cached function cannot satisfy."
  ([var-meta]
   (prim-hinted? var-meta nil))
  ([var-meta init-form]
   (let [tag (:tag var-meta)
         arglists (:arglists var-meta)
         arglists (if (and (seq? arglists) (= 'quote (first arglists))) (second arglists) arglists)]
     (boolean
       (or (contains? prim-tags tag)
           (identical? tag long)
           (identical? tag double)
           (some params-prim-hinted? arglists)
           (some params-prim-hinted? (init-fn-arglists init-form)))))))

(defn bind
  "Bind a cache to a fn or var. Internal function."
  [fn-or-var mount-conf cache]
  (if (var? fn-or-var)
    (alter-var-root fn-or-var
                    (fn [f]
                      ;; The primitive IFn interfaces also expose hints hidden by overridden :arglists.
                      (when (or (prim-hinted? (meta fn-or-var))
                                (some #(identical? IFn (.getDeclaringClass ^Class %)) (supers (class f))))
                        (throw (IllegalArgumentException.
                                 (str "Cannot memoize " fn-or-var
                                      ": primitive type hints are not supported on memoized functions"))))
                      (bind f (var-mount-conf fn-or-var mount-conf) cache)))
    (let [mount-conf (reify-mount-conf mount-conf)
          constructor (if (instance? MultiFn fn-or-var)
                        #(CachedMultiFn. (str (config/id mount-conf)) %1 %2 %3 %4)
                        #(CachedFn. %1 %2 %3 %4))
          stacking (if (instance? Cached fn-or-var) (config/bind-mode mount-conf :new) :none)
          ^IMountPoint cache-mount (case stacking
                                     :new (create-mount (.getOriginalFn ^Cached fn-or-var) cache mount-conf)
                                     :keep (.getMp ^Cached fn-or-var)
                                     (:none :stack) (create-mount fn-or-var cache mount-conf))
          reload-guard (when (and config/reload-guards? (instance? TaggedMountPoint cache-mount) (not= :keep stacking))
                         (doto (Object.)
                           (IMountPoint/register (->TagsUnloader cache-mount))))
          f (case stacking
              :keep fn-or-var
              (:new :stack) (constructor reload-guard cache-mount (meta fn-or-var) (.getOriginalFn ^Cached fn-or-var))
              :none (constructor reload-guard cache-mount (meta fn-or-var) fn-or-var))]
      (when-let [seed (config/seed mount-conf)]
        (when (seq seed)
          (.addEntries (.getMp ^Cached f) seed)))
      f)))

(defn bind-var-fn
  "Binds a new cache to fn f, which is about to become the root of var v,
  without touching the var. Conf map is as described in meta-confs. Used by defmemo."
  [f v conf]
  (let [[mount-conf cache-conf] (meta-confs conf)]
    (bind f (var-mount-conf v mount-conf) (base/base-create-cache cache-conf))))

(defn var-value
  "Dereference a Var using its current binding; pass other values through."
  [obj]
  (if (var? obj) @obj obj))

(defn mount-point
  "Return obj or its current Var binding if it implements IMountPoint; otherwise nil."
  [obj]
  (let [value (var-value obj)]
    (when (instance? IMountPoint value) value)))

(defn- apply-cache-update [cache cache-fn]
  (let [replacement (cache-fn cache)]
    (when-not (instance? ICache replacement)
      (throw (IllegalArgumentException. "Cache update function must return a memento.base.ICache instance")))
    replacement))

(defn update-scoped-caches
  "Returns updated thread-local override map for all mount points tagged with tag."
  [overrides tag cache-fn]
  (reduce (fn [m ^TaggedMountPoint mp]
            (let [cur (if (and overrides (contains? overrides mp))
                        (get overrides mp)
                        @(.-root-cache-atom mp))]
              (assoc m mp (apply-cache-update cur cache-fn))))
          (or overrides {})
          (get @tags tag [])))

(defn update-tag-caches!
  "Internal function. Updates caches for all mount points with the given tag.
  If *caches* has a thread-local binding (inside with-caches), updates that binding;
  otherwise updates each mount point's root cache atomically."
  [tag cache-fn]
  (if (.getThreadBinding #'*caches*)
    (var-set #'*caches* (update-scoped-caches *caches* tag cache-fn))
    (run! #(swap! (.-root-cache-atom ^TaggedMountPoint %) apply-cache-update cache-fn) (get @tags tag []))))
