(ns behave-cms.auth.tokens
  "The CMS's JWTs and the cookies that carry them.

  The CMS signs `session`, `mfa` and `device` tokens with its own Ed25519
  key. Behave's servers and its release build each sign `service` tokens with
  their own key, named by the token's `kid`; the CMS holds only their public
  keys, in `:auth :behave-public-keys` (a map of kid to PEM path). Listing a
  new kid before removing the old one rotates a key without downtime, and
  removing one kid revokes that signer alone.

  Key paths come from `:auth` in config.edn, or else from the environment
  variables in [[key-env-vars]]."
  (:require [clojure.string   :as str]
            [config.interface :refer [get-config]]
            [jwt.interface    :as jwt])
  (:import [java.util Base64]))

;;; Constants

(def ttl-secs
  "Lifetime of each kind of user token, in seconds."
  {:mfa     (* 10 60)
   :session (* 8 60 60)
   :device  (* 30 24 60 60)})

(def ^:private service-max-ttl-secs 60)

(def ^:private cookie-names
  {:mfa     "behave_cms_mfa"
   :session "behave_cms_session"
   :device  "behave_cms_device"})

(def key-env-vars
  "Environment variables that name key PEM files when config.edn does not.
  `BEHAVE_JWT_PUBLIC_KEYS` holds `kid=path` pairs separated by commas."
  {:otp-pepper-path    "BEHAVE_CMS_OTP_PEPPER_PATH"
   :totp-key-path      "BEHAVE_CMS_TOTP_KEY_PATH"
   :cms-private-key    "BEHAVE_CMS_JWT_PRIVATE_KEY_PATH"
   :cms-public-key     "BEHAVE_CMS_JWT_PUBLIC_KEY_PATH"
   :behave-public-keys "BEHAVE_JWT_PUBLIC_KEYS"})

(def ^:private user-claims {:iss "cms" :aud "cms"})

(def ^:private service-claims {:iss "behave" :aud "cms" :typ "service"})

;;; Keys

(defn- parse-kid-paths
  "`{\"kid\" \"path\"}` from `\"kid=path,kid=path\"`."
  [s]
  (into {}
        (keep #(let [[kid path] (map str/trim (str/split % #"=" 2))]
                 (when (and (seq kid) (seq path)) [kid path])))
        (str/split s #",")))

(defn- key-source [k]
  (or (get-config :auth k)
      (some-> (System/getenv (key-env-vars k))
              (cond-> (= k :behave-public-keys) (parse-kid-paths)))
      (throw (ex-info (str "No path configured for JWT key " k) {:key k}))))

(def ^:private read-key
  (memoize (fn [private? path]
             (if private? (jwt/private-key path) (jwt/public-key path)))))

(defn- signing-key []
  (read-key true (key-source :cms-private-key)))

(defn- cms-public-key []
  (read-key false (key-source :cms-public-key)))

(defn- behave-public-keys
  "Map of kid to public key for every accepted Behave signer."
  []
  (update-vals (key-source :behave-public-keys) #(read-key false %)))

(def ^:private read-pepper
  (memoize (fn [path]
             (let [pepper (.getBytes (str/trim (slurp path)) "UTF-8")]
               (when (< (count pepper) 32)
                 (throw (ex-info "The OTP pepper must be at least 32 bytes" {:path path})))
               pepper))))

(defn otp-pepper
  "The server-side secret that login-code hashes are keyed with."
  []
  (read-pepper (key-source :otp-pepper-path)))

(def ^:private totp-kid
  "The key id that new TOTP secrets are sealed under."
  "k1")

(def ^:private read-totp-key
  (memoize (fn [path]
             (let [k (try
                       (.decode (Base64/getDecoder) (str/trim (slurp path)))
                       (catch IllegalArgumentException _
                         (throw (ex-info "The TOTP key file must be base64" {:path path}))))]
               (when (not= 32 (alength ^bytes k))
                 (throw (ex-info "The TOTP key must be 32 bytes" {:path path})))
               k))))

(defn totp-key
  "The current key for sealing TOTP secrets, as `[kid key-bytes]`. The key file
  holds 32 random bytes, base64-encoded. Its contents are never logged."
  []
  [totp-kid (read-totp-key (key-source :totp-key-path))])

(defn totp-keyring
  "Every key that can open a TOTP secret, as a map of kid to key bytes."
  []
  (into {} [(totp-key)]))

(defn check-keys!
  "Loads every key once so that a missing or bad key fails at startup."
  []
  (otp-pepper)
  (totp-key)
  (signing-key)
  (cms-public-key)
  (when (empty? (behave-public-keys))
    (throw (ex-info "No Behave public keys configured" {}))))

;;; User Tokens

(defn- user-token [typ user-uuid extra]
  (jwt/sign (merge user-claims {:sub user-uuid :typ (name typ)} extra)
            (signing-key)
            (ttl-secs typ)))

(defn session-token
  "A session token for `user-uuid` at the user's `token-version`."
  [user-uuid token-version]
  (user-token :session user-uuid {:ver token-version}))

(defn mfa-token
  "A token proving `user-uuid` passed the password step and now owes a code."
  [user-uuid]
  (user-token :mfa user-uuid {}))

(defn device-token
  "A token marking this browser as trusted by `user-uuid`. Its `jti` is
  `device-uuid`, the trusted-device entity's ID."
  [user-uuid device-uuid]
  (user-token :device user-uuid {:jti device-uuid}))

(defn read-user-token
  "The claims of `token` if it is a valid CMS token of type `typ`, else nil."
  [token typ]
  (jwt/verify token (cms-public-key) (assoc user-claims :typ (name typ))))

;;; Service Tokens

(defn publish-token
  "A 60-second service token asking Behave to pull the VMS (aud `behave`,
  scope `vms:sync`) on behalf of `editor-email`. Its header names the CMS key
  as `:auth :cms-key-id` (default `cms-1`), which Behave looks up in its
  `:vms :cms-public-keys`."
  [editor-email]
  (jwt/sign {:iss "cms" :aud "behave" :sub editor-email :typ "service" :scope "vms:sync"}
            (signing-key)
            service-max-ttl-secs
            (or (get-config :auth :cms-key-id) "cms-1")))

(defn read-service-token
  "The claims of `token` if a configured Behave signer (picked by the token's
  `kid`) signed it as a service token for `scope` with a lifetime of at most
  60 s, else nil."
  [token scope]
  (when-let [claims (jwt/verify token (behave-public-keys) service-claims)]
    (when (and (= scope (:scope claims))
               (<= (- (:exp claims) (:iat claims)) service-max-ttl-secs))
      claims)))

(defn bearer-token
  "The token in `request`'s `Authorization: Bearer` header, or nil."
  [request]
  (some->> (get-in request [:headers "authorization"])
           (re-matches #"(?i)Bearer\s+(\S+)")
           (second)))

;;; Cookies

(defn- cookie-attrs
  "HttpOnly, SameSite=Strict and Path=/ always. Secure unless config.edn sets
  `:auth {:cookie-attrs {:secure false}}` (local HTTP only)."
  []
  (merge {:secure true}
         (get-config :auth :cookie-attrs)
         {:http-only true :same-site :strict :path "/"}))

(defn cookie
  "The value of `request`'s cookie for token kind `kind`."
  [request kind]
  (get-in request [:cookies (cookie-names kind) :value]))

(defn set-cookie
  "Adds a cookie holding `token` of kind `kind` to `response`."
  [response kind token]
  (assoc-in response
            [:cookies (cookie-names kind)]
            (assoc (cookie-attrs) :value token :max-age (ttl-secs kind))))

(defn clear-cookie
  "Adds an expired, empty cookie of kind `kind` to `response`."
  [response kind]
  (assoc-in response
            [:cookies (cookie-names kind)]
            (assoc (cookie-attrs) :value "" :max-age 0)))
