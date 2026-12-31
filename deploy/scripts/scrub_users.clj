;;;; Removes every CMS user from a Datomic database across all of history,
;;;; with excision, and checks that none is left. Run by scrub-users.sh
;;;; against a throwaway copy of a backup, never against a live database:
;;;; excision is permanent.
;;;;
;;;; Usage (classpath of the CMS image):
;;;;   java -cp /app/resources:/app/app.jar clojure.main scrub_users.clj \
;;;;     scrub [ADMIN_EMAIL ADMIN_NAME] | verify | rawcheck
;;;;
;;;; `scrub` saves the old users' values to $SCRUB_WORK/values, and the
;;;; database's name to $SCRUB_WORK/db-name, for `rawcheck` and the shell
;;;; script. It prints counts and attribute names only, never values.

(ns scrub-users
  (:require [clojure.edn :as edn]
            [datomic.api :as d])
  (:import (java.io ByteArrayInputStream ByteArrayOutputStream)
           (java.sql DriverManager)
           (java.util.zip GZIPInputStream Inflater)))

;;;; Settings

(def ^:private user-namespaces
  "Attribute namespaces that hold users and what hangs off them."
  #{"user" "trusted-device" "recovery-code"})

(def ^:private email-re #"(?i)[a-z0-9._%+-]+@[a-z0-9.-]+\.[a-z]{2,}")

(def ^:private min-raw-length
  "Shortest value `rawcheck` looks for: shorter ones, such as first names,
  could match unrelated bytes."
  12)

(def ^:private timeout-ms (* 15 60 1000))

(defn- env [k] (System/getenv k))

(defn- work-file [f] (str (or (env "SCRUB_WORK") "/work") "/" f))

;;;; Connection

(defn- storage-uri
  "Returns the Datomic URI for database `db-name` (or \"*\") in the SQL storage."
  [db-name]
  (format "datomic:sql://%s?jdbc:postgresql://%s:5432/datomic?user=datomic&password=%s"
          db-name
          (env "DATOMIC_SQL_HOST")
          (env "DATOMIC_SQL_PASSWORD")))

(defn- db-name
  "Returns DATOMIC_DB_NAME, or the storage's only database."
  []
  (or (env "DATOMIC_DB_NAME")
      (let [names (d/get-database-names (storage-uri "*"))]
        (when-not (= 1 (count names))
          (throw (ex-info (str "expected one database in the backup, found "
                               (vec names) ": set DATOMIC_DB_NAME")
                          {})))
        (first names))))

;;;; What to remove

(defn- user-attrs
  "Returns the idents of every attribute in [[user-namespaces]], sorted."
  [db]
  (->> (d/q '[:find [?ident ...] :where [?a :db/valueType] [?a :db/ident ?ident]] db)
       (filter #(user-namespaces (namespace %)))
       sort))

(defn- attr-ids [db attrs] (into #{} (map #(d/entid db %)) attrs))

(defn- history-datoms
  "Returns every datom of attribute `attr` in all of history."
  [db attr]
  (seq (d/datoms (d/history db) :aevt attr)))

(defn- user-eids
  "Returns the ids of every entity that ever had one of `attrs`."
  [db attrs]
  (into #{} (comp (mapcat #(history-datoms db %)) (map :e)) attrs))

(defn- user-values
  "Returns the old users' string values long enough to search raw storage for."
  [db attrs]
  (->> attrs
       (mapcat #(history-datoms db %))
       (map :v)
       (filter #(and (string? %) (<= min-raw-length (count %))))
       distinct
       vec))

(defn- foreign-refs
  "Returns `[e a]` pairs where an attribute outside `ids` points at a user."
  [db ids eids]
  (->> eids
       (mapcat #(d/datoms (d/history db) :vaet %))
       (remove #(ids (:a %)))
       (map (juxt :e :a))
       distinct))

(defn- stray-emails
  "Returns {attribute count} of other string values that contain an address."
  [db ids]
  (->> (d/datoms (d/history db) :eavt)
       (filter #(and (string? (:v %))
                     (not (ids (:a %)))
                     (re-find email-re (:v %))))
       (map #(d/ident db (:a %)))
       frequencies))

(defn- log-count
  "Returns how many datoms in the transaction log use one of `ids`."
  [conn ids]
  (->> (d/tx-range (d/log conn) nil nil)
       (mapcat :data)
       (filter #(ids (:a %)))
       count))

;;;; Report

(defn- report!
  "Prints what is left of the users in `db`; returns the total datom count."
  [conn db attrs]
  (let [c    (into (sorted-map) (map (juxt identity #(count (history-datoms db %)))) attrs)
        logs (log-count conn (attr-ids db attrs))]
    (doseq [[a n] c] (println (format "  %-34s %6d datoms in history" a n)))
    (println (format "  %-34s %6d datoms" "transaction log" logs))
    (+ logs (reduce + (vals c)))))

(defn- warn-strays!
  "Prints other attributes whose values contain an email address."
  [db attrs]
  (let [strays (stray-emails db (attr-ids db attrs))]
    (doseq [[a n] (sort-by key strays)]
      (println (format "  WARNING: %s holds %d value(s) with an email address" a n)))
    (when (empty? strays)
      (println "  no other attribute holds an email address"))))

;;;; Excision

(defn- await!
  "Derefs future `fut`, throwing when it takes longer than [[timeout-ms]]."
  [fut what]
  (let [v (deref fut timeout-ms ::timeout)]
    (when (= ::timeout v)
      (throw (ex-info (str "timed out waiting for " what) {})))
    v))

(defn- excision-tx
  "Returns the excision requests: every value of `attrs`, then `refs`."
  [attrs refs before-t]
  (concat (map (fn [a] {:db/excise a :db.excise/beforeT before-t}) attrs)
          (map (fn [[e a]] {:db/excise e :db.excise/attrs [a]}) refs)))

(defn- excise!
  "Excises `attrs` and `refs` and waits until indexing has applied it.
  The old segments stay in storage: scrub-users.sh drops them by copying
  the database with backup-db and restore-db."
  [conn attrs refs]
  (let [before-t (inc (d/basis-t (d/db conn)))
        t        (d/basis-t (:db-after @(d/transact conn (excision-tx attrs refs before-t))))]
    (d/request-index conn)
    (await! (d/sync-index conn t) "the indexing job")
    (await! (d/sync-excise conn t) "excision")))

(defn- add-admin!
  "Adds one super-admin with no password; they set one with Forgot password.
  Only attributes the backup's schema has are set: an older backup lacks
  :user/token-version, which the CMS's migration then adds."
  [conn email full-name]
  (let [db    (d/db conn)
        admin {:user/uuid          (str (random-uuid))
               :user/email         email
               :user/name          full-name
               :user/verified?     true
               :user/super-admin?  true
               :user/token-version 0}]
    @(d/transact conn [(into {} (filter (fn [[k _]] (d/entid db k))) admin)]))
  (println "added super-admin" email "(no password: use Forgot password)"))

;;;; Raw storage

(defn- inflate
  "Returns `b` inflated (zlib, or raw deflate if `nowrap`), or nil."
  [^bytes b nowrap]
  (try
    (let [inf (Inflater. (boolean nowrap)) out (ByteArrayOutputStream.) buf (byte-array 65536)]
      (.setInput inf b)
      (loop []
        (let [n (.inflate inf buf)]
          (.write out buf 0 n)
          (if (or (zero? n) (.finished inf)) (.toByteArray out) (recur)))))
    (catch Exception _ nil)))

(defn- gunzip [^bytes b]
  (try (.readAllBytes (GZIPInputStream. (ByteArrayInputStream. b))) (catch Exception _ nil)))

(defn- segment-texts
  "Returns segment `b` as stored and decompressed, as Latin-1 strings."
  [^bytes b]
  (->> [b (gunzip b) (inflate b false) (inflate b true)]
       (remove nil?)
       (map #(String. ^bytes % "ISO-8859-1"))))

(defn- raw-segments
  "Returns every value in datomic_kvs, read straight from Postgres."
  []
  (with-open [c  (DriverManager/getConnection
                  (format "jdbc:postgresql://%s:5432/datomic" (env "DATOMIC_SQL_HOST"))
                  "datomic" (env "DATOMIC_SQL_PASSWORD"))
              rs (.executeQuery (.createStatement c) "SELECT val FROM datomic_kvs")]
    (loop [acc []]
      (if (.next rs) (recur (conj acc (.getBytes rs 1))) acc))))

(defn- found-in-raw
  "Returns how many of `values` occur anywhere in raw storage."
  [values]
  (let [texts   (vec (mapcat segment-texts (remove nil? (raw-segments))))
        latin-1 #(String. (.getBytes ^String % "UTF-8") "ISO-8859-1")]
    (count (filter (fn [v] (let [s (latin-1 v)] (some #(.contains ^String % s) texts)))
                   values))))

;;;; Commands

(defn- scrub!
  "Removes all users from `conn`, database `db-label`; with `email` and
  `full-name`, adds one super-admin after."
  [conn db-label [email full-name]]
  (let [db    (d/db conn)
        attrs (user-attrs db)
        refs  (foreign-refs db (attr-ids db attrs) (user-eids db attrs))]
    ;; the new admin may reuse an old address and name: those may stay
    (spit (work-file "values") (pr-str (vec (remove #{email full-name} (user-values db attrs)))))
    (spit (work-file "db-name") db-label)
    (println "before:" (count (user-eids db attrs)) "users and devices in history")
    (report! conn db attrs)
    (println " " (count refs) "reference(s) to users from other attributes")
    (let [after (excise! conn attrs refs)]
      (println "after excision:")
      (when (pos? (report! conn after attrs))
        (throw (ex-info "user datoms remain after excision" {})))
      (warn-strays! after attrs))
    (when email (add-admin! conn email full-name))))

(defn- verify!
  "Checks that `conn` holds no old user (an added admin is allowed)."
  [conn]
  (let [db    (d/db conn)
        attrs (user-attrs db)
        admin (set (d/q '[:find [?e ...] :where [?e :user/super-admin? true]] db))
        users (user-eids db attrs)]
    (println "check:" (count users) "user(s) in all of history")
    (report! conn db attrs)
    (warn-strays! db attrs)
    (when (seq (remove admin users))
      (throw (ex-info "old users are still in the database" {})))))

(defn- rawcheck!
  "Checks that no saved old-user value is anywhere in raw storage."
  []
  (let [values (edn/read-string (slurp (work-file "values")))
        found  (found-in-raw values)]
    (println "raw storage:" found "of" (count values) "old user values found")
    (when (pos? found)
      (throw (ex-info "old user values are still in raw storage" {})))))

(defn- main!
  "Runs `command` against the backup's database."
  [command args]
  (if (= "rawcheck" command)
    (rawcheck!)
    (let [db-label (db-name)
          conn     (d/connect (storage-uri db-label))]
      (case command
        "scrub"  (scrub! conn db-label args)
        "verify" (verify! conn)
        (throw (ex-info (str "unknown command " command) {}))))))

(try
  (main! (first *command-line-args*) (rest *command-line-args*))
  (println "OK")
  (flush)
  (System/exit 0)
  (catch Exception e
    (println "FAILED:" (ex-message e))
    (flush)
    (System/exit 1)))
