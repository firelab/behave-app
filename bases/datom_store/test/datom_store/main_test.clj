(ns datom-store.main-test
  "Contexts keep their connections, storage and transaction indexes apart."
  (:require [clojure.test     :refer [deftest is testing use-fixtures]]
            [datascript.core  :as d]
            [datom-store.main :as s])
  (:import [java.io File]
           [java.nio.file Files]))

(def ^:private schema
  [{:db/ident       :worksheet/uuid
    :db/valueType   :db.type/string
    :db/unique      :db.unique/identity
    :db/cardinality :db.cardinality/one}
   {:db/ident       :worksheet/name
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one}])

(def ^:private tx0 536870913)

(defn- temp-db-config []
  (let [f (File/createTempFile "datom-store-test" ".sqlite")]
    (.delete f)
    (.deleteOnExit f)
    {:store {:backend :file :path (str f)}}))

(defn- worksheet-datoms
  ([ws-name tx] (worksheet-datoms 1 ws-name tx))
  ([eid ws-name tx]
   [[eid :worksheet/uuid (str ws-name "-uuid") tx true]
    [eid :worksheet/name ws-name tx true]]))

(defn- names [datoms]
  (set (keep (fn [[_ a v]] (when (= :worksheet/name a) v)) datoms)))

(defn- reset-default-context! []
  (s/release-conn!)
  (reset! s/tx-index (sorted-map)))

(use-fixtures :each (fn [t] (reset-default-context!) (t) (reset-default-context!)))

(deftest contexts-are-isolated-test
  (let [a      (s/new-context)
        b      (s/new-context)
        conn-a (s/context-conn a schema (temp-db-config))
        conn-b (s/context-conn b schema (temp-db-config))]
    (s/sync-datoms a conn-a (worksheet-datoms "A" tx0))
    (testing "B sees none of A's datoms"
      (is (= #{"A"} (names (s/export-datoms conn-a))))
      (is (empty? (names (s/export-datoms conn-b)))))
    (testing "B's transaction index is untouched"
      (is (seq @(:tx-index a)))
      (is (empty? @(:tx-index b)))
      (is (empty? (s/latest-datoms b conn-b 0)))
      (is (= #{"A"} (names (s/latest-datoms a conn-a 0)))))
    (testing "the default context is untouched"
      (is (nil? @s/conn))
      (is (empty? @s/tx-index)))
    (s/release-conn! a)
    (s/release-conn! b)))

(deftest listener-writes-its-own-index-test
  (let [a      (s/new-context)
        b      (s/new-context)
        conn-a (s/context-conn a schema (temp-db-config))
        _      (s/context-conn b schema (temp-db-config))]
    (d/transact! conn-a [{:worksheet/uuid "x" :worksheet/name "via-listener"}])
    (is (= #{"via-listener"} (names (s/latest-datoms a conn-a 0))))
    (is (empty? @(:tx-index b)))
    (is (empty? @s/tx-index))
    (s/release-conn! a)
    (s/release-conn! b)))

(deftest reopening-a-context-restores-its-data-test
  (let [config (temp-db-config)
        a      (s/new-context)]
    (s/sync-datoms a (s/context-conn a schema config) (worksheet-datoms "kept" tx0))
    (s/release-conn! a)
    (is (nil? @(:conn a)))
    (is (nil? @(:storage a)))
    (let [a2 (s/new-context)]
      (is (= #{"kept"} (names (s/export-datoms (s/context-conn a2 schema config)))))
      (is (= #{"kept"} (names (s/latest-datoms a2 nil 0))) "the index is rebuilt")
      (s/release-conn! a2))))

(deftest default-context-behaves-as-before-test
  (let [default (s/default-conn schema (temp-db-config))]
    (is (identical? default @s/conn))
    (is (identical? default (s/default-conn schema)) "connected once")
    (s/sync-datoms s/conn (worksheet-datoms "desktop" tx0))
    (is (= #{"desktop"} (names (s/export-datoms @s/conn))))
    (is (= #{"desktop"} (names (s/latest-datoms @s/conn 0))))
    (is (= #{"desktop"} (names (s/latest-datoms s/default-context nil 0))))
    (testing "only datoms after `tx-id`"
      ;; Client tx ids run ahead of the server's own, which the listener also indexes.
      (s/sync-datoms s/conn (worksheet-datoms 2 "later" (+ tx0 1000)))
      (is (= #{"later"} (names (s/latest-datoms @s/conn (+ tx0 500))))))))

(deftest opening-an-existing-store-does-not-write-test
  ;; deploy/scripts/blue-green.sh starts a new Behave on the worksheet
  ;; database while the old one is still writing it.
  (let [config (temp-db-config)
        file   (File. ^String (get-in config [:store :path]))
        writer (s/new-context)
        reader (s/new-context)]
    (s/sync-datoms writer (s/context-conn writer schema config) (worksheet-datoms "A" tx0))
    (let [before (vec (Files/readAllBytes (.toPath file)))]
      (.setReadOnly file)
      (testing "a second process's view of the file, opened read-only"
        (is (= #{"A"} (names (s/export-datoms (s/context-conn reader schema config))))))
      (testing "the file is byte for byte the same"
        (is (= before (vec (Files/readAllBytes (.toPath file)))))))
    (s/release-conn! reader)
    (s/release-conn! writer)))
