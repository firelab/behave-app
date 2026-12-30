(ns crypto.core-test
  "AES-256-GCM sealing of secrets, and reading a key file."
  (:require [clojure.test     :refer [deftest is testing]]
            [crypto.interface :as crypto])
  (:import [java.io File]
           [java.util Base64]))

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

(defn- key-file [content]
  (let [f (File/createTempFile "crypto-test" ".key")]
    (.deleteOnExit f)
    (spit f content)
    (str f)))

(deftest read-key-test
  (testing "a base64 file of 32 bytes, with a trailing newline"
    (let [k (crypto/read-key (key-file (str (.encodeToString (Base64/getEncoder) (key-bytes 3)) "\n")))]
      (is (= (seq (key-bytes 3)) (seq k)))))
  (testing "a key of another length"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"32 bytes"
                          (crypto/read-key (key-file (.encodeToString (Base64/getEncoder) (byte-array 16)))))))
  (testing "a file that is not base64"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"base64"
                          (crypto/read-key (key-file "not base64!"))))))
