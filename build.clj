(ns build
  (:refer-clojure :exclude [test])
  (:require [clojure.java.io :as io]
            [clojure.tools.build.api :as b]
            [org.corfield.build :as bb]))

(def lib 'org.clojars.roklenarcic/memento)
(def version (format "3.1.%s" (b/git-count-revs nil)))
(def java-src-dir "java")

(defn add-defaults [opts]
  (assoc opts :lib lib :version version))

(defn compile-java [{:keys [basis class-dir target] :as opts}]
  (-> opts
      add-defaults
      (assoc :javac-opts ["--release" "11"]
             :basis     (bb/default-basis basis)
             :src-dirs [java-src-dir]
             :class-dir (bb/default-class-dir class-dir target))
      b/javac)
  opts)

(defn test "Recompile Java sources from scratch and run the tests."
  [{:keys [class-dir target] :as opts}]
  (doseq [^java.io.File file (file-seq (io/file (bb/default-class-dir class-dir target) "memento"))
          :when (and (.isFile file) (.endsWith (.getName file) ".class"))]
    (io/delete-file file))
  (compile-java opts)
  (bb/run-tests opts))

(defn ci "Run the CI pipeline of tests (and build the JAR)." [opts]
  (-> opts
      add-defaults
      (test)
      (bb/clean)
      compile-java
      (bb/jar)))

(defn install "Install the JAR locally." [opts]
  (-> opts
      add-defaults
      (bb/install)))

(defn deploy "Deploy the JAR to Clojars." [opts]
  (-> opts
      add-defaults
      (assoc :sign-releases? true)
      (bb/deploy)))
