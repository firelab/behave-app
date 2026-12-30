(ns otp.core
  "One-time login codes, such as those sent by email: generating, hashing and
  checking them.

  Only `salt:mac` is stored, where mac = HMAC-SHA256(pepper, salt || code) and
  the pepper is a server-side secret kept outside the database. A leaked hash
  is useless without the pepper, so the 10^6 codes cannot be tried offline."
  (:require [clojure.string :as str])
  (:import [java.security MessageDigest SecureRandom]
           [java.util Date HexFormat]
           [javax.crypto Mac]
           [javax.crypto.spec SecretKeySpec]))

(def ttl-secs
  "How long a code stays valid."
  (* 10 60))

(def max-attempts
  "How many guesses a single code allows."
  5)

(def resend-cooldown-secs
  "The minimum time between two codes for the same user."
  60)

(defonce ^:private ^SecureRandom rng (SecureRandom.))

(def ^:private ^HexFormat hex (HexFormat/of))

(defn new-code
  "Returns a random 6-digit code, drawn from `SecureRandom`."
  []
  (format "%06d" (.nextInt rng 1000000)))

(defn- mac ^bytes [^bytes pepper ^bytes salt ^String code]
  (let [m (Mac/getInstance "HmacSHA256")]
    (.init m (SecretKeySpec. pepper "HmacSHA256"))
    (.update m salt)
    (.doFinal m (.getBytes code "UTF-8"))))

(defn code-hash
  "Returns `salt:mac` (hex) for `code` under the secret `pepper` (bytes), with
  a fresh random 16-byte salt."
  [pepper code]
  (let [salt (byte-array 16)]
    (.nextBytes rng salt)
    (str (.formatHex hex salt) ":" (.formatHex hex (mac pepper salt code)))))

(defn code-matches?
  "True when `code` under `pepper` gives `stored-hash`. Compares in constant time."
  [pepper stored-hash code]
  (let [[salt-hex mac-hex] (some-> stored-hash (str/split #":" 2))]
    (boolean
     (when (and salt-hex mac-hex (string? code))
       (try
         (MessageDigest/isEqual (.parseHex hex mac-hex)
                                (mac pepper (.parseHex hex salt-hex) code))
         (catch IllegalArgumentException _ false))))))

(defn expires-at
  "When a code issued at `now` expires."
  ^Date [^Date now]
  (Date. (+ (.getTime now) (* 1000 ttl-secs))))

(defn check
  "The outcome of trying `code` at `now` against a stored code, given as
  `{:hash :expires-at :attempts}`, under `pepper`: `:ok`, `:wrong`,
  `:expired`, `:locked` (no attempts left) or `:missing`."
  [pepper {stored-hash :hash expiry :expires-at :keys [attempts]} code ^Date now]
  (cond
    (nil? stored-hash)                      :missing
    (>= (or attempts 0) max-attempts)       :locked
    (not (.before now expiry))              :expired
    (code-matches? pepper stored-hash code) :ok
    :else                                   :wrong))

(defn resend-allowed?
  "True when there is no stored code (`{:hash :expires-at}`), or it is older
  than the cooldown."
  [{stored-hash :hash expiry :expires-at} ^Date now]
  (or (nil? stored-hash)
      (nil? expiry)
      (let [issued-ms (- (.getTime ^Date expiry) (* 1000 ttl-secs))]
        (>= (- (.getTime now) issued-ms) (* 1000 resend-cooldown-secs)))))

(defn read-pepper
  "The pepper (bytes) in the file at `path`, trimmed. Throws when it is
  shorter than 32 bytes."
  ^bytes [path]
  (let [pepper (.getBytes (str/trim (slurp path)) "UTF-8")]
    (when (< (alength pepper) 32)
      (throw (ex-info "The OTP pepper must be at least 32 bytes" {:path path})))
    pepper))
