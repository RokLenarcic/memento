(ns build
  (:refer-clojure :exclude [test])
  (:require [clojure.java.io :as io]
            [clojure.pprint :as pprint]
            [clojure.string :as str]
            [clojure.tools.build.api :as b]
            [clojure.xml :as xml]
            [org.corfield.build :as bb])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)
           (javax.xml.parsers SAXParserFactory)
           (org.xml.sax.helpers DefaultHandler)))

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

(defn- recompile-java [{:keys [class-dir target] :as opts}]
  (doseq [^java.io.File file (file-seq (io/file (bb/default-class-dir class-dir target) "memento"))
          :when (and (.isFile file) (.endsWith (.getName file) ".class"))]
    (io/delete-file file))
  (compile-java opts))

(defn test "Recompile Java sources from scratch and run the tests." [opts]
  (bb/run-tests (recompile-java opts)))

(def ^:private coverage-dir "target/coverage")

(defn- java-coverage-row [class-name node]
  (into {"Class" class-name}
        (for [{:keys [tag attrs]} (:content node)
              :when (= tag :counter)
              :let [{:keys [type missed covered]} attrs
                    covered (Long/parseLong covered)
                    total (+ covered (Long/parseLong missed))]]
          [type (format "%.2f%%" (/ (* 100.0 covered) total))])))

(defn- print-java-coverage [report-file]
  ;; Use JaCoCo's aggregate counters so overlapping lines in nested classes
  ;; are counted the same way as in the HTML report.
  (let [report (xml/parse report-file
                         (fn [^java.io.File file ^DefaultHandler handler]
                           (let [factory (SAXParserFactory/newInstance)]
                             (.setFeature factory "http://apache.org/xml/features/nonvalidating/load-external-dtd" false)
                             (.parse (.newSAXParser factory) file handler))))
        classes (for [package (:content report)
                      :when (= :package (:tag package))
                      class (:content package)
                      :when (= :class (:tag class))]
                  (java-coverage-row (str/replace (get-in class [:attrs :name]) "/" ".") class))]
    (pprint/print-table ["Class" "LINE" "BRANCH" "INSTRUCTION" "METHOD"]
                        (concat (sort-by #(get % "Class") classes)
                                [(java-coverage-row "ALL CLASSES" report)]))))

(defn- report-java-coverage []
  (.mkdirs (io/file coverage-dir))
  (let [basis (b/create-basis {:aliases [:coverage]})
        agent-jar (first (get-in basis [:libs 'org.jacoco/org.jacoco.agent$runtime :paths]))
        cli-jar (first (get-in basis [:libs 'org.jacoco/org.jacoco.cli$nodeps :paths]))
        output-dir (str (io/file coverage-dir "java"))
        class-dir (io/file (bb/default-class-dir) "memento")
        work-dir (.toFile (Files/createTempDirectory (.toPath (io/file coverage-dir))
                                                    "jacoco-" (make-array FileAttribute 0)))
        exec-file (io/file work-dir "jacoco.exec")
        report-file (io/file work-dir "jacoco.xml")]
    (try
      (b/delete {:path output-dir})
      (bb/run-tests {:jvm-opts [(str "-javaagent:" agent-jar "=destfile=" exec-file
                                     ",append=false,includes=memento.*")]})
      (let [{:keys [exit]} (b/process {:command-args ["java" "-jar" cli-jar "report" (str exec-file)
                                                     "--classfiles" (str class-dir)
                                                     "--sourcefiles" java-src-dir
                                                     "--name" "Memento Java coverage"
                                                     "--html" output-dir
                                                     "--xml" (str report-file)]})]
        (when-not (zero? exit)
          (throw (ex-info "JaCoCo report generation failed" {:exit exit}))))
      (print-java-coverage report-file)
      (println "Java coverage report:" (str (io/file output-dir "index.html")))
      (finally
        (b/delete {:path (str work-dir)})))))

(defn- report-clojure-coverage []
  (let [output-dir (str (io/file coverage-dir "clojure"))]
    (b/delete {:path output-dir})
    (bb/run-task {:main-args ["-m" "cloverage.coverage" "-p" "src" "-s" "test"
                              "-o" output-dir "--no-colorize"]}
                 [:test :coverage])))

(defn coverage-java "Run the tests with JaCoCo and report Java coverage." [_]
  (recompile-java {})
  (report-java-coverage))

(defn coverage-clj "Run the tests with Cloverage and report Clojure coverage." [_]
  (recompile-java {})
  (report-clojure-coverage))

(defn coverage "Recompile Java and report Java and Clojure test coverage." [_]
  (recompile-java {})
  (report-java-coverage)
  (report-clojure-coverage))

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
