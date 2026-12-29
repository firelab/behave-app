(ns behave.visitor.handlers
  "The worksheet endpoints in per-visitor mode. Each reads and writes only the
  database of the visitor named by the request's `:visitor/id` (see
  [[behave.visitor.token]]); a request without one is a new visitor, who has
  no worksheets until their first write creates a database."
  (:require [behave.request-log         :as request-log]
            [behave.schema.core         :refer [all-schemas]]
            [behave.visitor.cache       :as cache]
            [behave.visitor.core        :as visitor]
            [behave.visitor.storage     :as vs]
            [clojure.string             :as str]
            [datom-compressor.interface :as c]
            [datom-store.main           :as s]
            [logging.interface          :refer [log-str]]
            [rate-limit.interface       :as rl]
            [transport.interface        :refer [clj-> mime->type]])
  (:import [java.io ByteArrayInputStream File]
           [java.nio.file CopyOption Files StandardCopyOption]))

;;; CSRF

(def ^:private form-content-types
  "Content types a cross-site form, or a no-cors fetch, can send without a
  CORS preflight."
  #{"text/plain" "application/x-www-form-urlencoded" "multipart/form-data"})

(defn- media-type [content-type]
  (some-> content-type (str/split #";" 2) (first) (str/trim) (str/lower-case)))

(defn csrf-ok?
  "True when a state-changing `request` can't have come from another site:
  it carries `X-Requested-With: XMLHttpRequest` (which only a same-origin
  script can set without a preflight), or its body's content type is one
  that a cross-site page can't send without a preflight (e.g.
  `application/edn` from `navigator.sendBeacon`, which can't set headers).
  Behave never approves a CORS preflight."
  [{:keys [headers]}]
  (or (= "XMLHttpRequest" (get headers "x-requested-with"))
      (let [mt (media-type (get headers "content-type"))]
        (boolean (and mt (not (form-content-types mt)))))))

(def ^:private forbidden
  {:status 403 :headers {"Content-Type" "text/plain"} :body "Missing X-Requested-With header."})

;;; Limits

(defn max-bytes
  "The per-visitor database cap, `:max-db-mb`, in bytes."
  []
  (* 1024 1024 (:max-db-mb (visitor/config))))

(def ^:private hour-ms (* 60 60 1000))

(defn- free-mb [data-dir]
  (quot (.getUsableSpace (vs/ensure-dir! data-dir)) (* 1024 1024)))

(defn- refuse-new-db
  "A response refusing to create a visitor database for `req`, or nil when
  one may be created (or already exists). New visitor IDs are rate-limited
  per client address (believing `X-Forwarded-For` only from
  `:trusted-proxies`); and no database is created while `:data-dir` has less
  than `:min-free-mb` free."
  [{:visitor/keys [id] :as req}]
  (let [{:keys [data-dir min-free-mb new-visitors-per-hour trusted-proxies]} (visitor/config)]
    (when-not (vs/existing-db-file data-dir id)
      (let [free (free-mb data-dir)]
        (cond
          (< free min-free-mb)
          (do (log-str "Refusing a new visitor database: " free " MB free in the data dir, under "
                       min-free-mb " MB")
              {:status  503
               :headers {"Content-Type" "text/plain" "Retry-After" "3600"}
               :body    "Worksheets can't be saved right now; try again later."})

          (and (nil? id)
               (not (rl/allow! (str "new-visitor:" (rl/client-ip req trusted-proxies))
                               new-visitors-per-hour
                               hour-ms)))
          {:status  429
           :headers {"Content-Type" "text/plain" "Retry-After" "3600"}
           :body    "Too many new worksheets from your address; try again later."})))))

;;; Responses

(defn- res-type [accept]
  (or (mime->type accept) :edn))

(defn datoms-response
  "A 200 response carrying `datoms` in the format `accept` asks for."
  [datoms accept]
  {:status  200
   :body    (if (= :msgpack (res-type accept))
              (ByteArrayInputStream. (c/pack datoms))
              (clj-> datoms (res-type accept)))
   :headers {"Content-Type" accept}})

(defn- read-visitor
  "Calls `f` with the request visitor's context, or nil when they have no
  database. Never creates one."
  [{:visitor/keys [id]} f]
  (if id
    (cache/with-context (visitor/visitor-cache) id false f)
    (f nil)))

(defn- write-visitor
  "Calls `f` with the request visitor's context and ID, creating their
  database (and for a new visitor, their ID) if needed. Returns
  `[visitor-id result]`."
  [{:visitor/keys [id]} f]
  (let [id (or id (vs/new-id))]
    [id (cache/with-context (visitor/visitor-cache) id true #(f % id))]))

(defn- export [ctx]
  (if ctx (vec (s/export-datoms @(:conn ctx))) []))

;;; Handlers

(defn init-handler
  "`GET /api/init`: the visitor's datoms, or none for a new visitor."
  [{:keys [request-method accept] :as req}]
  (when (= :get request-method)
    (datoms-response (read-visitor req export) accept)))

(defn- sync-get [{:keys [params accept] :as req}]
  (datoms-response
   (read-visitor req (fn [ctx]
                       (cond
                         (nil? ctx)          []
                         (nil? (:tx params)) (export ctx)
                         :else               (s/latest-datoms ctx @(:conn ctx) (:tx params)))))
   accept))

(defn- over-cap?
  "True when a write of `body-bytes` would take visitor `id`'s database past
  `:max-db-mb`. The database file grows by about the size of what is
  written."
  [id body-bytes]
  (> (+ (vs/db-size (:data-dir (visitor/config)) id) (or body-bytes 0))
     (max-bytes)))

(def ^:private over-cap-response
  {:status 413                                                    :headers {"Content-Type" "text/plain"}
   :body   "This would take your worksheets past the size limit."})

(defn- sync-write! [{:keys [params] :visitor/keys [body-bytes] :as req}]
  (if (and (nil? (:visitor/id req)) (over-cap? nil body-bytes))
    [nil ::over-cap]
    (write-visitor req (fn [ctx id]
                         (if (over-cap? id body-bytes)
                           ::over-cap
                           (s/sync-datoms ctx @(:conn ctx) (:tx-data params)))))))

(defn- sync-post [{:keys [accept] :as req}]
  (let [rt (res-type accept)]
    (try
      (or (refuse-new-db req)
          (let [[id result] (sync-write! req)]
            (if (= ::over-cap result)
              over-cap-response
              {:status     201
               :body       (clj-> {:success true} rt)
               :headers    {"Content-Type" accept}
               :visitor/id id})))
      (catch Exception e
        (log-str "Unable to sync a visitor's datoms:" (request-log/failure e))
        {:status  500
         :body    (clj-> {:success false} rt)
         :headers {"Content-Type" accept}}))))

(defn sync-handler
  "`GET /api/sync` reads the visitor's datoms (all, or those after `:tx`);
  `POST /api/sync` writes `:tx-data` to the visitor's database."
  [{:keys [request-method] :as req}]
  (case request-method
    :get  (sync-get req)
    :post (cond
            (not (csrf-ok? req))           forbidden
            (empty? (:tx-data (:params req))) {:status 400 :body "No tx-data."}
            :else                          (sync-post req))
    nil))

;;; Open

(defn- text [status body]
  {:status status :headers {"Content-Type" "text/plain"} :body body})

(defn- upload-datoms
  "The datoms of the Behave worksheet file `f`, or nil when it isn't one."
  [^File f]
  (let [ctx (s/new-context)]
    (try
      (vec (s/export-datoms (s/context-conn ctx all-schemas {:store {:path (str f)}})))
      (catch Exception _ nil)
      (catch AssertionError _ nil)        ; datascript's preconditions on a non-db
      (finally (s/release-conn! ctx)))))

(defn- replace-db!
  "Makes `upload` visitor `id`'s database, closing the old one first.
  Returns false when another of the visitor's requests is using it."
  [id ^File upload]
  (let [data-dir (:data-dir (visitor/config))
        target   (vs/db-file data-dir id)]
    (cache/close! (visitor/visitor-cache) id
                  (fn []
                    (vs/ensure-dir! data-dir)
                    (Files/move (.toPath upload) (.toPath target)
                                (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING
                                                        StandardCopyOption/ATOMIC_MOVE]))))))

(defn- open-upload [{:keys [accept] :visitor/keys [id]} upload]
  (if-let [datoms (upload-datoms upload)]
    (let [id (or id (vs/new-id))]
      (if (replace-db! id upload)
        (do (visitor/mark-opened! id)
            (assoc (datoms-response datoms accept) :visitor/id id))
        (text 409 "Busy; try again.")))
    (text 400 "Not a Behave worksheet file.")))

(defn open-handler
  "`POST /api/open`: replaces the visitor's database with the uploaded
  `.bp7` file (multipart `file`, stored by [[behave.visitor.upload/capped-store]])
  and returns its datoms. Other visitors are unaffected. The upload is
  deleted afterwards, whatever happens."
  [{:keys [request-method params] :as req}]
  (when (= :post request-method)
    (let [{:keys [tempfile too-large?]} (:file params)]
      (try
        (cond
          (not (csrf-ok? req))            forbidden
          too-large?                      (text 413 "The file is larger than the per-visitor limit.")
          (not (instance? File tempfile)) (text 400 "No file.")
          :else                           (or (refuse-new-db req)
                                              (open-upload req tempfile)))
        (finally
          (when (instance? File tempfile)
            (.delete ^File tempfile)))))))
