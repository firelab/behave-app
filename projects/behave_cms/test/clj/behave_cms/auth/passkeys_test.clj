(ns behave-cms.auth.passkeys-test
  "Passkey glue: challenges, freshness, the credential repository, ownership of
  passkeys, and the HTTP surface. Signature verification itself is Yubico's
  library; a real authenticator ceremony is not covered here (see PASSKEYS.org)."
  (:require [behave-cms.auth.passkeys     :as passkeys]
            [behave-cms.auth.store        :as store]
            [behave-cms.auth.test-support :as ts :refer [body cookies]]
            [behave.schema.core           :refer [all-schemas]]
            [clojure.edn                  :as edn]
            [clojure.test                 :refer [deftest is testing use-fixtures]]
            [config.interface             :as config]
            [datom-utils.core             :as datom-utils]
            [datomic.api                  :as d]))

(use-fixtures :each ts/with-env)

(def ^:private email "editor@example.com")

(defn- edn-body [response]
  (edn/read-string (body response)))

(defn- session-cookies
  "Signs `email` in with password and emailed code; returns the cookie map."
  []
  (let [login  (ts/login! email)
        verify (ts/verify! login (ts/last-code email))]
    (assert (= 200 (:status verify)) (pr-str verify))
    (cookies verify)))

(defn- session-only [cookie-map]
  (select-keys cookie-map ["behave_cms_session"]))

(defn- add-passkey!
  "Stores a passkey for `user-email` directly, as a registration would."
  [user-email credential-id & {:keys [label]}]
  (store/save-passkey! (ts/conn) (ts/user user-email)
                       {:credential-id credential-id
                        :cose          (.getBytes "not-a-real-cose-key")
                        :sign-count    0
                        :label         (or label "Test key")
                        :at            (java.util.Date.)}))

;;; Challenges

(deftest challenge-is-single-use-test
  (let [id (passkeys/put-challenge! :sign-in nil :request)]
    (is (= :request (passkeys/take-challenge! id :sign-in nil)))
    (is (nil? (passkeys/take-challenge! id :sign-in nil)) "a second take finds nothing")))

(deftest challenge-expires-test
  (let [now (System/currentTimeMillis)
        id  (passkeys/put-challenge! :sign-in nil :request now)]
    (is (nil? (passkeys/take-challenge! id :sign-in nil (+ now (* 6 60 1000)))))))

(deftest challenge-is-bound-to-kind-and-user-test
  (let [id (passkeys/put-challenge! :register "user-a" :request)]
    (is (nil? (passkeys/take-challenge! id :sign-in nil)) "wrong kind")
    (is (nil? (passkeys/take-challenge! id :register "user-b")) "wrong user")
    (is (= :request (passkeys/take-challenge! id :register "user-a")) "right kind and user")))

;;; Freshness

(deftest fresh-session-window-test
  (let [now 1000000]
    (is (passkeys/fresh-session? {:iat now} now))
    (is (passkeys/fresh-session? {:iat (- now (* 15 60))} now))
    (is (not (passkeys/fresh-session? {:iat (- now (* 15 60) 1)} now)))
    (is (not (passkeys/fresh-session? {} now)) "a session with no iat is stale")))

;;; Credential repository

(deftest repository-lists-credentials-and-handles-test
  (ts/create-user! email)
  (add-passkey! email "AAAA")
  (let [repo (@#'passkeys/credential-repository)]
    (is (= 1 (count (.getCredentialIdsForUsername repo email))))
    (is (.isPresent (.getUserHandleForUsername repo email)))
    (is (.isPresent (.getUsernameForUserHandle
                     repo (.get (.getUserHandleForUsername repo email)))))
    (is (empty? (.getCredentialIdsForUsername repo "nobody@example.com")))))

;;; Sign-in options

(deftest sign-in-options-are-username-less-and-require-uv-test
  (let [{:keys [challenge-id options]} (edn-body (ts/request :post "/api/passkeys/sign-in-options"))]
    (is (string? challenge-id))
    (is (re-find #"\"userVerification\"\s*:\s*\"required\"" options))
    (is (not (re-find #"allowCredentials\"\s*:\s*\[\s*\{" options)))))

(deftest sign-in-rejects-unknown-challenge-test
  (let [r (ts/request :post "/api/passkeys/sign-in"
                      :body {:api-args {:challenge-id "nope" :credential "{}"}})]
    (is (= 401 (:status r)))
    (is (nil? (get (cookies r) "behave_cms_session")))))

(deftest sign-in-with-bad-credential-consumes-challenge-test
  (let [opts (edn-body (ts/request :post "/api/passkeys/sign-in-options"))
        id   (:challenge-id opts)
        r    (ts/request :post "/api/passkeys/sign-in"
                         :body {:api-args {:challenge-id id :credential "{\"id\":\"x\"}"}})]
    (is (= 401 (:status r)))
    (is (nil? (get (cookies r) "behave_cms_session")))
    (is (= 401 (:status (ts/request :post "/api/passkeys/sign-in"
                                    :body {:api-args {:challenge-id id
                                                      :credential   "{}"}}))))))

;;; Registration

(deftest register-options-need-a-session-test
  (is (= 401 (:status (ts/request :post "/api/passkeys/register-options")))))

(deftest register-options-issue-a-challenge-for-a-fresh-session-test
  (ts/create-user! email)
  (let [r (ts/request :post "/api/passkeys/register-options"
                      :cookies (session-only (session-cookies)))]
    (is (= 200 (:status r)))
    (is (string? (:challenge-id (edn-body r))))
    (is (re-find #"userVerification\"\s*:\s*\"required\"" (:options (edn-body r))))))

(deftest register-finish-needs-a-matching-challenge-test
  (ts/create-user! email)
  (let [r (ts/request :post "/api/passkeys/register"
                      :cookies (session-only (session-cookies))
                      :body {:api-args {:challenge-id "nope" :credential "{}"}})]
    (is (= 401 (:status r)))))

;;; Listing and removing

(deftest list-needs-a-session-test
  (is (= 401 (:status (ts/request :get "/api/passkeys")))))

(deftest users-see-and-remove-only-their-own-passkeys-test
  (ts/create-user! email)
  (ts/create-user! "other@example.com")
  (add-passkey! email "MINE")
  (add-passkey! "other@example.com" "THEIRS")
  (let [mine   (session-only (session-cookies))
        listed (edn-body (ts/request :get "/api/passkeys" :cookies mine))]
    (is (= ["MINE"] (map :id listed))))
  (testing "deleting someone else's passkey answers 404 and removes nothing"
    (let [r (ts/request :post "/api/passkeys/delete"
                        :cookies (session-only (session-cookies))
                        :body {:api-args {:id "THEIRS"}})]
      (is (= 404 (:status r)))
      (is (some? (store/passkey-by-credential-id (d/db (ts/conn)) "THEIRS")))))
  (testing "deleting one's own passkey removes it"
    (let [r (ts/request :post "/api/passkeys/delete"
                        :cookies (session-only (session-cookies))
                        :body {:api-args {:id "MINE"}})]
      (is (= 200 (:status r)))
      (is (nil? (store/passkey-by-credential-id (d/db (ts/conn)) "MINE"))))))

;;; Storage

(deftest passkey-attributes-are-kept-out-of-sync-test
  (let [unsafe (datom-utils/unsafe-attrs all-schemas)]
    (doseq [a [:passkey/credential-id :passkey/user :passkey/public-key-cose
               :passkey/sign-count :passkey/name :passkey/created-at :passkey/last-used-at]]
      (is (contains? unsafe a) (str a " must not sync to Behave")))))

(deftest passkey-routes-are-off-without-webauthn-config-test
  (let [get-config config/get-config]
    (with-redefs [config/get-config (fn [& ks]
                                      (when-not (= ks [:auth :webauthn]) (apply get-config ks)))]
      (ts/create-user! email)
      (doseq [[method path] [[:post "/api/passkeys/sign-in-options"]
                             [:post "/api/passkeys/sign-in"]
                             [:post "/api/passkeys/register-options"]
                             [:post "/api/passkeys/register"]
                             [:post "/api/passkeys/delete"]
                             [:get  "/api/passkeys"]]]
        (is (= 404 (:status (ts/request method path :body {:api-args {}}))) path))
      (testing "password sign-in is unaffected"
        (is (= 200 (:status (ts/login! email))))))))
