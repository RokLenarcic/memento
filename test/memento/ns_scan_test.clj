(ns memento.ns-scan-test
  (:require [clojure.test :refer :all]
            [memento.config :as mc]
            [memento.core :as m]
            [memento.ns-scan :as ns-scan]))

(def shared-cache (m/create {mc/type mc/caffeine}))

(defn x
  {mc/tags [:x]}
  [] 1)

(defn y
  {mc/size< 1 mc/type mc/caffeine}
  [] 1)

(defn z
  {mc/tags [:z] mc/cache shared-cache}
  [] 1)

(deftest test-ns-scan
  (testing "attaches caches to vars with mc/tags, mc/type, or mc/cache"
    (is (= {:vars #{#'x #'y #'z}
            :memoized [true true true]
            :z-shared true}
           {:vars (set (ns-scan/attach-caches))
            :memoized [(m/memoized? x) (m/memoized? y) (m/memoized? z)]
            :z-shared (identical? shared-cache (m/active-cache z))})))
  (testing "attaches a new cache on rescan"
    (let [temp x
          _ (ns-scan/attach-caches)]
      (is (not= x temp)))))
