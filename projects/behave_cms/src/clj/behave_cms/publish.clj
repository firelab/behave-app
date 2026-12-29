(ns behave-cms.publish
  "`POST /api/publish`: a super-admin asks every Behave in `:publish :targets`
  to pull the latest VMS now. Each target gets a 60-second service JWT signed
  by the CMS (see [[tokens/publish-token]]) on `POST <target>/api/vms-sync`.
  Behave answers 202 when it starts a sync and 409 when one is already
  running, then pulls from the CMS with its own key, as at startup."
  (:require [behave-cms.auth.login  :as login]
            [behave-cms.auth.tokens :as tokens]
            [behave-cms.views       :refer [data-response]]
            [clj-http.client        :as http]
            [config.interface       :refer [get-config]]
            [logging.interface      :refer [log-str]])
  (:import [java.io InterruptedIOException]
           [java.net ConnectException UnknownHostException]))

(def ^:private key-hint
  (str "Behave refused the CMS's token. Check that Behave's :vms :cms-public-keys "
       "holds this CMS's public key under the kid in the CMS's :auth :cms-key-id."))

(defn- outcome [status]
  (case (int status)
    202       {:outcome :accepted}
    409       {:outcome :already-running}
    (401 403) {:outcome :rejected :hint key-hint}
    {:outcome :failed}))

(defn- trigger!
  "Asks the Behave at `target` to sync. Never throws; returns the outcome."
  [target token]
  (try
    (let [{:keys [status]} (http/post (str target "/api/vms-sync")
                                      {:headers            {"Authorization" (str "Bearer " token)}
                                       :throw-exceptions   false
                                       :connection-timeout 5000
                                       :socket-timeout     10000})]
      (merge {:target target :status status} (outcome status)))
    (catch ConnectException _
      {:target target :outcome :unreachable})
    (catch UnknownHostException _
      {:target target :outcome :unreachable})
    (catch InterruptedIOException _
      {:target target :outcome :timeout})
    (catch Exception e
      {:target target :outcome :failed :error (.getMessage e)})))

(defn publish!
  "Triggers a VMS sync on each configured Behave. Super-admins only."
  [request]
  (let [user (login/session-user request)]
    (cond
      (nil? user)
      (data-response {:message "Please log in."} {:status 401})

      (not (true? (:user/super-admin? user)))
      (data-response {:message "Only super-admins can publish."} {:status 403})

      :else
      (let [email   (:user/email user)
            results (mapv #(trigger! % (tokens/publish-token email))
                          (get-config :publish :targets))]
        (log-str "Publish by " email ": " (pr-str (mapv (juxt :target :outcome) results)))
        (data-response {:results results})))))
