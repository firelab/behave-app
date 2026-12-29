(ns behave.visitor.storage-test
  "Visitor IDs map to files only inside the visitors directory, created
  owner-only and only on the first write."
  (:require [behave.schema.core     :refer [all-schemas]]
            [behave.visitor.storage :as vs]
            [clojure.java.io        :as io]
            [clojure.test           :refer [deftest is testing]]
            [datom-store.main       :as s])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- temp-data-dir []
  (str (Files/createTempDirectory "visitor-storage-test" (make-array FileAttribute 0))))

(deftest new-ids-are-valid-and-distinct-test
  (let [ids (repeatedly 100 vs/new-id)]
    (is (every? vs/valid-id? ids))
    (is (every? #(= 22 (count %)) ids))
    (is (= 100 (count (set ids))))))

(deftest traversal-ids-are-rejected-test
  (let [data-dir (temp-data-dir)]
    (doseq [id ["../x" "..%2F..%2Fetc" "%2e%2e" "%2e%2e%2f%2e%2e%2fpasswd00" "/etc/passwd"
                "/tmp/aaaaaaaaaaaaaaaaaaa" "../../../../../../aaaa" "aaaaaaaaaaaaaaaaaaaa/.."
                "aaaaaaaaaaaaaaaaaaaaa" "aaaaaaaaaaaaaaaaaaaaaaa" "" nil 42
                "aaaaaaaaaaaaaaaaaaaa.." "aaaaaaaaaaaaaaaaaaa\u0000a" "aaaaaaaaaaaaaaaaaaaaa\n"]]
      (testing (pr-str id)
        (is (not (vs/valid-id? id)))
        (is (nil? (vs/db-file data-dir id)))
        (is (thrown? clojure.lang.ExceptionInfo
                     (vs/open! (s/new-context) data-dir id all-schemas)))))
    (is (not (.exists (io/file data-dir "visitors"))) "nothing was created")))

(deftest valid-ids-resolve-inside-the-visitors-dir-test
  (let [data-dir (temp-data-dir)
        id       (vs/new-id)
        f        (vs/db-file data-dir id)]
    (is (= (vs/visitors-dir data-dir) (.getParentFile f)))
    (is (= (str id ".sqlite") (.getName f)))))

(deftest no-file-before-first-write-test
  (let [data-dir (temp-data-dir)
        id       (vs/new-id)]
    (is (nil? (vs/existing-db-file data-dir id)))
    (is (not (.exists (vs/db-file data-dir id))))
    (is (not (.exists (io/file data-dir "visitors"))))))

(deftest modes-are-owner-only-test
  (let [data-dir (temp-data-dir)
        id       (vs/new-id)
        ctx      (s/new-context)
        conn     (vs/open! ctx data-dir id all-schemas)]
    (try
      (s/sync-datoms ctx conn [[1 :worksheet/uuid "ws-1" 536870913 true]])
      (is (= "rwx------" (vs/mode (vs/visitors-dir data-dir))))
      (is (= "rw-------" (vs/mode (vs/existing-db-file data-dir id))))
      (finally
        (s/release-conn! ctx)))))

(deftest open-tightens-an-existing-loose-dir-test
  (let [data-dir (temp-data-dir)
        dir      (io/file data-dir "visitors")]
    (.mkdirs dir)
    (.setReadable dir true false)
    (vs/ensure-dir! data-dir)
    (is (= "rwx------" (vs/mode dir)))))

(deftest private-temp-files-are-owner-only-test
  (let [f (vs/private-temp-file! "visitor-test" ".bp7")]
    (try
      (is (= "rw-------" (vs/mode f)))
      (finally (.delete f)))))
