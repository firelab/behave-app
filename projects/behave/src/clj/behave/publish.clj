(ns behave.publish
  "`POST /api/vms-sync`: the CMS's Publish button asks Behave to pull the
  latest VMS. The request must carry a service token signed by the CMS (`iss`
  `cms`, `aud` `behave`, scope `vms:sync`, at most 60 seconds). Behave checks
  it with the public key its `kid` names in `:vms :cms-public-keys`, or in
  BEHAVE_CMS_JWT_PUBLIC_KEYS as `kid=path,...`. With no key configured, as in
  the desktop app, every request gets 401.

  The pull runs in the background: the request that starts it gets 202, and
  any request while it runs gets 409."
  (:require [config.interface  :refer [get-config]]
            [jwt.interface     :as jwt]
            [logging.interface :refer [exception-classes log-str]]))

(def ^:private expected-claims {:iss "cms" :aud "behave" :scope "vms:sync"})

(defonce ^:private running? (atom false))

;;; Keys

(defn- cms-key-paths []
  (or (get-config :vms :cms-public-keys)
      (some-> (System/getenv "BEHAVE_CMS_JWT_PUBLIC_KEYS") (jwt/parse-kid-paths))))

(def ^:private read-public-key (memoize jwt/public-key))

(defn- cms-public-keys
  "Map of kid to public key. A key file that can't be read is logged and
  left out, so tokens naming it are refused."
  []
  (reduce-kv (fn [acc kid path]
               (try
                 (assoc acc kid (read-public-key path))
                 (catch Exception e
                   (log-str "Could not read the CMS public key " kid " at " path ": " (exception-classes e))
                   acc)))
             {}
             (cms-key-paths)))

;;; Handler

(defn- sync-request?
  "Whether the CMS signed `request` to ask for a VMS sync."
  [request]
  (some? (some-> (jwt/bearer-token request)
                 (jwt/verify-service (cms-public-keys) expected-claims))))

(defn- run-in-background! [sync!]
  (future
    (try
      (sync!)
      (log-str "VMS sync finished")
      (catch Exception e
        (log-str "VMS sync failed: " (ex-message e)))
      (finally
        (reset! running? false)))))

(defn handler
  "Ring handler for `POST /api/vms-sync`. `sync!` does the pull and returns
  when it is done."
  [sync! {:keys [request-method] :as request}]
  (cond
    (not= :post request-method)
    {:status 405 :headers {"Allow" "POST"} :body "Method Not Allowed"}

    (not (sync-request? request))
    {:status 401 :body "Unauthorized"}

    (not (compare-and-set! running? false true))
    (do (log-str "VMS sync requested by the CMS while one is running")
        {:status 409 :body "A VMS sync is already running."})

    :else
    (do (log-str "VMS sync requested by the CMS")
        (run-in-background! sync!)
        {:status 202 :body "VMS sync started."})))
