(ns behave-cms.auth.store-test
  (:require [behave-cms.auth.store        :as store]
            [behave-cms.auth.test-support :as ts]
            [clojure.test                 :refer [deftest is testing use-fixtures]]
            [datomic-store.main           :as s]
            [datomic.api                  :as d]
            [otp.interface                :as otp])
  (:import [java.util Date]))

(use-fixtures :each ts/with-env)

(def ^:private pepper (.getBytes "pepper-for-tests-0123456789-abcdef" "UTF-8"))

(defn- save-code! [email code]
  (store/save-code! (ts/conn) (ts/user email) (otp/code-hash pepper code) (Date.)))

(defn- in-days [n]
  (Date. (+ (System/currentTimeMillis) (* n 24 60 60 1000))))

(deftest code-is-single-use-test
  (ts/create-user! "a@example.com")
  (save-code! "a@example.com" "123456")
  (let [user (ts/user "a@example.com")]
    (is (= :ok (otp/check pepper (store/login-code user) "123456" (Date.))))
    (is (store/record-attempt! (ts/conn) user :ok)))
  (is (= :missing (otp/check pepper (store/login-code (ts/user "a@example.com")) "123456" (Date.)))))

(deftest attempt-limit-test
  (ts/create-user! "a@example.com")
  (save-code! "a@example.com" "123456")
  (dotimes [_ otp/max-attempts]
    (let [user (ts/user "a@example.com")]
      (is (= :wrong (otp/check pepper (store/login-code user) "000000" (Date.))))
      (is (store/record-attempt! (ts/conn) user :wrong))))
  (testing "the fifth wrong guess burns the code"
    (is (= :missing (otp/check pepper (store/login-code (ts/user "a@example.com")) "123456" (Date.))))))

(deftest concurrent-attempts-count-once-test
  (ts/create-user! "a@example.com")
  (save-code! "a@example.com" "123456")
  (let [stale (ts/user "a@example.com")]
    (is (store/record-attempt! (ts/conn) stale :ok))
    (is (not (store/record-attempt! (ts/conn) stale :ok)) "a racing second use fails")))

(deftest device-trust-test
  (let [alice (ts/create-user! "alice@example.com")
        bob   (ts/create-user! "bob@example.com")]
    (store/trust-device! (ts/conn) (ts/user "alice@example.com") "dev-valid" (in-days 30))
    (store/trust-device! (ts/conn) (ts/user "alice@example.com") "dev-expired" (in-days -1))
    (let [db (d/db (ts/conn))]
      (testing "valid"
        (is (store/trusted-device? db alice "dev-valid" (Date.))))
      (testing "expired"
        (is (not (store/trusted-device? db alice "dev-expired" (Date.)))))
      (testing "another user's device"
        (is (not (store/trusted-device? db bob "dev-valid" (Date.)))))
      (testing "unknown or missing ID"
        (is (not (store/trusted-device? db alice "nope" (Date.))))
        (is (not (store/trusted-device? db alice nil (Date.))))))
    (testing "revoked"
      (store/revoke-all! (ts/conn) (ts/user "alice@example.com"))
      (is (not (store/trusted-device? (d/db (ts/conn)) alice "dev-valid" (Date.)))))))

(deftest trusting-prunes-expired-devices-test
  (ts/create-user! "a@example.com")
  (store/trust-device! (ts/conn) (ts/user "a@example.com") "old" (in-days -1))
  (store/trust-device! (ts/conn) (ts/user "a@example.com") "new" (in-days 30))
  (is (nil? (d/entity (d/db (ts/conn)) [:trusted-device/uuid "old"]))))

(deftest token-version-test
  (ts/create-user! "a@example.com")
  (is (= 0 (store/token-version (ts/user "a@example.com"))))
  (store/bump-token-version! (ts/conn) (ts/user "a@example.com"))
  (is (= 1 (store/token-version (ts/user "a@example.com")))))

(deftest auth-datoms-are-not-exported-test
  (ts/create-user! "a@example.com")
  (save-code! "a@example.com" "123456")
  (store/trust-device! (ts/conn) (ts/user "a@example.com") "dev" (in-days 30))
  (let [attrs (set (map second (s/export-datoms (ts/conn))))]
    (is (contains? attrs :user/email))
    (is (empty? (filter #{:user/password :user/otp-hash :user/otp-attempts :user/otp-expires-at
                          :user/token-version :trusted-device/uuid :trusted-device/user}
                        attrs)))))

(deftest migration-sets-token-version-test
  (require 'migrations.2026-12-17-add-user-token-version)
  (ts/create-user! "a@example.com")
  (let [payload-fn (resolve 'migrations.2026-12-17-add-user-token-version/payload-fn)
        tx         (payload-fn (d/db (ts/conn)))]
    (is (= 1 (count tx)))
    @(d/transact (ts/conn) tx)
    (is (= 0 (:user/token-version (ts/user "a@example.com"))))
    (is (empty? (payload-fn (d/db (ts/conn)))) "running it again changes nothing")))
