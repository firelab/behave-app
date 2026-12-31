(ns behave.publish-test
  (:require [behave.publish      :as publish]
            [behave.test-support :as ts]
            [buddy.sign.jwt      :as buddy]
            [clojure.test        :refer [deftest is testing use-fixtures]]
            [config.interface    :refer [load-config]]
            [jwt.interface       :as jwt]))

(def ^:private cms (ts/key-pair))
(def ^:private behave (ts/key-pair))

(use-fixtures :each
  (fn [f]
    (load-config (ts/temp-file ".edn" (pr-str {:vms {:cms-public-keys {"cms-1" (:public cms)
                                                                       "cms-2" "/no/such/key.pem"}}})))
    (f)))

(defn- call [sync! token & {:keys [method] :or {method :post}}]
  (publish/handler sync! {:request-method method
                          :headers        (when token {"authorization" (str "Bearer " token)})}))

(defn- now-secs [] (quot (System/currentTimeMillis) 1000))

(defn- raw-token [claims]
  (buddy/sign (merge {:iss "cms" :aud "behave" :typ "service" :scope "vms:sync" :sub "x" :jti "j"} claims)
              (jwt/private-key (:private cms))
              {:alg :eddsa :header {:kid "cms-1"}}))

(deftest rejects-bad-tokens-test
  (let [ran?  (atom false)
        sync! #(reset! ran? true)]
    (testing "no token"
      (is (= 401 (:status (call sync! nil)))))
    (testing "signed by Behave's key, not the CMS's"
      (is (= 401 (:status (call sync! (ts/publish-token behave "cms-1"))))))
    (testing "unknown kid"
      (is (= 401 (:status (call sync! (ts/publish-token cms "cms-9"))))))
    (testing "a kid whose key file is missing"
      (is (= 401 (:status (call sync! (ts/publish-token cms "cms-2"))))))
    (testing "wrong audience"
      (is (= 401 (:status (call sync! (ts/publish-token cms "cms-1" :aud "cms"))))))
    (testing "wrong scope"
      (is (= 401 (:status (call sync! (ts/publish-token cms "cms-1" :scope "vms:export"))))))
    (testing "a user's session token"
      (is (= 401 (:status (call sync! (ts/publish-token cms "cms-1" :typ "session"))))))
    (testing "expired"
      (is (= 401 (:status (call sync! (raw-token {:iat (- (now-secs) 300) :exp (- (now-secs) 120)}))))))
    (testing "valid for longer than 60 seconds"
      (is (= 401 (:status (call sync! (raw-token {:iat (now-secs) :exp (+ (now-secs) 3600)}))))))
    (testing "GET is not allowed, even with a good token"
      (is (= 405 (:status (call sync! (ts/publish-token cms "cms-1") :method :get)))))
    (is (not @ran?) "no rejected request started a sync")))

(deftest no-keys-configured-test
  (load-config (ts/temp-file ".edn" (pr-str {})))
  (is (= 401 (:status (call #(throw (ex-info "must not run" {})) (ts/publish-token cms "cms-1"))))))

(deftest starts-one-sync-at-a-time-test
  (let [release (promise)
        started (promise)
        sync!   (fn [] (deliver started true) @release)]
    (is (= 202 (:status (call sync! (ts/publish-token cms "cms-1")))))
    (is (deref started 2000 false))
    (testing "a second request while it runs"
      (is (= 409 (:status (call sync! (ts/publish-token cms "cms-1"))))))
    (deliver release :done)
    (Thread/sleep 200)
    (testing "after it finishes, a new sync may start"
      (let [again (promise)]
        (is (= 202 (:status (call (fn [] (deliver again true)) (ts/publish-token cms "cms-1")))))
        (is (deref again 2000 false))))
    (Thread/sleep 200)))

(deftest a-failed-sync-frees-the-slot-test
  (is (= 202 (:status (call #(throw (ex-info "CMS down" {})) (ts/publish-token cms "cms-1")))))
  (Thread/sleep 200)
  (let [again (promise)]
    (is (= 202 (:status (call (fn [] (deliver again true)) (ts/publish-token cms "cms-1")))))
    (is (deref again 2000 false)))
  (Thread/sleep 200))
