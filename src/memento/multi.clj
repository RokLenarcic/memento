(ns memento.multi
  {:author "Rok Lenarčič"}
  (:require [memento.base :as b])
  (:import (memento.multi MultiCache MultiCache$Strategy)))

(defn- create-multi-cache [conf strategy]
  (MultiCache. (b/base-create-cache (::cache conf))
               (b/base-create-cache (::upstream conf))
               conf
               strategy))

(defmethod b/new-cache :memento.core/daisy [conf]
  (create-multi-cache conf MultiCache$Strategy/DAISY))

(defmethod b/new-cache :memento.core/tiered [conf]
  (create-multi-cache conf MultiCache$Strategy/TIERED))

(defmethod b/new-cache :memento.core/consulting [conf]
  (create-multi-cache conf MultiCache$Strategy/CONSULTING))

(defn delegate [^MultiCache multi-cache]
  (.getDelegate multi-cache))

(defn upstream [^MultiCache multi-cache]
  (.getUpstream multi-cache))
