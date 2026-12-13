(ns memento.test-support
  (:import (java.lang Thread$State)
           (memento.caffeine SpecialPromise)))

(defn call-in-background [f]
  (let [thread (promise)]
    [thread (future (deliver thread (Thread/currentThread)) (f))]))

(defn- in-method? [^Thread thread class-name method]
  (some (fn [^StackTraceElement frame]
          (and (= class-name (.getClassName frame))
               (= method (.getMethodName frame))))
        (.getStackTrace thread)))

(defn await-parked [thread-promise ^Class owner method state]
  (let [^Thread thread (deref thread-promise 5000 nil)
        class-name (.getName owner)
        deadline (+ (System/nanoTime) 5000000000)]
    (when thread
      (loop []
        (cond
          (and (= state (.getState thread)) (in-method? thread class-name method)) true
          (< (System/nanoTime) deadline) (do (Thread/sleep 1) (recur))
          :else false)))))

(defn await-load [thread]
  (await-parked thread SpecialPromise "await" Thread$State/WAITING))
