(ns behave-cms.auth.totp-store-test
  "Datomic writes and reads for the authenticator app, against an in-memory DB."
  (:require [behave-cms.auth.crypto       :as crypto]
            [behave-cms.auth.recovery     :as recovery]
            [behave-cms.auth.store        :as store]
            [behave-cms.auth.test-support :as ts]
            [behave-cms.auth.tokens       :as tokens]
            [behave-cms.auth.totp         :as totp]
            [behave.schema.core           :refer [all-schemas]]
            [clojure.test                 :refer [deftest is testing use-fixtures]]
            [datomic-store.main           :as s]
            [datomic.api                  :as d])
  (:import [java.util Date]))

(use-fixtures :each ts/with-env)

(def ^:private email "a@example.com")

(defn- now [] (Date.))

(defn- ago [ms] (Date. (- (System/currentTimeMillis) ms)))

(defn- sealed-secret
  "The sealed form of a fresh secret, and the secret's bytes."
  []
  (let [secret (totp/new-secret)]
    [(crypto/encrypt (tokens/totp-key) (totp/base32-encode secret)) secret]))

(defn- enrol!
  "Begins and confirms an enrolment for `email`; returns [sealed secret step]."
  []
  (let [[sealed secret] (sealed-secret)
        step            (totp/current-step (quot (System/currentTimeMillis) 1000))]
    (store/begin-enrolment! (ts/conn) (ts/user email) sealed (now))
    (store/confirm-enrolment! (ts/conn) (ts/user email) sealed step
                              (recovery/hashes (recovery/new-codes)) (now))
    [sealed secret step]))

(deftest begin-then-confirm-test
  (ts/create-user! email)
  (testing "pending is not enrolment"
    (let [[sealed] (sealed-secret)]
      (store/begin-enrolment! (ts/conn) (ts/user email) sealed (now))
      (is (not (store/totp-enrolled? (ts/user email))))
      (is (= sealed (store/pending-totp-secret (ts/user email) (now))))))
  (let [user     (ts/user email)
        step     (totp/current-step (quot (System/currentTimeMillis) 1000))
        [sealed] (sealed-secret)]
    (store/begin-enrolment! (ts/conn) user sealed (now))
    (is (true? (store/confirm-enrolment! (ts/conn) (ts/user email) sealed step
                                         (recovery/hashes (recovery/new-codes)) (now))))
    (let [user (ts/user email)]
      (testing "enrolled, pending cleared, last step set, sessions revoked"
        (is (store/totp-enrolled? user))
        (is (nil? (store/pending-totp-secret user (now))))
        (is (= step (:user/totp-last-step user)))
        (is (= 1 (store/token-version user)))
        (is (= 10 (count (store/recovery-codes (d/db (ts/conn)) user))))))))

(deftest pending-secret-expires-after-ten-minutes-test
  (ts/create-user! email)
  (let [[sealed] (sealed-secret)]
    (store/begin-enrolment! (ts/conn) (ts/user email) sealed (ago (* 11 60 1000)))
    (is (nil? (store/pending-totp-secret (ts/user email) (now))))
    (store/begin-enrolment! (ts/conn) (ts/user email) sealed (ago (* 9 60 1000)))
    (is (= sealed (store/pending-totp-secret (ts/user email) (now))))))

(deftest begin-twice-replaces-the-pending-secret-test
  (ts/create-user! email)
  (let [[first-sealed]  (sealed-secret)
        [second-sealed] (sealed-secret)]
    (store/begin-enrolment! (ts/conn) (ts/user email) first-sealed (now))
    (store/begin-enrolment! (ts/conn) (ts/user email) second-sealed (now))
    (is (= second-sealed (store/pending-totp-secret (ts/user email) (now))))))

(deftest concurrent-confirms-exactly-one-wins-test
  (ts/create-user! email)
  (let [[sealed] (sealed-secret)
        step     (totp/current-step (quot (System/currentTimeMillis) 1000))
        stale    (ts/user email)
        hashes   (recovery/hashes (recovery/new-codes))]
    (store/begin-enrolment! (ts/conn) stale sealed (now))
    (is (true? (store/confirm-enrolment! (ts/conn) (ts/user email) sealed step hashes (now))))
    (is (false? (store/confirm-enrolment! (ts/conn) stale sealed step hashes (now))))))

(deftest record-totp-step-is-a-compare-and-swap-test
  (ts/create-user! email)
  (let [stale (ts/user email)]
    (is (true? (store/record-totp-step! (ts/conn) stale 100)))
    (is (false? (store/record-totp-step! (ts/conn) stale 101)) "the old read is stale")
    (is (= 100 (:user/totp-last-step (ts/user email))))))

(deftest clear-second-factors-test
  (ts/create-user! email)
  (enrol!)
  (store/save-code! (ts/conn) (ts/user email) "hash" (now))
  (store/clear-second-factors! (ts/conn) (ts/user email))
  (let [user (ts/user email)]
    (is (not (store/totp-enrolled? user)))
    (is (nil? (:user/totp-last-step user)))
    (is (nil? (:user/otp-hash user)) "the emailed code is gone too")
    (is (empty? (store/recovery-codes (d/db (ts/conn)) user)))
    (is (= 2 (store/token-version user)) "enrol and clear each bump the version")))

(deftest totp-datoms-are-not-exported-test
  (ts/create-user! email)
  (let [[sealed] (enrol!)]
    (store/begin-enrolment! (ts/conn) (ts/user email) sealed (now))
    (let [attrs (set (map second (s/export-datoms (ts/conn))))]
      (is (contains? attrs :user/email))
      (is (empty? (filter #{:user/totp-secret :user/totp-pending-secret :user/totp-pending-at
                            :user/totp-enrolled-at :user/totp-last-step
                            :recovery-code/user :recovery-code/hash :recovery-code/used-at}
                          attrs))))))

(deftest every-totp-attribute-is-in-the-schema-once-test
  (let [idents (map :db/ident (filter :db/ident (flatten all-schemas)))]
    (doseq [a [:user/totp-secret :user/totp-pending-secret :user/totp-pending-at
               :user/totp-enrolled-at :user/totp-last-step
               :recovery-code/user :recovery-code/hash :recovery-code/used-at]]
      (is (= 1 (count (filter #{a} idents))) (str a)))))
