(ns behave.download-vms
  "Downloads the VMS layout and images from the CMS. Each request carries a
  60-second service JWT signed with a Behave private key: the server's key in
  production, or the release build's key in CI. The CMS picks the public key
  by the token's `kid`."
  (:require [behave.views         :refer [reset-vms-version!]]
            [clj-http.client      :as client]
            [clojure.java.io      :as io]
            [date-utils.interface :refer [today]]
            [file-utils.interface :refer [resource-file unzip-file]]
            [jwt.interface        :as jwt]
            [logging.interface    :refer [log-str]]
            [me.raynes.fs         :as fs]))

(def ^:private default-url "https://firelab.sig-gis.com")

(def ^:private signer-env-vars
  {:key-path "BEHAVE_JWT_PRIVATE_KEY_PATH"
   :key-id   "BEHAVE_JWT_KEY_ID"})

(defn config->signer
  "`{:key-path :key-id}` for signing service tokens: from `opts` (e.g. the
  `:vms` config), else from the environment variables in `signer-env-vars`."
  [opts]
  (let [result (merge-with #(or %1 %2)
                           (select-keys opts [:key-path :key-id])
                           (update-vals signer-env-vars #(System/getenv %)))]
    (when-not (and (:key-path result) (:key-id result))
      (throw (ex-info "VMS sync needs :key-path and :key-id (or BEHAVE_JWT_PRIVATE_KEY_PATH and BEHAVE_JWT_KEY_ID)"
                      {})))
    result))

(defn- service-token [{:keys [key-path key-id]}]
  (jwt/sign {:iss "behave" :aud "cms" :sub "behave" :typ "service" :scope "vms:export"}
            (jwt/private-key key-path)
            60
            key-id))

(defn- vms-get
  "GETs `path` from the VMS. A connection failure is logged and returns
  `{:status nil}`, so an unreachable CMS never takes Behave down."
  [key-signer url path accept]
  (try
    (client/get (str (or url default-url) path)
                {:as               :byte-array
                 :throw-exceptions false
                 :headers          {"Accept"        accept
                                    "Authorization" (str "Bearer " (service-token key-signer))}})
    (catch java.io.IOException e
      (log-str "VMS request to " path " failed: " (.getMessage e))
      {:status nil})))

(defn export-images-from-vms
  "Downloads the CMS's images, signing with `key-signer`. Returns the HTTP status."
  [key-signer & [url]]
  (log-str "Beginning download of images from VMS...")
  (let [{:keys [status body]} (vms-get key-signer url "/clj/sync-images" "application/zip")
        file                  (io/file (resource-file "public") (format "images-%s.zip" (today)))]
    (log-str "VMS images response: " status)
    (when (= status 200)
      (let [files-dir (io/file (resource-file "public") "files")]
        (io/copy body file)
        (when (.exists files-dir) (fs/delete-dir files-dir))
        (unzip-file file files-dir))
      (log-str "Completed downloading images from VMS!"))
    status))

(defn export-from-vms
  "Downloads the VMS layout, signing with `key-signer`. Returns the HTTP status."
  [key-signer & [url]]
  (log-str "Beginning download from VMS...")
  (let [{:keys [status body]} (vms-get key-signer url "/sync" "application/msgpack")
        file                  (io/file (resource-file "public") "layout.msgpack")]
    (log-str "VMS layout response: " status)
    (when (= status 200)
      (io/copy body file)
      (reset-vms-version!)
      (log-str "Completed downloading from VMS!"))
    status))

(defn exec-export-from-vms
  "`clojure -X:download-vms :url '\"https://...\"' :key-path '\"/path/key.pem\"'
  :key-id '\"behave-build-1\"'`. `:key-path` and `:key-id` may instead come from
  BEHAVE_JWT_PRIVATE_KEY_PATH and BEHAVE_JWT_KEY_ID. Throws unless the CMS
  answers 200, so a build never ships a stale layout."
  [{:keys [url] :as opts}]
  (let [status (export-from-vms (config->signer opts) url)]
    (when-not (= 200 status)
      (throw (ex-info (str "VMS download failed with status " status) {:status status})))))
