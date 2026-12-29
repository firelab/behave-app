(ns behave-cms.auth.totp-test
  "RFC test vectors, drift and replay for the TOTP core. No database."
  (:require [behave-cms.auth.totp :as totp]
            [clojure.string      :as str]
            [clojure.test        :refer [deftest is testing]]))

;; The RFC 4226 Appendix D and RFC 6238 Appendix B secret: ASCII "12345678901234567890".
(def ^:private rfc-key (.getBytes "12345678901234567890" "UTF-8"))

(deftest ^:parallel hotp-rfc4226-vectors-test
  (testing "RFC 4226 Appendix D, counts 0 to 9"
    (is (= ["755224" "287082" "359152" "969429" "338314"
            "254676" "287922" "162583" "399871" "520489"]
           (map #(totp/hotp rfc-key % 6) (range 10))))))

(deftest ^:parallel totp-rfc6238-sha1-vectors-test
  (testing "RFC 6238 Appendix B, SHA-1, 8 digits, time in seconds"
    (doseq [[t expected] [[59 "94287082"]
                          [1111111109 "07081804"]
                          [1111111111 "14050471"]
                          [1234567890 "89005924"]
                          [2000000000 "69279037"]
                          [20000000000 "65353130"]]]
      (is (= expected (totp/hotp rfc-key (totp/current-step t) 8)) (str "T=" t))))
  (testing "the app's 6-digit code is the last six digits of the 8-digit value"
    (is (= "287082" (totp/code rfc-key 1)))))

(deftest ^:parallel code-is-stable-within-a-step-test
  (let [step (totp/current-step 1700000000)]
    (is (= (totp/code rfc-key step) (totp/code rfc-key step)))
    (is (not= (totp/code rfc-key step) (totp/code rfc-key (inc step))) "new step, new code")))

(deftest ^:parallel check-accepts-the-current-step-test
  (let [t    1700000000
        code (totp/code rfc-key (totp/current-step t))]
    (is (= [:ok (totp/current-step t)] (totp/check rfc-key t nil code)))))

(deftest ^:parallel check-drift-window-test
  (let [t    1700000000
        step (totp/current-step t)
        at   (fn [s] (totp/code rfc-key s))]
    (testing "one step earlier is accepted, and reports that step"
      (is (= [:ok (dec step)] (totp/check rfc-key t nil (at (dec step))))))
    (testing "one step later is accepted"
      (is (= [:ok (inc step)] (totp/check rfc-key t nil (at (inc step))))))
    (testing "two steps either side is rejected"
      (is (= :wrong (totp/check rfc-key t nil (at (- step 2)))))
      (is (= :wrong (totp/check rfc-key t nil (at (+ step 2))))))))

(deftest ^:parallel check-replay-test
  (let [t    1700000000
        step (totp/current-step t)
        code (totp/code rfc-key step)]
    (testing "a code is accepted once"
      (is (= [:ok step] (totp/check rfc-key t nil code)))
      (is (= :replay (totp/check rfc-key t step code))))
    (testing "an earlier step after a later one was accepted is a replay"
      (is (= :replay (totp/check rfc-key t step (totp/code rfc-key (dec step))))))
    (testing "a later step is still accepted after an earlier one"
      (is (= [:ok (inc step)] (totp/check rfc-key t (dec step) (totp/code rfc-key (inc step))))))))

(deftest ^:parallel check-bad-input-test
  (let [t 1700000000]
    (testing "non-numeric, wrong length and nil are :wrong, never an exception"
      (doseq [bad ["abcdef" "12345" "1234567" "" nil "12 34x" "١٢٣٤٥٦"]]
        (is (= :wrong (totp/check rfc-key t nil bad)) (pr-str bad))))
    (testing "spaces in the typed code are ignored"
      (let [code   (totp/code rfc-key (totp/current-step t))
            spaced (str (subs code 0 3) " " (subs code 3))]
        (is (= [:ok (totp/current-step t)] (totp/check rfc-key t nil spaced)))))))

(deftest ^:parallel base32-rfc4648-vectors-test
  (testing "RFC 4648 section 10, without padding"
    (doseq [[plain encoded] [["f" "MY"] ["fo" "MZXQ"] ["foo" "MZXW6"]
                             ["foob" "MZXW6YQ"] ["fooba" "MZXW6YTB"] ["foobar" "MZXW6YTBOI"]]]
      (is (= encoded (totp/base32-encode (.getBytes plain "UTF-8"))) plain)
      (is (= plain (String. (totp/base32-decode encoded) "UTF-8")) plain))))

(deftest ^:parallel base32-round-trip-test
  (doseq [n [0 1 19 20 32]]
    (let [bs (byte-array (range n))]
      (is (java.util.Arrays/equals bs (totp/base32-decode (totp/base32-encode bs))) (str n " bytes")))))

(deftest ^:parallel base32-decode-input-rules-test
  (let [bs (.getBytes "foobar" "UTF-8")
        s  (totp/base32-encode bs)]
    (testing "case, spaces, dashes and padding are ignored"
      (is (java.util.Arrays/equals bs (totp/base32-decode (str/lower-case s))))
      (is (java.util.Arrays/equals bs (totp/base32-decode (totp/secret-groups s))))
      (is (java.util.Arrays/equals bs (totp/base32-decode (str s "======")))))
    (testing "other characters are rejected"
      (is (nil? (totp/base32-decode "MZXW6!YT")))
      (is (nil? (totp/base32-decode "MZ0W6"))) ; 0 and 1 are not in base32
      (is (nil? (totp/base32-decode "mzxw6ytb#"))))))

(deftest ^:parallel secret-test
  (testing "a new secret is 32 bytes and differs each time"
    (let [a (totp/new-secret)
          b (totp/new-secret)]
      (is (= 32 (alength a)))
      (is (not (java.util.Arrays/equals a b)))))
  (testing "groups of four"
    (is (= "ABCD EFGH IJ" (totp/secret-groups "ABCDEFGHIJ")))))

(deftest ^:parallel otpauth-uri-test
  (let [secret (.getBytes "12345678901234567890" "UTF-8")
        uri    (totp/otpauth-uri "FireLab CMS" "a+b@example.com" secret)
        query  (second (re-find #"\?(.*)$" uri))
        params (into {} (map #(str/split % #"=" 2)) (str/split query #"&"))]
    (is (str/starts-with? uri "otpauth://totp/FireLab%20CMS:a%2Bb%40example.com?"))
    (is (= (totp/base32-encode secret) (get params "secret")))
    (is (= "FireLab%20CMS" (get params "issuer")))
    (is (= {"algorithm" "SHA1" "digits" "6" "period" "30"}
           (select-keys params ["algorithm" "digits" "period"])))
    (testing "the secret in the URI decodes to the same bytes"
      (is (java.util.Arrays/equals secret (totp/base32-decode (get params "secret")))))))
