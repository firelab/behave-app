(ns behave-cms.auth.routing-test
  "Each endpoint with and without credentials, through the full handler stack."
  (:require [behave-cms.auth.test-support :as ts :refer [request body cookies]]
            [behave-cms.handler           :as handler]
            [behave-cms.remote-api        :as remote-api]
            [behave-cms.routes            :refer [app-routes]]
            [bidi.bidi                    :as bidi]
            [clojure.edn                  :as edn]
            [clojure.java.io              :as io]
            [clojure.string               :as str]
            [clojure.test                 :refer [deftest is testing use-fixtures]]
            [datomic.api                  :as d]))

(use-fixtures :each ts/with-env)

(def ^:private email "editor@example.com")

(defn- edn-body [response]
  (edn/read-string (body response)))

(defn- session-for
  "Logs in with password and emailed code; returns the cookie map."
  [& {:keys [trust-device?]}]
  (let [login  (ts/login! email)
        verify (ts/verify! login (ts/last-code email) :trust-device? trust-device?)]
    (assert (= 200 (:status verify)) (pr-str verify))
    (cookies verify)))

(defn- session-cookie [cookie-map]
  (select-keys cookie-map ["behave_cms_session"]))

;;; Login

(deftest login-needs-csrf-header-test
  (ts/create-user! email)
  (is (= 403 (:status (ts/login! email :csrf? false)))))

(deftest login-does-not-reveal-accounts-test
  (ts/create-user! email)
  (let [unknown (request :post "/api/login" :body {:api-args {:email "nobody@example.com" :password ts/password}})
        wrong   (request :post "/api/login" :body {:api-args {:email email :password "nope"}})]
    (is (= 401 (:status unknown) (:status wrong)))
    (is (= (body unknown) (body wrong)))
    (is (empty? (ts/set-cookies unknown)))
    (is (empty? (ts/set-cookies wrong)))
    (is (empty? @ts/sent-mail))))

(deftest login-sends-code-and-sets-mfa-cookie-test
  (ts/create-user! email)
  (let [response (ts/login! email)
        cookie   (first (filter #(str/starts-with? % "behave_cms_mfa=") (ts/set-cookies response)))]
    (is (= 200 (:status response)))
    (is (= {:mfa-required? true} (edn-body response)))
    (is (re-matches #"\d{6}" (ts/last-code email)))
    (testing "cookie attributes"
      (is (re-find #"(?i)HttpOnly" cookie))
      (is (re-find #"(?i);\s*Secure" cookie))
      (is (re-find #"(?i)SameSite=Strict" cookie))
      (is (re-find #"(?i)Path=/" cookie)))
    (testing "no session yet"
      (is (nil? (get (cookies response) "behave_cms_session"))))))

(deftest login-rate-limit-test
  (ts/create-user! email)
  (let [statuses (mapv (fn [_] (:status (request :post "/api/login"
                                                 :body {:api-args {:email email :password "nope"}})))
                       (range 11))]
    (is (= (concat (repeat 10 401) [429]) statuses))))

;;; Codes

(deftest verify-code-test
  (ts/create-user! email)
  (testing "without the mfa cookie"
    (is (= 401 (:status (request :post "/api/verify-code" :body {:api-args {:code "123456"}})))))
  (let [login (ts/login! email)
        code  (ts/last-code email)]
    (testing "wrong code"
      (is (= 401 (:status (ts/verify! login (if (= code "000000") "111111" "000000"))))))
    (testing "right code sets a session cookie and clears the mfa cookie"
      (let [response (ts/verify! login code)]
        (is (= 200 (:status response)))
        (is (seq (get (cookies response) "behave_cms_session")))
        (is (= "" (get (cookies response) "behave_cms_mfa")))))
    (testing "the code works once"
      (is (= 401 (:status (ts/verify! login code)))))))

(deftest verify-code-attempt-limit-test
  (ts/create-user! email)
  (let [login (ts/login! email)
        code  (ts/last-code email)
        wrong (if (= code "000000") "111111" "000000")]
    (dotimes [_ 5] (ts/verify! login wrong))
    (is (= 401 (:status (ts/verify! login code))) "the right code is dead after 5 misses")))

(deftest resend-code-test
  (ts/create-user! email)
  (is (= 401 (:status (request :post "/api/resend-code"))) "no mfa cookie")
  (let [login (ts/login! email)
        mfa   (select-keys (cookies login) ["behave_cms_mfa"])]
    (ts/last-code email)
    (is (= 429 (:status (request :post "/api/resend-code" :cookies mfa))) "within the 60 s cooldown")
    (is (= 403 (:status (request :post "/api/resend-code" :cookies mfa :csrf? false))))))

;;; Sessions

(deftest pages-need-a-session-test
  (ts/create-user! email)
  (is (= 302 (:status (request :get "/applications"))))
  (is (= 200 (:status (request :get "/applications" :cookies (session-cookie (session-for)))))))

(deftest forged-session-cookie-test
  (ts/create-user! email)
  (let [forged (ts/service-token ts/stranger-keys "x" :typ "session")]
    (is (= 302 (:status (request :get "/applications" :cookies {"behave_cms_session" forged}))))))

(deftest logout-revokes-sessions-test
  (ts/create-user! email)
  (let [session (session-cookie (session-for))]
    (is (= 200 (:status (request :post "/api/logout" :cookies session))))
    (is (= 302 (:status (request :get "/applications" :cookies session))) "the old cookie is dead")))

(deftest password-reset-revokes-sessions-test
  (ts/create-user! email)
  (let [session (session-cookie (session-for))
        user    (ts/user email)]
    @(d/transact (ts/conn) [{:db/id                     (:db/id user)
                             :user/reset-key            (ts/key-hash "reset-key-1")
                             :user/reset-key-expires-at (java.util.Date. (+ (System/currentTimeMillis) 60000))}])
    (is (= 200 (:status (request :post "/api/reset-password"
                                 :body {:api-args {:email email :password "New-pass-123!" :reset-key "reset-key-1"}}))))
    (is (= 302 (:status (request :get "/applications" :cookies session))))))

;;; Trusted Devices

(deftest trusted-device-skips-code-test
  (ts/create-user! email)
  (let [device (select-keys (session-for :trust-device? true) ["behave_cms_device"])]
    (is (seq (get device "behave_cms_device")))
    (reset! ts/sent-mail [])
    (let [response (ts/login! email :cookies device)]
      (is (= {:mfa-required? false} (edn-body response)))
      (is (seq (get (cookies response) "behave_cms_session")))
      (is (empty? @ts/sent-mail) "no code was sent"))))

(deftest device-cookie-for-another-user-test
  (ts/create-user! email)
  (ts/create-user! "other@example.com")
  (let [device (select-keys (session-for :trust-device? true) ["behave_cms_device"])]
    (is (= {:mfa-required? true} (edn-body (ts/login! "other@example.com" :cookies device))))))

(deftest untrusted-login-still-needs-code-test
  (ts/create-user! email)
  (session-for)
  (is (= {:mfa-required? true} (edn-body (ts/login! email)))))

;;; Behave → CMS sync

(defn- sync-status [& {:keys [token query method] :or {method :get}}]
  (:status (request method (str "/sync" query)
                    :headers (when token {"authorization" (str "Bearer " token)}))))

(deftest sync-needs-a-behave-jwt-test
  (testing "no credentials"
    (is (= 401 (sync-status))))
  (testing "the old auth-token query parameter is ignored"
    (is (= 401 (:status (request :get "/sync" :headers {} :cookies {}
                                 :ip "127.0.0.1")))))
  (testing "signed by an unknown key"
    (is (= 401 (sync-status :token (ts/service-token ts/stranger-keys "behave-server-2")))))
  (testing "unknown kid"
    (is (= 401 (sync-status :token (ts/service-token ts/behave-server-keys "behave-server-9")))))
  (testing "wrong scope or audience"
    (is (= 401 (sync-status :token (ts/service-token ts/behave-server-keys "behave-server-2" :scope "vms:sync"))))
    (is (= 401 (sync-status :token (ts/service-token ts/behave-server-keys "behave-server-2" :aud "behave")))))
  (testing "a CMS user token is not a service token"
    (is (= 401 (sync-status :token (ts/service-token ts/cms-keys "behave-server-2")))))
  (testing "server key, during a rotation: old and new kids both work"
    (is (= 200 (sync-status :token (ts/service-token ts/behave-server-keys "behave-server-2"))))
    (is (= 200 (sync-status :token (ts/service-token ts/behave-server-old-keys "behave-server-1")))))
  (testing "build key"
    (is (= 200 (sync-status :token (ts/service-token ts/behave-build-keys "behave-build-1")))))
  (testing "a service token cannot write"
    (is (= 401 (sync-status :method :post :token (ts/service-token ts/behave-server-keys "behave-server-2"))))))

(deftest sync-service-token-is-read-only-test
  (is (= 401 (:status (request :post "/sync"
                               :body {:tx-data []}
                               :headers {"authorization" (str "Bearer " (ts/service-token ts/behave-server-keys "behave-server-2"))})))))

(deftest sync-for-signed-in-users-test
  (ts/create-user! email)
  (let [session (session-cookie (session-for))]
    (is (= 200 (:status (request :get "/sync" :cookies session))))
    (testing "browsers cannot write auth attributes through /sync"
      (is (= 403 (:status (request :post "/sync" :cookies session
                                   :body {:tx-data [[1 :user/token-version 99 1 true]]})))))))

(defn- behave-bearer []
  {"authorization" (str "Bearer " (ts/service-token ts/behave-server-keys "behave-server-2"))})

(deftest clj-routes-need-a-jwt-test
  (is (= 401 (:status (request :get "/clj/no-such-fn"))))
  (is (= 401 (:status (request :get "/clj/no-such-fn"
                               :headers {"authorization" (str "Bearer " (ts/service-token ts/stranger-keys "behave-server-2"))}))))
  (testing "a signed-in user gets past the gate (400: no such function)"
    (ts/create-user! email)
    (is (= 400 (:status (request :get "/clj/no-such-fn" :cookies (session-cookie (session-for))))))))

(deftest clj-service-token-allow-list-test
  (let [calls (atom [])
        fns   {"sync-images" (fn [& args] (swap! calls conj (vec args)) {:status 200 :body "zip"})
               "danger"      (fn [& args] (swap! calls conj [:danger (vec args)]) {:status 200 :body "ran"})}]
    (with-redefs [remote-api/name->fn fns]
      (testing "a Behave token may GET /clj/sync-images, and its arguments are dropped"
        (is (= 200 (:status (request :get "/clj/sync-images" :headers (behave-bearer)
                                     :query "clj-args=%5B%22%2Fetc%2Fpasswd%22%5D"))))
        (is (= [[]] @calls)))
      (testing "but no other /clj/ function, even one that exists"
        (is (= 401 (:status (request :get "/clj/danger" :headers (behave-bearer)))))
        (is (= 401 (:status (request :get "/clj/no-such-fn" :headers (behave-bearer)))))
        (is (= 401 (:status (request :get "/clj/sync-images/" :headers (behave-bearer))))))
      (testing "and not with POST"
        (is (= 401 (:status (request :post "/clj/sync-images" :headers (behave-bearer) :body {})))))
      (testing "a signed-in user can still call other functions, with arguments"
        (ts/create-user! email)
        (is (= 200 (:status (request :get "/clj/danger" :cookies (session-cookie (session-for))
                                     :query "clj-args=%5B1%5D"))))
        (is (= [:danger [1]] (last @calls))))
      (is (not-any? #(= :danger (first %)) (butlast @calls)) "danger never ran for a service token"))))

;;; Signed out

(deftest only-sign-in-pages-are-public-test
  (let [paths  (map #(apply bidi/path-for app-routes % [:nid "x"])
                    (map :handler (bidi/route-seq app-routes)))
        public (filter #(= 200 (:status (request :get %))) paths)]
    (is (< 50 (count paths)))
    (is (= #{"/login" "/verify-code" "/verify-email" "/reset-password"} (set public)))))

(deftest home-page-needs-a-session-test
  (let [response (request :get "/")]
    (is (= 302 (:status response)))
    (is (str/includes? (get-in response [:headers "Location"]) "/login?redirect=%2F"))))

(deftest reference-data-is-not-served-test
  (is (some? (io/resource "csv/mortality_tree_species_master_table.csv")))
  (is (= 302 (:status (request :get "/csv/mortality_tree_species_master_table.csv")))))

(deftest page-identity-comes-only-from-the-session-test
  (let [query "user-uuid=x&super-admin%3F=true&gravatar-hash=x&redirect=%2Flists"]
    (testing "signed out, the address can't make the page look signed in"
      (let [html (body (request :get "/login" :query query))]
        (is (str/includes? html "redirect"))
        (is (not-any? #(str/includes? html %) ["user-uuid" "super-admin" "gravatar-hash"]))))
    (testing "signed in, it can't override who the user is"
      (ts/create-user! email)
      (let [html (body (request :get "/lists" :query query :cookies (session-cookie (session-for))))]
        (is (str/includes? html (:user/uuid (ts/user email))))
        (is (str/includes? html "\"super-admin?\":false"))))))

;;; Rendered pages

(deftest pages-are-not-indexed-test
  (is (str/includes? (body (request :get "/login")) "noindex, nofollow")))

(deftest login-page-has-no-secrets-test
  (let [html (body (request :get "/login"))]
    (is (str/includes? html "behave_cms.client.init"))
    (is (not (str/includes? html "secret")))
    (is (not (str/includes? html "token")))
    (is (not (re-find #"eyJ[A-Za-z0-9_-]{10,}" html)) "no JWTs")
    (is (not (str/includes? html "PRIVATE KEY")))))

(deftest ^:parallel gravatar-hash-test
  (testing "SHA-256 of the trimmed, lower-cased email, as Gravatar expects"
    (is (= "258d8dc916db8cea2cafb6c3cd0cb0246efe061421dbd83ec3a350428cabda4f"
           (#'handler/gravatar-hash "  Admin@Example.com ")))
    (is (nil? (#'handler/gravatar-hash nil)))))
