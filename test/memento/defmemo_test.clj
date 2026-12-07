(ns memento.defmemo-test
  (:require [clojure.test :refer :all]
            [memento.core :as m]
            [memento.config :as mc]
            [memento.mount :as mount])
  (:import (memento.mount Cached)))

(def inf {mc/type mc/caffeine})

(defn- eval-in-temp-ns
  "Evaluates forms in a fresh namespace (with m and mc aliases) using the given
  compiler options, returns the last result. The namespace is removed afterwards, so
  vars with cache meta don't leak into other tests (e.g. ns-scan)."
  [compiler-options & forms]
  (let [ns-sym (gensym "memento.defmemo-test")]
    (try
      (binding [*ns* (create-ns ns-sym)
                *compiler-options* (merge *compiler-options* compiler-options)]
        (refer-clojure)
        (alias 'm 'memento.core)
        (alias 'mc 'memento.config)
        (reduce (fn [_ form] (eval form)) nil forms))
      (finally (remove-ns ns-sym)))))

(defn segment-id [f] (-> ^Cached f .getMp .segment .getId))

(deftest defmemo-test
  (testing "preserves defn metadata, evaluates root config once, binds memoized fn with var id"
    (let [[var-meta evals var-name id results]
          (eval-in-temp-ns
            {}
            '(def evals (atom 0))
            '(m/defmemo f
               "Docstring."
               {mc/type (do (swap! evals inc) mc/caffeine)
                mc/tags [:t]
                :custom :value}
               (^String [^Long x] (str x))
               ([x y] (str x y)))
            `[(meta (var ~'f)) @~'evals (str (var ~'f)) (segment-id ~'f)
              [(m/memoized? ~'f) (m/tags ~'f) (~'f 1) (~'f 1 2)]])
          [arity-1] (:arglists var-meta)]
      (is (= {:doc "Docstring."
              :custom :value
              :arglists '([x] [x y])
              mc/type mc/caffeine
              mc/tags [:t]
              :return-tag 'java.lang.String
              :arg-tag 'Long
              :evals 1
              :id var-name
              :results [true [:t] "1" "12"]}
             (-> (select-keys var-meta [:doc :custom :arglists mc/type mc/tags])
                 (assoc :return-tag (:tag (meta arity-1))
                        :arg-tag (:tag (meta (first arity-1)))
                        :evals evals
                        :id id
                        :results results))))))
  (testing "supports mc/cache as an ICache instance (including with mc/ttl/mc/fade) or cache-only config map"
    (let [result (eval-in-temp-ns
                   {}
                   '(def calls (atom 0))
                   '(def shared (m/create {mc/type mc/caffeine}))
                   '(m/defmemo f-shared
                      {mc/tags [:shared]
                       mc/ttl [5 :m]
                       mc/cache shared}
                      [x]
                      (swap! calls inc)
                      x)
                   '(m/defmemo f-cache-map
                      {mc/tags [:mapped]
                       mc/key-fn rest
                       mc/cache {mc/type mc/caffeine
                                 mc/key-fn #(mapv inc %)}}
                      [_ignored x]
                      (swap! calls inc)
                      x)
                   '[(f-shared 1) (f-shared 1)
                     (identical? shared (m/active-cache f-shared))
                     (m/tags f-shared)
                     (-> ^memento.mount.Cached f-shared .getMp .segment .getConf mc/ttl)
                     (f-cache-map :a 10) (f-cache-map :b 10)
                     (m/as-map f-cache-map)
                     @calls])]
      (is (= [1 1 true [:shared] [5 :m] 10 10 {[11] 10} 2]
             result))))
  (testing "primitive hints are rejected at macro expansion time, even when :arglists is overridden"
    (are [form] (re-find #"primitive type hints"
                         (try (macroexpand-1 form) ""
                              (catch Exception e (ex-message (ex-cause e)))))
      '(memento.core/defmemo f [^long x] x)
      '(memento.core/defmemo f ^double [x] x)
      '(memento.core/defmemo f ([x] x) ([x ^double y] y))
      '(memento.core/defmemo ^long f [x] x)
      '(memento.core/defmemo f {:arglists '([x])} [^long x] x))))

(deftest defmemo-legacy-metadata-test
  (is (= [[:combined] :seeded {[1] :seeded}
          [:separate] {[2] :loaded}
          [:root] :nested-id]
         (eval-in-temp-ns
           {}
           '(m/defmemo combined
              {mc/cache {mc/type mc/caffeine mc/tags [:combined]
                         mc/seed {[0] :seeded} mc/key-fn #(mapv inc %)}}
              [x] :loaded)
           '(m/defmemo separate
              {mc/cache {mc/type mc/caffeine mc/key-fn #(mapv inc %)}
               mc/mount [:separate]}
              [x] :loaded)
           '(m/defmemo mixed
              {mc/type mc/caffeine :memento.core/mount {mc/id :nested-id mc/tags [:legacy]}
               mc/tags [:root]}
              [x] x)
           '[(m/tags combined) (combined 0) (m/as-map combined)
             (m/tags separate) (do (separate 1) (m/as-map separate))
             (m/tags mixed) (-> ^memento.mount.Cached mixed .getMp .segment .getId)]))))

(deftest shared-backend-conf-test
  (let [custom-setting ::custom-shared-setting
        cache (m/create inf)]
    (derive custom-setting mount/shared-conf)
    (is (= [{custom-setting :mount}
            {mc/type mc/caffeine custom-setting :cache}]
           (mount/meta-confs
             {mc/type mc/caffeine
              custom-setting :mount
              mc/cache {mc/type mc/caffeine
                        custom-setting :cache}})))
    (is (= [{custom-setting :mount} cache]
           (mount/meta-confs {custom-setting :mount mc/cache cache})))))

(deftest defmemo-mount-id-test
  (are [extra-meta expected-id]
    (let [[var-name id] (eval-in-temp-ns
                          {}
                          `(m/defmemo ~'f ~(merge inf extra-meta) [~'x] ~'x)
                          `[(str (var ~'f)) (segment-id ~'f)])]
      (= (or expected-id var-name) id))
    {} nil
    {mc/tags [:tag-a]} nil
    {mc/tags :tag-a} nil
    {mc/id :custom} :custom))

(deftest defmemo-direct-linking-test
  (testing "callers and recursive calls hit the cache with direct linking"
    (is (= [15 21 21 7 true]
           (eval-in-temp-ns
             {:direct-linking true}
             '(def calls (atom 0))
             '(m/defmemo f {mc/type mc/caffeine} [n]
                (swap! calls inc)
                (if (zero? n) 0 (+ n (f (dec n)))))
              '(defn g [n] (f n))
              '[(g 5) (g 6) (g 6) @calls (m/memoized? f)])))))

(deftest defmemo-installs-only-the-memoized-var-root-test
  (is (= [[[:previous true :seeded]] :seeded 0]
         (eval-in-temp-ns
           {}
           '(def calls (atom 0))
           '(def changes (atom []))
           '(def previous (constantly :previous))
           '(def f previous)
           '(add-watch #'f ::root-change
                       (fn [_ _ old-root new-root]
                         (swap! changes conj [(old-root :key) (m/memoized? new-root) (new-root :key)])))
           '(m/defmemo f {mc/type mc/caffeine mc/seed {[:key] :seeded}} [key]
              (swap! calls inc)
              :computed)
           '[@changes (f :key) @calls]))))

(deftest defmemo-names-stack-frames-test
  (let [frame (eval-in-temp-ns
                {}
                '(m/defmemo lookup-user {mc/type mc/caffeine} []
                   (throw (ex-info "No user" {})))
                '(try
                   (lookup-user)
                   (catch clojure.lang.ExceptionInfo ex
                     (.getClassName ^StackTraceElement (first (.getStackTrace ex))))))]
    (is (re-find #"\$lookup_user__" frame))))
