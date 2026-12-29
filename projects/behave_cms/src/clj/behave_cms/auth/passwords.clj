(ns behave-cms.auth.passwords
  "Password hashing and the password rules.

  Passwords are hashed and checked with Argon2id only, OWASP's first choice,
  stored as PHC strings: `$argon2id$v=19$m=65536,t=2,p=1$<salt>$<hash>`
  (base64, no padding). Any other stored value, a bcrypt hash included,
  never matches. [[rehash?]] says when a hash made with older Argon2id
  settings should be replaced at the next login."
  (:require [clojure.string :as str])
  (:import [java.security MessageDigest SecureRandom]
           [java.util Base64]
           [org.bouncycastle.crypto.generators Argon2BytesGenerator]
           [org.bouncycastle.crypto.params Argon2Parameters Argon2Parameters$Builder]))

;;; Settings

(def ^:private params
  "Memory in KiB, iterations, lanes. OWASP's minimum is 19 MiB, 2, 1."
  {:m 65536 :t 2 :p 1})

(def ^:private max-params
  "The most a stored hash may ask for, so a tampered one can't exhaust memory."
  {:m 262144 :t 10 :p 4})

(def min-length "Fewest characters a new password may have." 12)

(def max-length "Most characters a new password may have." 128)

(defonce ^:private ^SecureRandom rng (SecureRandom.))

(def ^:private b64-encoder (.withoutPadding (Base64/getEncoder)))

(defn- b64 [^bytes b] (.encodeToString b64-encoder b))

(defn- unb64 ^bytes [^String s] (.decode (Base64/getDecoder) s))

;;; Argon2id

(defn- argon2
  "Returns the 32-byte Argon2id hash of `password` with `salt` and `p`."
  ^bytes [^String password ^bytes salt {:keys [m t p]}]
  (let [out (byte-array 32)]
    (doto (Argon2BytesGenerator.)
      (.init (-> (Argon2Parameters$Builder. Argon2Parameters/ARGON2_id)
                 (.withVersion Argon2Parameters/ARGON2_VERSION_13)
                 (.withMemoryAsKB (int m))
                 (.withIterations (int t))
                 (.withParallelism (int p))
                 (.withSalt salt)
                 (.build)))
      (.generateBytes (.getBytes password "UTF-8") out))
    out))

(defn- phc [{:keys [m t p]} salt digest]
  (format "$argon2id$v=19$m=%d,t=%d,p=%d$%s$%s" m t p (b64 salt) (b64 digest)))

(def ^:private phc-re
  #"^\$argon2id\$v=19\$m=(\d{1,7}),t=(\d{1,2}),p=(\d{1,2})\$([A-Za-z0-9+/]+)\$([A-Za-z0-9+/]+)$")

(defn- parse
  "Returns `{:params :salt :hash}` from an Argon2id PHC string, or nil."
  [s]
  (when-let [[_ m t p salt digest] (and (string? s) (re-find phc-re s))]
    (let [ps (zipmap [:m :t :p] (map parse-long [m t p]))]
      (when (every? (fn [[k v]] (<= 1 v (max-params k))) ps)
        {:params ps :salt (unb64 salt) :hash (unb64 digest)}))))

(defn hash-password
  "Returns an Argon2id PHC string for `password`, with a fresh 16-byte salt."
  [^String password]
  (let [salt (byte-array 16)]
    (.nextBytes rng salt)
    (phc params salt (argon2 password salt params))))

;;; Checking

(defn- matches?
  "True when `password` gives the parsed Argon2id hash."
  [^String password {p :params salt :salt h :hash}]
  (MessageDigest/isEqual ^bytes h (argon2 password salt p)))

(def ^:private dummy-hash
  "Checked when an account has no usable hash, so the cost is paid either way."
  (parse (hash-password "not a real password")))

(defn valid?
  "True when `password` matches `stored`, an Argon2id PHC string. Anything
  else never matches; it checks a dummy hash instead, so the time taken
  doesn't reveal which accounts exist or how their hash is stored."
  [password stored]
  (let [parsed (parse stored)
        ok?    (matches? (str password) (or parsed dummy-hash))]
    (boolean (and ok? parsed (string? password)))))

(defn rehash?
  "True when `stored` was made with other Argon2id settings than [[params]]."
  [stored]
  (not= params (:params (parse stored))))

;;; Rules

(defn problem
  "Returns why `password` can't be used as a new password, or nil."
  [password]
  (let [n (when (string? password) (.codePointCount ^String password 0 (count password)))]
    (cond
      (nil? n)                            "Password is required."
      (str/blank? password)               "Password is required."
      (< n min-length)                    (format "Password must be at least %d characters." min-length)
      (> n max-length)                    (format "Password must be at most %d characters." max-length))))
