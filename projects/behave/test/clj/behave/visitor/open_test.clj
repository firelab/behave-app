(ns behave.visitor.open-test
  "`POST /api/open` in per-visitor mode replaces only the opener's database,
  enforces the size cap, and leaves no upload behind."
  (:require [behave.schema.core          :refer [all-schemas]]
            [behave.visitor.core         :as visitor]
            [behave.visitor.harness      :as h :refer [browser init jwt-claims open!
                                                       read-body sync! tx0 values
                                                       worksheet]]
            [clojure.test                :refer [deftest is testing use-fixtures]]
            [datom-store.visitor.storage :as vs]
            [file-utils.interface        :as file-utils]))

(use-fixtures :each h/fixture)

(def ^:private file-bytes
  (delay (h/bp7-bytes all-schemas (worksheet "ws-file" "From a file" "file note" tx0))))

(defn- no-uploads-left? []
  (empty? (h/files-in "tmp")))

(deftest opening-replaces-only-the-openers-database-test
  (let [a (browser)
        b (browser)]
    (sync! a (worksheet "ws-a" "A before" "A's note" tx0))
    (sync! b (worksheet "ws-b" "B's" "B's note" tx0))
    (let [res (open! a @file-bytes)]
      (is (= 200 (:status res)))
      (is (= #{"From a file"} (values (read-body res) :worksheet/name))))
    (testing "A now has the file's worksheet, and only that"
      (is (= #{"From a file"} (values (init a) :worksheet/name)))
      (is (= #{"file note"} (values (init a) :note/content))))
    (testing "B is untouched"
      (is (= #{"B's"} (values (init b) :worksheet/name))))
    (testing "A's later writes go to A's replaced database"
      (sync! a [[5 :note/content "after open" (+ tx0 100) true]])
      (is (= #{"file note" "after open"} (values (init a) :note/content)))
      (is (= #{"B's note"} (values (init b) :note/content))))
    (is (visitor/opened? (:sub (jwt-claims @a))))
    (is (not (visitor/opened? (:sub (jwt-claims @b)))))
    (is (no-uploads-left?))
    (is (= "rw-------" (file-utils/posix-mode (vs/existing-db-file (h/data-dir) (:sub (jwt-claims @a))))))))

(deftest a-new-visitor-can-open-a-file-test
  (let [c (browser)]
    (is (= 200 (:status (open! c @file-bytes))))
    (is (vs/valid-id? (:sub (jwt-claims @c))) "and gets a cookie")
    (is (= #{"From a file"} (values (init c) :worksheet/name)))
    (is (no-uploads-left?))))

(deftest an-oversized-upload-gets-413-test
  (visitor/stop!)
  (h/start! :max-db-mb 1)
  (let [a   (browser)
        _   (sync! a (worksheet "ws-a" "A" "A's note" tx0))
        big (byte-array (* 3 512 1024) (byte 7))
        res (open! a big)]
    (is (= 413 (:status res)))
    (is (= #{"A"} (values (init a) :worksheet/name)) "A's database is unchanged")
    (is (no-uploads-left?))))

(deftest a-file-that-is-not-a-worksheet-gets-400-test
  (let [a (browser)]
    (sync! a (worksheet "ws-a" "A" "A's note" tx0))
    (doseq [junk [(.getBytes "not a database" "UTF-8") (byte-array 0)]]
      (is (= 400 (:status (open! a junk)))))
    (is (= #{"A"} (values (init a) :worksheet/name)))
    (is (no-uploads-left?))))

(deftest open-needs-the-csrf-header-test
  (let [a (browser)]
    (is (= 403 (:status (open! a @file-bytes :headers {}))))
    (is (nil? @a))
    (is (empty? (h/files-in "visitors")))
    (is (no-uploads-left?))))
