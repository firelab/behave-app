(ns behave-cms.auth.second-factor
  "Which second factor a user owes at sign-in, and whether they gave it.

  A user with a confirmed authenticator app owes a six-digit app code, or one
  recovery code. Anyone else owes the emailed code, until they enrol. An
  emailed code is never accepted from a user who has enrolled.

  Passkeys do not come through here. A passkey is a complete sign-in on its
  own (see `behave-cms.auth.passkeys`)."
  (:require [behave-cms.auth.crypto   :as crypto]
            [behave-cms.auth.otp      :as otp]
            [behave-cms.auth.recovery :as recovery]
            [behave-cms.auth.store    :as store]
            [behave-cms.auth.tokens   :as tokens]
            [behave-cms.auth.totp     :as totp]
            [logging.interface        :refer [log-str]])
  (:import [java.util Date]))

(def ^:private audit-events
  "Every event `audit!` accepts."
  #{"enrol-begin" "enrol-confirm" "enrol-cancel" "sign-in-ok" "sign-in-fail"
    "recovery-regenerated" "disabled" "admin-reset"})

(defn audit!
  "Logs a second-factor event for `user-uuid`, with optional detail strings.
  Lines carry the user's UUID and the event, never a code, secret, recovery
  code or password. Throws for an event name not in `audit-events`."
  [event user-uuid & details]
  (when-not (contains? audit-events event)
    (throw (ex-info "Unknown second-factor audit event" {:event event})))
  (log-str "second-factor " event " user=" user-uuid
           (apply str (map #(str " " %) details))))

(defn method
  "The second factor `user` owes: `:totp` once an authenticator app is
  confirmed, else `:email`."
  [user]
  (if (store/totp-enrolled? user) :totp :email))

(defn- check-totp
  "`:ok` when `code` is the user's current app code and it is not a replay."
  [conn user code ^Date now]
  (if-let [secret (crypto/decrypt (tokens/totp-keyring) (:user/totp-secret user))]
    (let [outcome (totp/check (totp/base32-decode secret)
                              (quot (.getTime now) 1000)
                              (:user/totp-last-step user)
                              code)]
      (if (and (vector? outcome) (store/record-totp-step! conn user (second outcome)))
        :ok
        (do (when (= :replay outcome)
              (log-str "totp code replayed user=" (:user/uuid user)))
            :wrong)))
    :wrong))

(defn- check-email
  "`:ok` when `code` is the user's live emailed code. Counts the attempt."
  [conn user code ^Date now]
  (let [outcome (otp/check (tokens/otp-pepper) user code now)]
    (if (and (#{:ok :wrong} outcome)
             (store/record-attempt! conn user outcome)
             (= :ok outcome))
      :ok
      :wrong)))

(defn check!
  "The outcome of `code` as the second factor for `user` at `now`: `:ok` or
  `:wrong`. With `:recovery? true`, `code` is a recovery code, which only an
  enrolled user can have. Otherwise the method from [[method]] decides."
  [conn user {:keys [code recovery? now]}]
  (let [code (str code)]
    (cond
      recovery?                     (if (recovery/use! conn user code) :ok :wrong)
      (= :totp (method user))       (check-totp conn user code now)
      :else                         (check-email conn user code now))))
