(ns behave-cms.auth.test-support
  "Fixtures for auth tests: throwaway Ed25519 keys, a temp config.edn, an
  in-memory Datomic, users, and a handler driven with plain Ring maps."
  (:require [behave-cms.auth.passwords  :as passwords]
            [behave-cms.handler         :refer [create-handler-stack]]
            [behave-cms.utils.mail      :as mail]
            [behave.schema.core         :refer [all-schemas]]
            [clojure.string             :as str]
            [config.interface           :refer [load-config]]
            [datomic-store.main         :as s]
            [datomic.api                :as d]
            [jwt.interface              :as jwt]
            [rate-limit.interface       :as rl])
  (:import [java.io ByteArrayInputStream File]
           [java.security KeyPair KeyPairGenerator SecureRandom]
           [java.util Base64]))

;;; Keys

(defn- temp-file [suffix content]
  (let [f (File/createTempFile "auth-test" suffix)]
    (.deleteOnExit f)
    (spit f content)
    (str f)))

(defn- pem [label ^bytes der]
  (str "-----BEGIN " label "-----\n"
       (.encodeToString (Base64/getMimeEncoder) der)
       "\n-----END " label "-----\n"))

(defn key-pair
  "A fresh Ed25519 pair as PEM file paths: `{:private path :public path}`."
  []
  (let [^KeyPair kp (.generateKeyPair (KeyPairGenerator/getInstance "Ed25519"))]
    {:private (temp-file ".pem" (pem "PRIVATE KEY" (.getEncoded (.getPrivate kp))))
     :public  (temp-file ".pem" (pem "PUBLIC KEY" (.getEncoded (.getPublic kp))))}))

(def cms-keys "The CMS's pair." (key-pair))
(def behave-server-keys "Behave server's current pair (kid behave-server-2)." (key-pair))
(def behave-server-old-keys "Behave server's previous pair (kid behave-server-1)." (key-pair))
(def behave-build-keys "The release build's pair (kid behave-build-1)." (key-pair))
(def stranger-keys "A pair the CMS has never heard of." (key-pair))

(defn service-token
  "A Behave service token signed with `pair`'s private key under `kid`."
  [pair kid & {:as overrides}]
  (jwt/sign (merge {:iss "behave" :aud "cms" :sub "behave" :typ "service" :scope "vms:export"}
                   overrides)
            (jwt/private-key (:private pair))
            60
            kid))

;;; Config and DB

(def otp-pepper-path
  "A throwaway OTP pepper file."
  (temp-file ".pepper" "test-pepper-0123456789-abcdefghijklmnop"))

(defn- random-base64
  "`n` random bytes, base64-encoded, as a key file holds them."
  [n]
  (let [b (byte-array n)]
    (.nextBytes (SecureRandom.) b)
    (.encodeToString (Base64/getEncoder) b)))

(def totp-key-path
  "A throwaway TOTP key file: 32 random bytes, base64-encoded."
  (temp-file ".totp-key" (random-base64 32)))

(defn load-test-config!
  "Loads a config.edn that points at the test keys and accepts three Behave kids."
  []
  (load-config
   (temp-file ".edn"
              (pr-str {:server  {:mode "test"}
                       :mail    {:site-url "http://localhost"}
                       :auth    {:otp-pepper-path    otp-pepper-path
                                 :totp-key-path      totp-key-path
                                 :totp-issuer        "Behave CMS (test)"
                                 :cms-private-key    (:private cms-keys)
                                 :cms-public-key     (:public cms-keys)
                                 :behave-public-keys {"behave-server-1" (:public behave-server-old-keys)
                                                      "behave-server-2" (:public behave-server-keys)
                                                      "behave-build-1"  (:public behave-build-keys)}
                                 :cms-key-id         "cms-1"
                                 :cookie-attrs       {:secure true}
                                 :webauthn           {:rp-id   "localhost"
                                                      :origin  "http://localhost"
                                                      :rp-name "Behave CMS (test)"}}

                       :publish {:targets ["http://behave-a.test" "http://behave-b.test"
                                           "http://behave-c.test" "http://behave-d.test"]}}))))

;; datomic-store's `unwrap-db` recognises only SQL-storage connections
;; (`datomic.peer.Connection`); in-memory ones are `datomic.peer.LocalConnection`.
;; Teach it the public `datomic.Connection` interface, for tests only.
(alter-var-root #'s/unwrap-db
                (fn [unwrap-db]
                  (fn [conn]
                    (if (instance? datomic.Connection conn)
                      (d/db conn)
                      (unwrap-db conn)))))

(defn fresh-db!
  "Points the CMS at a new in-memory Datomic with the full schema."
  []
  (let [uri (str "datomic:mem://auth-test-" (random-uuid))]
    (reset! s/datomic-conn nil)
    (with-redefs [s/->datomic-uri (constantly uri)]
      (reset! s/datomic-conn (s/connect! {} all-schemas nil [:bp/migration-id])))))

(defn conn
  "The current test connection."
  []
  @s/datomic-conn)

(def password "Every test user's password." "Correct-horse-9!")

(def password-hash
  "The Argon2id hash of [[password]], made once: every test user shares it."
  (delay (passwords/hash-password password)))

(defn create-user!
  "Adds a user with [[password]] and returns its UUID."
  [email & {:keys [super-admin?]}]
  (let [user-uuid (str (random-uuid))]
    @(d/transact (conn) [{:user/uuid         user-uuid
                          :user/email        email
                          :user/name         "Test User"
                          :user/super-admin? (boolean super-admin?)
                          :user/password     @password-hash}])
    user-uuid))

(defn key-hash
  "The stored form of reset key `k`: its SHA-256, hex."
  [^String k]
  (.formatHex (java.util.HexFormat/of)
              (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes k "UTF-8"))))

(defn user
  "The user entity with `email`, from the latest DB."
  [email]
  (d/entity (d/db (conn)) [:user/email email]))

;;; Mail

(def sent-mail "Every captured email as `{:to :subject :body}`." (atom []))

(defn with-env
  "A `:each` fixture: config, fresh DB, empty rate limits, captured mail."
  [f]
  (load-test-config!)
  (fresh-db!)
  (rl/reset-all!)
  (reset! sent-mail [])
  (with-redefs [mail/send-mail (fn [to _ _ subject body _]
                                 (swap! sent-mail conj {:to to :subject subject :body body}))]
    (f)))

(defn last-code
  "The code in the newest email to `email`, waiting briefly for it to arrive."
  [email]
  (loop [tries 50]
    (if-let [m (last (filter #(= email (:to %)) @sent-mail))]
      (second (re-find #"(?m)^\s+(\d{6})\s*$" (:body m)))
      (when (pos? tries)
        (Thread/sleep 20)
        (recur (dec tries))))))

;;; Requests

(def app "The CMS handler stack, as production builds it over HTTP." (delay (create-handler-stack false false)))

(defn- cookie-header [cookies]
  (when (seq cookies)
    (str/join "; " (map (fn [[k v]] (str k "=" v)) cookies))))

(defn request
  "Sends a Ring request to the CMS. Options: `:body` (EDN data), `:cookies`
  (name -> value), `:headers`, `:csrf?` (default true), `:ip`, `:query`."
  [method uri & {:keys [body cookies headers csrf? ip query] :or {csrf? true ip "127.0.0.1"}}]
  (@app {:request-method method
         :uri            uri
         :query-string   query
         :remote-addr    ip
         :scheme         :http
         :server-name    "localhost"
         :server-port    80
         :headers        (cond-> (merge {"accept" "application/edn" "host" "localhost"} headers)
                           body               (assoc "content-type" "application/edn")
                           csrf?              (assoc "x-requested-with" "XMLHttpRequest")
                           (seq cookies)      (assoc "cookie" (cookie-header cookies)))
         :body           (when body (ByteArrayInputStream. (.getBytes (pr-str body) "UTF-8")))}))

(defn set-cookies
  "The raw `Set-Cookie` header values of `response`."
  [response]
  (let [v (get-in response [:headers "Set-Cookie"])]
    (if (string? v) [v] (vec v))))

(defn cookies
  "Name -> value for each cookie `response` sets."
  [response]
  (into {} (map #(let [[_ k v] (re-find #"^([^=]+)=([^;]*)" %)] [k v])) (set-cookies response)))

(defn body
  "`response`'s body as a string."
  [response]
  (let [b (:body response)]
    (if (string? b) b (slurp b))))

(defn login!
  "Logs `email` in with the right password; returns the response."
  [email & {:as opts}]
  (apply request :post "/api/login"
         :body {:api-args {:email email :password password}}
         (mapcat identity opts)))

(defn verify!
  "Submits `code`, with the `mfa` cookie from `login-response`."
  [login-response code & {:keys [trust-device?]}]
  (request :post "/api/verify-code"
           :body {:api-args {:code code :trust-device? (boolean trust-device?)}}
           :cookies (select-keys (cookies login-response) ["behave_cms_mfa"])))
