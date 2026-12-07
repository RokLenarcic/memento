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

(defn legacy
  {mc/cache {mc/type mc/caffeine mc/tags [:legacy]}}
  [] 1)

(deftest test-ns-scan
  (testing "attaches caches to vars with mc/tags, mc/type, or mc/cache"
    (is (= {:vars #{#'x #'y #'z #'legacy}
            :memoized [true true true true]
            :z-shared true
            :legacy-tags [:legacy]}
           {:vars (set (ns-scan/attach-caches))
            :memoized (mapv m/memoized? [x y z legacy])
            :z-shared (identical? shared-cache (m/active-cache z))
            :legacy-tags (m/tags legacy)})))
   (testing "attaches a new cache on rescan"
     (let [temp x
           _ (ns-scan/attach-caches)]
       (is (not= x temp)))))

(defn- primitive-arg [^long x] x)
(defn- primitive-return ^double [x] (double x))
(defn- ^long primitive-var-tag [x] x)
(defn- primitive-hidden {:arglists '([x])} [^long x] x)

(deftest rejects-primitive-var-bindings-test
  (let [cache (m/create {mc/type mc/caffeine})]
    (doseq [v [#'primitive-arg #'primitive-return #'primitive-var-tag #'primitive-hidden]]
      (testing (str v)
        (let [original @v]
          (are [operation] (thrown-with-msg? IllegalArgumentException #"primitive type hints" operation)
            (m/bind v {} cache)
            (m/memo v {mc/type mc/caffeine}))
          (is (identical? original @v))))))
  (testing "namespace scanning rejects a configured primitive Var"
    (let [ns-sym (gensym "memento.ns-scan-primitive")
          original primitive-hidden]
      (try
        (let [v (intern (create-ns ns-sym) 'configured original)]
          (alter-meta! v assoc mc/type mc/caffeine)
          (with-redefs [ns-scan/vars (constantly [v])]
            (is (thrown-with-msg? IllegalArgumentException #"configured: primitive type hints"
                                  (ns-scan/attach-caches))))
          (is (identical? original @v)))
        (finally (remove-ns ns-sym))))))
