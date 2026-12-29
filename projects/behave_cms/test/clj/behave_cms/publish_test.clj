(ns behave-cms.publish-test
  (:require [behave-cms.auth.test-support :as ts :refer [request cookies]]
            [clj-http.client              :as http]
            [clojure.edn                  :as edn]
            [clojure.test                 :refer [deftest is testing use-fixtures]]
            [jwt.interface                :as jwt])
  (:import [java.net ConnectException SocketTimeoutException]))

(use-fixtures :each ts/with-env)

(defn- session-of [email]
  (let [login (ts/login! email)]
    (select-keys (cookies (ts/verify! login (ts/last-code email))) ["behave_cms_session"])))

(defn- publish [session]
  (request :post "/api/publish" :cookies session))

(deftest publish-needs-a-super-admin-test
  (is (= 401 (:status (publish {})))
      "not logged in")
  (ts/create-user! "editor@example.com")
  (is (= 403 (:status (publish (session-of "editor@example.com"))))
      "logged in, not a super-admin")
  (ts/create-user! "admin@example.com" :super-admin? true)
  (is (= 403 (:status (request :post "/api/publish" :cookies (session-of "admin@example.com") :csrf? false)))
      "the CSRF header is still required"))

(deftest publish-reports-each-target-test
  (ts/create-user! "admin@example.com" :super-admin? true)
  (let [sent    (atom [])
        session (session-of "admin@example.com")]
    (with-redefs [http/post (fn [url {:keys [headers]}]
                              (swap! sent conj [url (get headers "Authorization")])
                              (case url
                                "http://behave-a.test/api/vms-sync" {:status 202}
                                "http://behave-b.test/api/vms-sync" {:status 409}
                                "http://behave-c.test/api/vms-sync" {:status 401}
                                "http://behave-d.test/api/vms-sync" (throw (ConnectException. "refused"))))]
      (let [response (publish session)
            results  (:results (edn/read-string (ts/body response)))]
        (is (= 200 (:status response)))
        (is (= [:accepted :already-running :rejected :unreachable] (mapv :outcome results)))
        (is (string? (:hint (nth results 2))) "a 401 explains which keys to check")
        (testing "each target gets a CMS-signed token for Behave"
          (let [[_ auth] (first @sent)
                token    (subs auth (count "Bearer "))
                claims   (jwt/verify token
                                     {"cms-1" (jwt/public-key (:public ts/cms-keys))}
                                     {:iss "cms" :aud "behave" :typ "service"})]
            (is (= 4 (count @sent)))
            (is (= "vms:sync" (:scope claims)))
            (is (= "admin@example.com" (:sub claims)))
            (is (= 60 (- (:exp claims) (:iat claims))))))))))

(deftest publish-reports-timeouts-test
  (ts/create-user! "admin@example.com" :super-admin? true)
  (with-redefs [http/post (fn [& _] (throw (SocketTimeoutException. "slow")))]
    (is (= #{:timeout}
           (->> (publish (session-of "admin@example.com")) ts/body edn/read-string :results (map :outcome) set)))))

(deftest super-admin-flag-reaches-the-page-test
  (ts/create-user! "admin@example.com" :super-admin? true)
  (is (re-find #"\"super-admin\?\":true" (ts/body (request :get "/applications" :cookies (session-of "admin@example.com"))))))
