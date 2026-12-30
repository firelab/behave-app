(ns behave-cms.auth.email-change-test
  "A signed-in user changes their own email: current password required, the
  old address told, and nothing changes until the new address confirms."
  (:require [behave-cms.auth.test-support :as ts :refer [request body cookies]]
            [clojure.string               :as str]
            [clojure.test                 :refer [deftest is testing use-fixtures]]
            [datomic.api                  :as d])
  (:import [java.util Date]))

(use-fixtures :each ts/with-env)

(defn- session-of [email]
  (select-keys (cookies (ts/verify! (ts/login! email) (ts/last-code email))) ["behave_cms_session"]))

(defn- set-email [session password new-email]
  (request :post "/api/set-email" :cookies session
           :body {:api-args {:password password :new-email new-email}}))

(defn- confirm [email token]
  (:status (request :post "/api/verify-email" :body {:api-args {:email email :reset-key token}})))

(defn- mail-to [email]
  (loop [n 50]
    (or (last (filter #(= email (:to %)) @ts/sent-mail))
        (when (pos? n) (Thread/sleep 20) (recur (dec n))))))

(defn- link-token [mail]
  (second (re-find #"token=([0-9a-f]+)" (:body mail))))

(deftest needs-a-session-and-the-password-test
  (ts/create-user! "me@example.com")
  (is (= 403 (:status (set-email {} ts/password "new@example.com"))) "not logged in")
  (let [session (session-of "me@example.com")]
    (is (= 403 (:status (set-email session "wrong-password" "new@example.com"))))
    (is (= 400 (:status (set-email session ts/password "not-an-email"))))
    (Thread/sleep 100)
    (is (nil? (some #(= "new@example.com" (:to %)) @ts/sent-mail)))
    (is (nil? (:user/pending-email (ts/user "me@example.com"))))))

(deftest change-takes-effect-only-when-confirmed-test
  (ts/create-user! "me@example.com")
  (let [response (set-email (session-of "me@example.com") ts/password "new@example.com")
        link     (mail-to "new@example.com")
        notice   (mail-to "me@example.com")
        token    (link-token link)]
    (is (= 200 (:status response)))
    (testing "the old address is told"
      (is (str/includes? (:body notice) "new@example.com")))
    (testing "the new address gets a one-hour link; nothing has changed yet"
      (is (re-matches #"[0-9a-f]{64}" token))
      (is (str/includes? (:body link) "email=new%40example.com"))
      (is (some? (ts/user "me@example.com")))
      (is (nil? (ts/user "new@example.com"))))
    (testing "a wrong token changes nothing"
      (is (= 403 (confirm "new@example.com" (apply str (repeat 64 "0")))))
      (is (nil? (ts/user "new@example.com"))))
    (testing "the link changes the email, once"
      (is (= 200 (confirm "new@example.com" token)))
      (is (nil? (ts/user "me@example.com")))
      (is (nil? (:user/pending-email (ts/user "new@example.com"))))
      (is (= 403 (confirm "new@example.com" token))))
    (testing "the new email logs in"
      (is (= 200 (:status (ts/login! "new@example.com")))))))

(deftest expired-link-test
  (ts/create-user! "me@example.com")
  (set-email (session-of "me@example.com") ts/password "new@example.com")
  (let [token (link-token (mail-to "new@example.com"))]
    @(d/transact (ts/conn) [{:db/id                        (:db/id (ts/user "me@example.com"))
                             :user/email-change-expires-at (Date. (- (System/currentTimeMillis) 1000))}])
    (is (= 403 (confirm "new@example.com" token)))
    (is (some? (ts/user "me@example.com")))))

(deftest taken-email-is-not-revealed-test
  (ts/create-user! "me@example.com")
  (ts/create-user! "other@example.com")
  (let [session (session-of "me@example.com")
        taken   (set-email session ts/password "other@example.com")
        free    (set-email session ts/password "free@example.com")]
    (is (= 200 (:status taken) (:status free)))
    (is (= (body taken) (body free)))
    (is (some? (mail-to "free@example.com")))
    (is (not-any? #(and (= "other@example.com" (:to %)) (str/includes? (:subject %) "Confirm"))
                  @ts/sent-mail))))
