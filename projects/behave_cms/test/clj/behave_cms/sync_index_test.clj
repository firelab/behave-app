(ns behave-cms.sync-index-test
  "GET /sync?tx= serves datomic-store's transaction index. It must never hold
  passwords, reset keys, login codes, token versions or trusted devices."
  (:require [behave-cms.auth.test-support :as ts :refer [request cookies]]
            [behave.schema.core           :refer [all-schemas]]
            [clojure.edn                  :as edn]
            [clojure.test                 :refer [deftest is testing use-fixtures]]
            [datom-utils.interface        :refer [unsafe-attrs]]
            [datomic-store.main           :as s]))

(use-fixtures :each ts/with-env)

(def ^:private protected (unsafe-attrs all-schemas))

(defn- create-via-store!
  "A user written through datomic-store's own transact, as invites and
  password changes are, so its datoms pass through the transaction index."
  [email]
  (s/create! (ts/conn) {:user/uuid                 (str (random-uuid))
                        :user/email                email
                        :user/name                 "Indexed User"
                        :user/reset-key            (ts/key-hash "reset-key-for-index-test")
                        :user/reset-key-expires-at (java.util.Date. (+ (System/currentTimeMillis) 60000))
                        :user/password             @ts/password-hash}))

(defn- attrs [datoms]
  (set (map second datoms)))

(deftest tx-index-holds-no-unsafe-attrs-test
  (create-via-store! "indexed@example.com")
  (let [login   (ts/login! "indexed@example.com")
        session (select-keys (cookies (ts/verify! login (ts/last-code "indexed@example.com")))
                             ["behave_cms_session"])]
    (is (= 200 (:status (request :post "/api/reset-password"
                                 :body {:api-args {:email     "indexed@example.com"
                                                   :password  "New-pass-123!"
                                                   :reset-key "reset-key-for-index-test"}}))))
    (testing "the index as the live transactions built it"
      (let [datoms (s/latest-datoms nil 0)]
        (is (contains? (attrs datoms) :user/email) "attributes are idents, not numeric ids")
        (is (empty? (filter protected (attrs datoms))))))
    (testing "the index as connect! builds it from the database"
      (#'s/build-tx-index! (ts/conn))
      (is (empty? (filter protected (attrs (s/latest-datoms nil 0))))))
    (testing "what a signed-in user downloads (session cookies were revoked by the reset)"
      (let [admin    (ts/create-user! "admin@example.com")
            _        admin
            session2 (select-keys (cookies (ts/verify! (ts/login! "admin@example.com")
                                                       (ts/last-code "admin@example.com")))
                                  ["behave_cms_session"])
            response (request :get "/sync" :cookies session2 :query "tx=0")]
        (is (= 200 (:status response)))
        (is (empty? (filter protected (attrs (edn/read-string (ts/body response))))))
        (is (seq session) "the first session existed")))))

(deftest latest-datoms-with-ds-mapping-test
  (create-via-store! "mapped@example.com")
  (s/export-datoms (ts/conn) true all-schemas)
  (let [datoms (s/latest-datoms nil 0 true all-schemas)]
    (is (vector? datoms))
    (is (seq datoms))))
