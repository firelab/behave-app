(ns datom-store.visitor.test-support
  "A schema and temp directories for the visitor database tests."
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(def schema
  "A small schema: worksheets with a unique UUID."
  [{:db/ident       :worksheet/uuid
    :db/valueType   :db.type/string
    :db/unique      :db.unique/identity
    :db/cardinality :db.cardinality/one}])

(defn temp-dir
  "A new temp directory's path."
  [prefix]
  (str (Files/createTempDirectory prefix (make-array FileAttribute 0))))
