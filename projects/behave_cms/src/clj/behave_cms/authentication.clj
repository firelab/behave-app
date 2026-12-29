(ns behave-cms.authentication
  (:require [behave-cms.auth.client-ip  :refer [request-ip]]
            [behave-cms.auth.passwords  :as passwords]
            [behave-cms.auth.store      :as auth-store]
            [behave-cms.utils.mail      :refer [get-site-url email? send-mail]]
            [behave-cms.views           :refer [data-response]]
            [clojure.string             :as str]
            [datomic-store.main         :as s]
            [datomic.api                :as d]
            [logging.interface          :refer [log-str]]
            [rate-limit.interface       :as rl])
  (:import [java.net URLEncoder]
           [java.security MessageDigest SecureRandom]
           [java.util Date HexFormat]))

;;; Constants

(def users-table :users)

;;; Helpers

(defn default-conn []
  (when @s/datomic-conn
    @s/datomic-conn))

(def ^:private reset-ttl-ms
  "How long a password-reset link works."
  (* 60 60 1000))

(def ^:private invite-ttl-ms
  "How long an invitation's set-password link works."
  (* 7 24 60 60 1000))

(def ^:private email-change-ttl-ms
  "How long the link that confirms a new email address works."
  (* 60 60 1000))

(defonce ^:private ^SecureRandom rng (SecureRandom.))

(defn- new-reset-key
  "A random 256-bit key, hex-encoded. Only its [[key-hash]] is stored: the key
  itself goes out in the email and nowhere else."
  []
  (let [b (byte-array 32)]
    (.nextBytes rng b)
    (.formatHex (HexFormat/of) b)))

(defn- key-hash
  "The SHA-256 of `k`, hex-encoded: how reset, invitation and email-change keys
  are stored. A fast hash is enough: the keys are random."
  [^String k]
  (.formatHex (HexFormat/of) (.digest (MessageDigest/getInstance "SHA-256") (.getBytes k "UTF-8"))))

(defn- expires-in [ms]
  (Date. (+ (System/currentTimeMillis) ms)))

(defn- reset-key-valid?
  "True when `reset-key` hashes to `user`'s stored key hash (compared in
  constant time) and has not expired."
  [user reset-key]
  (let [stored  (:user/reset-key user)
        expires (:user/reset-key-expires-at user)]
    (boolean (and (string? stored) (string? reset-key) expires
                  (.before (Date.) expires)
                  (MessageDigest/isEqual (.getBytes ^String stored "UTF-8")
                                         (.getBytes ^String (key-hash reset-key) "UTF-8"))))))

(defn- email-change-key-valid?
  "True when `k` hashes to `user`'s pending email change (compared in constant
  time) and the change has not expired."
  [user k]
  (let [stored  (:user/email-change-hash user)
        expires (:user/email-change-expires-at user)]
    (boolean (and (string? stored) (string? k) expires
                  (.before (Date.) expires)
                  (MessageDigest/isEqual (.getBytes ^String stored "UTF-8")
                                         (.getBytes ^String (key-hash k) "UTF-8"))))))

(defn- only-public-cols
  "The fields of `user` (a `:user/*` entity) that are safe to send back."
  [user]
  {:uuid  (str (:user/uuid user))
   :email (:user/email user)
   :name  (:user/name user)})

(defn- email-taken?
  [conn email]
  (and (email? email)
       (some? (s/q '[:find ?e .
                     :in $ ?email
                     :where [?e :user/email ?email]]
                   conn email))))

(defn- is-super-admin? [conn email]
  (some? (s/q '[:find ?admin .
                :in $ ?email
                :where [?e :user/email ?email]
                [?e :user/super-admin? ?admin]]
              conn email)))

(defn- get-user-id [conn email]
  (s/q '[:find ?e .
         :in $ ?email
         :where [?e :user/email ?email]]
       conn email))

(defn- get-user [conn email]
  (when-let [user-id (get-user-id conn email)]
    (s/entity conn {:db/id user-id})))

(defn- create-user!
  "Creates an unverified user; returns the invitation key for the email."
  [conn email name]
  (let [k (new-reset-key)]
    (s/create! conn {:user/uuid                 (str (random-uuid))
                     :user/email                email
                     :user/name                 name
                     :user/verified?            false
                     :user/super-admin?         false
                     :user/reset-key            (key-hash k)
                     :user/reset-key-expires-at (expires-in invite-ttl-ms)})
    k))

(defn- super-admin-exists? [conn]
  (some? (s/q '[:find ?e . :where [?e :user/super-admin? true]] conn)))

(defn- set-password-url [email k]
  (format "%s/reset-password?email=%s&reset-key=%s"
          (get-site-url) (URLEncoder/encode ^String email "UTF-8") k))

(defn first-super-admin!
  "Adds the first super-admin, `full-name` at `email`, with no password.
  Returns `{:link url}`, a set-password link that works for an hour, or
  `{:error message}` with nothing added. It refuses once any super-admin
  exists, so it works once per database."
  [conn email full-name]
  (cond
    (not (email? email))       {:error (str "Not an email address: " email)}
    (str/blank? full-name)     {:error "The name is empty."}
    (super-admin-exists? conn) {:error "A super-admin already exists. They can invite users, or use Forgot password."}
    (email-taken? conn email)  {:error (str email " already has an account.")}
    :else
    (let [k (new-reset-key)]
      (s/create! conn {:user/uuid                 (str (random-uuid))
                       :user/email                email
                       :user/name                 (str/trim full-name)
                       :user/verified?            true
                       :user/super-admin?         true
                       :user/reset-key            (key-hash k)
                       :user/reset-key-expires-at (expires-in reset-ttl-ms)})
      {:link (set-password-url email k)})))

(defn- update-password!
  "Sets `email`'s password when `reset-key` is valid, and uses the key up."
  [db email new-password reset-key]
  (when-let [user (get-user db email)]
    (when (reset-key-valid? user reset-key)
      (let [id (:db/id user)]
        (s/transact db [{:db/id id :user/password (passwords/hash-password new-password)}
                        [:db/retract id :user/reset-key (:user/reset-key user)]
                        [:db/retract id :user/reset-key-expires-at (:user/reset-key-expires-at user)]])))))

(defn- update-reset-key!
  "Gives `email`'s user a new reset key; returns the key, or nil if there is
  no such user."
  [db email]
  (when-let [id (get-user-id db email)]
    (let [k (new-reset-key)]
      (s/update! db {:db/id                     id
                     :user/reset-key            (key-hash k)
                     :user/reset-key-expires-at (expires-in reset-ttl-ms)})
      k)))

(defn- update-verify!
  "Marks `email` verified when `reset-key` is valid, and uses the key up."
  [db email reset-key]
  (when-let [user (get-user db email)]
    (when (reset-key-valid? user reset-key)
      (let [id (:db/id user)]
        (s/transact db [{:db/id id :user/verified? true}
                        [:db/retract id :user/reset-key (:user/reset-key user)]
                        [:db/retract id :user/reset-key-expires-at (:user/reset-key-expires-at user)]])))))

(defn- start-email-change!
  "Records `new-email` as `user`'s pending address; returns the key that confirms it."
  [conn user new-email]
  (let [k (new-reset-key)]
    (s/update! conn {:db/id                        (:db/id user)
                     :user/pending-email           new-email
                     :user/email-change-hash       (key-hash k)
                     :user/email-change-expires-at (expires-in email-change-ttl-ms)})
    k))

(defn- confirm-email-change!
  "Makes `new-email` the email of the user who asked for it, when `k` is that
  request's valid key. Uses the key up. Nil when nothing changed."
  [conn new-email k]
  (when-let [user (->> (s/q '[:find [?e ...] :in $ ?email :where [?e :user/pending-email ?email]]
                            conn new-email)
                       (map #(s/entity conn {:db/id %}))
                       (filter #(email-change-key-valid? % k))
                       (first))]
    (let [id (:db/id user)]
      (try
        (s/transact conn [{:db/id id :user/email new-email :user/verified? true}
                          [:db/retract id :user/pending-email new-email]
                          [:db/retract id :user/email-change-hash (:user/email-change-hash user)]
                          [:db/retract id :user/email-change-expires-at (:user/email-change-expires-at user)]])
        (catch Exception e
          (log-str "Could not change an email: " (.getMessage e)))))))

;;; Mailers

(defn- send-invite-email! [name email timestamp reset-key]
  (let [email-msg (format (str "Dear %s,\n\n"
                               "You have been invited to collaborate on a FireLab project.\n\n"
                               "Your Account Summary Details:\n\n"
                               "  Email: %s\n"
                               "  Created on: %s\n\n"
                               "  Click the following link to set your password:\n"
                               "  %s/reset-password?email=%s&reset-key=%s\n\n"
                               "Kind Regards,\n"
                               "  The FireLab Team")
                          name email timestamp (get-site-url) (URLEncoder/encode email) reset-key)]
    (send-mail email nil nil "[FireLab] Welcome to the FireLab!" email-msg "text/plain")))

(defn send-reset-email! [name email reset-key]
  (let [email-msg (format (str "Hi %s,\n\n"
                               "  If you did not request a password reset, please ignore this message.\n"
                               "  To reset your password, simply click the following link:\n\n"
                               "  %s/reset-password?email=%s&reset-key=%s")
                          name (get-site-url) (URLEncoder/encode email) reset-key)]
    (send-mail email nil nil "[FireLab] Password reset request" email-msg "text/plain")))

(defn- send-email-change-emails!
  "Asks `new-email` to confirm the change, and tells `user`'s current address."
  [user new-email k]
  (send-mail new-email nil nil "[FireLab] Confirm your new email address"
             (format (str "Hi %s,\n\n"
                          "  To make this your FireLab CMS email address, click the following link\n"
                          "  within an hour:\n\n"
                          "  %s/verify-email?email=%s&token=%s\n\n"
                          "  If you did not ask for this, ignore this message.")
                     (:user/name user) (get-site-url) (URLEncoder/encode ^String new-email "UTF-8") k)
             "text/plain")
  (send-mail (:user/email user) nil nil "[FireLab] Your email address is changing"
             (format (str "Hi %s,\n\n"
                          "  Someone signed in as you asked to change your FireLab CMS email address\n"
                          "  to %s. It changes once the new address is confirmed.\n\n"
                          "  If this was not you, reset your password now and tell a FireLab admin.")
                     (:user/name user) new-email)
             "text/plain"))

(defn- success [data & [status]]
  (data-response data {:status (or status 200) :type :edn}))

(defn- unathorized [message]
  (data-response {:message message} {:status 403 :type :edn}))

;;; Public Fns

(def ^:private email-change-requested
  (data-response {:message "We sent a link to the new address. Your email changes once you open it."}))

(defn- request-email-change! [conn user {:keys [password new-email]}]
  (cond
    (not (passwords/valid? password (:user/password user)))
    (unathorized "Invalid password.")

    (not (email? new-email))
    (data-response {:message "That is not a valid email address."} {:status 400})

    ;; Same answer either way, so this does not reveal which emails have accounts.
    (email-taken? conn new-email)
    email-change-requested

    :else
    (do (future
          (try
            (send-email-change-emails! user new-email (start-email-change! conn user new-email))
            (catch Exception e
              (log-str "Could not start an email change: " (.getMessage e)))))
        email-change-requested)))

(defn set-email-request!
  "`POST /api/set-email` with `{:password :new-email}`: the signed-in user asks
  to change their own email. Needs their current password. The old address is
  told; the new one changes nothing until its link is opened ([[verify-email!]])."
  [{:keys [session] :as request}]
  (let [conn (default-conn)
        user (some->> (:user-uuid session) (auth-store/user-by-uuid (d/db conn)))
        args (get-in request [:params :api-args])]
    (cond
      (nil? user)
      (unathorized "Please log in.")

      (not (rl/allow! (str "set-email:" (:user/uuid user)) 5 (* 15 60 1000)))
      (data-response {:message "Too many requests. Please wait a few minutes and try again."} {:status 429})

      :else
      (request-email-change! conn user (if (map? args) args {})))))

(defn reset-password!
  "Sets a new password, then revokes the user's sessions and trusted devices."
  [{:keys [email password reset-key]}]
  (let [conn (default-conn)]
    (if-let [problem (passwords/problem password)]
      (data-response {:message problem} {:status 400 :type :edn})
      (if (update-password! conn email password reset-key)
        (do (auth-store/revoke-all! conn (get-user conn email))
            (data-response {:message "Updated password."}))
        (unathorized "This link is invalid or has expired. Use Forgot password to get a new one.")))))

(def ^:private reset-requested
  (data-response {:message "If that email has an account, we sent it a link to reset the password."}))

(defn- send-reset-link! [email]
  (future
    (try
      (let [conn (default-conn)]
        (when-let [k (update-reset-key! conn email)]
          (send-reset-email! (:user/name (get-user conn email)) email k)))
      (catch Exception e
        (log-str "Could not send a password reset email: " (.getMessage e))))))

(defn request-reset!
  "`POST /api/reset-key` with `{:email}` (\"Forgot password\"). The answer is
  the same whether or not the account exists; the work happens off-thread."
  [request]
  (let [email (get-in request [:params :api-args :email])
        ok?   (every? true? (mapv #(rl/allow! % 5 (* 15 60 1000))
                                  [(str "reset-ip:" (request-ip request))
                                   (str "reset-email:" (str/lower-case (str email)))]))]
    (if-not ok?
      (data-response {:message "Too many requests. Please wait a few minutes and try again."} {:status 429})
      (do (when (string? email) (send-reset-link! email))
          reset-requested))))

(defn verify-email!
  "Confirms `email` with `reset-key`: an account's own address (with its reset
  key), or a pending change to `email` (with the key from its link)."
  [{:keys [email reset-key]}]
  (let [conn (default-conn)]
    (if (or (update-verify! conn email reset-key)
            (confirm-email-change! conn email reset-key))
      (success (only-public-cols (get-user conn email)))
      (unathorized ""))))

(defn- invite-user! [{:keys [email name]}]
  (let [conn (default-conn)]
    (if (email-taken? conn email)
      (unathorized (format "Email '%s' has been taken." email))
      (let [k    (create-user! conn email name)
            user (get-user conn email)]
        (send-invite-email! (:user/name user)
                            email
                            (:user/created user)
                            k)
        (success (only-public-cols user))))))

(defn invite-user-request!
  "`POST /api/invite-user` with `{:name :email}`. Super-admins only."
  [{:keys [session] :as request}]
  (if (:super-admin? session)
    (invite-user! (get-in request [:params :api-args]))
    (unathorized "Only super-admins can invite users.")))
