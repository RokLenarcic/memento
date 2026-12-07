(ns memento.core
  "Memoization library."
  {:author "Rok Lenarčič"}
  (:require [memento.base :as base]
            [memento.caffeine]
            [memento.multi :as multi]
            [memento.mount :as mount])
  (:import (java.util IdentityHashMap)
           (memento.base EntryMeta ICache)
           (memento.mount Cached IMountPoint)))

(defn do-not-cache
  "Wrap a function result value in a wrapper that tells the Cache not to
  cache this particular value."
  [v]
  (if (instance? EntryMeta v)
    (let [^EntryMeta em v]
      (if (.isNoCache em)
        em
        (EntryMeta/of (.getV em) true (.getSecIds em))))
    (EntryMeta/of v true nil)))

(defn with-sec-id
  "Wrap a function result value with an additional secondary ID.

   A value may have multiple secondary IDs. This information is later used by
   memo-clear-sec-id! and start-invalidation!."
  [v sec-id]
  (if (instance? EntryMeta v)
    (let [^EntryMeta em v]
      (EntryMeta/of (.getV em) (.isNoCache em) (conj (.getSecIds em) sec-id)))
    (EntryMeta/of v false #{sec-id})))

(defn create
  "Create a cache.

  A conf is a map of cache settings, see memento.config namespace for names of settings."
  [conf]
  (base/base-create-cache conf))

(defn bind
  "Bind the cache to a function or a var. If a var is specified, then var root
   binding is modified.

   The mount-conf can be a map of options, a vector of tags, or a single tag.
   Built-in mount options (see memento.config) are :memento.core/bind-mode,
   :memento.core/id, :memento.core/key-fn, :memento.core/key-fn*,
   :memento.core/ret-fn, :memento.core/ret-ex-fn, :memento.core/tags,
   :memento.core/evt-fn, and :memento.core/seed. Backends may also use
   mount settings such as :memento.core/ttl and :memento.core/fade.

   Vars with primitive type hints (long, double) are not supported."
  [fn-or-var mount-conf cache]
  (when-not (instance? ICache cache)
    (throw (IllegalArgumentException. "Argument should implement memento.base.ICache")))
  (mount/bind fn-or-var mount-conf cache))

(defn memo
  "Combines cache create and bind operations from this namespace.

  If conf is provided, it is used as mount-conf in bind operation, but with any extra map keys
  going into cache create configuration.

  If no configuration is provided, meta of the fn or var is examined.
  Memento config keys (memento.config/*, memento.caffeine.config/*, etc.) at the root of meta
   are split into mount and cache settings; an optional :memento.core/cache key may supply an
   ICache instance or a cache-only config map. With no root settings, the legacy nested
   configuration is also supported. See memento.config/cache and memento.config/mount."
  ([fn-or-var]
   (let [[mount-conf cache-conf] (mount/meta-confs (meta fn-or-var))]
     (memo fn-or-var mount-conf cache-conf)))
  ([fn-or-var conf]
   (let [[mount-conf cache-conf] (mount/split-conf conf)]
     (memo fn-or-var mount-conf cache-conf)))
  ([fn-or-var mount-conf cache-conf]
   (->> cache-conf
        create
        (bind fn-or-var mount-conf))))

(defn- resolve-meta-key [env k]
  (cond
    (keyword? k) k
    (and (symbol? k) (not (contains? env k)))
    (let [v (resolve env k)]
      (when (var? v) @v))
    :else nil))

(defmacro defmemo
  "Like defn, but the var is defined with a memoized function in a single def
  (the var is never bound to the uncached function, no alter-var-root is used).

  Place Memento configuration keys directly in the function metadata map (e.g.
  {mc/type mc/caffeine mc/ttl [5 :m] mc/tags [:request]}). An optional mc/cache
  (:memento.core/cache) key may be used to pass an existing ICache instance or a
   cache-only configuration map when using root settings. Legacy nested settings
   still work as in 1-arg memo. Config forms are evaluated once, stored in var
   meta, and used for caching.

  Primitive type hints (long, double) are not supported."
  {:arglists '([name doc-string? attr-map? [params*] prepost-map? body]
               [name doc-string? attr-map? ([params*] prepost-map? body) + attr-map?])}
  [& body]
  (let [[_ name-sym init] (macroexpand-1 `(defn ~@body))
        name-meta (meta name-sym)
        conf-entries (keep (fn [[raw-k v]]
                             (let [resolved (resolve-meta-key &env raw-k)]
                               (when (mount/config-key? resolved)
                                 [raw-k resolved (gensym (name resolved)) v])))
                           name-meta)
        bindings (mapcat (fn [[_ _ local v]] [local v]) conf-entries)
        var-meta (reduce (fn [m [raw-k resolved local _]]
                           (-> m (dissoc raw-k) (assoc resolved local)))
                         name-meta
                         conf-entries)
        conf-map (into {} (map (fn [[_ resolved local _]] [resolved local])) conf-entries)]
    (when (mount/prim-hinted? name-meta init)
      (throw (IllegalArgumentException.
               (str "defmemo " name-sym ": primitive type hints are not supported on memoized functions"))))
    ;; Give the stack frame a recognizable name without shadowing recursive calls to the var.
    (let [fn-name (gensym (str (name name-sym) "__"))
          named-init (with-meta (list* (first init) fn-name (rest init)) (meta init))]
      `(let [~@bindings]
         (def ~(with-meta name-sym var-meta)
           (mount/bind-var-fn ~named-init (var ~(with-meta name-sym nil)) ~conf-map))))))

(defn active-cache
  "Return the active cache of a memoized function or Var, if present."
  [f] (some-> (mount/mount-point f) mount/mounted-cache))

(defn memoized?
  "Return true if f is a memoized function or a Var currently bound to one."
  [f] (instance? Cached (mount/var-value f)))

(defn memo-unwrap
  "Return the original function for a memoized function or Var. Otherwise return f."
  [f]
  (let [value (mount/var-value f)]
    (if (instance? Cached value) (.getOriginalFn ^Cached value) f)))

(defn memo-clear-cache!
  "Invalidate all entries in Cache. Returns cache."
  [cache]
  (when-not (instance? ICache cache)
    (throw (IllegalArgumentException. "Argument should implement memento.base.ICache")))
  (base/invalidate-all cache))

(defn none-cache?
  "Returns true if this cache is one that does no caching."
  [cache]
  (= cache base/no-cache))

(defn memo-clear!
  "Invalidate entries for the memoized function or Var f in its active cache.
   With arguments, invalidate only the matching entry. Returns f."
  ([f]
   (when-let [^IMountPoint mp (mount/mount-point f)] (.invalidateAll mp))
   f)
  ([f & fargs]
   (when-let [^IMountPoint mp (mount/mount-point f)] (.invalidate mp fargs))
   f))

(defn memo-add!
  "Add entries to the active cache of memoized function or Var f. The keys are argument lists.

  Returns f."
  [f m]
  (when-let [^IMountPoint mp (mount/mount-point f)] (.addEntries mp m))
  f)

(defn as-map
  "Return a map of the stored entries for a memoized function or Var.
   Caffeine includes entries under a secondary-ID lockout until they are invalidated."
  [f]
  (when-let [^IMountPoint mp (mount/mount-point f)] (.asMap mp)))

(defn tags
  "Return tags of a memoized function or Var."
  [f]
  (when-let [^IMountPoint mp (mount/mount-point f)] (.getTags mp)))

(defn mounts-by-tag
  "Returns the set of mount points for memoized functions with this tag."
  [tag]
  (get @mount/tags tag #{}))

(defn caches-by-tag
  "Returns a vector of distinct caches that are mounted with a tag."
  [tag]
  (let [m (IdentityHashMap.)]
    (run! #(.put m (mount/mounted-cache %) nil) (mounts-by-tag tag))
    (vec (.keySet m))))

(defn fire-event!
  "Fire an event to a memoized function or Var, or to all functions with the given tag."
  [f-or-tag evt]
  (if-let [^IMountPoint mp (mount/mount-point f-or-tag)]
    (.handleEvent mp evt)
    (run! #(.handleEvent ^IMountPoint % evt) (mounts-by-tag f-or-tag))))

(declare start-invalidation!)

(defn memo-clear-sec-id!
  "Invalidate all entries indexed by sec-id. Returns nil.

   This opens and immediately closes an invalidation window. When the invalidation
   accompanies a write to the underlying data, prefer with-invalidation, which keeps
   the window open for the duration of the write."
  [sec-id]
  ((start-invalidation! sec-id) true))

(defn start-invalidation!
  "Start a secondary-index invalidation for secondary IDs.

   Returns a single-use function accepting a boolean. Call it with true after the
   underlying change succeeds to invalidate matching entries and end the lockout;
   call it with false to end the lockout without invalidating. With no IDs, the
   returned function is still single-use, but no backends are contacted. A single
   nil argument is a secondary ID.

   While the lockout is open, a call to a memoized function whose result carries a
   locked-out secondary ID blocks until the lockout ends, then loads fresh data.
   Two consequences follow:

   - You MUST call the returned function. If you do not, every affected secondary ID
     stays locked out and callers wait for up to one minute before an
     IllegalStateException explains the likely leaked completion. Use with-invalidation,
     which completes the lifecycle for you.
   - Do not call a memoized function that returns one of these secondary IDs from the
     thread holding the lockout open. It cannot complete until that thread ends the
     invalidation, so the call times out after one minute with an IllegalStateException.
     Waiters are interruptible."
  [& sec-ids]
  (base/start-secondary-invalidation-all! sec-ids))

(defmacro with-invalidation
  "Run body while matching secondary IDs are locked out.

   Invalidates matching entries after body returns normally. If body throws, ends
   the lockout without invalidating and rethrows the original exception. An empty
   ID collection runs body without starting an invalidation.

   Callers of memoized functions whose results carry these secondary IDs block until
   body completes, then load fresh data. Body itself must therefore not call such a
   memoized function; the self-lockout times out after one minute with an
   IllegalStateException. See start-invalidation!.

     (m/with-invalidation [[:user user-id]]
       (db/update-user! user-id changes))"
  [sec-ids & body]
  `(let [finish# (apply start-invalidation! ~sec-ids)]
     (let [result# (try
                     (do ~@body)
                     (catch Throwable t#
                       (try
                         (finish# false)
                         (catch Throwable cleanup#
                           (when-not (identical? t# cleanup#)
                             (.addSuppressed t# cleanup#))))
                       (throw t#)))]
       (finish# true)
       result#)))

(defn update-tag-caches!
  "For each memoized function with the specified tag, set the Cache used by the fn to (cache-fn current-cache).
  cache-fn must return an ICache instance. Root caches are updated individually.

  Cache update function is run on each
  memoized function (mount point), so if one cache is backing multiple functions, the cache update function is called
  multiple times on it. If you want to run cache-fn on each Cache instance only once, I recommend wrapping it
  in clojure.core/memoize.

  If caches are thread-bound to a different value with with-caches, then those
  bindings are modified instead of root bindings."
  [tag cache-fn]
  (mount/update-tag-caches! tag cache-fn))

(defmacro with-caches
  "Within the block, each memoized function with the specified tag has its cache updated by cache-fn.
  cache-fn must return an ICache instance.

  The values are bound within the block as a thread local binding. Cache update function is run on each
  memoized function (mount point), so if one cache is backing multiple functions, the cache update function is called
  multiple times on it. If you want to run cache-fn on each Cache instance only once, I recommend wrapping it
  in clojure.core/memoize."
  [tag cache-fn & body]
  `(binding [mount/*caches* (mount/update-scoped-caches mount/*caches* ~tag ~cache-fn)]
     ~@body))

(defn evt-cache-add
  "Convenience function. It creates or wraps event handler fn,
  with an implementation which expects an event to be a vector of
  [event-type payload], it checks for matching event type and inserts
  the result of (->entries payload) into the cache."
  ([evt-type ->entries] (evt-cache-add (constantly nil) evt-type ->entries))
  ([evt-fn evt-type ->entries]
   (fn [mountp evt]
     (when (and (vector? evt)
                (= (count evt) 2)
                (= evt-type (first evt)))
       (memo-add! mountp (->entries (second evt))))
     (evt-fn mountp evt))))

(defn tiered
  "Creates a configuration for a tiered cache. Both parameters are either a conf map or a cache.

  Entry is fetched from cache, delegating to upstream if not found. After the operation
  the entry is in both caches.

  Useful when upstream is a big cache that's outside the JVM, but it's not that inexpensive, so you
  want a local smaller cache in front of it.

  Invalidation operations also affect upstream. Other operations only affect local cache."
  [cache upstream]
  {::type ::tiered
   ::multi/cache cache
   ::multi/upstream upstream})

(defn consulting
  "Creates a configuration for a consulting tiered cache. Both parameters are either a conf map or a cache.

  Entry is fetched from cache, if not found, the upstream is asked for entry if present (but not to make one
  in the upstream).

  After the operation, the entry is in local cache, upstream is unchanged.

  Useful when you want to consult a long term upstream cache for existing entries, but you don't want any
  entries being created for the short term cache to be pushed upstream.

  Invalidation operations also affect upstream. Other operations only affect local cache."
  [cache upstream]
  {::type ::consulting
   ::multi/cache cache
   ::multi/upstream upstream})

(defn daisy
  "Creates a configuration for a daisy chained cache. Cache parameter is a conf map or a cache.

  Entry is returned from cache IF PRESENT, otherwise upstream is hit. The returned value
  is NOT added to cache.

  After the operation the entry is either in local or upstream cache.

  Useful when you don't want entries from upstream accumulating in local
  cache, and you're feeding the local cache via some other means:
  - a preloaded fixed cache
  - manually adding entries

  Invalidation operations also affect upstream. Other operations only affect local cache."
  [cache upstream]
  {::type ::daisy
   ::multi/cache cache
   ::multi/upstream upstream})

(defmacro if-cached
  "Like if-let, but then clause is executed if the call in the binding is cached, with the binding symbol
  being bound to the cached value.

  The top form in bindings must call a memoized function or a Var bound to one, or this throws.

  e.g. (if-cached [my-val (my-cached-fn arg1)] ...)"
  ([bindings then]
   `(if-cached ~bindings ~then nil))
  ([bindings then else]
   (when-not (and (vector? bindings) (= 2 (count bindings)))
     (throw (IllegalArgumentException. "if-cached requires a binding vector with exactly two forms")))
   (let [[form cache-call] bindings]
     (when-not (and (seq? cache-call) (seq cache-call))
       (throw (IllegalArgumentException. "if-cached requires a function call as the second binding form")))
     (let [[f & arg-forms] cache-call]
       `(if-let [^memento.mount.IMountPoint mnt# (mount/mount-point ~f)]
          (let [cached# (.ifCached mnt# ~(when arg-forms `(list ~@arg-forms)))]
            (if (identical? cached# base/absent)
              ~else
              (let [~form cached#] ~then)))
          (throw (ex-info (str "Function " ~(pr-str f) " is not a cached function")
                          {:form '~cache-call})))))))
