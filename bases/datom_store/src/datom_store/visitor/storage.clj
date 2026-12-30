(ns datom-store.visitor.storage
  "Where a website visitor's database lives:
  `<data-dir>/visitors/<visitor-id>.sqlite`.

  A visitor ID is 128 random bits as unpadded URL-safe base64 (22 chars).
  [[db-file]] refuses anything else, and anything that would resolve outside
  the visitors directory, before it touches the filesystem. The directory is
  0700 and each database 0600. A database is created only by [[open!]], which
  callers use on a visitor's first write; reads use [[existing-db-file]]."
  (:require [clojure.java.io      :as io]
            [datom-store.main     :as s]
            [file-utils.interface :refer [ensure-private-dir! owner-only!]])
  (:import [java.io File]
           [java.security SecureRandom]
           [java.util Base64]))

;;; Visitor IDs

(def ^:private id-pattern #"[A-Za-z0-9_-]{22}")

(defonce ^:private random (SecureRandom.))

(defn new-id
  "A new visitor ID: 128 random bits as unpadded URL-safe base64."
  []
  (let [bs (byte-array 16)]
    (.nextBytes ^SecureRandom random bs)
    (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) bs)))

(defn valid-id?
  "True when `id` has the shape of a visitor ID from [[new-id]]."
  [id]
  (and (string? id) (some? (re-matches id-pattern id))))

;;; Paths

(defn visitors-dir
  "The directory that holds every visitor database under `data-dir`."
  ^File [data-dir]
  (.getCanonicalFile (io/file data-dir "visitors")))

(defn db-file
  "Visitor `id`'s database file under `data-dir`, or nil when `id` is not a
  valid visitor ID or would resolve outside the visitors directory. Never
  creates anything."
  ^File [data-dir id]
  (when (valid-id? id)
    (let [dir (visitors-dir data-dir)
          f   (.getCanonicalFile (io/file dir (str id ".sqlite")))]
      (when (= dir (.getParentFile f))
        f))))

(defn existing-db-file
  "Visitor `id`'s database file when it exists, else nil."
  ^File [data-dir id]
  (when-let [f (db-file data-dir id)]
    (when (.isFile f) f)))

(defn ensure-dir!
  "Creates the visitors directory under `data-dir` if needed, owner-only (0700)."
  ^File [data-dir]
  (ensure-private-dir! (visitors-dir data-dir)))

(defn temp-dir
  "The directory under `data-dir` for uploads and downloads in flight."
  ^File [data-dir]
  (.getCanonicalFile (io/file data-dir "tmp")))

(defn ensure-temp-dir!
  "Creates [[temp-dir]] if needed, owner-only (0700)."
  ^File [data-dir]
  (ensure-private-dir! (temp-dir data-dir)))

(defn db-size
  "The bytes visitor `id`'s database takes on disk, journal included; 0 when
  it has none."
  [data-dir id]
  (if-let [f (db-file data-dir id)]
    (->> ["" "-journal" "-wal" "-shm"]
         (map #(io/file (str f %)))
         (filter #(.isFile ^File %))
         (map #(.length ^File %))
         (reduce + 0))
    0))

;;; Opening

(defn open!
  "Connects context `ctx` to visitor `id`'s database under `data-dir`,
  creating the directory (0700) and the file (0600) when they don't exist.
  Returns the connection. Throws when `id` is invalid."
  [ctx data-dir id schemas]
  (let [f (or (db-file data-dir id)
              (throw (ex-info "Invalid visitor ID" {:type ::invalid-id})))]
    (ensure-dir! data-dir)
    (let [conn (s/context-conn ctx schemas {:store {:backend :file :path (str f)}})]
      (owner-only! f)
      conn)))
