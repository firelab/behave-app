(ns behave-cms.auth.totp-enrol
  "Ring handlers for the authenticator app: enrol, confirm, cancel, new
  recovery codes, turn off, and a super-admin reset.

  Enrolling needs the current password, so a stolen session cookie cannot
  add a second factor and lock the owner out. Turning the app off, or getting
  new recovery codes, needs the password and a current app code. Each change
  bumps the token version where the caller's own session must be reissued,
  and is audit-logged (see [[second-factor/audit!]])."
  (:require [behave-cms.auth.crypto         :as crypto]
            [behave-cms.auth.login          :as login]
            [behave-cms.auth.recovery       :as recovery]
            [behave-cms.auth.second-factor  :as second-factor :refer [audit!]]
            [behave-cms.auth.store          :as store]
            [behave-cms.auth.tokens         :as tokens]
            [behave-cms.auth.totp           :as totp]
            [behave-cms.store               :refer [default-conn]]
            [behave-cms.views               :refer [data-response]]
            [clojure.string                 :as str]
            [config.interface               :refer [get-config]]
            [datomic.api                    :as d]
            [rate-limit.interface :as rl])
  (:import [com.google.zxing BarcodeFormat]
           [com.google.zxing.common BitMatrix]
           [com.google.zxing.qrcode QRCodeWriter]
           [java.util Date]))

;;; Limits and Messages

(def ^:private fifteen-minutes-ms (* 15 60 1000))

(def ^:private enrol-limit
  "Password and code attempts allowed per user in each 15-minute window."
  5)

(defn- message [status text]
  (data-response {:message text} {:status status}))

(def ^:private not-signed-in (message 401 "Please sign in."))
(def ^:private bad-password (message 401 "That password is not right."))
(def ^:private bad-code (message 401 "That code is not right. Check the time on your phone and try again."))
(def ^:private pending-expired (message 409 "That set-up has expired. Start again."))
(def ^:private not-enrolled (message 409 "Set up an authenticator app first."))
(def ^:private too-many (message 429 "Too many attempts. Please wait a few minutes and try again."))
(def ^:private not-super-admin (message 403 "Only super-admins can reset a second factor."))

;;; Helpers

(defn- api-args [request]
  (let [args (get-in request [:params :api-args])]
    (if (map? args) args {})))

(defn- allowed? [user]
  (rl/allow! (str "enrol-user:" (:user/uuid user)) enrol-limit fifteen-minutes-ms))

(defn- issuer
  "The name the authenticator app shows for this CMS, from `:auth :totp-issuer`."
  []
  (get-config :auth :totp-issuer))

(defn check-config!
  "Throws unless `:auth :totp-issuer` is configured. Called at startup."
  []
  (when-not (and (string? (issuer)) (seq (issuer)))
    (throw (ex-info "Set :auth :totp-issuer in config.edn" {}))))

(defn- qr-svg
  "`text` as a QR code in SVG: one path, with a white background and the quiet
  zone the QR standard asks for. Only the module pattern is in the markup."
  [^String text]
  (let [^BitMatrix m (.encode (QRCodeWriter.) text BarcodeFormat/QR_CODE 0 0)
        n            (.getWidth m)
        cells        (for [y (range n) x (range n) :when (.get m (int x) (int y))]
                       (str "M" x " " y "h1v1h-1z"))]
    (str "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 " n " " n "\""
         " shape-rendering=\"crispEdges\">"
         "<rect width=\"" n "\" height=\"" n "\" fill=\"#fff\"/>"
         "<path fill=\"#000\" d=\"" (str/join cells) "\"/></svg>")))

(defn- sealed-of
  "`secret` (bytes) sealed for storage, as the text of its base32 form."
  [^bytes secret]
  (crypto/encrypt (tokens/totp-key) (totp/base32-encode secret)))

(defn- code-ok?
  "The step `code` matches for the sealed secret `sealed` at `now`, or nil."
  [sealed code ^Date now]
  (when-let [secret (crypto/decrypt (tokens/totp-keyring) sealed)]
    (let [outcome (totp/check (totp/base32-decode secret)
                              (quot (.getTime now) 1000)
                              nil
                              code)]
      (when (vector? outcome) (second outcome)))))

(defn- second-factor-check
  "`:ok` when `code` is `user`'s current app code, else `:wrong`."
  [conn user code]
  (second-factor/check! conn user {:code code :now (Date.)}))

;;; Handlers

(defn second-factors!
  "`GET /api/second-factors`: the signed-in user's authenticator app and
  recovery codes, without any secret."
  [request]
  (if-let [user (login/session-user request)]
    (let [db  (d/db (default-conn))
          now (Date.)]
      (data-response {:app-enrolled?       (store/totp-enrolled? user)
                      :app-enrolled-at     (:user/totp-enrolled-at user)
                      :enrol-pending?      (some? (store/pending-totp-secret user now))
                      :recovery-codes-left (recovery/left db user)}))
    not-signed-in))

(defn enrol-begin!
  "`POST /api/totp/enrol/begin` with `{:password}`. Starts an enrolment and
  answers with the secret, the `otpauth://` URI and a QR code. Nothing is
  active until [[enrol-confirm!]], so an enrolled user can start a replacement
  this way, for example after signing in with a recovery code."
  [request]
  (if-let [user (login/session-user request)]
    (let [{:keys [password]} (api-args request)]
      (cond
        (not (allowed? user))                  too-many
        (not (login/password-ok? user password)) bad-password
        :else
        (let [conn   (default-conn)
              secret (totp/new-secret)
              uri    (totp/otpauth-uri (issuer) (:user/email user) secret)]
          (store/begin-enrolment! conn user (sealed-of secret) (Date.))
          (audit! "enrol-begin" (:user/uuid user))
          (data-response {:secret      (totp/secret-groups (totp/base32-encode secret))
                          :otpauth-uri uri
                          :qr-svg      (qr-svg uri)}))))
    not-signed-in))

(defn enrol-confirm!
  "`POST /api/totp/enrol/confirm` with `{:code}`. The first correct code
  confirms the app. Answers with the ten recovery codes, once, and a session
  at the new token version, since every older session is now revoked."
  [request]
  (if-let [user (login/session-user request)]
    (let [{:keys [code]} (api-args request)
          conn           (default-conn)
          now            (Date.)
          sealed         (store/pending-totp-secret user now)]
      (cond
        (not (allowed? user))     too-many
        (nil? sealed)             pending-expired
        :else
        (if-let [step (code-ok? sealed (str code) now)]
          (let [codes (recovery/new-codes)]
            (if (store/confirm-enrolment! conn user sealed step
                                          (recovery/hashes codes) now)
              (do (audit! "enrol-confirm" (:user/uuid user))
                  (login/session-response
                   (store/user-by-uuid (d/db conn) (:user/uuid user))
                   {:recovery-codes codes}))
              bad-code))
          bad-code)))
    not-signed-in))

(defn enrol-cancel!
  "`POST /api/totp/enrol/cancel`: forgets a pending enrolment."
  [request]
  (if-let [user (login/session-user request)]
    (do (store/cancel-enrolment! (default-conn) user)
        (data-response {:message "Cancelled."}))
    not-signed-in))

(defn- with-password-and-code
  "Runs `f` when the request's password and app code are both right, after
  the rate limit. `f` gets the user and the connection."
  [request f]
  (if-let [user (login/session-user request)]
    (let [{:keys [password code]} (api-args request)
          conn                    (default-conn)]
      (cond
        (not (allowed? user))                    too-many
        (not (store/totp-enrolled? user))        not-enrolled
        (not (login/password-ok? user password)) bad-password
        (not= :ok (second-factor-check conn user (str code))) bad-code
        :else (f user conn)))
    not-signed-in))

(defn regenerate-recovery!
  "`POST /api/totp/recovery-codes` with `{:password :code}`. Replaces the
  recovery codes and answers with the new set, once."
  [request]
  (with-password-and-code
    request
    (fn [user conn]
      (let [codes (recovery/issue! conn user)]
        (audit! "recovery-regenerated" (:user/uuid user))
        (data-response {:recovery-codes codes})))))

(defn disable!
  "`POST /api/totp/disable` with `{:password :code}`. Turns the app off,
  clears the recovery codes and reissues the caller's session."
  [request]
  (with-password-and-code
    request
    (fn [user conn]
      (store/clear-second-factors! conn user)
      (audit! "disabled" (:user/uuid user))
      (login/session-response (store/user-by-uuid (d/db conn) (:user/uuid user))
                              {:message "Authenticator app turned off."}))))

(defn admin-reset!
  "`POST /api/totp/admin-reset` with `{:email}`. Super-admins only. Clears every
  second factor the named user has (app, recovery codes, pending set-up and
  passkeys) and signs that user out everywhere, so they fall back to the
  emailed code."
  [request]
  (let [actor (:session request)]
    (if-not (:super-admin? actor)
      not-super-admin
      (let [email (:email (api-args request))
            conn  (default-conn)
            user  (store/user-by-email (d/db conn) email)]
        (if-not user
          (message 404 "No user has that email.")
          (do (store/clear-second-factors! conn user)
              (store/retract-passkeys! conn user)
              (audit! "admin-reset" (:user/uuid user) (str "by=" (:user-uuid actor)))
              (data-response {:message (str "Reset the second factors for " email ".")})))))))

(def handlers
  "Authenticator-app API handlers, keyed by route. Each takes the Ring request."
  {:api/second-factors           second-factors!
   :api/totp-enrol-begin         enrol-begin!
   :api/totp-enrol-confirm       enrol-confirm!
   :api/totp-enrol-cancel        enrol-cancel!
   :api/totp-recovery-regenerate regenerate-recovery!
   :api/totp-disable             disable!
   :api/totp-admin-reset         admin-reset!})
