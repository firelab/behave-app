(ns behave-cms.auth.login
  "Ring handlers for CMS login: a password, then a 6-digit code sent by email.

  1. `POST /api/login` checks the password. A trusted device gets a session
     straight away; anyone else gets a code by email and an `mfa` cookie.
  2. `POST /api/verify-code` trades the `mfa` cookie and the code for a
     `session` cookie, plus a `device` cookie when asked to trust the device.
  3. `POST /api/resend-code` and `POST /api/logout`.

  Every answer to a bad email or password is the same, and the hash check runs either
  way, so login does not reveal which emails have accounts."
  (:require [behave-cms.auth.client-ip     :refer [request-ip]]
            [behave-cms.auth.recovery      :as recovery]
            [behave-cms.auth.second-factor :as second-factor :refer [audit!]]
            [behave-cms.auth.store         :as store]
            [behave-cms.auth.tokens        :as tokens]
            [behave-cms.store              :refer [default-conn]]
            [behave-cms.utils.mail         :refer [send-mail]]
            [behave-cms.views              :refer [data-response]]
            [clojure.string                :as str]
            [datomic.api                   :as d]
            [logging.interface             :refer [log-str]]
            [otp.interface                 :as otp]
            [passwords.interface           :as passwords]
            [rate-limit.interface          :as rl])
  (:import [java.util Date UUID]))

;;; Limits and Messages

(def ^:private fifteen-minutes-ms (* 15 60 1000))

(def ^:private limits
  "Hits allowed per key in each 15-minute window."
  {:login-ip    20
   :login-email 10
   :verify-ip   30
   :verify-user 10
   :resend-ip   10
   :resend-user 5})

(defn- message [status text]
  (data-response {:message text} {:status status}))

(def ^:private bad-credentials (message 401 "Invalid email or password."))
(def ^:private bad-code (message 401 "That code is invalid or has expired."))
(def ^:private login-expired (message 401 "Your login has expired. Please log in again."))
(def ^:private too-many (message 429 "Too many attempts. Please wait a few minutes and try again."))
(def ^:private resend-too-soon (message 429 "Please wait a minute before asking for another code."))
(def ^:private app-code-only
  (message 409 "Your sign-in uses your authenticator app. No code is emailed."))

;;; Helpers

(defn- allowed?
  "Counts a hit on every `[limit-key id]` pair; true when none is over its limit."
  [& pairs]
  (every? true? (mapv (fn [[k id]] (rl/allow! (str (name k) ":" id) (limits k) fifteen-minutes-ms))
                      pairs)))

(defn- api-args [request]
  (let [args (get-in request [:params :api-args])]
    (if (map? args) args {})))

(defn- ip [request]
  (request-ip request))

(defn password-ok?
  "True when `password` is `user`'s password. The hash check runs even when
  there is no such user, so timing doesn't reveal which emails have accounts."
  [user password]
  (passwords/valid? password (:user/password user)))

(defn- upgrade-hash!
  "Replaces `user`'s hash after a correct `password` when it was made with
  older Argon2id settings."
  [conn user password]
  (when (passwords/rehash? (:user/password user))
    (store/set-password-hash! conn user (passwords/hash-password password))))

(defn- code-email [code]
  (format (str "Your FireLab CMS login code is:\n\n"
               "  %s\n\n"
               "It works once and expires in 10 minutes.\n\n"
               "If you did not just try to log in, someone else knows your password. "
               "Reset it now.\n\n"
               "The FireLab Team")
          code))

(defn- send-code! [email code]
  (future
    (try
      (send-mail email nil nil "[FireLab] Your login code" (code-email code) "text/plain")
      (catch Exception e
        (log-str "Could not send a login code email: " (.getMessage e))))))

(defn- issue-code!
  "Emails `user` a new code, unless one went out less than a minute ago."
  [conn user now]
  (when (otp/resend-allowed? (store/login-code user) now)
    (let [code (otp/new-code)]
      (store/save-code! conn user (otp/code-hash (tokens/otp-pepper) code) now)
      (send-code! (:user/email user) code))))

(defn- pending-login
  "The claims of `request`'s `mfa` cookie, or nil."
  [request]
  (some-> (tokens/cookie request :mfa) (tokens/read-user-token :mfa)))

(defn- trusted-device? [db user request now]
  (let [claims (some-> (tokens/cookie request :device) (tokens/read-user-token :device))]
    (and (some? claims)
         (= (:user/uuid user) (:sub claims))
         (store/trusted-device? db (:sub claims) (:jti claims) now))))

(defn session-response
  "The response that signs `user` in with `body` as its data: a session cookie
  at the user's current token version, and no `mfa` cookie."
  [user body]
  (-> (data-response body)
      (tokens/set-cookie :session (tokens/session-token (:user/uuid user) (store/token-version user)))
      (tokens/clear-cookie :mfa)))

(defn start-session
  "The response that signs `user` in: a session cookie, and no `mfa` cookie."
  [user]
  (session-response user {:mfa-required? false}))

(defn- remember-device [response conn user ^Date now]
  (let [device-uuid (str (UUID/randomUUID))
        expires-at  (Date. (+ (.getTime now) (* 1000 (tokens/ttl-secs :device))))]
    (store/trust-device! conn user device-uuid expires-at)
    (tokens/set-cookie response :device (tokens/device-token (:user/uuid user) device-uuid))))

(defn- second-factor-begun
  "The answer to a correct password for a user who must now give a second
  factor. An app-code user gets no email, and the answer says so. Everyone else
  gets the emailed code, as before."
  [conn user now]
  (if (= :totp (second-factor/method user))
    (data-response {:mfa-required? true :method "totp"})
    (do (issue-code! conn user now)
        (data-response {:mfa-required? true}))))

;;; Request Identity

(defn session-user
  "The user entity whose session cookie `request` carries, or nil. A session
  is valid only while its `ver` matches the user's token version."
  [request]
  (when-let [claims (some-> (tokens/cookie request :session) (tokens/read-user-token :session))]
    (when-let [user (store/user-by-uuid (d/db (default-conn)) (:sub claims))]
      (when (= (:ver claims) (store/token-version user))
        user))))

(defn session-user-uuid
  "The UUID of the user whose session cookie `request` carries, or nil."
  [request]
  (:user/uuid (session-user request)))

(defn service-request?
  "True when `request` carries a Behave service token scoped to `vms:export`."
  [request]
  (some? (some-> (tokens/bearer-token request) (tokens/read-service-token "vms:export"))))

;;; Handlers

(defn login!
  "`POST /api/login` with `{:email :password}`."
  [request]
  (let [{:keys [email password]} (api-args request)
        now                      (Date.)]
    (if-not (allowed? [:login-ip (ip request)] [:login-email (str/lower-case (str email))])
      too-many
      (let [conn (default-conn)
            db   (d/db conn)
            user (store/user-by-email db email)]
        (cond
          (not (password-ok? user password))    bad-credentials
          :else
          (do (upgrade-hash! conn user password)
              (if (trusted-device? db user request now)
                (start-session user)
                (tokens/set-cookie (second-factor-begun conn user now)
                                   :mfa (tokens/mfa-token (:user/uuid user))))))))))

(defn- sign-in-body
  "The answer to a second factor that was accepted. An emailed-code user who
  has not enrolled is asked to set up an authenticator app next. A recovery
  code reports how many are left."
  [conn user recovery?]
  (cond-> {:mfa-required? false}
    (not (store/totp-enrolled? user)) (assoc :enrol-prompt? true)
    recovery?                         (assoc :recovery-codes-left
                                             (recovery/left (d/db conn) user))))

(defn- accept-code [request conn user now]
  (let [{:keys [code trust-device? method]} (api-args request)
        recovery?                           (= "recovery" method)
        outcome                             (second-factor/check!
                                             conn user
                                             {:code code :recovery? recovery? :now now})]
    (audit! (if (= :ok outcome) "sign-in-ok" "sign-in-fail")
            (:user/uuid user)
            (cond recovery?                     "recovery"
                  (= :totp (second-factor/method user)) "app"
                  :else                         "email"))
    (if (= :ok outcome)
      (cond-> (session-response user (sign-in-body conn user recovery?))
        (true? trust-device?) (remember-device conn user now))
      bad-code)))

(defn verify-code!
  "`POST /api/verify-code` with `{:code :trust-device?}`; needs the `mfa` cookie."
  [request]
  (let [claims (pending-login request)]
    (cond
      (nil? claims)
      login-expired

      (not (allowed? [:verify-ip (ip request)] [:verify-user (:sub claims)]))
      too-many

      :else
      (let [conn (default-conn)]
        (if-let [user (store/user-by-uuid (d/db conn) (:sub claims))]
          (accept-code request conn user (Date.))
          login-expired)))))

(defn resend-code!
  "`POST /api/resend-code`; needs the `mfa` cookie. One code a minute at most."
  [request]
  (let [claims (pending-login request)
        conn   (default-conn)
        user   (some->> (:sub claims) (store/user-by-uuid (d/db conn)))
        now    (Date.)]
    (cond
      (nil? user)                                                               login-expired
      (store/totp-enrolled? user)                                               app-code-only
      (not (allowed? [:resend-ip (ip request)] [:resend-user (:user/uuid user)])) too-many
      (not (otp/resend-allowed? (store/login-code user) now))                   resend-too-soon
      :else (do (issue-code! conn user now)
                (data-response {:message "We sent you a new code."})))))

(defn logout!
  "`POST /api/logout`. Revokes all of the user's sessions, everywhere."
  [request]
  (when-let [user-uuid (session-user-uuid request)]
    (let [conn (default-conn)]
      (store/bump-token-version! conn (store/user-by-uuid (d/db conn) user-uuid))))
  (-> (data-response {:message "Logged out."})
      (tokens/clear-cookie :session)
      (tokens/clear-cookie :mfa)))

(def handlers
  "Login API route handlers, keyed by route. Each takes the Ring request."
  {:api/login       login!
   :api/verify-code verify-code!
   :api/resend-code resend-code!
   :api/logout      logout!})
