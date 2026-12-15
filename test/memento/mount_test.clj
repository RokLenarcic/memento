(ns memento.mount-test
  (:require [memento.mount :as m]
            [memento.base :as b]
            [memento.config :as mc]
            [memento.core :as core]
            [clojure.test :refer :all])
  (:import (clojure.lang IFn MultiFn)
           (memento.base Segment)
           (memento.mount Cached IMountPoint TagsUnloader)))

(deftest cache-tags-test
  (testing "Add tags"
    (is (= #:memento.mount-test{:a #{1} :b #{1} :c #{1}}
           (m/assoc-cache-tags {} [::a ::b ::c] 1)))
    (is (= #:memento.mount-test{:a #{2 3 4} :b #{2} :c #{2 3 4} :d #{2}}
           (-> {}
               (m/assoc-cache-tags [::a ::b ::c] 2)
               (m/assoc-cache-tags [::a ::c] 3)
               (m/assoc-cache-tags [::a ::c] 4)
               (m/assoc-cache-tags [::a ::c ::d] 2)))))
  (testing "Remove tags"
    (is (= #:memento.mount-test{:a #{3 4} :c #{3 4}}
           (-> {}
               (m/assoc-cache-tags [::a ::b ::c] 2)
               (m/assoc-cache-tags [::a ::c] 3)
               (m/assoc-cache-tags [::a ::c] 4)
               (m/assoc-cache-tags [::a ::c ::d] 2)
               (m/dissoc-cache-tags 2))))))

(deftest reify-mount-conf-test
  (are [input expected] (= expected (m/reify-mount-conf input))
    {:a 1 :B 3} {:a 1 :B 3}
    nil {}
    1 {:memento.core/tags [1]}
    [1 2 3] {:memento.core/tags [1 2 3]}))

(deftest update-scoped-caches-test
  (let [tag ::scoped-helper-tag
        c1 (core/create {mc/type mc/caffeine})
        c2 (core/create {mc/type mc/caffeine})
        c3 (core/create {mc/type mc/caffeine})
        mp (m/create-mount inc c1 {mc/tags [tag]})]
    (try
      (let [outer (m/update-scoped-caches nil tag (fn [cur]
                                                    (is (identical? c1 cur))
                                                    c2))
            inner (m/update-scoped-caches outer tag (fn [cur]
                                                      (is (identical? c2 cur))
                                                      c3))]
        (is (= {:outer-cache true :inner-cache true}
               {:outer-cache (identical? c2 (get outer mp))
                :inner-cache (identical? c3 (get inner mp))})))
      (finally
        (.run (TagsUnloader. mp))))))

(deftest split-conf-test
  (are [conf expected] (= expected (m/split-conf conf))
    {mc/tags [:a] mc/type mc/caffeine} [{mc/tags [:a]} {mc/type mc/caffeine}]
    {mc/bind-mode :keep mc/type mc/caffeine} [{mc/bind-mode :keep} {mc/type mc/caffeine}]
    {mc/ttl 10 mc/size< 5} [{mc/ttl 10} {mc/ttl 10 mc/size< 5}]
    {mc/fade 10} [{mc/fade 10} {mc/fade 10}]
    :tag [:tag {}]
    nil [nil {}]))

(deftest meta-confs-test
  (let [c (core/create {mc/type mc/caffeine})]
    (are [meta-map expected] (= expected (m/meta-confs meta-map))
      {:doc "hi" :private true mc/tags [:a] mc/size< 5 mc/type mc/caffeine}
      [{mc/tags [:a]} {mc/size< 5 mc/type mc/caffeine}]

      {mc/tags [:a] mc/key-fn rest mc/cache {mc/type mc/caffeine mc/key-fn first}}
      [{mc/tags [:a] mc/key-fn rest} {mc/type mc/caffeine mc/key-fn first}]

      {mc/tags [:a] mc/ttl 5 mc/cache {mc/type mc/caffeine mc/ttl 60 mc/size< 10}}
      [{mc/tags [:a] mc/ttl 5} {mc/type mc/caffeine mc/ttl 5 mc/size< 10}]

      {mc/tags [:a] mc/cache c}
      [{mc/tags [:a]} c]

      {mc/tags [:a] mc/ttl 5 mc/fade 10 mc/cache c}
      [{mc/tags [:a] mc/ttl 5 mc/fade 10} c]

      {:doc "legacy" mc/cache {mc/tags [:legacy] mc/key-fn first mc/size< 5 mc/ttl 10}}
      [{mc/tags [:legacy] mc/key-fn first mc/ttl 10} {mc/size< 5 mc/ttl 10}]

      {mc/cache [:legacy :request]}
      [{mc/tags [:legacy :request]} {}]

      {mc/cache :legacy}
      [{mc/tags [:legacy]} {}]

      {mc/cache c}
      [{} c]

      {mc/cache {mc/key-fn first} mc/mount :legacy}
      [{mc/tags [:legacy]} {mc/key-fn first}]

      {mc/cache {mc/key-fn first} mc/mount {}}
      [{} {mc/key-fn first}]

      {mc/cache {mc/key-fn first mc/size< 20}
       mc/mount {mc/id :legacy mc/tags [:legacy]}
       mc/tags nil mc/size< 10}
      [{mc/id :legacy mc/tags nil} {mc/key-fn first mc/size< 10}]

      {:doc "plain"}
      [{} {}]

      {}
      [{} {}])
    (are [metadata message]
      (thrown-with-msg? clojure.lang.ExceptionInfo message (m/meta-confs metadata))
      {mc/cache c mc/size< 5}                    #"Cannot combine an ICache"
      {mc/cache :legacy mc/tags [:root]}         #"must be an ICache"
      {mc/cache {mc/tags [:legacy]} mc/type nil}  #"Move mount-only settings.*:memento.core/tags"
      {mc/cache {mc/bind-mode :keep} mc/ttl 5}   #"Move mount-only settings.*:memento.core/bind-mode"
      {mc/cache {mc/mount :legacy} mc/tags []}   #"Move mount-only settings.*:memento.core/mount")))

(deftest prim-hinted?-test
  (are [var-meta expected] (= expected (m/prim-hinted? var-meta))
    {:arglists '([x] [x y])} false
    {:arglists '(quote ([^String x] [x ^Long y]))} false
    {:arglists '(quote ([^long x]))} true
    {:arglists '(quote ([x] ^double [x y]))} true
    {:arglists '([x {:keys [^long y]}])} false
    {:tag 'long :arglists '([x])} true)
  (is (true? (m/prim-hinted? {:arglists '([x])} '(fn ([^long x] x)))))
  (is (false? (m/prim-hinted? {:arglists '([x])} '(fn ([^String x] x))))))

(defn test-fn [x] nil)
(def test-fn-saved test-fn)

(deftest id-test
  (let [x inc]
    (are [expected-id fn-or-var conf]
      (= expected-id (-> (m/bind fn-or-var conf b/no-cache) .getMp .segment .getId))
      test-fn-saved test-fn {}
      test-fn-saved test-fn :a
      "#'memento.mount-test/test-fn" #'test-fn {}
      :x #'test-fn {mc/id :x}
      :x test-fn {mc/id :x})))

(def a (atom 0))

(defn add-prefix
  [x]
  (swap! a inc)
  (str "prefix-" x))

(defn add-suffix
  [x]
  (swap! a + 10)
  (str (add-prefix x) "-suffix"))

(core/memo #'add-prefix {mc/tags [:test]})
(core/memo #'add-suffix {mc/tags [:test]})

(defn fib
  [x]
  (if (<= x 1) 1 (+ (fib (dec x)) (fib (dec (dec x))))))

(core/memo #'fib {mc/tags [:test]})

(deftest recursive-call-test
  (testing "Call same cache recursively."
    (let [_ (reset! a 0)
          c (core/create {mc/type mc/caffeine})]
      (is (= "prefix-A-suffix"
             (core/with-caches
               :test (constantly c)
               (add-suffix "A")
               (add-suffix "A")
               (add-suffix "A"))))
      (is (= @a 11))))
  (testing "Call same cache function recursively."
    (let [c (core/create {mc/type mc/caffeine
                          mc/initial-capacity 4})]
      (core/with-caches
        :test (constantly c)
        (is (= 10946 (fib 20)))))))

(defmulti odd-even (fn [x] (odd? x)))
(defonce orig-multi-fn odd-even)

(core/memo #'odd-even {mc/type mc/caffeine})

(deftest bind-mode-and-mount-edge-cases-test
  (testing "mc/bind-mode :keep, :new, and :stack work with 2-arg memo"
    (let [calls (atom 0)
          base-fn (fn [x] (swap! calls inc) (inc x))
          f1 (core/memo base-fn {mc/type mc/caffeine mc/seed {[10] :original}})
          f-keep (core/memo f1 {mc/type mc/caffeine mc/bind-mode :keep mc/seed {[10] :overwritten [11] :extra}})
          f-new (core/memo f1 {mc/type mc/caffeine mc/bind-mode :new})
          f-stack (core/memo f1 {mc/type mc/caffeine mc/bind-mode :stack})]
      (f-stack 1)
      (core/memo-clear! f-stack)
      ;; Clearing outer stacked cache still hits inner f1 cache
      (let [after-outer-clear (f-stack 1)]
        (is (= {:kept true
                :keep-seed-untouched [:original :missing]
                :replaced true
                :stack-unwrap true
                :after-outer-clear 2
                :calls 1}
               {:kept (identical? f1 f-keep)
                :keep-seed-untouched [(f-keep 10) (core/if-cached [v (f-keep 11)] v :missing)]
                :replaced (and (not (identical? f1 f-new))
                               (identical? base-fn (core/memo-unwrap f-new)))
                :stack-unwrap (identical? base-fn (core/memo-unwrap f-stack))
                :after-outer-clear after-outer-clear
                :calls @calls})))))
  (testing "empty tags, nil id, and nil seed are handled safely"
    (let [f (core/memo inc {mc/type mc/caffeine mc/tags [] mc/id nil mc/seed nil})]
      (is (= {:result 2
              :tags []
              :untagged true}
             {:result (f 1)
              :tags (core/tags f)
              :untagged (instance? memento.mount.UntaggedMountPoint (.getMp ^memento.mount.Cached f))})))))

(deftest segment-equals-hashcode-test
  (let [s1 (Segment. inc identity :seg {})
        s2 (.withFn s1 dec)
        s-null-id (Segment. inc identity nil {})
        s-int (Segment. inc identity (int 1) {})
        s-long (Segment. inc identity (long 1) {})]
    (is (= {:eq true
            :hash-eq true
            :null-id-eq true
            :equiv-id true
            :equiv-hash true}
           {:eq (.equals s1 s2)
            :hash-eq (= (.hashCode s1) (.hashCode s2))
            :null-id-eq (.equals s-null-id (.withFn s-null-id dec))
            :equiv-id (.equals s-int s-long)
             :equiv-hash (= (.hashCode s-int) (.hashCode s-long))}))
    (is (.equals s1 s1))
    (are [other] (not (.equals s1 other))
      nil
      :seg
      (Segment. inc vec :seg {})
      (Segment. inc identity :other {}))))

(deftest with-caches-preserves-newly-created-unrelated-tagged-fn-test
  (let [calls (atom 0)
        f-scope (core/memo identity {mc/tags [::scope-a] mc/type mc/caffeine})]
    (core/with-caches ::scope-a (constantly (core/create {mc/type mc/caffeine}))
      (let [f-late (core/memo (fn [x] (swap! calls inc) (* x 2))
                              {mc/tags [::scope-b] mc/type mc/caffeine})]
        (is (= {:first 10 :second 10 :calls 1 :scope-a-works 1}
               {:first (f-late 5)
                :second (f-late 5)
                :calls @calls
                :scope-a-works (f-scope 1)}))))))

(deftest tagged-mount-point-identity-on-reload-test
  (let [tag ::reload-identity-tag
        shared-evt (fn [_ _] nil)
        cache1 (core/create {mc/type mc/caffeine})
        cache2 (core/create {mc/type mc/caffeine})
        mp1 (m/create-mount inc cache1 {mc/tags [tag] mc/id ::same-id mc/evt-fn shared-evt})
        mp2 (m/create-mount dec cache2 {mc/tags [tag] mc/id ::same-id mc/evt-fn shared-evt})]
    (try
      (.run (TagsUnloader. mp1))
      (is (= {:distinct true
              :mp1-unloaded true
              :mp2-cache-preserved true
              :mp2-tag-preserved #{mp2}}
             {:distinct (not= mp1 mp2)
              :mp1-unloaded (core/none-cache? (m/mounted-cache mp1))
              :mp2-cache-preserved (identical? cache2 (m/mounted-cache mp2))
              :mp2-tag-preserved (get @m/tags tag)}))
      (finally
        (.run (TagsUnloader. mp2))))))

(deftest multi-method-test
  (let [access-count (atom 0)]
    (testing "Allows multimethod utilites"
      (defmethod odd-even true [x]
        (swap! access-count inc)
        (println x " is odd"))
      (remove-all-methods odd-even)
      (defmethod odd-even false [x]
        (swap! access-count inc)
        (str x " is even"))
      (is (thrown? Exception (odd-even 1)))
      (is (= ["2 is even" true nil]
             [(odd-even 2) (some? (get-method odd-even false)) (get-method odd-even true)])))
    (testing "Is cached"
      (is (= {:results ["2 is even" "2 is even" "2 is even"]
              :calls 1 :original orig-multi-fn :memoized true}
             {:results (mapv odd-even [2 2 2])
              :calls @access-count
              :original (core/memo-unwrap odd-even)
               :memoized (core/memoized? odd-even)})))))

(deftest cached-multifn-method-management-test
  (let [hierarchy (-> (make-hierarchy) (derive ::both ::left) (derive ::both ::right))
        original (doto (MultiFn. "method-management" identity :default (atom hierarchy))
                   (.addMethod ::left (constantly :left))
                   (.addMethod ::right (constantly :right)))
        f (core/memo original {mc/type mc/caffeine})]
    (is (thrown-with-msg? IllegalArgumentException #"Multiple methods" (f ::both)))
    (prefer-method f ::left ::right)
    (is (= [{::left #{::right}} :left] [(prefers f) (f ::both)]))
    (remove-method f ::left)
    (core/memo-clear! f)
    (is (= [#{::right} :right] [(set (keys (methods f))) (f ::both)]))))

(deftest cached-functions-invoke-all-arities-test
  (doseq [multimethod? [false true]]
    (testing (if multimethod? "CachedMultiFn" "CachedFn")
      (let [loads (atom [])
            load-value (fn [& args] (swap! loads conj (vec args)) (vec args))
            original (if multimethod?
                       (doto (MultiFn. "all-arities" (constantly :default) :default (atom (make-hierarchy)))
                         (.addMethod :default load-value))
                       load-value)
            f (core/memo original {mc/type mc/caffeine})]
        (doseq [arity (range 22)]
          (testing (str "arity " arity)
            (let [args (vec (range arity))
                  ;; Compile a direct call; `apply` bypasses the invoke overloads.
                  invoke (eval `(fn [f#] (f# ~@args)))]
              (is (= [args args args] [(invoke f) (invoke f) (apply f args)])))))
        (is (= (mapv #(vec (range %)) (range 22)) @loads))))))

(deftest cached-functions-meta-and-java-interop-test
  (doseq [multimethod? [false true]]
    (testing (if multimethod? "CachedMultiFn" "CachedFn")
      (let [calls (atom 0)
            load-value (fn [] (core/with-sec-id (swap! calls inc) ::interop))
            original (if multimethod?
                       (doto (MultiFn. "interop" (constantly :default) :default (atom (make-hierarchy)))
                         (.addMethod :default load-value))
                       load-value)
            f (core/memo original {mc/type mc/caffeine})
            copy (with-meta f {:label :copy})]
        (.run ^Runnable copy)
        (is (= {nil 1} (core/as-map f)))
        (core/memo-clear! copy)
        (is (= [nil {:label :copy} true true 2 2 2]
               [(meta f) (meta copy) (identical? original (core/memo-unwrap copy))
                (identical? (core/active-cache f) (core/active-cache copy))
                (.call ^java.util.concurrent.Callable f) (copy) @calls]))))))

(deftest empty-argument-sequence-test
  (doseq [multimethod? [false true]
          tagged? [false true]]
    (testing (str (if tagged? "Tagged " "Untagged ") (if multimethod? "multimethod" "function"))
      (let [calls (atom 0)
            load-value (fn [& _] (swap! calls inc))
            original (if multimethod?
                       (doto (MultiFn. "empty-args" (constantly :default) :default (atom (make-hierarchy)))
                         (.addMethod :default load-value))
                       load-value)
            conf (cond-> {mc/type mc/caffeine}
                   tagged? (assoc mc/tags [::empty-args]))
            ^IFn f (core/memo original conf)
            ^IMountPoint mp (.getMp ^Cached f)]
        (is (= [1 1 1 1 {nil 1}]
               [(f) (.applyTo f '()) (.ifCached mp '()) (.cached mp '()) (core/as-map f)]))
        (.invalidate mp '())
        (is (= [true 2 2 3 {nil 2 ['()] 3}]
               [(identical? b/absent (.ifCached mp nil))
                (.applyTo f '()) (f) (f '()) (core/as-map f)]))
        (.invalidate mp '())
        (is (= [4 4 {nil 4 ['()] 3}]
               [(.cached mp '()) (f) (core/as-map f)]))))))

(deftest wrap-fn-test
  (testing "mount-level ret-fn and ret-ex-fn handle 0-arg, multi-arg, and variadic fns"
    (let [f-ret (core/memo (fn [& xs] (vec xs))
                           {mc/type mc/caffeine
                            mc/ret-fn (fn [args res] {:args args :res res})})
          orig-ex (IllegalStateException. "boom")
          mapped-ex (RuntimeException. "mapped")
          f-ex (core/memo (fn [x] (if (= x :throw) (throw orig-ex) x))
                          {mc/type mc/caffeine
                           mc/ret-ex-fn (fn [args ex]
                                          (when (= args '(:throw)) mapped-ex))})
          f-ex-nil (core/memo (fn [_] (throw orig-ex))
                              {mc/type mc/caffeine
                               mc/ret-ex-fn (constantly nil)})
          f-both (core/memo (fn [x] (inc x))
                            {mc/type mc/caffeine
                             mc/ret-fn (fn [_ r] (if (= r 2) (throw orig-ex) (* r 10)))
                             mc/ret-ex-fn (fn [_ _] mapped-ex)})]
      (is (= {:zero {:args nil :res []}
              :two {:args '(1 2) :res [1 2]}
              :ok :ok
              :mapped true
              :nil-fallback true
              :both-ok 30
              :both-ret-throws true}
             {:zero (f-ret)
              :two (f-ret 1 2)
              :ok (f-ex :ok)
              :mapped (identical? mapped-ex (try (f-ex :throw) (catch Throwable t t)))
              :nil-fallback (identical? orig-ex (try (f-ex-nil :x) (catch Throwable t t)))
              :both-ok (f-both 2)
              :both-ret-throws (identical? mapped-ex (try (f-both 1) (catch Throwable t t)))})))
  (testing "mount-level ret-fn receives unwrapped values and preserves EntryMeta annotations"
    (doseq [with-ex? [false true]]
      (let [calls (atom 0)
            extra (when with-ex? {mc/ret-ex-fn (fn [_ e] e)})
            f-no-cache (core/memo (fn []
                                    (core/do-not-cache {:value (swap! calls inc)}))
                                  (merge {mc/type mc/caffeine
                                          mc/ret-fn (fn [_ m] (:value m))}
                                         extra))
            sec-calls (atom 0)
            f-sec (core/memo (fn [id]
                               (core/with-sec-id {:id id :n (swap! sec-calls inc)} [::body id]))
                             (merge {mc/type mc/caffeine
                                     mc/ret-fn (fn [[id] m]
                                                 (core/with-sec-id (:n m) [::ret id]))}
                                    extra))]
        (let [r1 (f-no-cache)
              r2 (f-no-cache)
              no-cache-map (core/as-map f-no-cache)
              s1 (f-sec 1)
              _ (core/memo-clear-sec-id! [::body 1])
              after-body-clear (core/as-map f-sec)
              s2 (f-sec 1)
              _ (core/memo-clear-sec-id! [::ret 1])
              after-ret-clear (core/as-map f-sec)]
          (is (= {:no-cache [1 2 {}]
                  :sec [1 {} 2 {}]}
                 {:no-cache [r1 r2 no-cache-map]
                  :sec [s1 after-body-clear s2 after-ret-clear]}))))))))
