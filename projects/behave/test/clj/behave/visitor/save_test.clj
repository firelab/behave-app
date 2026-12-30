(ns behave.visitor.save-test
  "`POST /api/save` in per-visitor mode returns only the saver's worksheet,
  from a private temp file that is gone once the download has been sent."
  (:require [behave.schema.core          :refer [all-schemas]]
            [behave.visitor.harness      :as h :refer [browser open! request! sync!
                                                       tx0 values worksheet]]
            [clojure.java.io             :as io]
            [clojure.test                :refer [deftest is testing use-fixtures]]
            [datom-store.main            :as s]
            [file-utils.interface        :as file-utils])
  (:import [java.io File InputStream]))

(use-fixtures :each h/fixture)

(defn- save! [jar ws-uuid & {:keys [headers] :or {headers h/edn-post}}]
  (request! jar :post "/api/save" :body (pr-str {:ws-uuid ws-uuid :file-name "mine.bp7"}) :headers headers))

(defn- saved-datoms
  "Reads a save response's body to the end (closing it, as ring does) and
  returns the datoms of the database it holds."
  [{:keys [body]}]
  (let [f   (File/createTempFile "save-test" ".bp7")
        ctx (s/new-context)]
    (.deleteOnExit f)
    (with-open [^InputStream in body] (io/copy in f))
    (try
      (vec (s/export-datoms (s/context-conn ctx all-schemas {:store {:path (str f)}})))
      (finally (s/release-conn! ctx)))))

(deftest a-save-returns-only-the-savers-worksheet-test
  (let [a (browser)
        b (browser)]
    (sync! a (worksheet "ws-a" "A's" "A's note" tx0))
    (sync! a [[7 :worksheet/uuid "ws-a2" (inc tx0) true]
              [7 :worksheet/name "A's other" (inc tx0) true]])
    (sync! b (worksheet "ws-b" "B's" "B's note" tx0))
    (let [res (save! a "ws-a")]
      (is (= 200 (:status res)))
      (testing "while the download is in flight, its temp file is owner-only"
        (let [[f & more] (.listFiles (io/file (h/data-dir) "tmp"))]
          (is (nil? more))
          (is (= "rw-------" (file-utils/posix-mode f)))))
      (let [datoms (saved-datoms res)]
        (is (= #{"A's"} (values datoms :worksheet/name)) "just the one worksheet")
        (is (= #{"A's note"} (values datoms :note/content)))))
    (is (empty? (h/files-in "tmp")) "the temp file is deleted once sent")))

(deftest no-one-can-save-another-visitors-worksheet-test
  (let [a (browser)
        b (browser)]
    (sync! a (worksheet "ws-a" "A's" "A's note" tx0))
    (sync! b (worksheet "ws-b" "B's" "B's note" tx0))
    (testing "B, by A's ws-uuid"
      (is (= 400 (:status (save! b "ws-a")))))
    (testing "a new visitor, by A's ws-uuid"
      (let [c (browser)]
        (is (= 400 (:status (save! c "ws-a"))))
        (is (nil? @c))))
    (is (empty? (h/files-in "tmp")))))

(deftest saving-after-open-returns-the-whole-file-test
  (let [a    (browser)
        file (h/bp7-bytes all-schemas (concat (worksheet "ws-1" "First" "n1" tx0)
                                              [[9 :worksheet/uuid "ws-2" tx0 true]
                                               [9 :worksheet/name "Second" tx0 true]]))]
    (open! a file)
    (sync! a [[20 :note/content "added after open" (+ tx0 50) true]])
    (let [datoms (saved-datoms (save! a "ws-1"))]
      (is (= #{"First" "Second"} (values datoms :worksheet/name)))
      (is (= #{"n1" "added after open"} (values datoms :note/content))))
    (is (empty? (h/files-in "tmp")))))

(deftest save-needs-the-csrf-header-test
  (let [a (browser)]
    (sync! a (worksheet "ws-a" "A's" "A's note" tx0))
    (is (= 403 (:status (save! a "ws-a" :headers {"content-type" "text/plain"}))))))
