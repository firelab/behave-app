(ns behave-cms.auth.crypto-test
  "AES-256-GCM sealing of TOTP secrets, and the TOTP key file."
  (:require [behave-cms.auth.crypto :as crypto]
            [behave-cms.auth.test-support :as ts]
            [behave-cms.auth.tokens :as tokens]
            [clojure.test :refer [deftest is testing use-fixtures]])
  (:import [java.io File]
           [java.util Base64]))

(use-fixtures :each ts/with-env)

(defn- key-bytes [seed]
  (byte-array (repeat 32 (byte seed))))

(def ^:private kid-key ["k1" (byte-array (range 32))])

(def ^:private keyring {"k1" (second kid-key)})

(defn- flip-last-hex [s]
  (let [i (dec (count s))
        c (get s i)]
    (str (subs s 0 i) (if (= c \0) \1 \0))))

(deftest round-trip-test
  (let [secret "JBSWY3DPEHPK3PXP-round-trip"
        sealed (crypto/encrypt kid-key secret)]
    (is (= secret (crypto/decrypt keyring sealed)))
    (is (re-matches #"v1:k1:[0-9a-f]{24}:[0-9a-f]+" sealed) "format")
    (is (not (.contains ^String sealed secret)) "the plaintext is not in the output")))

(deftest fresh-iv-test
  (is (not= (crypto/encrypt kid-key "same")
            (crypto/encrypt kid-key "same"))))

(deftest tampered-ciphertext-fails-closed-test
  (let [sealed (crypto/encrypt kid-key "secret")]
    (is (nil? (crypto/decrypt keyring (flip-last-hex sealed))))))

(deftest wrong-key-fails-closed-test
  (let [sealed (crypto/encrypt kid-key "secret")
        other  {"k1" (key-bytes 7)}]
    (is (nil? (crypto/decrypt other sealed)))))

(deftest unknown-kid-test
  (let [sealed (crypto/encrypt ["k9" (second kid-key)] "secret")]
    (testing "a kid the keyring does not hold"
      (is (nil? (crypto/decrypt keyring sealed))))))

(deftest bad-format-is-nil-not-an-exception-test
  (doseq [bad ["" "not-a-ciphertext" "v2:k1:00:00" "v1:k1:zz:zz" "v1:k1" nil 42]]
    (is (nil? (crypto/decrypt keyring bad)) (pr-str bad))))

(deftest totp-key-file-must-be-32-bytes-test
  (let [short-file (File/createTempFile "totp-short" ".key")
        _          (.deleteOnExit short-file)
        _          (spit short-file (.encodeToString (Base64/getEncoder) (byte-array 16)))
        path       (str short-file)]
    (with-redefs [tokens/key-source (fn [k]
                                      (when (= k :totp-key-path) path))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"32 bytes"
                            (tokens/totp-key))))))

(deftest totp-key-file-is-read-with-the-current-kid-test
  (let [[kid k] (tokens/totp-key)]
    (is (= "k1" kid))
    (is (= 32 (alength ^bytes k)))
    (is (= 32 (alength ^bytes (get (tokens/totp-keyring) kid))))))
