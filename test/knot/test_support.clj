(ns knot.test-support
  "Helpers shared by the test namespaces."
  (:require [babashka.fs :as fs]))

(defmacro with-tmp
  "Bind `bind` to a fresh temp dir path for `body`, deleting the dir after."
  [bind & body]
  `(let [tmp# (str (fs/create-temp-dir))
         ~bind tmp#]
     (try ~@body
          (finally (fs/delete-tree tmp#)))))
