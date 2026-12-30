(ns behave-cms.sync-write-test
  "POST /sync lets an editor change content, never accounts: no editor may
  make itself a super-admin or change anyone's email that way."
  (:require [behave-cms.auth.test-support :as ts :refer [request cookies]]
            [clojure.edn                  :as edn]
            [clojure.test                 :refer [deftest is testing use-fixtures]]
            [datomic.api                  :as d]))

(use-fixtures :each ts/with-env)

(defn- editor-session []
  (select-keys (cookies (ts/verify! (ts/login! "editor@example.com")
                                    (ts/last-code "editor@example.com")))
               ["behave_cms_session"]))

(defn- export-id
  "The DataScript id the editor's export gives the entity whose `a` is `v`."
  [session a v]
  (some (fn [[e a' v']] (when (and (= a a') (= v v')) e))
        (edn/read-string (ts/body (request :get "/sync" :cookies session)))))

(defn- write! [session datom]
  (:status (request :post "/sync" :cookies session :body {:tx-data [datom]})))

(deftest editors-cannot-write-accounts-through-sync-test
  (ts/create-user! "editor@example.com")
  (ts/create-user! "admin@example.com" :super-admin? true)
  @(d/transact (ts/conn) [{:language/uuid (str (random-uuid)) :language/name "English"}])
  (let [session (editor-session)
        editor  (export-id session :user/email "editor@example.com")
        admin   (export-id session :user/email "admin@example.com")
        lang    (export-id session :language/name "English")]
    (testing "no self-promotion"
      (is (= 403 (write! session [editor :user/super-admin? true 0 true])))
      (is (false? (:user/super-admin? (ts/user "editor@example.com")))))
    (testing "no changing someone else's email"
      (is (= 403 (write! session [admin :user/email "attacker@example.net" 0 true])))
      (is (some? (ts/user "admin@example.com"))))
    (testing "content still saves"
      (is (= 201 (write! session [lang :language/name "Deutsch" 0 true])))
      (is (= "Deutsch" (d/q '[:find ?n . :where [_ :language/name ?n]] (d/db (ts/conn))))))))
