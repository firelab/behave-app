(ns behave-cms.authentication.passkeys
  "Passkeys in the browser: sign in with one, or add one to the signed-in user.

  TURNED OFF for now: nothing requires this namespace, so it is not in the
  build, and the server answers 404 on the passkey routes unless
  `:auth :webauthn` is set. To bring passkeys back, require it from
  behave-cms.authentication.core and restore the UI (see git history).

  The server sends WebAuthn options as JSON with base64url fields. This
  namespace decodes them for `navigator.credentials`, then sends the resulting
  credential back as JSON, which is what the server's Yubico library expects."
  (:require [behave-cms.routes :refer [api-routes]]
            [bidi.bidi         :refer [path-for]]
            [clojure.string    :as str]
            [re-frame.core     :as rf]))

;;; Encoding

(defn- b64url->buffer
  "The bytes of the base64url string `s`, as an ArrayBuffer."
  [s]
  (let [b64 (-> s (str/replace "-" "+") (str/replace "_" "/"))
        pad (apply str (repeat (mod (- 4 (mod (count b64) 4)) 4) "="))
        bin (js/atob (str b64 pad))
        buf (js/Uint8Array. (count bin))]
    (dotimes [i (count bin)]
      (aset buf i (.charCodeAt bin i)))
    (.-buffer buf)))

(defn- decode-get-options
  "Options for `navigator.credentials.get` from the server's JSON."
  [json]
  (let [o  (js/JSON.parse json)
        pk (.-publicKey o)]
    (aset pk "challenge" (b64url->buffer (.-challenge pk)))
    o))

(defn- decode-create-options
  "Options for `navigator.credentials.create` from the server's JSON."
  [json]
  (let [o  (js/JSON.parse json)
        pk (.-publicKey o)]
    (aset pk "challenge" (b64url->buffer (.-challenge pk)))
    (aset (.-user pk) "id" (b64url->buffer (.-id (.-user pk))))
    (when-let [excluded (.-excludeCredentials pk)]
      (doseq [c (array-seq excluded)]
        (aset c "id" (b64url->buffer (.-id c)))))
    o))

;;; Ceremonies

(defn- run-ceremony!
  "Settles `promise` from a `navigator.credentials` call: `on-ok` gets the
  credential as JSON, `on-err` gets a message for the user."
  [promise on-ok on-err]
  (-> promise
      (.then (fn [cred]
               (if (and cred (.-toJSON cred))
                 (on-ok (.stringify js/JSON (.toJSON cred)))
                 (on-err "This browser did not return a passkey."))))
      (.catch (fn [e]
                (on-err (if (= "NotAllowedError" (.-name e))
                          "The passkey request was cancelled or timed out."
                          "This browser could not use a passkey."))))))

(rf/reg-fx
 :passkey/get
 (fn [{:keys [options on-credential on-error]}]
   (run-ceremony! (.. js/navigator -credentials (get (decode-get-options options)))
                  #(rf/dispatch (conj on-credential %))
                  #(rf/dispatch (conj on-error {:response {:message %}})))))

(rf/reg-fx
 :passkey/create
 (fn [{:keys [options on-credential on-error]}]
   (run-ceremony! (.. js/navigator -credentials (create (decode-create-options options)))
                  #(rf/dispatch (conj on-credential %))
                  #(rf/dispatch (conj on-error {:response {:message %}})))))

(rf/reg-fx
 :passkey/alert
 (fn [message]
   (js/alert message)))

;;; Sign-in

(rf/reg-event-fx
 :auth/passkey-sign-in
 (fn [{db :db} [_ redirect-to]]
   {:db          (assoc-in db [:state :loading?] true)
    :api/request {:method     :post
                  :uri        (path-for api-routes :api/passkey-sign-in-options)
                  :fn-args    [(or redirect-to "/")]
                  :on-success :auth/passkey-options
                  :on-error   :auth/login-error}}))

(rf/reg-event-fx
 :auth/passkey-options
 (fn [_ [_ body [redirect-to]]]
   {:passkey/get {:options       (:options body)
                  :on-credential [:auth/passkey-sign-in-finish (:challenge-id body) redirect-to]
                  :on-error      [:auth/login-error]}}))

(rf/reg-event-fx
 :auth/passkey-sign-in-finish
 (fn [_ [_ challenge-id redirect-to credential]]
   {:api/request {:method     :post
                  :uri        (path-for api-routes :api/passkey-sign-in)
                  :data       {:challenge-id challenge-id :credential credential}
                  :fn-args    [(or redirect-to "/")]
                  :on-success :auth/login-success
                  :on-error   :auth/login-error}}))

;;; Adding a passkey to the signed-in user

(rf/reg-event-fx
 :passkeys/register
 (fn [_ _]
   {:api/request {:method     :post
                  :uri        (path-for api-routes :api/passkey-register-options)
                  :on-success :passkeys/options
                  :on-error   :passkeys/failed}}))

(rf/reg-event-fx
 :passkeys/options
 (fn [_ [_ body]]
   {:passkey/create {:options       (:options body)
                     :on-credential [:passkeys/finish (:challenge-id body)]
                     :on-error      [:passkeys/failed]}}))

(rf/reg-event-fx
 :passkeys/finish
 (fn [_ [_ challenge-id credential]]
   {:api/request {:method     :post
                  :uri        (path-for api-routes :api/passkey-register)
                  :data       {:challenge-id challenge-id
                               :credential   credential
                               :label        (str "Passkey added "
                                                  (.toLocaleDateString (js/Date.)))}
                  :on-success :passkeys/added
                  :on-error   :passkeys/failed}}))

(rf/reg-event-fx
 :passkeys/added
 (fn [_ _]
   {:passkey/alert "Passkey added. You can now sign in with it."
    :fx            [[:dispatch [:security/load]]]}))

(rf/reg-event-fx
 :passkeys/failed
 (fn [_ [_ response]]
   {:passkey/alert (or (get-in response [:response :message])
                       "The passkey could not be added.")}))
