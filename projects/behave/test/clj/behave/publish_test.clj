(ns behave.publish-test
  (:require [behave.publish   :as publish]
            [buddy.sign.jwt   :as buddy]
            [clojure.test     :refer [deftest is testing use-fixtures]]
            [config.interface :refer [load-config]]
            [jwt.interface    :as jwt])
  (:import [java.io File]
           [java.security KeyPair KeyPairGenerator]
           [java.util Base64]))

;;; Keys and config

(defn- temp-file [suffix content]
  (let [f (File/createTempFile "publish-test" suffix)]
    (.deleteOnExit f)
    (spit f content)
    (str f)))

(defn- pem [label ^bytes der]
  (str "-----BEGIN " label "-----\n" (.encodeToString (Base64/getMimeEncoder) der) "\n-----END " label "-----\n"))

(defn- key-pair []
  (let [^KeyPair kp (.generateKeyPair (KeyPairGenerator/getInstance "Ed25519"))]
    {:private (jwt/private-key (temp-file ".pem" (pem "PRIVATE KEY" (.getEncoded (.getPrivate kp)))))
     :public  (temp-file ".pem" (pem "PUBLIC KEY" (.getEncoded (.getPublic kp))))}))

(def ^:private cms (key-pair))
(def ^:private behave (key-pair))

(use-fixtures :once
  (fn [f]
    (load-config (temp-file ".edn" (pr-str {:vms {:cms-public-keys {"cms-1" (:public cms)}}})))
    (f)))

(defn- token [signer kid & {:as overrides}]
  (jwt/sign (merge {:iss "cms" :aud "behave" :typ "service" :scope "vms:sync" :sub "editor@example.com"}
                   overrides)
            (:private signer)
            60
            kid))

(defn- call [sync! tok & {:keys [method] :or {method :post}}]
  (publish/handler sync! {:request-method method
                          :headers        (when tok {"authorization" (str "Bearer " tok)})}))

(defn- now-secs [] (quot (System/currentTimeMillis) 1000))

;;; Tests

(deftest rejects-bad-tokens-test
  (let [ran?  (atom false)
        sync! #(reset! ran? true)]
    (testing "no token"
      (is (= 401 (:status (call sync! nil)))))
    (testing "signed by Behave's key, not the CMS's"
      (is (= 401 (:status (call sync! (token behave "cms-1"))))))
    (testing "unknown kid"
      (is (= 401 (:status (call sync! (token cms "cms-9"))))))
    (testing "wrong audience"
      (is (= 401 (:status (call sync! (token cms "cms-1" :aud "cms"))))))
    (testing "wrong scope"
      (is (= 401 (:status (call sync! (token cms "cms-1" :scope "vms:export"))))))
    (testing "expired"
      (let [expired (buddy/sign {:iss "cms" :aud "behave"           :typ "service"          :scope "vms:sync" :sub "x"
                                 :jti "j"   :iat (- (now-secs) 300) :exp (- (now-secs) 120)}
                                (:private cms)
                                {:alg :eddsa :header {:kid "cms-1"}})]
        (is (= 401 (:status (call sync! expired))))))
    (testing "GET is not allowed"
      (is (= 405 (:status (call sync! (token cms "cms-1") :method :get)))))
    (is (not @ran?) "no rejected request started a sync")))

(deftest starts-one-sync-at-a-time-test
  (let [release (promise)
        started (promise)
        sync!   (fn [] (deliver started true) @release)]
    (is (= 202 (:status (call sync! (token cms "cms-1")))))
    (is (deref started 2000 false))
    (testing "a second request while it runs"
      (is (= 409 (:status (call sync! (token cms "cms-1"))))))
    (deliver release :done)
    (Thread/sleep 100)
    (testing "after it finishes, a new sync may start"
      (let [again (promise)]
        (is (= 202 (:status (call (fn [] (deliver again true)) (token cms "cms-1")))))
        (is (deref again 2000 false))))))
