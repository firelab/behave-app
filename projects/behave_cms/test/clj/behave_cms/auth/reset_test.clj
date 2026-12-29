(ns behave-cms.auth.reset-test
  "Forgot password, password reset keys and invitations."
  (:require [behave-cms.auth.passwords    :as passwords]
            [behave-cms.auth.test-support :as ts :refer [request body cookies]]
            [clojure.edn                  :as edn]
            [clojure.string               :as str]
            [clojure.test                 :refer [deftest is testing use-fixtures]]
            [datomic.api                  :as d])
  (:import [java.util Date]))

(use-fixtures :each ts/with-env)

(defn- forgot [email & {:keys [ip] :or {ip "127.0.0.1"}}]
  (request :post "/api/reset-key" :ip ip :body {:api-args {:email email}}))

(defn- reset [email reset-key password]
  (:status (request :post "/api/reset-password"
                    :body {:api-args {:email email :reset-key reset-key :password password}})))

(defn- wait-for-mail [email]
  (loop [n 50]
    (or (last (filter #(= email (:to %)) @ts/sent-mail))
        (when (pos? n) (Thread/sleep 20) (recur (dec n))))))

(defn- link-key [mail]
  (second (re-find #"reset-key=([0-9a-f]+)" (:body mail))))

(deftest forgot-password-does-not-reveal-accounts-test
  (ts/create-user! "real@example.com")
  (let [known   (forgot "real@example.com")
        unknown (forgot "ghost@example.com")]
    (is (= 200 (:status known) (:status unknown)))
    (is (= (body known) (body unknown)))
    (is (some? (wait-for-mail "real@example.com")))
    (Thread/sleep 100)
    (is (empty? (filter #(= "ghost@example.com" (:to %)) @ts/sent-mail)))))

(deftest reset-key-is-random-single-use-and-expires-test
  (ts/create-user! "real@example.com")
  (forgot "real@example.com")
  (let [mail (wait-for-mail "real@example.com")
        k    (link-key mail)
        user (ts/user "real@example.com")]
    (testing "256 bits from SecureRandom, hex"
      (is (re-matches #"[0-9a-f]{64}" k))
      (is (re-find #"email=real%40example.com" (:body mail)) "the email is URL-encoded"))
    (testing "expires in an hour"
      (let [ms (- (.getTime ^Date (:user/reset-key-expires-at user)) (System/currentTimeMillis))]
        (is (< (* 59 60 1000) ms (* 61 60 1000)))))
    (testing "a wrong key fails"
      (is (= 403 (reset "real@example.com" (apply str (repeat 64 "0")) "New-pass-123!"))))
    (testing "the right key works once"
      (is (= 200 (reset "real@example.com" k "New-pass-123!")))
      (is (nil? (:user/reset-key (ts/user "real@example.com"))))
      (is (= 403 (reset "real@example.com" k "Other-pass-123!"))))))

(deftest expired-reset-key-test
  (ts/create-user! "real@example.com")
  @(d/transact (ts/conn) [{:db/id                     (:db/id (ts/user "real@example.com"))
                           :user/reset-key            "k-expired"
                           :user/reset-key-expires-at (Date. (- (System/currentTimeMillis) 1000))}])
  (is (= 403 (reset "real@example.com" "k-expired" "New-pass-123!"))))

(deftest forgot-password-rate-limit-test
  (is (= [200 200 200 200 200 429]
         (mapv (fn [_] (:status (forgot "someone@example.com"))) (range 6)))))

(defn- session-of [email]
  (select-keys (cookies (ts/verify! (ts/login! email) (ts/last-code email))) ["behave_cms_session"]))

(deftest invites-need-a-super-admin-test
  (ts/create-user! "editor@example.com")
  (ts/create-user! "admin@example.com" :super-admin? true)
  (let [invite (fn [session email]
                 (request :post "/api/invite-user" :cookies session
                          :body {:api-args {:name "New Person" :email email}}))]
    (is (= 403 (:status (invite {} "a@example.com"))) "not logged in")
    (is (= 403 (:status (invite (session-of "editor@example.com") "b@example.com"))) "not a super-admin")
    (let [response (invite (session-of "admin@example.com") "new@example.com")
          k        (link-key (wait-for-mail "new@example.com"))]
      (is (= 200 (:status response)))
      (is (some? (ts/user "new@example.com")))
      (testing "the response carries only the new user's public fields"
        (is (= {:uuid  (:user/uuid (ts/user "new@example.com"))
                :email "new@example.com"
                :name  "New Person"}
               (edn/read-string (body response)))))
      (is (re-matches #"[0-9a-f]{64}" k))
      (testing "the invitation link lets the new user set a password, once"
        (is (= 200 (reset "new@example.com" k "First-pass-123!")))
        (is (= 403 (reset "new@example.com" k "Again-pass-123!")))))))

(defn- verify-email [email reset-key]
  (:status (request :post "/api/verify-email"
                    :body {:api-args {:email email :reset-key reset-key}})))

(defn- set-reset-key! [email k expires-in-ms]
  @(d/transact (ts/conn) [{:db/id                     (:db/id (ts/user email))
                           :user/reset-key            (ts/key-hash k)
                           :user/reset-key-expires-at (Date. (+ (System/currentTimeMillis) expires-in-ms))}]))

(deftest verify-email-checks-the-key-like-a-reset-test
  (ts/create-user! "real@example.com")
  (testing "an expired key fails"
    (set-reset-key! "real@example.com" "k-expired" -1000)
    (is (= 403 (verify-email "real@example.com" "k-expired")))
    (is (not (:user/verified? (ts/user "real@example.com")))))
  (testing "a wrong key fails"
    (set-reset-key! "real@example.com" "k-live" 60000)
    (is (= 403 (verify-email "real@example.com" "k-wrong"))))
  (testing "the right key works once"
    (is (= 200 (verify-email "real@example.com" "k-live")))
    (is (true? (:user/verified? (ts/user "real@example.com"))))
    (is (nil? (:user/reset-key (ts/user "real@example.com"))))
    (is (= 403 (verify-email "real@example.com" "k-live")))))

(deftest reset-keys-are-stored-hashed-test
  (ts/create-user! "real@example.com")
  (forgot "real@example.com")
  (let [k      (link-key (wait-for-mail "real@example.com"))
        stored (:user/reset-key (ts/user "real@example.com"))]
    (is (not= k stored) "the emailed key is not what is stored")
    (is (= (ts/key-hash k) stored))
    (testing "the stored value itself does not work as a key"
      (is (= 403 (reset "real@example.com" stored "New-pass-123!"))))))

(deftest new-passwords-are-checked-on-the-server-test
  (ts/create-user! "real@example.com")
  (forgot "real@example.com")
  (let [k (link-key (wait-for-mail "real@example.com"))]
    (is (= 400 (reset "real@example.com" k "short-1!")) "under 12 characters")
    (is (= 400 (reset "real@example.com" k (apply str (repeat 129 "x")))) "over 128")
    (testing "a refused password leaves the key usable"
      (is (= 200 (reset "real@example.com" k "Long-enough-pass"))))
    (testing "the new password is stored as Argon2id"
      (is (str/starts-with? (:user/password (ts/user "real@example.com")) "$argon2id$")))))

(defn- set-password-hash! [email h]
  @(d/transact (ts/conn) [{:db/id (:db/id (ts/user email)) :user/password h}]))

(deftest bcrypt-hash-cannot-sign-in-test
  (ts/create-user! "old@example.com")
  (set-password-hash! "old@example.com"
                      ;; jBCrypt 0.4, cost 4, of the test password
                      "$2a$04$ciILySPO/uhU8pMb94.o1uvKNW1Pcimj/M3WcAkF6S9OgnYajaOk.")
  (is (= 401 (:status (ts/login! "old@example.com"))) "the right password, but a bcrypt hash")
  (testing "Forgot password still lets the user set an Argon2id password"
    (forgot "old@example.com")
    (is (= 200 (reset "old@example.com" (link-key (wait-for-mail "old@example.com")) "Long-enough-pass")))
    (is (str/starts-with? (:user/password (ts/user "old@example.com")) "$argon2id$"))))

(deftest older-argon2id-settings-are-upgraded-at-login-test
  (ts/create-user! "old@example.com")
  (let [salt (byte-array 16)
        old  {:m 19456 :t 2 :p 1}]
    (set-password-hash! "old@example.com"
                        (#'passwords/phc old salt (#'passwords/argon2 ts/password salt old))))
  (is (str/includes? (:user/password (ts/user "old@example.com")) "m=19456"))
  (is (= 200 (:status (ts/login! "old@example.com"))))
  (is (str/includes? (:user/password (ts/user "old@example.com")) "$argon2id$v=19$m=65536,t=2,p=1$"))
  (testing "the same password still works with the new hash"
    (is (= 200 (:status (ts/login! "old@example.com"))))))

(deftest wrong-password-leaves-the-hash-alone-test
  (ts/create-user! "old@example.com")
  (let [before (:user/password (ts/user "old@example.com"))]
    (is (= 401 (:status (request :post "/api/login"
                                 :body {:api-args {:email "old@example.com" :password "wrong password"}}))))
    (is (= before (:user/password (ts/user "old@example.com"))))))
