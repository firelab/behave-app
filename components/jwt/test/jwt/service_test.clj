(ns jwt.service-test
  (:require [buddy.sign.jwt :as buddy]
            [clojure.test   :refer [deftest is testing]]
            [jwt.interface  :as jwt])
  (:import [java.security KeyPair KeyPairGenerator]))

(defn- key-pair []
  (let [^KeyPair kp (.generateKeyPair (KeyPairGenerator/getInstance "Ed25519"))]
    {:private (.getPrivate kp) :public (.getPublic kp)}))

(def ^:private cms (key-pair))
(def ^:private behave (key-pair))

(def ^:private ring {"cms-1" (:public cms)})

(def ^:private expected {:iss "cms" :aud "behave" :scope "vms:sync"})

(defn- token [signer kid & {:as overrides}]
  (jwt/sign-service (merge {:iss "cms" :aud "behave" :sub "editor@example.com" :scope "vms:sync"}
                           overrides)
                    (:private signer)
                    kid))

(defn- now-secs [] (quot (System/currentTimeMillis) 1000))

(defn- raw-token [iat exp]
  (buddy/sign {:iss "cms" :aud "behave" :typ "service" :scope "vms:sync" :sub "x"
               :jti "j"   :iat iat      :exp exp}
              (:private cms)
              {:alg :eddsa :header {:kid "cms-1"}}))

(deftest round-trip-test
  (let [claims (jwt/verify-service (token cms "cms-1") ring expected)]
    (is (= "editor@example.com" (:sub claims)))
    (is (= "service" (:typ claims)))
    (is (= jwt/service-max-ttl-secs (- (:exp claims) (:iat claims))))))

(deftest rejects-bad-tokens-test
  (testing "no token"
    (is (nil? (jwt/verify-service nil ring expected))))
  (testing "signed by another key"
    (is (nil? (jwt/verify-service (token behave "cms-1") ring expected))))
  (testing "unknown kid"
    (is (nil? (jwt/verify-service (token cms "cms-9") ring expected))))
  (testing "wrong audience"
    (is (nil? (jwt/verify-service (token cms "cms-1" :aud "cms") ring expected))))
  (testing "wrong issuer"
    (is (nil? (jwt/verify-service (token cms "cms-1" :iss "behave") ring expected))))
  (testing "wrong scope"
    (is (nil? (jwt/verify-service (token cms "cms-1" :scope "vms:export") ring expected))))
  (testing "a caller cannot choose another typ"
    (is (some? (jwt/verify-service (token cms "cms-1" :typ "session") ring expected))
        "sign-service always sets typ service")
    (is (nil? (jwt/verify-service (jwt/sign {:iss "cms" :aud "behave" :sub "x" :typ "session" :scope "vms:sync"}
                                            (:private cms) 60 "cms-1")
                                  ring expected))))
  (testing "expired"
    (is (nil? (jwt/verify-service (raw-token (- (now-secs) 300) (- (now-secs) 120)) ring expected))))
  (testing "a lifetime over 60 seconds"
    (is (nil? (jwt/verify-service (raw-token (now-secs) (+ (now-secs) 61)) ring expected)))
    (is (some? (jwt/verify-service (raw-token (now-secs) (+ (now-secs) 60)) ring expected)))))

(deftest bearer-token-test
  (is (= "abc.def.ghi" (jwt/bearer-token {:headers {"authorization" "Bearer abc.def.ghi"}})))
  (is (= "abc" (jwt/bearer-token {:headers {"authorization" "bearer   abc"}})))
  (is (nil? (jwt/bearer-token {:headers {"authorization" "Basic abc"}})))
  (is (nil? (jwt/bearer-token {:headers {}}))))

(deftest parse-kid-paths-test
  (is (= {"behave-1" "/keys/a.pem" "behave-build-1" "/keys/b.pem"}
         (jwt/parse-kid-paths "behave-1=/keys/a.pem, behave-build-1 = /keys/b.pem")))
  (is (= {} (jwt/parse-kid-paths "")))
  (is (= {"k" "/a=b.pem"} (jwt/parse-kid-paths "k=/a=b.pem,broken,=x,y="))))
