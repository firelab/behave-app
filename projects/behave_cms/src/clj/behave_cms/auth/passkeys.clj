(ns behave-cms.auth.passkeys
  "WebAuthn passkeys: registering, signing in with, listing and removing them.

  Verification is delegated to Yubico's `webauthn-server-core` (see PASSKEYS.org).
  This namespace is the glue: the relying party from config, a credential
  repository backed by Datomic, a short-lived single-use challenge store, and
  the Ring handlers.

  Sign-in is username-less: the authenticator offers a discoverable credential
  and user verification is required, so one passkey is a complete sign-in and
  stands in for both the password and the emailed code. Registration needs a
  session issued within the last `fresh-session-secs`, so a stolen session
  cookie cannot add a passkey on its own."
  (:require [behave-cms.auth.client-ip  :refer [request-ip]]
            [behave-cms.auth.login      :as login]
            [behave-cms.auth.store      :as store]
            [behave-cms.auth.tokens     :as tokens]
            [behave-cms.store           :refer [default-conn]]
            [behave-cms.views           :refer [data-response]]
            [clojure.string             :as str]
            [config.interface           :refer [get-config]]
            [datomic.api                :as d]
            [logging.interface          :refer [log-str]]
            [rate-limit.interface :as rl])
  (:import [com.yubico.webauthn CredentialRepository
            FinishAssertionOptions FinishRegistrationOptions RegisteredCredential
            RelyingParty StartAssertionOptions StartRegistrationOptions]
           [com.yubico.webauthn.data AuthenticatorSelectionCriteria ByteArray
            PublicKeyCredential PublicKeyCredentialDescriptor RelyingPartyIdentity
            ResidentKeyRequirement UserIdentity UserVerificationRequirement]
           [java.nio.charset StandardCharsets]
           [java.security SecureRandom]
           [java.util Base64 Date Optional]))

;;; Limits and Messages

(def ^:private fresh-session-secs
  "How recent a session must be before it may register a passkey."
  (* 15 60))

(def ^:private challenge-ttl-ms
  "How long a challenge stays usable."
  (* 5 60 1000))

(def ^:private fifteen-minutes-ms (* 15 60 1000))

(defn- message [status text]
  (data-response {:message text} {:status status}))

(def ^:private not-signed-in (message 401 "Please sign in."))
(def ^:private stale-session (message 403 "Please sign in again to add a passkey."))
(def ^:private bad-challenge (message 401 "That passkey request has expired. Please try again."))
(def ^:private sign-in-failed (message 401 "Could not sign in with that passkey."))
(def ^:private too-many (message 429 "Too many attempts. Please wait a few minutes and try again."))

;;; Relying Party

(defn- rp-config
  "The `:auth :webauthn` config map: `:rp-id`, `:origin` and `:rp-name`."
  []
  (let [{:keys [rp-id origin rp-name] :as cfg} (get-config :auth :webauthn)]
    (when-not (and (string? rp-id) (string? origin))
      (throw (ex-info "Set :auth :webauthn :rp-id and :origin in config.edn" {})))
    (assoc cfg :rp-name (or rp-name "Behave CMS"))))

;;; Credential Repository

(defn- b64url [^ByteArray ba]
  (.getBase64Url ba))

(defn- ba-from-b64url [^String s]
  (ByteArray/fromBase64Url s))

(defn- uuid->handle
  "The WebAuthn user handle for a user: their UUID's bytes."
  ^ByteArray [user-uuid]
  (ByteArray. (.getBytes ^String user-uuid StandardCharsets/UTF_8)))

(defn- handle->uuid [^ByteArray handle]
  (String. (.getBytes handle) StandardCharsets/UTF_8))

(defn- registered [passkey]
  (let [user (:passkey/user passkey)]
    (-> (RegisteredCredential/builder)
        (.credentialId (ba-from-b64url (:passkey/credential-id passkey)))
        (.userHandle (uuid->handle (:user/uuid user)))
        (.publicKeyCose (ByteArray. (:passkey/public-key-cose passkey)))
        (.signatureCount (long (or (:passkey/sign-count passkey) 0)))
        (.build))))

(defn- credential-repository
  "A `CredentialRepository` reading Datomic. Usernames are the users' emails."
  []
  (reify CredentialRepository
    (getCredentialIdsForUsername [_ email]
      (let [db   (d/db (default-conn))
            user (store/user-by-email db email)]
        (->> (when user (store/passkeys-of db user))
             (map #(-> (PublicKeyCredentialDescriptor/builder)
                       (.id (ba-from-b64url (:passkey/credential-id %)))
                       (.build)))
             (set))))

    (getUserHandleForUsername [_ email]
      (let [user (store/user-by-email (d/db (default-conn)) email)]
        (if user
          (Optional/of (uuid->handle (:user/uuid user)))
          (Optional/empty))))

    (getUsernameForUserHandle [_ handle]
      (let [user (store/user-by-uuid (d/db (default-conn)) (handle->uuid handle))]
        (if user
          (Optional/of (:user/email user))
          (Optional/empty))))

    (lookup [_ credential-id handle]
      (let [db      (d/db (default-conn))
            passkey (store/passkey-by-credential-id db (b64url credential-id))]
        (if (and passkey
                 (= (handle->uuid handle) (:user/uuid (:passkey/user passkey))))
          (Optional/of (registered passkey))
          (Optional/empty))))

    (lookupAll [_ credential-id]
      (let [db      (d/db (default-conn))
            passkey (store/passkey-by-credential-id db (b64url credential-id))]
        (if passkey
          #{(registered passkey)}
          #{})))))

(defn- relying-party ^RelyingParty []
  (let [{:keys [rp-id rp-name origin]} (rp-config)]
    (-> (RelyingParty/builder)
        (.identity (-> (RelyingPartyIdentity/builder)
                       (.id rp-id)
                       (.name rp-name)
                       (.build)))
        (.credentialRepository (credential-repository))
        (.origins #{origin})
        (.validateSignatureCounter true)
        (.build))))

;;; Challenges

(defonce ^:private ^SecureRandom rng (SecureRandom.))

(defonce ^:private challenges
  (atom {}))

(defn- new-challenge-id []
  (let [b (byte-array 32)]
    (.nextBytes rng b)
    (.encodeToString (Base64/getUrlEncoder) b)))

(defn- live-challenges [m now-ms]
  (into {} (filter #(< now-ms (:expires-ms (val %)))) m))

(defn put-challenge!
  "Stores `request` (a Yubico request object) for `kind` and `user-uuid` and
  returns its ID. It expires after [[challenge-ttl-ms]]."
  ([kind user-uuid request]
   (put-challenge! kind user-uuid request (System/currentTimeMillis)))
  ([kind user-uuid request now-ms]
   (let [id (new-challenge-id)]
     (swap! challenges
            (fn [m] (assoc (live-challenges m now-ms) id
                           {:kind       kind                        :user-uuid user-uuid :request request
                            :expires-ms (+ now-ms challenge-ttl-ms)})))
     id)))

(defn take-challenge!
  "Removes and returns the request stored under `id` when it is live and was
  issued for `kind` and `user-uuid` (nil for username-less sign-in). A
  challenge can be taken once; otherwise nil."
  ([id kind user-uuid]
   (take-challenge! id kind user-uuid (System/currentTimeMillis)))
  ([id kind user-uuid now-ms]
   (let [taken (volatile! nil)]
     (swap! challenges
            (fn [m]
              (let [m     (live-challenges m now-ms)
                    entry (get m id)]
                (if (and entry
                         (= kind (:kind entry))
                         (= user-uuid (:user-uuid entry)))
                  (do (vreset! taken (:request entry))
                      (dissoc m id))
                  m))))
     @taken)))

;;; Session Freshness

(defn fresh-session?
  "True when session `claims` were issued within [[fresh-session-secs]] of `now-secs`."
  [claims now-secs]
  (<= (- now-secs (:iat claims 0)) fresh-session-secs))

(defn- fresh-session-claims [request]
  (some-> (tokens/cookie request :session) (tokens/read-user-token :session)))

;;; Handlers

(defn- api-args [request]
  (let [args (get-in request [:params :api-args])]
    (if (map? args) args {})))

(defn- allowed-ip?
  "Counts a hit for `request`'s IP under `bucket`; true while under `limit`."
  [request bucket limit]
  (rl/allow! (str bucket ":" (request-ip request)) limit fifteen-minutes-ms))

(defn- finish-sign-in
  "Verifies `credential` against `request-obj` and, on success, the user it names."
  [request-obj credential]
  (let [pkc    (PublicKeyCredential/parseAssertionResponseJson (str credential))
        result (.finishAssertion
                (relying-party)
                (-> (FinishAssertionOptions/builder)
                    (.request request-obj)
                    (.response pkc)
                    (.build)))]
    (when (.isSuccess result)
      {:user-uuid  (handle->uuid (.getUserHandle result))
       :cred-id    (b64url (.getCredentialId result))
       :sign-count (.getSignatureCount result)})))

(defn- sign-in-with-challenge
  "Completes a sign-in for `request-obj`, or answers 401 when the passkey does
  not verify."
  [request-obj credential]
  (try
    (if-let [{:keys [user-uuid cred-id sign-count]} (finish-sign-in request-obj credential)]
      (let [conn (default-conn)
            user (store/user-by-uuid (d/db conn) user-uuid)]
        (if-let [passkey (store/passkey-by-credential-id (d/db conn) cred-id)]
          (do (store/record-passkey-sign-in! conn passkey sign-count (Date.))
              (log-str "passkey sign-in user=" user-uuid)
              (login/start-session user))
          sign-in-failed))
      sign-in-failed)
    (catch Exception e
      (log-str "passkey sign-in failed: " (.getMessage e))
      sign-in-failed)))

(defn delete-passkey!
  "`POST /api/passkeys/delete` with `{:id}`: removes one of the signed-in
  user's passkeys. Other users' passkeys answer 404."
  [request]
  (if-let [user (login/session-user request)]
    (let [{:keys [id]} (api-args request)
          conn         (default-conn)
          passkey      (store/passkey-by-credential-id (d/db conn) id)]
      (if (and passkey (= (:db/id (:passkey/user passkey)) (:db/id user)))
        (do (store/retract-passkey! conn (:db/id passkey))
            (log-str "passkey removed user=" (:user/uuid user))
            (data-response {:message "Removed passkey."}))
        (message 404 "No such passkey.")))
    not-signed-in))

(defn- passkey-json [passkey]
  {:id           (:passkey/credential-id passkey)
   :name         (:passkey/name passkey)
   :created-at   (:passkey/created-at passkey)
   :last-used-at (:passkey/last-used-at passkey)})

(defn list-passkeys!
  "`GET /api/passkeys`: the signed-in user's passkeys."
  [request]
  (if-let [user (login/session-user request)]
    (data-response (mapv passkey-json (store/passkeys-of (d/db (default-conn)) user)))
    not-signed-in))

(defn register-options!
  "`POST /api/passkeys/register-options`: starts a registration for the signed-in
  user, who must have signed in within [[fresh-session-secs]]."
  [request]
  (let [user (login/session-user request)]
    (cond
      (nil? user)
      not-signed-in

      (not (fresh-session? (fresh-session-claims request) (quot (System/currentTimeMillis) 1000)))
      stale-session

      (not (rl/allow! (str "passkey-register:" (:user/uuid user)) 10 fifteen-minutes-ms))
      too-many

      :else
      (let [options (.startRegistration
                     (relying-party)
                     (-> (StartRegistrationOptions/builder)
                         (.user (-> (UserIdentity/builder)
                                    (.name (:user/email user))
                                    (.displayName (or (:user/name user) (:user/email user)))
                                    (.id (uuid->handle (:user/uuid user)))
                                    (.build)))
                         (.authenticatorSelection
                          (-> (AuthenticatorSelectionCriteria/builder)
                              (.residentKey ResidentKeyRequirement/REQUIRED)
                              (.userVerification UserVerificationRequirement/REQUIRED)
                              (.build)))
                         (.build)))
            id      (put-challenge! :register (:user/uuid user) options)]
        (data-response {:challenge-id id
                        :options      (.toCredentialsCreateJson options)})))))

(defn register!
  "`POST /api/passkeys/register` with `{:challenge-id :credential :label}`."
  [request]
  (let [user                                    (login/session-user request)
        {:keys [challenge-id credential label]} (api-args request)]
    (if-let [options (and user (take-challenge! challenge-id :register (:user/uuid user)))]
      (try
        (let [pkc     (PublicKeyCredential/parseRegistrationResponseJson (str credential))
              result  (.finishRegistration
                       (relying-party)
                       (-> (FinishRegistrationOptions/builder)
                           (.request options)
                           (.response pkc)
                           (.build)))
              cred-id (b64url (.getId (.getKeyId result)))]
          (store/save-passkey! (default-conn) user
                               {:credential-id cred-id
                                :cose          (.getBytes (.getPublicKeyCose result))
                                :sign-count    (.getSignatureCount result)
                                :label         (if (string? label) (str/trim label) "Passkey")
                                :at            (Date.)})
          (log-str "passkey registered user=" (:user/uuid user))
          (data-response {:id cred-id}))
        (catch Exception e
          (log-str "passkey registration failed: " (.getMessage e))
          (message 400 "That passkey could not be registered.")))
      (if user bad-challenge not-signed-in))))

(defn sign-in-options!
  "`POST /api/passkeys/sign-in-options`: a username-less sign-in request."
  [request]
  (if-not (allowed-ip? request "passkey-options" 30)
    too-many
    (let [request-obj (.startAssertion (relying-party)
                                       (-> (StartAssertionOptions/builder)
                                           (.userVerification UserVerificationRequirement/REQUIRED)
                                           (.build)))
          id          (put-challenge! :sign-in nil request-obj)]
      (data-response {:challenge-id id
                      :options      (.toCredentialsGetJson request-obj)}))))

(defn sign-in!
  "`POST /api/passkeys/sign-in` with `{:challenge-id :credential}`. A valid
  passkey signs the user in on its own: no password and no emailed code."
  [request]
  (let [{:keys [challenge-id credential]} (api-args request)]
    (cond
      (not (allowed-ip? request "passkey-sign-in" 20))
      too-many

      :else
      (if-let [request-obj (take-challenge! challenge-id :sign-in nil)]
        (sign-in-with-challenge request-obj credential)
        bad-challenge))))

(def handlers
  "Passkey API handlers, keyed by route. Each takes the Ring request."
  {:api/passkey-list             list-passkeys!
   :api/passkey-register-options register-options!
   :api/passkey-register         register!
   :api/passkey-delete           delete-passkey!
   :api/passkey-sign-in-options  sign-in-options!
   :api/passkey-sign-in          sign-in!})
