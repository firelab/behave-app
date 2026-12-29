(ns behave-cms.auth.store
  "Datomic reads and writes for login codes, token versions and trusted
  devices.

  Writes call `datomic.api/transact` directly rather than datomic-store's
  `transact`, so these datoms never enter the transaction index that
  `GET /sync?tx=` serves."
  (:require [behave-cms.auth.otp :as otp]
            [datomic.api         :as d])
  (:import [java.util Date]))

;;; Reads

(defn user-by-email
  "The user entity with `email`, or nil."
  [db email]
  (when (string? email)
    (some->> (d/q '[:find ?e . :in $ ?email :where [?e :user/email ?email]] db email)
             (d/entity db))))

(defn user-by-uuid
  "The user entity with `user-uuid`, or nil."
  [db user-uuid]
  (when (string? user-uuid)
    (d/entity db [:user/uuid user-uuid])))

(defn token-version
  "`user`'s token version. Users without one are at 0."
  [user]
  (or (:user/token-version user) 0))

(defn trusted-device?
  "True when `device-uuid` names a trusted device of `user-uuid` that has not
  expired at `now`."
  [db user-uuid device-uuid ^Date now]
  (boolean
   (when (string? device-uuid)
     (when-let [device (d/entity db [:trusted-device/uuid device-uuid])]
       (and (= user-uuid (get-in device [:trusted-device/user :user/uuid]))
            (.before now (:trusted-device/expires-at device)))))))

(defn- device-ids [db user & [expired-before]]
  (d/q '[:find [?d ...]
         :in $ ?u ?cutoff
         :where
         [?d :trusted-device/user ?u]
         [?d :trusted-device/expires-at ?exp]
         [(< ?exp ?cutoff)]]
       db
       (:db/id user)
       (or expired-before (Date. Long/MAX_VALUE))))

(defn- retract-all [ids]
  (mapv (fn [id] [:db/retractEntity id]) ids))

;;; Writes

(defn set-password-hash!
  "Stores `password-hash` (see [[behave-cms.auth.passwords/hash-password]]) as
  `user`'s password."
  [conn user password-hash]
  @(d/transact conn [{:db/id (:db/id user) :user/password password-hash}]))

(defn save-code!
  "Stores `code-hash` (see [[otp/code-hash]]), issued at `now`, as `user`'s
  only live code."
  [conn user code-hash now]
  @(d/transact conn [{:db/id               (:db/id user)
                      :user/otp-hash       code-hash
                      :user/otp-expires-at (otp/expires-at now)
                      :user/otp-attempts   0}]))

(defn- attempt-tx [user outcome]
  (let [eid      (:db/id user)
        attempts (:user/otp-attempts user)
        next-n   (inc (or attempts 0))]
    (cond-> [[:db/cas eid :user/otp-attempts attempts next-n]]
      (or (= :ok outcome) (>= next-n otp/max-attempts))
      (conj [:db/retract eid :user/otp-hash (:user/otp-hash user)]))))

(defn record-attempt!
  "Counts one attempt against `user`'s code. Consumes the code when `outcome`
  is `:ok` or when no attempts remain. Returns false when a concurrent attempt
  got there first, so each attempt (and each code) counts exactly once."
  [conn user outcome]
  (try
    @(d/transact conn (attempt-tx user outcome))
    true
    (catch Exception _ false)))

(defn bump-token-version!
  "Revokes every session token `user` holds."
  [conn user]
  @(d/transact conn [{:db/id (:db/id user) :user/token-version (inc (token-version user))}]))

(defn trust-device!
  "Records `device-uuid` as trusted by `user` until `expires-at`, and drops the
  user's devices that have already expired."
  [conn user device-uuid ^Date expires-at]
  @(d/transact conn (conj (retract-all (device-ids (d/db conn) user (Date.)))
                          {:trusted-device/uuid       device-uuid
                           :trusted-device/user       (:db/id user)
                           :trusted-device/expires-at expires-at})))

(defn revoke-all!
  "Revokes all of `user`'s sessions and trusted devices."
  [conn user]
  (bump-token-version! conn user)
  (when-let [ids (seq (device-ids (d/db conn) user))]
    @(d/transact conn (retract-all ids))))

;;; Authenticator App and Recovery Codes

(def ^:private pending-ttl-ms
  "How long a pending authenticator secret stays usable."
  (* 10 60 1000))

(defn totp-enrolled?
  "True when `user` has confirmed an authenticator app."
  [user]
  (some? (:user/totp-secret user)))

(defn pending-totp-secret
  "The sealed pending secret of `user` when it was issued less than ten
  minutes before `now`, else nil."
  [user ^Date now]
  (let [issued (:user/totp-pending-at user)]
    (when (and (:user/totp-pending-secret user)
               issued
               (< (- (.getTime now) (.getTime ^Date issued)) pending-ttl-ms))
      (:user/totp-pending-secret user))))

(defn- retract-attrs-tx
  "Retracts the current value of each of `attrs` on `eid`, as seen in `db`.
  Attributes with no value are skipped."
  [db eid attrs]
  (vec (keep (fn [attr]
               (when-let [v (d/q '[:find ?v . :in $ ?e ?a :where [?e ?a ?v]] db eid attr)]
                 [:db/retract eid attr v]))
             attrs)))

(def ^:private pending-attrs
  [:user/totp-pending-secret :user/totp-pending-at])

(def ^:private emailed-code-attrs
  [:user/otp-hash :user/otp-expires-at :user/otp-attempts])

(defn- recovery-code-ids [db user]
  (d/q '[:find [?r ...] :in $ ?u :where [?r :recovery-code/user ?u]] db (:db/id user)))

(defn begin-enrolment!
  "Stores `sealed` as `user`'s pending authenticator secret, issued at `now`.
  It replaces any earlier pending secret."
  [conn user sealed ^Date now]
  @(d/transact conn [{:db/id                    (:db/id user)
                      :user/totp-pending-secret sealed
                      :user/totp-pending-at     now}]))

(defn cancel-enrolment!
  "Forgets `user`'s pending authenticator secret."
  [conn user]
  @(d/transact conn (retract-attrs-tx (d/db conn) (:db/id user) pending-attrs)))

(defn confirm-enrolment!
  "Makes `sealed` (the secret whose code `step` was just checked) `user`'s
  authenticator app. In one transaction it records `step` as the last used
  (a compare-and-swap, so two confirmations of one code cannot both win),
  replaces the recovery codes with the hashes in `recovery-hashes`, clears
  any emailed code, and bumps the token version. Returns false when the
  check lost a race."
  [conn user sealed step recovery-hashes ^Date now]
  (let [db  (d/db conn)
        eid (:db/id user)]
    (try
      @(d/transact
        conn
        (-> [[:db/cas eid :user/totp-last-step (:user/totp-last-step user) step]
             {:db/id                 eid
              :user/totp-secret      sealed
              :user/totp-enrolled-at now
              :user/token-version    (inc (token-version user))}]
            (into (retract-attrs-tx db eid (into pending-attrs emailed-code-attrs)))
            (into (retract-all (recovery-code-ids db user)))
            (into (map #(hash-map :recovery-code/user eid :recovery-code/hash %)
                       recovery-hashes))))
      true
      (catch Exception _ false))))

(defn record-totp-step!
  "Records `step` as `user`'s last accepted TOTP step, with a compare-and-swap
  on the step read before. False when a concurrent request got there first."
  [conn user step]
  (try
    @(d/transact conn [[:db/cas (:db/id user) :user/totp-last-step
                        (:user/totp-last-step user) step]])
    true
    (catch Exception _ false)))

(defn clear-second-factors!
  "Forgets `user`'s authenticator app, pending secret, emailed code and recovery
  codes, and bumps the token version, in one transaction. The user's sessions
  stop working."
  [conn user]
  (let [db  (d/db conn)
        eid (:db/id user)]
    @(d/transact conn (-> [{:db/id eid :user/token-version (inc (token-version user))}]
                          (into (retract-attrs-tx
                                 db eid
                                 (into [:user/totp-secret :user/totp-enrolled-at
                                        :user/totp-last-step]
                                       (concat pending-attrs emailed-code-attrs))))
                          (into (retract-all (recovery-code-ids db user)))))))

(defn recovery-codes
  "The recovery code entities of `user` that are not used yet."
  [db user]
  (->> (d/q '[:find [?r ...] :in $ ?u :where
              [?r :recovery-code/user ?u]
              [(missing? $ ?r :recovery-code/used-at)]]
            db (:db/id user))
       (map #(d/entity db %))))

(defn replace-recovery-codes!
  "Replaces `user`'s recovery codes with the hashes in `hashes`."
  [conn user hashes]
  @(d/transact conn (into (retract-all (recovery-code-ids (d/db conn) user))
                          (map #(hash-map :recovery-code/user (:db/id user)
                                          :recovery-code/hash %)
                               hashes))))

(defn consume-recovery-code!
  "Marks the recovery code entity `code-eid` used at `now`. A compare-and-swap
  on the unused state: false when it was used already."
  [conn code-eid ^Date now]
  (try
    @(d/transact conn [[:db/cas code-eid :recovery-code/used-at nil now]])
    true
    (catch Exception _ false)))

;;; Passkeys

(defn passkeys-of
  "The passkey entities `user` has registered, oldest first."
  [db user]
  (->> (d/q '[:find [?p ...] :in $ ?u :where [?p :passkey/user ?u]] db (:db/id user))
       (map #(d/entity db %))
       (sort-by :passkey/created-at)))

(defn passkey-by-credential-id
  "The passkey entity with `credential-id` (base64url), or nil."
  [db credential-id]
  (when (string? credential-id)
    (d/entity db [:passkey/credential-id credential-id])))

(defn save-passkey!
  "Records a new passkey for `user`. `cose` is the public key bytes."
  [conn user {:keys [credential-id cose sign-count label at]}]
  @(d/transact conn [{:passkey/credential-id   credential-id
                      :passkey/user            (:db/id user)
                      :passkey/public-key-cose cose
                      :passkey/sign-count      sign-count
                      :passkey/name            label
                      :passkey/created-at      at}]))

(defn record-passkey-sign-in!
  "Stores the signature counter and last-use time after a successful sign-in."
  [conn passkey sign-count ^Date now]
  @(d/transact conn [{:db/id                (:db/id passkey)
                      :passkey/sign-count   sign-count
                      :passkey/last-used-at now}]))

(defn retract-passkey!
  "Deletes the passkey entity with `passkey-eid`."
  [conn passkey-eid]
  @(d/transact conn [[:db/retractEntity passkey-eid]]))

(defn retract-passkeys!
  "Deletes every passkey `user` has registered."
  [conn user]
  (when-let [ids (seq (map :db/id (passkeys-of (d/db conn) user)))]
    @(d/transact conn (retract-all ids))))
