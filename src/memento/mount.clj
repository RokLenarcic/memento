(ns memento.mount
  "Mount points, they serve as glue between a cache that can house entries from
  multiple functions and the individual functions."
  {:author "Rok Lenarčič"}
  (:require [memento.base :as base]
            [memento.config :as config])
  (:import (clojure.lang AFn IFn MultiFn RestFn)
           (java.lang.ref Cleaner)
           (memento.base ICache Segment)
           (memento.mount Cached CachedFn CachedMultiFn IMountPoint)))

(def ^:dynamic *caches* "Contains thread-local map of mount point to scoped cache override, or nil." nil)
(def tags "Map tag to mount-point" (atom {}))
(def ^:private cleaner (delay (Cleaner/create)))

(def mount-conf
  "Hierarchy parent for settings that belong to a function mount. Backend-specific
  settings can derive from this keyword to be recognized as mount configuration."
  ::conf)

(def shared-conf
  "Hierarchy parent for settings that can also appear in a nested `mc/cache` map
  alongside root mount settings. Deriving a backend setting from this keyword also
  makes it a mount setting."
  ::shared-conf)

(derive shared-conf mount-conf)
(derive ::conf ::config/conf)
(derive config/bind-mode ::conf)
(derive config/key-fn shared-conf)
(derive config/ret-fn shared-conf)
(derive config/seed ::conf)
(derive config/tags ::conf)
(derive config/evt-fn ::conf)
(derive config/id ::conf)
(derive config/key-fn* ::conf)
(derive config/ret-ex-fn shared-conf)
(derive config/ttl shared-conf)
(derive config/fade shared-conf)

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

(deftype UntaggedMountPoint [^ICache cache ^Segment segment evt-handler]
  IMountPoint
  (getTags [this] [])
  (handleEvent [this evt] (evt-handler this evt))
  (mountedCache [this] cache)
  (segment [this] segment))

(deftype TaggedMountPoint [tags ^Segment segment evt-handler ^clojure.lang.Atom root-cache-atom]
  IMountPoint
  (mountedCache [this]
    (if-let [overrides *caches*]
      (get overrides this @root-cache-atom)
      @root-cache-atom))
  (getTags [this] tags)
  (handleEvent [this evt] (evt-handler this evt))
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

(defn- wrap-ret-ex [f ret-ex-fn]
  (fn [& args]
    (try (invoke-fn f args)
         (catch Throwable t (throw ^Throwable (or (ret-ex-fn args t) t))))))

(defn- wrap-ret-and-ex [f ret-fn ret-ex-fn]
  (fn [& args]
    (try (ret-fn args (invoke-fn f args))
         (catch Throwable t (throw ^Throwable (or (ret-ex-fn args t) t))))))

(defn wrap-fn
  [f ret-fn ret-ex-fn]
  (cond
    (and ret-fn ret-ex-fn) (wrap-ret-and-ex f ret-fn ret-ex-fn)
    ret-fn (fn [& args] (ret-fn args (invoke-fn f args)))
    ret-ex-fn (wrap-ret-ex f ret-ex-fn)
    :else f))

(defn- wrap-key-fn* [base]
  (if (instance? RestFn base)
    (fn [args] (.applyTo ^RestFn base (seq args)))
    (fn [args] (AFn/applyToHelper base (seq args)))))

(defn- resolve-key-fn [mount-conf]
  (or (config/key-fn mount-conf)
      (some-> (config/key-fn* mount-conf) wrap-key-fn*)
      identity))

(defn- normalize-tags [raw-tags]
  (cond
    (nil? raw-tags) nil
    (sequential? raw-tags) (when (seq raw-tags) (vec raw-tags))
    :else [raw-tags]))

(defn create-mount
  "Create mount record by specified map conf"
  [f cache mount-conf]
  (let [key-fn (resolve-key-fn mount-conf)
        evt-fn (or (config/evt-fn mount-conf) (fn [_ _] nil))
        f* (wrap-fn f (config/ret-fn mount-conf) (config/ret-ex-fn mount-conf))
        segment (Segment. f* key-fn (or (config/id mount-conf) f) mount-conf)
        wrapped-t (normalize-tags (config/tags mount-conf))]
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

(defn- extract-root-conf [m]
  (if (map? m)
    (reduce-kv (fn [acc k v]
                 (if (and (not= k config/cache)
                          (not= k config/mount)
                          (config-key? k))
                   (assoc acc k v)
                   acc))
               {}
               m)
    {}))

(defn- mount-only-key? [k]
  (or (= k config/mount)
      (and (isa? k ::conf) (not (isa? k shared-conf)))))

(defn- resolve-cache-instance [root-cache explicit-cache]
  (let [cache-only-keys (dissoc root-cache config/ttl config/fade)]
    (when (seq cache-only-keys)
      (throw (ex-info "Cannot combine an ICache instance in :memento.core/cache with cache configuration keys at metadata root"
                      {:cache-keys (keys cache-only-keys)})))
    explicit-cache))

(defn- resolve-cache-map [root-config? root-cache explicit-cache]
  (let [mount-only-keys (when root-config?
                          (filterv mount-only-key? (keys explicit-cache)))]
    (when (seq mount-only-keys)
      (throw (ex-info (str "Move mount-only settings from :memento.core/cache to the metadata root: "
                           (pr-str mount-only-keys))
                      {:mount-keys mount-only-keys})))
    (merge explicit-cache root-cache)))

(defn- use-root-cache? [m root-config? explicit-cache]
  (or (not (contains? m config/cache))
      (and (not root-config?) (nil? explicit-cache))))

(defn- resolve-explicit-cache [m root-config? root-cache explicit-cache]
  (cond
    (use-root-cache? m root-config? explicit-cache) (or root-cache {})
    (instance? ICache explicit-cache) (resolve-cache-instance root-cache explicit-cache)
    (map? explicit-cache) (resolve-cache-map root-config? root-cache explicit-cache)
    :else (throw (ex-info ":memento.core/cache must be an ICache instance or a cache configuration map"
                          {:value explicit-cache}))))

(defn meta-confs
  "Returns [mount-conf cache-conf] extracted from a metadata map (e.g. var meta).

  Root Memento settings override the corresponding settings in the deprecated
  :memento.core/mount and in :memento.core/cache. A cache map is split into
  mount and cache settings only in the legacy form without root settings or
  an explicit mount."
  [m]
  (let [root-conf (extract-root-conf m)
        root-config? (boolean (seq root-conf))
        explicit-mount (config/mount m)
        explicit-cache (config/cache m)]
    (if (or root-config? explicit-mount (instance? ICache explicit-cache))
      (let [[root-mount root-cache] (split-conf root-conf)
            mount-conf (merge (reify-mount-conf (or explicit-mount {})) root-mount)]
        [mount-conf (resolve-explicit-cache m root-config? root-cache explicit-cache)])
      (let [[mount-conf cache-conf] (split-conf explicit-cache)]
        [(reify-mount-conf mount-conf) (or cache-conf {})]))))

(def prim-tags "Type hints that produce primitive invoke interfaces." '#{long double})

(defn- prim-tag? [tag]
  (or (contains? prim-tags tag)
      (identical? tag long)
      (identical? tag double)))

(defn- params-prim-hinted? [params]
  (let [prim? #(prim-tag? (:tag (meta %)))]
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
       (or (prim-tag? tag)
           (some params-prim-hinted? arglists)
           (some params-prim-hinted? (init-fn-arglists init-form)))))))

(defn- assert-no-prim-hints! [v f]
  ;; The primitive IFn interfaces also expose hints hidden by overridden :arglists.
  (when (or (prim-hinted? (meta v))
            (some #(identical? IFn (.getDeclaringClass ^Class %)) (supers (class f))))
    (throw (IllegalArgumentException.
             (str "Cannot memoize " v
                  ": primitive type hints are not supported on memoized functions")))))

(defn- register-reload-guard [cache-mount]
  (when (and config/reload-guards? (instance? TaggedMountPoint cache-mount))
    (let [guard (Object.)]
      (.register ^Cleaner @cleaner guard (->TagsUnloader cache-mount))
      guard)))

(defn- wrap-cached [fn-or-var mount-conf cache-mount reload-guard]
  (let [original (if (instance? Cached fn-or-var) (.getOriginalFn ^Cached fn-or-var) fn-or-var)
        m (meta fn-or-var)]
    (if (instance? MultiFn fn-or-var)
      (CachedMultiFn. (str (config/id mount-conf)) reload-guard cache-mount m original)
      (CachedFn. reload-guard cache-mount m original))))

(defn- seed-mount! [^Cached f mount-conf]
  (when-let [seed (config/seed mount-conf)]
    (when (seq seed)
      (.addEntries (.getMp f) seed)))
  f)

(defn- bind-fn [f mount-conf cache]
  (let [mount-conf (reify-mount-conf mount-conf)
        stacking (if (instance? Cached f) (config/bind-mode mount-conf :new) :none)
        bound (if (= :keep stacking)
                f
                (let [target (case stacking
                               :new (.getOriginalFn ^Cached f)
                               (:none :stack) f)
                      cache-mount (create-mount target cache mount-conf)]
                  (wrap-cached f mount-conf cache-mount (register-reload-guard cache-mount))))]
    (seed-mount! bound mount-conf)))

(defn bind
  "Bind a cache to a fn or var. Internal function."
  [fn-or-var mount-conf cache]
  (if (var? fn-or-var)
    (alter-var-root fn-or-var
                    (fn [f]
                      (assert-no-prim-hints! fn-or-var f)
                      (bind-fn f (var-mount-conf fn-or-var mount-conf) cache)))
    (bind-fn fn-or-var mount-conf cache)))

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
