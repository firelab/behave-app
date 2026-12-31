(ns behave.download-vms
  "Downloads the VMS layout and images from the CMS. Each request carries a
  60-second service token signed with a Behave private key: a server's own
  key, or the release build's. The CMS picks the public key by the token's
  `kid`.

  A download that fails throws an exception that says what to check, and
  leaves the files already on disk as they were."
  (:require [behave.views         :refer [reset-vms-version!]]
            [clj-http.client      :as client]
            [clojure.java.io      :as io]
            [clojure.string       :as str]
            [file-utils.interface :refer [resource-file unzip-file]]
            [jwt.interface        :as jwt]
            [logging.interface    :refer [log-str]]
            [me.raynes.fs         :as fs])
  (:import [java.io File IOException]
           [java.nio.file CopyOption Files StandardCopyOption]))

(def signer-env-vars
  "Environment variables that name the signing key when the options do not."
  {:key-path "BEHAVE_JWT_PRIVATE_KEY_PATH"
   :key-id   "BEHAVE_JWT_KEY_ID"})

(def ^:private connection-timeout-ms 10000)

(def ^:private socket-timeout-ms (* 10 60 1000))

;;; Signing

(defn- not-blank [x]
  (when-not (str/blank? (str x)) (str x)))

(defn- env-signer []
  (update-vals signer-env-vars #(System/getenv %)))

(defn config->signer
  "`{:key-path :key-id}` for signing service tokens: from `opts` (such as the
  `:vms` config), else from the environment variables in [[signer-env-vars]].
  Throws when either is missing."
  [opts]
  (let [env    (env-signer)
        signer {:key-path (or (not-blank (:key-path opts)) (not-blank (:key-path env)))
                :key-id   (or (not-blank (:key-id opts)) (not-blank (:key-id env)))}]
    (when-not (and (:key-path signer) (:key-id signer))
      (throw (ex-info (str "No key to sign the VMS download with. Set :key-path and :key-id "
                           "(in config.edn under :vms, or as arguments), or "
                           (:key-path signer-env-vars) " and " (:key-id signer-env-vars) ".")
                      {})))
    signer))

(defn- signing-key [key-path]
  (try
    (jwt/private-key key-path)
    (catch Exception e
      (throw (ex-info (str "Could not read the signing key at " key-path
                           " (" (.getName (class e)) "). It must be an Ed25519 private key in PEM form.")
                      {:key-path key-path})))))

(defn- service-token [{:keys [key-path key-id]}]
  (jwt/sign-service {:iss "behave" :aud "cms" :sub "behave" :scope "vms:export"}
                    (signing-key key-path)
                    key-id))

;;; Requests

(defn- request [signer url path accept]
  (try
    (client/get (str url path)
                {:as                 :byte-array
                 :throw-exceptions   false
                 :connection-timeout connection-timeout-ms
                 :socket-timeout     socket-timeout-ms
                 :headers            {"Accept"        accept
                                      "Authorization" (str "Bearer " (service-token signer))}})
    (catch IOException e
      (throw (ex-info (str "Could not reach the CMS at " url " (" (.getName (class e)) ": " (.getMessage e) ").")
                      {:url url})))))

(defn- vms-get
  "The body of `path` on the CMS at `url`, as bytes. Throws unless the CMS
  answers 200 with a body."
  [{:keys [key-id] :as signer} url path accept]
  (when-not (not-blank url)
    (throw (ex-info "No CMS address to download the VMS from. Set :url (in config.edn under :vms, or as an argument)." {})))
  (let [url                   (str url)
        {:keys [status body]} (request signer url path accept)]
    (cond
      (= 401 status)
      (throw (ex-info (str "The CMS at " url " refused the key \"" key-id "\" (HTTP 401). Its :auth "
                           ":behave-public-keys must list this key's public half under that name.")
                      {:status status :url url}))

      (not= 200 status)
      (throw (ex-info (str "The CMS at " url " answered HTTP " status " for " path ".")
                      {:status status :url url}))

      (zero? (count body))
      (throw (ex-info (str "The CMS at " url " sent nothing for " path ".") {:url url}))

      :else
      body)))

;;; Files

(defn- move! [^File from ^File to & options]
  (Files/move (.toPath from) (.toPath to) (into-array CopyOption options)))

(defn- replace-file!
  "Writes `content` beside `target`, then moves it over `target` in one step,
  so a reader sees the old file or the new one, never part of one."
  [^File target ^bytes content]
  (let [tmp (File/createTempFile (.getName target) ".tmp" (.getParentFile target))]
    (try
      (io/copy content tmp)
      (move! tmp target StandardCopyOption/REPLACE_EXISTING StandardCopyOption/ATOMIC_MOVE)
      (finally
        (.delete tmp)))))

(defn- zip?
  "Whether `content` starts as a zip archive does (`PK`)."
  [^bytes content]
  (and (<= 4 (alength content))
       (= 0x50 (aget content 0))
       (= 0x4B (aget content 1))))

(defn- replace-dir-from-zip!
  "Unpacks `zip` beside directory `target`, then puts the result in its
  place. `target` is untouched unless the whole archive unpacks."
  [^File target ^bytes zip]
  (when-not (zip? zip)
    (throw (ex-info "The CMS did not send a zip archive of images." {})))
  (let [parent   (.getParentFile target)
        zip-file (File/createTempFile (.getName target) ".zip" parent)
        new-dir  (io/file parent (str (.getName target) ".new"))
        old-dir  (io/file parent (str (.getName target) ".old"))]
    (try
      (io/copy zip zip-file)
      (fs/delete-dir new-dir)
      (.mkdirs new-dir)
      (unzip-file zip-file new-dir)
      (fs/delete-dir old-dir)
      (when (.exists target) (move! target old-dir))
      (try
        (move! new-dir target)
        (catch Exception e
          (when (.exists old-dir) (move! old-dir target))
          (throw e)))
      (finally
        (.delete zip-file)
        (fs/delete-dir new-dir)
        (fs/delete-dir old-dir)))))

;;; Downloads

(defn export-images-from-vms
  "Downloads the CMS's images into `public/files`, signing with `signer`."
  [signer url]
  (log-str "Beginning download of images from VMS...")
  (replace-dir-from-zip! (io/file (resource-file "public") "files")
                         (vms-get signer url "/clj/sync-images" "application/zip"))
  (log-str "Completed downloading images from VMS!"))

(defn export-from-vms
  "Downloads the VMS layout to `public/layout.msgpack`, signing with `signer`."
  [signer url]
  (log-str "Beginning download from VMS...")
  (replace-file! (io/file (resource-file "public") "layout.msgpack")
                 (vms-get signer url "/sync" "application/msgpack"))
  (reset-vms-version!)
  (log-str "Completed downloading from VMS!"))

(defn exec-export-from-vms
  "Downloads the layout for a build:
  `clojure -X:download-vms :url '\"https://...\"' :key-path '\"/path/key.pem\"' :key-id '\"behave-build-1\"'`.
  `:key-path` and `:key-id` may come from the environment instead (see
  [[signer-env-vars]]). Throws, so the build stops, unless the layout was
  downloaded."
  [{:keys [url] :as opts}]
  (export-from-vms (config->signer opts) url))
