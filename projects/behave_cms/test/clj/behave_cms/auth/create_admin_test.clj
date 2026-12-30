(ns behave-cms.auth.create-admin-test
  "The first super-admin, added from the command line."
  (:require [behave-cms.auth.test-support :as ts :refer [request]]
            [behave-cms.authentication    :refer [first-super-admin!]]
            [clojure.test                 :refer [deftest is testing use-fixtures]]))

(use-fixtures :each ts/with-env)

(defn- link-key [link]
  (second (re-find #"reset-key=([0-9a-f]+)" link)))

(defn- set-password [email k]
  (:status (request :post "/api/reset-password"
                    :body {:api-args {:email email :reset-key k :password ts/password}})))

(deftest first-super-admin-sets-a-password-and-signs-in-test
  (let [{:keys [link error]} (first-super-admin! (ts/conn) "boss@example.com" "The Boss")
        user                 (ts/user "boss@example.com")]
    (is (nil? error))
    (is (re-find #"^http://localhost/reset-password\?email=boss%40example.com&reset-key=" link))
    (is (true? (:user/super-admin? user)))
    (is (nil? (:user/password user)) "no password until the link is used")
    (is (not= (link-key link) (:user/reset-key user)) "only the key's hash is stored")
    (is (= 200 (set-password "boss@example.com" (link-key link))))
    (is (= 200 (:status (ts/login! "boss@example.com"))))
    (testing "the link works once"
      (is (= 403 (set-password "boss@example.com" (link-key link)))))))

(deftest only-once-per-database-test
  (first-super-admin! (ts/conn) "boss@example.com" "The Boss")
  (is (re-find #"already exists" (:error (first-super-admin! (ts/conn) "second@example.com" "Second"))))
  (is (nil? (ts/user "second@example.com"))))

(deftest refuses-when-a-super-admin-is-already-there-test
  (ts/create-user! "admin@example.com" :super-admin? true)
  (is (:error (first-super-admin! (ts/conn) "boss@example.com" "The Boss")))
  (is (nil? (ts/user "boss@example.com"))))

(deftest does-not-promote-an-existing-user-test
  (ts/create-user! "editor@example.com")
  (is (re-find #"already has an account" (:error (first-super-admin! (ts/conn) "editor@example.com" "Ed"))))
  (is (false? (:user/super-admin? (ts/user "editor@example.com")))))

(deftest checks-its-arguments-test
  (is (:error (first-super-admin! (ts/conn) "not-an-email" "Name")))
  (is (:error (first-super-admin! (ts/conn) "boss@example.com" "  ")))
  (is (nil? (ts/user "boss@example.com"))))
