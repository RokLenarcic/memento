(ns memento.config
  "Memoization library config.

  Contains global settings that manipulate the cache mechanisms.
  See doc strings.

  Contains conf settings as vars.

  Also contains documented definitions of standard options of cache config."
  {:author "Rok Lenarčič"}
  (:refer-clojure :exclude [type])
  (:import (java.util.concurrent TimeUnit)))

(def ^:redef enabled?
  "If false, then all cache attach operations create a cache that does no
  caching (changing this value doesn't affect caches already created).

  Initially has the value of java property `memento.enabled` (defaulting to true)."
  (Boolean/valueOf (System/getProperty "memento.enabled" "true")))

(def ^:redef reload-guards?
  "If true, then whenever a function cached with tags is garbage collected (e.g. after a namespace reload in REPL),
  a cleanup is done of global tags map. Can be turned off if you don't intend to reload namespaces or do other
  actions that would GC cached function instances.

  Initially has the value of java property `memento.reloadable` (defaulting to true)."
  (Boolean/valueOf (System/getProperty "memento.reloadable" "true")))

(def ^:dynamic *default-type* "Default cache type." :memento.core/none)

(def type
  "Cache setting, type of cache or region that will be instantiated, a keyword.

   The library has three built-ins:
   - memento.core/none
   - memento.core/caffeine
   - memento.core/lite

  If not specified the caches created default to *default-type*."
  :memento.core/type)

(def bind-mode
  "Function bind setting, defaults to :new. It governs what the bind will do if you try to bind
  a cache to a function that is already cached, e.g. what happens when memo is called multiple times
  on same Var. Options are:
  - :keep, keeps old cache binding
  - :new, keeps the new cache binding
  - :stack, wraps the older cached function as-is. The new binding caches the value that
    function returns; the older binding's do-not-cache and secondary IDs do not carry over."
  :memento.core/bind-mode)

(def key-fn
  "Cache and function bind setting, a function to be used to calculate the cache key (fn [f-args] key).

  Cache key affects what is considered the 'same' argument list for a function and it will affect caching in that manner.

  If both function bind and cache have this setting, then function bind key-fn is applied first.

  It's a function of 1 argument, the seq of function arguments. If not provided it defaults to identity."
  :memento.core/key-fn)

(def key-fn*
  "Function bind setting, works same as key-fn but the function will be called with arguments of the
  cached call, e.g. (fn [arg1 arg2 arg3] key) rather than a seq of arguments. If both key-fn and key-fn* are provided, key-fn is used."
  :memento.core/key-fn*)

(def ret-fn
  "Cache and function bind setting, a function that is run to process the return of the function, before it's memoized,
   (fn [fn-args ret-value] transformed-value).

  It can provide some generic transformation facility, but more importantly, it can wrap specific return
   values in a 'do-not-cache' object, that prevents caching or wrap with secondary IDs.

   A cache-level ret-fn on a Caffeine-backed cache receives the unwrapped value.
   Existing secondary IDs and do-not-cache annotations carry over to the transformed value."
  :memento.core/ret-fn)

(def evt-fn
  "Function bind setting, a function that is invoked when any event is fired at the function.

   (fn [mnt-point event] void)

   Useful for pushing data into the related cache. The mnt-point parameter implements
   memento.mount.IMountPoint, so you can invoke memo-add! and similar functions on it.
   The event can be any data. Choose a format that lets handlers distinguish event types."
  :memento.core/evt-fn)

(def seed
  "Function bind setting, a map of cache keys to values that will be preloaded when cache is bound."
  :memento.core/seed)

(def caffeine
  "Cache setting value, type name of Caffeine cache implementation"
  :memento.core/caffeine)

(def lite
  "Cache setting value, type name of the Caffeine implementation without secondary-index support."
  :memento.core/lite)

(def none
  "Cache setting value, type name of noop cache implementation"
  :memento.core/none)

(def initial-capacity
  "Cache setting, supported by: caffeine, an int.

  Sets the minimum total size for the internal hash tables. Providing a large enough estimate
  at construction time avoids the need for expensive resizing operations later,
  but setting this value unnecessarily high wastes memory."
  :memento.core/initial-capacity)

(def size<
  "Cache setting, supported by: caffeine, a long.

  Specifies the maximum number of entries the cache may contain. Some implementations might evict entries
  even before the number of entries reaches the limit."
  :memento.core/size<)

(def ttl
  "Cache setting. Also a mount setting for backends that support mount-level expiry, such as Memento Redis.
   Caffeine uses the cache configuration, even with variable expiry enabled.

  Specifies that each entry should be automatically removed from the cache once a duration
  has elapsed after the entry's creation, or the most recent replacement of its value via a put.

  Duration is specified by a number (of seconds) or a vector of a number and unit keyword.
  So ttl of 10 or [10 :s] is the same. See 'timeunits' var."
  :memento.core/ttl)

(def fade
  "Cache setting. Also a mount setting for backends that support mount-level expiry, such as Memento Redis.
   Caffeine uses the cache configuration, even with variable expiry enabled.

  Specifies that each entry should be automatically removed from the cache once a fixed duration
  has elapsed after the entry's creation, the most recent replacement of its value, or its last access.
  Access time is reset by all cache read and write operations.

  Duration is specified by a number (of seconds) or a vector of a number and unit keyword.
  So fade of 10 or [10 :s] is the same. See 'timeunits' var."
  :memento.core/fade)

(def tags
  "Function bind setting.

  List of tags for this memoized bind."
  :memento.core/tags)

(def id
  "Function bind setting.

  Id of the function bind. If you're memoizing a Var, this defaults to stringified var name,
  otherwise the ID is the function itself.

  This is useful to specify when you're using Cache implementation that stores data outside JVM,
  as they often need a name for each function's cache."
  :memento.core/id)

(def timeunits
  "Timeunits keywords, corresponds with Durations class."
  {:ns TimeUnit/NANOSECONDS
   :us TimeUnit/MICROSECONDS
   :ms TimeUnit/MILLISECONDS
   :s TimeUnit/SECONDS
   :m TimeUnit/MINUTES
   :h TimeUnit/HOURS
   :d TimeUnit/DAYS})

(def cache
  "Metadata key for passing an ICache instance or a configuration map to defmemo,
   1-arg memo, or ns-scan. When root Memento settings or an explicit mount are
   supplied, the map configures only the cache. Otherwise the legacy combined
   configuration (mount and cache settings, or a tag shorthand) is accepted."
  :memento.core/cache)

(def ^:deprecated mount
  "Deprecated metadata key for mount settings. Use root metadata settings instead.
   Accepts a map, a single tag, or a vector of tags. Root mount settings override
   any matching keys here."
  :memento.core/mount)

(def ret-ex-fn
  "Cache and function bind setting, a function that is run to process the throwable thrown by the function,
   (fn [fn-args throwable] throwable)."
  :memento.core/ret-ex-fn)
