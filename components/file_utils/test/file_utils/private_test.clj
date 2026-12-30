(ns file-utils.private-test
  (:require [clojure.java.io      :as io]
            [clojure.test         :refer [deftest is]]
            [file-utils.interface :refer [ensure-private-dir! owner-only!
                                          posix-mode private-temp-file!]])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- temp-dir []
  (.toFile (Files/createTempDirectory "file-utils-private-test" (make-array FileAttribute 0))))

(deftest private-temp-files-are-owner-only-test
  (let [f (private-temp-file! "private-test" ".tmp")
        g (private-temp-file! (temp-dir) "private-test" ".tmp")]
    (try
      (is (= "rw-------" (posix-mode f)))
      (is (= "rw-------" (posix-mode g)))
      (finally (.delete f) (.delete g)))))

(deftest ensure-private-dir-tightens-a-loose-dir-test
  (let [dir (io/file (temp-dir) "a" "b")]
    (.mkdirs dir)
    (.setReadable dir true false)
    (is (= dir (ensure-private-dir! dir)))
    (is (= "rwx------" (posix-mode dir)))))

(deftest owner-only-test
  (let [f (io/file (temp-dir) "loose")]
    (spit f "x")
    (.setReadable f true false)
    (owner-only! f)
    (is (= "rw-------" (posix-mode f)))))
