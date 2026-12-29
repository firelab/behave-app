(ns behave-cms.auth.totp-flow-test
  "The authenticator app through the whole CMS handler stack: the emailed code
  before enrolment, enrolment, app-code sign-in, recovery codes, replay,
  disable, super-admin reset, and passkeys."
  (:require [behave-cms.auth.passkeys        :as passkeys]
            [behave-cms.auth.recovery        :as recovery]
            [behave-cms.auth.second-factor   :as second-factor]
            [behave-cms.auth.store           :as store]
            [behave-cms.auth.test-support    :as ts :refer [request body cookies]]
            [behave-cms.auth.totp            :as totp]
            [behave-cms.auth.totp-enrol      :as totp-enrol]
            [clojure.edn                     :as edn]
            [clojure.string                  :as str]
            [clojure.test                    :refer [deftest is testing use-fixtures]]
            [datomic.api                     :as d]
            [logging.interface]))

(use-fixtures :each ts/with-env)

(def ^:private email "editor@example.com")

;;; Helpers

(defn- edn-body [response] (edn/read-string (body response)))

(defn- session-of [response]
  (select-keys (cookies response) ["behave_cms_session"]))

(defn- app-code
  "The app's code for `secret-bytes` `ahead` steps from now."
  [secret-bytes & {:keys [ahead] :or {ahead 0}}]
  (totp/code secret-bytes (+ ahead (totp/current-step (quot (System/currentTimeMillis) 1000)))))

(defn- email-session!
  "Signs `address` in with the emailed code. Returns its session cookie."
  [address]
  (let [verify (ts/verify! (ts/login! address) (ts/last-code address))]
    (assert (= 200 (:status verify)) (body verify))
    (session-of verify)))

(defn- enrol!
  "Enrols an app through `session`. Returns [secret-bytes recovery-codes
  new-session]. The first code is for the current step."
  [session]
  (let [begin        (request :post "/api/totp/enrol/begin" :cookies session
                              :body {:api-args {:password ts/password}})
        secret-bytes (totp/base32-decode (:secret (edn-body begin)))
        confirm      (request :post "/api/totp/enrol/confirm" :cookies session
                              :body {:api-args {:code (app-code secret-bytes)}})]
    (assert (= 200 (:status begin)) (body begin))
    (assert (= 200 (:status confirm)) (body confirm))
    [secret-bytes (:recovery-codes (edn-body confirm)) (session-of confirm)]))

(defn- recovery-sign-in [address code]
  (let [login (ts/login! address)]
    (request :post "/api/verify-code"
             :body {:api-args {:code code :method "recovery" :trust-device? false}}
             :cookies (select-keys (cookies login) ["behave_cms_mfa"]))))

(defn- sent-to [address] (count (filter #(= address (:to %)) @ts/sent-mail)))

;;; Before enrolment: the emailed code, then the set-up prompt

(deftest emailed-code-then-enrolment-prompt-test
  (ts/create-user! email)
  (let [verify (ts/verify! (ts/login! email) (ts/last-code email))]
    (is (= 200 (:status verify)))
    (is (true? (:enrol-prompt? (edn-body verify))) "an unenrolled user is asked to set up an app")
    (is (seq (get (cookies verify) "behave_cms_session")))))

(deftest unenrolled-login-has-no-method-field-test
  (ts/create-user! email)
  (is (= {:mfa-required? true} (edn-body (ts/login! email)))))

;;; Enrolment

(deftest enrolment-needs-a-session-and-the-password-test
  (ts/create-user! email)
  (let [session (email-session! email)]
    (testing "no session"
      (is (= 401 (:status (request :post "/api/totp/enrol/begin"
                                   :body {:api-args {:password ts/password}})))))
    (testing "wrong password: refused, and nothing pending"
      (let [r (request :post "/api/totp/enrol/begin" :cookies session
                       :body {:api-args {:password "nope"}})]
        (is (= 401 (:status r)))
        (is (nil? (store/pending-totp-secret (ts/user email) (java.util.Date.))))))
    (testing "right password: secret, URI and an SVG QR code"
      (let [r (request :post "/api/totp/enrol/begin" :cookies session
                       :body {:api-args {:password ts/password}})
            b (edn-body r)]
        (is (= 200 (:status r)))
        (is (str/starts-with? (:otpauth-uri b) "otpauth://totp/"))
        (is (str/starts-with? (:qr-svg b) "<svg"))
        (is (not (str/includes? (:qr-svg b) (:secret b))) "the QR markup has no secret text")))))

(deftest enrolment-confirm-needs-the-right-code-test
  (ts/create-user! email)
  (let [session (email-session! email)]
    (request :post "/api/totp/enrol/begin" :cookies session
             :body {:api-args {:password ts/password}})
    (let [wrong (request :post "/api/totp/enrol/confirm" :cookies session
                         :body {:api-args {:code "000000"}})]
      (is (= 401 (:status wrong)))
      (is (not (store/totp-enrolled? (ts/user email))) "a wrong code does not enrol"))))

(deftest enrolment-returns-recovery-codes-once-and-revokes-old-sessions-test
  (ts/create-user! email)
  (let [old-session           (email-session! email)
        [_ codes new-session] (enrol! old-session)]
    (is (= 10 (count codes)))
    (is (store/totp-enrolled? (ts/user email)))
    (testing "the session from before enrolment is dead"
      (is (= 302 (:status (request :get "/applications" :cookies old-session)))))
    (testing "the session issued by the confirmation works"
      (is (= 200 (:status (request :get "/applications" :cookies new-session)))))
    (testing "the codes are not returned again"
      (let [r (request :get "/api/second-factors" :cookies new-session)]
        (is (= 10 (:recovery-codes-left (edn-body r))))
        (is (not (str/includes? (body r) (first codes))))))))

;;; After enrolment: app code, refused email code, replay, recovery

(deftest enrolled-user-is-asked-for-the-app-code-and-never-emailed-test
  (ts/create-user! email)
  (let [[secret _ _] (enrol! (email-session! email))
        sent         (sent-to email)
        login        (ts/login! email)]
    (testing "the password step names the app, and sends nothing"
      (is (= {:mfa-required? true :method "totp"} (edn-body login)))
      (is (= sent (sent-to email))))
    (testing "resending a code is refused"
      (let [r (request :post "/api/resend-code"
                       :cookies (select-keys (cookies login) ["behave_cms_mfa"]))]
        (is (= 409 (:status r)))
        (is (= sent (sent-to email)))))
    (testing "an app code signs in"
      (is (= 200 (:status (ts/verify! login (app-code secret :ahead 1))))))))

(deftest emailed-code-is-refused-once-enrolled-test
  (ts/create-user! email)
  (let [session (email-session! email)
        pending (ts/login! email)]
    (is (re-matches #"\d{6}" (ts/last-code email)) "a code was emailed while unenrolled")
    (let [[secret] (enrol! session)]
      (testing "the code emailed before enrolment is no longer accepted"
        (is (= 401 (:status (ts/verify! pending (ts/last-code email)))))
        (is (nil? (:user/otp-hash (ts/user email)))))
      (testing "a fresh sign-in cannot use it either"
        (let [login (ts/login! email)]
          (is (= 401 (:status (ts/verify! login (ts/last-code email)))))
          (is (= 200 (:status (ts/verify! login (app-code secret :ahead 1))))))))))

(deftest app-code-works-once-test
  (ts/create-user! email)
  (let [[secret] (enrol! (email-session! email))
        code     (app-code secret :ahead 1)]
    (is (= 200 (:status (ts/verify! (ts/login! email) code))))
    (is (= 401 (:status (ts/verify! (ts/login! email) code))) "replay")))

(deftest wrong-app-code-is-refused-test
  (ts/create-user! email)
  (let [[secret] (enrol! (email-session! email))
        code     (app-code secret :ahead 1)
        wrong    (if (= code "000000") "111111" "000000")]
    (is (= 401 (:status (ts/verify! (ts/login! email) wrong))))
    (is (= 200 (:status (ts/verify! (ts/login! email) code))) "the right one still works")))

(deftest recovery-code-works-once-test
  (ts/create-user! email)
  (let [[_ [c1 c2] _] (enrol! (email-session! email))
        r1            (recovery-sign-in email c1)]
    (is (= 200 (:status r1)))
    (is (= 9 (:recovery-codes-left (edn-body r1))))
    (is (seq (get (cookies r1) "behave_cms_session")))
    (is (= 401 (:status (recovery-sign-in email c1))) "the same code again")
    (is (= 200 (:status (recovery-sign-in email c2))) "another code still works")))

(deftest recovery-code-needs-the-right-user-test
  (ts/create-user! email)
  (ts/create-user! "other@example.com")
  (let [[_ [c1] _] (enrol! (email-session! email))]
    (is (= 401 (:status (recovery-sign-in "other@example.com" c1))))))

(deftest regenerated-recovery-codes-replace-the-old-set-test
  (ts/create-user! email)
  (let [[secret [old] session] (enrol! (email-session! email))
        r                      (request :post "/api/totp/recovery-codes" :cookies session
                                        :body {:api-args {:password ts/password
                                                          :code     (app-code secret :ahead 1)}})]
    (is (= 200 (:status r)))
    (let [new-codes (:recovery-codes (edn-body r))]
      (is (= 10 (count new-codes)))
      (is (= 401 (:status (recovery-sign-in email old))) "old codes are dead")
      (is (= 200 (:status (recovery-sign-in email (first new-codes))))))))

;;; Turning the app off

(deftest disable-needs-the-password-and-a-code-test
  (ts/create-user! email)
  (let [[secret _ session] (enrol! (email-session! email))
        disable            (fn [password code]
                             (request :post "/api/totp/disable" :cookies session
                                      :body {:api-args {:password password :code code}}))]
    (is (= 401 (:status (disable "nope" (app-code secret :ahead 1)))) "wrong password")
    (is (= 401 (:status (disable ts/password "000000"))) "wrong code")
    (is (store/totp-enrolled? (ts/user email)) "still enrolled after both refusals")
    (let [r (disable ts/password (app-code secret :ahead 1))]
      (is (= 200 (:status r)))
      (is (not (store/totp-enrolled? (ts/user email))))
      (is (seq (get (cookies r) "behave_cms_session")) "the caller stays signed in"))
    (testing "the emailed code is back"
      (reset! ts/sent-mail [])
      (is (= {:mfa-required? true} (edn-body (ts/login! email))))
      (is (re-matches #"\d{6}" (ts/last-code email))))))

;;; Admin reset

(deftest admin-reset-returns-the-user-to-the-emailed-code-test
  (ts/create-user! "admin@example.com" :super-admin? true)
  (ts/create-user! email)
  (let [[_ [code] user-session] (enrol! (email-session! email))
        admin-session           (email-session! "admin@example.com")
        reset                   (fn [session]
                                  (request :post "/api/totp/admin-reset" :cookies session
                                           :body {:api-args {:email email}}))]
    (testing "a user who is not a super-admin cannot reset"
      (is (= 403 (:status (reset user-session))))
      (is (store/totp-enrolled? (ts/user email))))
    (testing "a super-admin resets, and the user's sessions stop"
      (is (= 200 (:status (reset admin-session))))
      (is (= 302 (:status (request :get "/applications" :cookies user-session))))
      (is (not (store/totp-enrolled? (ts/user email))))
      (is (empty? (store/recovery-codes (d/db (ts/conn)) (ts/user email)))))
    (testing "sign-in is by the emailed code again"
      (reset! ts/sent-mail [])
      (is (= {:mfa-required? true} (edn-body (ts/login! email))))
      (is (re-matches #"\d{6}" (ts/last-code email)))
      (is (= 200 (:status (ts/verify! (ts/login! email) (ts/last-code email))))))
    (testing "the old recovery codes do not work"
      (is (= 401 (:status (recovery-sign-in email code)))))))

(deftest admin-reset-also-removes-passkeys-test
  (ts/create-user! "admin@example.com" :super-admin? true)
  (ts/create-user! email)
  (enrol! (email-session! email))
  (store/save-passkey! (ts/conn) (ts/user email) {:credential-id "cred-reset"      :cose  (byte-array 0)
                                                  :sign-count    0                 :label "Laptop"
                                                  :at            (java.util.Date.)})
  (is (= 1 (count (store/passkeys-of (d/db (ts/conn)) (ts/user email)))))
  (is (= 200 (:status (request :post "/api/totp/admin-reset"
                               :cookies (email-session! "admin@example.com")
                               :body {:api-args {:email email}}))))
  (is (empty? (store/passkeys-of (d/db (ts/conn)) (ts/user email)))))

(deftest admin-reset-unknown-user-test
  (ts/create-user! "admin@example.com" :super-admin? true)
  (let [admin (email-session! "admin@example.com")]
    (is (= 404 (:status (request :post "/api/totp/admin-reset" :cookies admin
                                 :body {:api-args {:email "nobody@example.com"}}))))))

;;; Passkeys

(defn- passkey-sign-in! [credential-id]
  (let [options (request :post "/api/passkeys/sign-in-options")]
    (request :post "/api/passkeys/sign-in"
             :body {:api-args {:challenge-id (:challenge-id (edn-body options))
                               :credential   credential-id}})))

(deftest passkey-sign-in-never-asks-for-the-app-code-test
  (ts/create-user! email)
  (let [[secret] (enrol! (email-session! email))
        user     (ts/user email)]
    (store/save-passkey! (ts/conn) user {:credential-id "cred-1" :cose  (byte-array 0)
                                         :sign-count    0        :label "Test"         :at (java.util.Date.)})
    (reset! ts/sent-mail [])
    (with-redefs [passkeys/finish-sign-in
                  (fn [_ _] {:user-uuid (:user/uuid user) :cred-id "cred-1" :sign-count 1})]
      (let [r (passkey-sign-in! "{}")]
        (testing "a verified passkey is a complete sign-in"
          (is (= 200 (:status r)))
          (is (seq (get (cookies r) "behave_cms_session")))
          (is (empty? (get (cookies r) "behave_cms_mfa")) "no second step: the mfa cookie is cleared"))
        (is (empty? @ts/sent-mail) "no email was sent")))
    (testing "the password still asks for the app code: passkeys are optional"
      (is (= {:mfa-required? true :method "totp"} (edn-body (ts/login! email))))
      (is (= 200 (:status (ts/verify! (ts/login! email) (app-code secret :ahead 1))))))))

;;; Status and audit

(deftest second-factors-status-test
  (ts/create-user! email)
  (testing "needs a session"
    (is (= 401 (:status (request :get "/api/second-factors")))))
  (let [[secret _ session] (enrol! (email-session! email))
        status             (edn-body (request :get "/api/second-factors" :cookies session))]
    (is (true? (:app-enrolled? status)))
    (is (= 10 (:recovery-codes-left status)))
    (is (not (str/includes? (pr-str status) (totp/base32-encode secret))) "no secret")))

(deftest enrolment-attempts-are-rate-limited-test
  (ts/create-user! email)
  (let [session  (email-session! email)
        statuses (mapv (fn [_] (:status (request :post "/api/totp/enrol/begin" :cookies session
                                                 :body {:api-args {:password "nope"}})))
                       (range 6))]
    (is (= (concat (repeat 5 401) [429]) statuses))))

(deftest issuer-must-be-configured-test
  (is (nil? (totp-enrol/check-config!)) "the test config sets an issuer")
  (with-redefs [totp-enrol/issuer (constantly nil)]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"totp-issuer"
                          (totp-enrol/check-config!)))))

(deftest log-lines-carry-no-secrets-test
  (ts/create-user! email)
  (let [logs (atom [])]
    (with-redefs [logging.interface/log-str (fn [& parts]
                                              (swap! logs conj (apply str parts))
                                              nil)]
      (let [[secret codes _] (enrol! (email-session! email))]
        (is (= 200 (:status (ts/verify! (ts/login! email) (app-code secret :ahead 1)))))
        (is (= 200 (:status (recovery-sign-in email (first codes)))))
        (let [all (str/join "\n" @logs)]
          (is (seq @logs) "the flow logged its audit lines")
          (is (str/includes? all "second-factor enrol-confirm"))
          (is (not (str/includes? all (totp/base32-encode secret))) "no secret")
          (is (not-any? #(str/includes? all (str/replace % "-" "")) codes) "no recovery code")
          (is (not (re-find #"\b\d{6}\b" all)) "no app or emailed code"))))))

(deftest audit-rejects-unknown-events-test
  (is (thrown? clojure.lang.ExceptionInfo (second-factor/audit! "made-up" "uuid"))))

(deftest recovery-count-matches-issue-test
  (ts/create-user! email)
  (let [user (ts/user email)]
    (recovery/issue! (ts/conn) user)
    (is (= 10 (recovery/left (d/db (ts/conn)) (ts/user email))))))
