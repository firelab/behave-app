(ns behave-cms.auth.totp
  "Time-based one-time passwords for authenticator apps such as Google
  Authenticator: HOTP (RFC 4226) over a time step (RFC 6238), with base32
  secrets (RFC 4648) and `otpauth://` URIs for QR codes.

  The app defaults are used throughout: HMAC-SHA1, 6 digits and a 30-second
  step. `check` accepts the current step and one either side, and reports the
  step it matched so the caller can refuse that step again (see [[check]])."
  (:require [clojure.string :as str])
  (:import [java.net URLEncoder]
           [java.nio ByteBuffer]
           [java.security MessageDigest SecureRandom]
           [javax.crypto Mac]
           [javax.crypto.spec SecretKeySpec]))

;;; Parameters

(def step-secs
  "Length of one time step, in seconds."
  30)

(def digits
  "Digits in a code."
  6)

(def drift-steps
  "Steps either side of the current one that `check` accepts."
  1)

(def ^:private secret-length
  "Length of a new secret, in bytes (256 bits)."
  32)

(defonce ^:private ^SecureRandom rng (SecureRandom.))

;;; Codes

(defn hotp
  "The `n`-digit HOTP value (RFC 4226) for `key-bytes` and `counter`.
  Dynamic truncation of HMAC-SHA1; the result keeps leading zeros."
  [^bytes key-bytes counter n]
  (let [m   (Mac/getInstance "HmacSHA1")
        _   (.init m (SecretKeySpec. key-bytes "HmacSHA1"))
        msg (.array (.putLong (ByteBuffer/allocate 8) (long counter)))
        h   (.doFinal m msg)
        off (bit-and (aget h (dec (alength h))) 0x0f)
        bin (bit-or (bit-shift-left (bit-and (aget h off) 0x7f) 24)
                    (bit-shift-left (bit-and (aget h (+ off 1)) 0xff) 16)
                    (bit-shift-left (bit-and (aget h (+ off 2)) 0xff) 8)
                    (bit-and (aget h (+ off 3)) 0xff))]
    (format (str "%0" n "d") (mod bin (long (Math/pow 10 n))))))

(defn code
  "The 6-digit code for `key-bytes` at time `step`."
  [key-bytes step]
  (hotp key-bytes step digits))

(defn current-step
  "The time step that `now-secs` (seconds since the epoch) falls in."
  [now-secs]
  (quot now-secs step-secs))

(defn- well-formed? [s]
  (and (string? s) (= digits (count s)) (every? #(<= (int \0) (int %) (int \9)) s)))

(defn- same? [a b]
  (MessageDigest/isEqual (.getBytes ^String a "UTF-8") (.getBytes ^String b "UTF-8")))

(defn check
  "Checks `input` (a 6-digit code typed by the user) against `key-bytes` at
  `now-secs`. Spaces are ignored. `last-step` is the last step accepted for
  this user, or nil.

  Returns `[:ok step]` for the newest step in the drift window that matches,
  `:replay` when the matching step is not after `last-step`, or `:wrong`.
  Never throws on bad input."
  [key-bytes now-secs last-step input]
  (let [input   (str/replace (str input) #"\s" "")
        now     (current-step now-secs)
        matched (when (well-formed? input)
                  (->> (range (- now drift-steps) (+ now drift-steps 1))
                       (filter #(same? (code key-bytes %) input))
                       (seq)))]
    (cond
      (nil? matched)                                      :wrong
      (and last-step (<= (apply max matched) last-step))  :replay
      :else                                               [:ok (apply max matched)])))

;;; Secrets

(defn new-secret
  "A fresh random secret of 32 bytes, from `SecureRandom`."
  ^bytes []
  (let [b (byte-array secret-length)]
    (.nextBytes rng b)
    b))

(def ^:private base32-alphabet "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567")

(defn base32-encode
  "`bs` as RFC 4648 base32, upper case and without padding."
  [^bytes bs]
  (let [bits (mapcat (fn [b] (for [i (range 7 -1 -1)]
                               (bit-and (bit-shift-right (bit-and b 0xff) i) 1)))
                     bs)]
    (apply str
           (for [group (partition-all 5 bits)]
             (nth base32-alphabet
                  (reduce (fn [acc bit] (+ (* acc 2) bit))
                          0
                          (take 5 (concat group (repeat 0)))))))))

(defn base32-decode
  "The bytes of the base32 string `s`. Case, spaces and dashes are ignored and
  padding is optional. Returns nil when `s` has any other character."
  ^bytes [s]
  (let [clean (-> (str s) (str/upper-case) (str/replace #"[\s\-=]" ""))]
    (when (every? #(not (neg? (.indexOf ^String base32-alphabet (int %)))) clean)
      (let [bits (mapcat (fn [c]
                           (let [v (.indexOf ^String base32-alphabet (int c))]
                             (for [i (range 4 -1 -1)] (bit-and (bit-shift-right v i) 1))))
                         clean)]
        (byte-array
         (for [byte-bits (partition 8 bits)]
           (unchecked-byte (reduce (fn [acc bit] (+ (* acc 2) bit)) 0 byte-bits))))))))

(defn secret-groups
  "`secret` (base32 text) in groups of four, for reading out by hand."
  [secret]
  (str/join " " (map #(apply str %) (partition-all 4 secret))))

;;; Provisioning

(defn- pct
  "`s` percent-encoded for a URI, with spaces as %20."
  [s]
  (-> (URLEncoder/encode (str s) "UTF-8")
      (str/replace "+" "%20")))

(defn otpauth-uri
  "The `otpauth://totp/` URI an authenticator app reads from a QR code, for
  `secret-bytes` under `issuer` and `label` (the user's email)."
  [issuer label ^bytes secret-bytes]
  (str "otpauth://totp/" (pct issuer) ":" (pct label)
       "?secret=" (base32-encode secret-bytes)
       "&issuer=" (pct issuer)
       "&algorithm=SHA1&digits=" digits "&period=" step-secs))
