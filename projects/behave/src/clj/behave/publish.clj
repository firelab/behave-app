(ns behave.publish
  "`POST /api/vms-sync`: the CMS's Publish button asks Behave to pull the
  latest VMS. The request must carry a service JWT signed by the CMS (aud
  `behave`, scope `vms:sync`, at most 60 s), verified with the public key its
  `kid` names in `:vms :cms-public-keys` (or BEHAVE_CMS_JWT_PUBLIC_KEYS as
  `kid=path,...`). Dev mode is no exception.

  The sync runs in the background: the first request gets 202, and any
  request while a sync is running gets 409. Behave then pulls from the CMS
  exactly as at startup, signing with its own key."
  (:require [clojure.string   :as str]
            [config.interface :refer [get-config]]
            [jwt.interface    :as jwt]
            [logging.interface :refer [log-str]]))

(def ^:private expected-claims {:iss "cms" :aud "behave" :typ "service"})

(def ^:private max-ttl-secs 60)

(defonce ^:private running? (atom false))

;;; Keys

(defn- parse-kid-paths [s]
  (into {}
        (keep #(let [[kid path] (map str/trim (str/split % #"=" 2))]
                 (when (and (seq kid) (seq path)) [kid path])))
        (str/split s #",")))

(defn- cms-key-paths []
  (or (get-config :vms :cms-public-keys)
      (some-> (System/getenv "BEHAVE_CMS_JWT_PUBLIC_KEYS") (parse-kid-paths))
      {}))

(def ^:private read-public-key (memoize jwt/public-key))

(defn- cms-public-keys []
  (update-vals (cms-key-paths) read-public-key))

;;; Verification

(defn- bearer-token [request]
  (some->> (get-in request [:headers "authorization"])
           (re-matches #"(?i)Bearer\s+(\S+)")
           (second)))

(defn sync-claims
  "The claims of `request`'s Bearer token when the CMS signed it to ask for a
  VMS sync, else nil."
  [request]
  (when-let [claims (some-> (bearer-token request)
                            (jwt/verify (cms-public-keys) expected-claims))]
    (when (and (= "vms:sync" (:scope claims))
               (<= (- (:exp claims) (:iat claims)) max-ttl-secs))
      claims)))

;;; Handler

(defn- run-in-background! [sync!]
  (future
    (try
      (sync!)
      (log-str "vms sync finished")
      (catch Exception e
        (log-str "vms sync failed: " (.getMessage e)))
      (finally
        (reset! running? false)))))

(defn handler
  "Ring handler for `POST /api/vms-sync`. `sync!` does the pull and blocks
  until it is done."
  [sync! {:keys [request-method] :as request}]
  (let [claims (sync-claims request)]
    (cond
      (not= :post request-method)
      {:status 405 :body "Method Not Allowed"}

      (nil? claims)
      {:status 401 :body "Unauthorized"}

      (not (compare-and-set! running? false true))
      (do (log-str "vms sync requested by " (:sub claims) " while one is running")
          {:status 409 :body "A VMS sync is already running."})

      :else
      (do (log-str "vms sync triggered by " (:sub claims))
          (run-in-background! sync!)
          {:status 202 :body "VMS sync started."}))))
