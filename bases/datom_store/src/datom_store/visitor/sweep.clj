(ns datom-store.visitor.sweep
  "Deletes expired visitor databases. A database expires `ttl-ms` after
  its last write (its file's modification time); its cached connection is
  closed first, and a database a request is using is left for the next
  sweep. Upload and download temp files older than an hour, which a crash
  could leave behind, go too. Only counts and bytes are logged, never
  visitor IDs or content."
  (:require [datom-store.visitor.cache   :as cache]
            [datom-store.visitor.storage :as vs]
            [logging.interface           :refer [log-str]])
  (:import [java.io File]))

(def ^:private temp-ttl-ms (* 60 60 1000))

(def ^:private db-suffixes ["" "-journal" "-wal" "-shm"])

(defn- db-files
  "Visitor ID to the existing files of its database, for each database in
  the visitors directory. Files that aren't visitor databases are ignored."
  [data-dir]
  (->> (.listFiles (vs/visitors-dir data-dir))
       (keep (fn [^File f]
               (let [[_ id] (re-matches #"(.+)\.sqlite(?:-journal|-wal|-shm)?" (.getName f))]
                 (when (vs/valid-id? id) id))))
       (distinct)
       (map (fn [id]
              (let [base (str (vs/db-file data-dir id))]
                [id (filter #(.isFile ^File %) (map #(File. (str base %)) db-suffixes))])))))

(defn- last-write [files]
  (reduce max 0 (map #(.lastModified ^File %) files)))

(defn- delete-files! [files]
  (reduce + 0 (for [^File f files
                    :let    [n (.length f)]
                    :when   (.delete f)]
                n)))

(defn- sweep-db!
  "Deletes visitor `id`'s database if it has expired, closing its cached
  connection first. Returns the bytes freed, or nil when it was kept."
  [c id files cutoff on-delete]
  (when (< (last-write files) cutoff)
    (let [freed (atom nil)]
      ;; Under the cache lock no request can open it, so check again.
      (cache/close! c id (fn []
                           (let [files (filter #(.isFile ^File %) files)]
                             (when (< (last-write files) cutoff)
                               (reset! freed (delete-files! files))
                               (on-delete id)))))
      @freed)))

(defn- sweep-temp-files! [data-dir now-ms]
  (let [stale (->> (.listFiles (vs/temp-dir data-dir))
                   (filter #(< (.lastModified ^File %) (- now-ms temp-ttl-ms))))]
    [(count stale) (delete-files! stale)]))

(defn sweep!
  "Deletes every visitor database under `data-dir` whose last write is more
  than `ttl-ms` before `now-ms`, closing it in cache `c` first, and calls
  `on-delete` with each deleted visitor's ID; then stale temp files. Logs
  and returns `{:deleted :bytes :temp-files}` (counts and bytes only)."
  [{:keys [data-dir ttl-ms now-ms cache on-delete] :or {on-delete (constantly nil)}}]
  (let [cutoff      (- now-ms ttl-ms)
        freed       (keep (fn [[id files]] (sweep-db! cache id files cutoff on-delete))
                          (doall (db-files data-dir)))
        [temps tmp] (sweep-temp-files! data-dir now-ms)
        result      {:deleted    (count freed)
                     :bytes      (+ (reduce + 0 freed) tmp)
                     :temp-files temps}]
    (log-str "Visitor sweep: deleted " (:deleted result) " databases and "
             temps " temp files, freeing " (:bytes result) " bytes")
    result))
