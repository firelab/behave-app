(ns crypto.core
  "AES-256-GCM for secrets kept in a database, such as TOTP secrets.

  A ciphertext is `v1:<kid>:<iv-hex>:<ct-and-tag-hex>`. The key id names the
  key in the keyring that sealed it, so keys can rotate. The key itself is
  never stored with the data. Decryption fails closed: any problem gives nil
  and a log line that names the key id, never the ciphertext or the key."
  (:require [clojure.string    :as str]
            [logging.interface :refer [log-str]])
  (:import [java.security SecureRandom]
           [java.util Base64 HexFormat]
           [javax.crypto Cipher]
           [javax.crypto.spec GCMParameterSpec SecretKeySpec]))

(defonce ^:private ^SecureRandom rng (SecureRandom.))

(def ^:private ^HexFormat hex (HexFormat/of))

(def ^:private iv-bytes 12)

(def ^:private tag-bits 128)

(defn encrypt
  "Seals `plaintext` (a string) under `[kid key]`, where `key` is 32 bytes.
  Returns the ciphertext string. Each call uses a fresh random IV."
  [[kid ^bytes k] ^String plaintext]
  (let [iv     (byte-array iv-bytes)
        _      (.nextBytes rng iv)
        cipher (doto (Cipher/getInstance "AES/GCM/NoPadding")
                 (.init Cipher/ENCRYPT_MODE
                        (SecretKeySpec. k "AES")
                        (GCMParameterSpec. tag-bits iv)))
        ct     (.doFinal cipher (.getBytes plaintext "UTF-8"))]
    (str "v1:" kid ":" (.formatHex hex iv) ":" (.formatHex hex ct))))

(defn- open-sealed
  "The plaintext of `ciphertext` under the key `k`, or throws."
  ^String [^bytes k ^String ciphertext]
  (let [[_ _ iv-hex ct-hex] (str/split ciphertext #":" 4)
        cipher              (doto (Cipher/getInstance "AES/GCM/NoPadding")
                              (.init Cipher/DECRYPT_MODE
                                     (SecretKeySpec. k "AES")
                                     (GCMParameterSpec. tag-bits (.parseHex hex iv-hex))))]
    (String. (.doFinal cipher (.parseHex hex ct-hex)) "UTF-8")))

(defn decrypt
  "The plaintext of `ciphertext`, or nil. `keyring` maps key ids to 32-byte
  keys. Returns nil, and logs the key id, when the id is unknown, the format is
  wrong, or the data was altered."
  [keyring ciphertext]
  (let [[version kid] (when (string? ciphertext) (str/split ciphertext #":" 4))]
    (cond
      (not= "v1" version)
      (do (log-str "Could not decrypt: unknown ciphertext format") nil)

      (not (contains? keyring kid))
      (do (log-str "Could not decrypt: no key for kid=" kid) nil)

      :else
      (try
        (open-sealed (get keyring kid) ciphertext)
        (catch Exception _
          (log-str "Could not decrypt: authentication failed for kid=" kid)
          nil)))))

(defn read-key
  "The 32-byte key in the file at `path`, which holds it base64-encoded.
  Throws when the file is not base64 or the key is not 32 bytes."
  ^bytes [path]
  (let [k (try
            (.decode (Base64/getDecoder) (str/trim (slurp path)))
            (catch IllegalArgumentException _
              (throw (ex-info "The key file must be base64" {:path path}))))]
    (when (not= 32 (alength ^bytes k))
      (throw (ex-info "The key must be 32 bytes" {:path path})))
    k))
