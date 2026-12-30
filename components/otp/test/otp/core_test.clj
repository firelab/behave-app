(ns otp.core-test
  (:require [clojure.java.io :as io]
            [clojure.string  :as str]
            [clojure.test    :refer [deftest is testing]]
            [otp.core        :as otp])
  (:import [java.io File]
           [java.util Date]))

(def ^:private now (Date. 1800000000000))

(def ^:private pepper (.getBytes "pepper-for-tests-0123456789-abcdef" "UTF-8"))
(def ^:private other-pepper (.getBytes "another-pepper-0123456789-abcdefgh" "UTF-8"))

(defn- at-secs [secs]
  (Date. (+ (.getTime now) (* 1000 secs))))

(defn- stored [code & {:keys [attempts issued-at] :or {attempts 0 issued-at now}}]
  {:hash       (otp/code-hash pepper code)
   :expires-at (otp/expires-at issued-at)
   :attempts   attempts})

(deftest new-code-test
  (let [codes (repeatedly 500 otp/new-code)]
    (is (every? #(re-matches #"\d{6}" %) codes))
    (is (< 450 (count (set codes))) "codes are not repeating")))

(deftest code-hash-test
  (let [h (otp/code-hash pepper "012345")]
    (testing "stores a salted MAC, never the code"
      (is (not (str/includes? h "012345")))
      (is (not= h (otp/code-hash pepper "012345")) "fresh salt each time"))
    (testing "matches only the right code"
      (is (otp/code-matches? pepper h "012345"))
      (is (not (otp/code-matches? pepper h "012346")))
      (is (not (otp/code-matches? pepper h "12345")))
      (is (not (otp/code-matches? pepper h nil))))
    (testing "malformed stored hashes never match"
      (is (not (otp/code-matches? pepper nil "012345")))
      (is (not (otp/code-matches? pepper "zz:zz" "012345")))
      (is (not (otp/code-matches? pepper "no-colon" "012345"))))))

(deftest pepper-test
  (let [h (otp/code-hash pepper "012345")]
    (testing "a wrong pepper does not verify, so a leaked hash cannot be checked offline"
      (is (otp/code-matches? pepper h "012345"))
      (is (not (otp/code-matches? other-pepper h "012345")))))
  (testing "the same code and salt under different peppers give different MACs"
    (let [salt (byte-array 16)]
      (is (not= (seq (#'otp/mac pepper salt "012345"))
                (seq (#'otp/mac other-pepper salt "012345")))))))

(deftest constant-time-compare-test
  (testing "the comparison is MessageDigest/isEqual, which is constant-time"
    (let [src (slurp (io/resource "otp/core.clj"))]
      (is (str/includes? src "MessageDigest/isEqual"))
      (is (str/includes? src "HmacSHA256"))
      (is (not (re-find #"\(= .*hash" src))))))

(deftest check-test
  (testing "right code in time"
    (is (= :ok (otp/check pepper (stored "111111") "111111" (at-secs 599)))))
  (testing "wrong code"
    (is (= :wrong (otp/check pepper (stored "111111") "222222" now))))
  (testing "expires after 10 minutes"
    (is (= :expired (otp/check pepper (stored "111111") "111111" (at-secs 600)))))
  (testing "locked after 5 attempts, even with the right code"
    (is (= :wrong (otp/check pepper (stored "111111" :attempts 4) "222222" now)))
    (is (= :locked (otp/check pepper (stored "111111" :attempts 5) "111111" now))))
  (testing "no code at all (never issued, or already used)"
    (is (= :missing (otp/check pepper {} "111111" now)))))

(deftest resend-allowed-test
  (is (otp/resend-allowed? {} now))
  (is (not (otp/resend-allowed? (stored "111111") (at-secs 59))))
  (is (otp/resend-allowed? (stored "111111") (at-secs 60))))

(defn- pepper-file [content]
  (let [f (File/createTempFile "otp-test" ".pepper")]
    (.deleteOnExit f)
    (spit f content)
    (str f)))

(deftest read-pepper-test
  (testing "the file's bytes, trimmed"
    (is (= (seq pepper) (seq (otp/read-pepper (pepper-file (str (String. ^bytes pepper "UTF-8") "\n")))))))
  (testing "a pepper under 32 bytes is refused"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"32 bytes"
                          (otp/read-pepper (pepper-file "too-short"))))))
