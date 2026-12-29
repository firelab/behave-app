(ns jwt.core-test
  (:require [buddy.sign.jwt    :as buddy]
            [clojure.data.json :as json]
            [clojure.java.io   :as io]
            [clojure.test      :refer [deftest is testing]]
            [jwt.core          :as jwt])
  (:import [java.io File]
           [java.security KeyPair KeyPairGenerator]
           [java.util Base64]))

;;; Helpers

(defn- pem [label ^bytes der]
  (str "-----BEGIN " label "-----\n"
       (.encodeToString (Base64/getMimeEncoder) der)
       "\n-----END " label "-----\n"))

(defn- temp-pem [label der]
  (let [f (File/createTempFile "jwt-test" ".pem")]
    (.deleteOnExit f)
    (spit f (pem label der))
    (str f)))

(defn- key-pair
  "A fresh Ed25519 pair, loaded back through PEM files as production does."
  []
  (let [^KeyPair kp (.generateKeyPair (KeyPairGenerator/getInstance "Ed25519"))]
    {:private (jwt/private-key (temp-pem "PRIVATE KEY" (.getEncoded (.getPrivate kp))))
     :public  (jwt/public-key (temp-pem "PUBLIC KEY" (.getEncoded (.getPublic kp))))}))

(def ^:private cms (key-pair))
(def ^:private other (key-pair))

(def ^:private expected {:iss "cms" :aud "cms" :typ "session"})

(defn- claims [& {:as overrides}]
  (merge {:iss "cms" :aud "cms" :sub "user-1" :typ "session"} overrides))

(defn- b64 [s]
  (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) (.getBytes ^String s "UTF-8")))

(defn- now-secs []
  (quot (System/currentTimeMillis) 1000))

;;; Tests

(deftest round-trip-test
  (let [token  (jwt/sign (claims) (:private cms) 60)
        result (jwt/verify token (:public cms) expected)]
    (is (= "user-1" (:sub result)))
    (is (string? (:jti result)))
    (is (= 60 (- (:exp result) (:iat result))))))

(deftest caller-jti-test
  (is (= "device-1" (:jti (jwt/verify (jwt/sign (claims :jti "device-1") (:private cms) 60)
                                      (:public cms)
                                      expected)))))

(deftest rejects-wrong-key-test
  (is (nil? (jwt/verify (jwt/sign (claims) (:private other) 60) (:public cms) expected))))

(deftest rejects-wrong-claims-test
  (let [token (jwt/sign (claims) (:private cms) 60)]
    (testing "audience"
      (is (nil? (jwt/verify token (:public cms) (assoc expected :aud "behave")))))
    (testing "type"
      (is (nil? (jwt/verify token (:public cms) (assoc expected :typ "mfa")))))
    (testing "issuer"
      (is (nil? (jwt/verify token (:public cms) (assoc expected :iss "behave")))))))

(deftest rejects-alg-none-test
  (let [token (str (b64 (json/write-str {:alg "none" :typ "JWT"})) "."
                   (b64 (json/write-str (assoc (claims) :jti "x" :iat (now-secs) :exp (+ (now-secs) 60))))
                   ".")]
    (is (nil? (jwt/verify token (:public cms) expected)))))

(deftest rejects-hs256-test
  (let [token (buddy/sign (assoc (claims) :jti "x" :iat (now-secs) :exp (+ (now-secs) 60))
                          "shared-secret"
                          {:alg :hs256})]
    (is (nil? (jwt/verify token (:public cms) expected)))))

(deftest expiry-test
  (let [sign-raw (fn [exp]
                   (buddy/sign (cond-> (assoc (claims) :jti "x" :iat (- (now-secs) 120))
                                 exp (assoc :exp exp))
                               (:private cms)
                               {:alg :eddsa}))]
    (testing "expired beyond the 30 s skew"
      (is (nil? (jwt/verify (sign-raw (- (now-secs) 31)) (:public cms) expected))))
    (testing "expired within the skew"
      (is (some? (jwt/verify (sign-raw (- (now-secs) 10)) (:public cms) expected))))
    (testing "no exp at all"
      (is (nil? (jwt/verify (sign-raw nil) (:public cms) expected))))))

(deftest rejects-garbage-test
  (is (nil? (jwt/verify nil (:public cms) expected)))
  (is (nil? (jwt/verify "" (:public cms) expected)))
  (is (nil? (jwt/verify "a.b.c" (:public cms) expected))))

(deftest jdk-signature-interop-test
  (testing "a token signed with java.security.Signature (as bb scripts do) verifies"
    (let [^KeyPair kp (.generateKeyPair (KeyPairGenerator/getInstance "Ed25519"))
          pub         (jwt/public-key (temp-pem "PUBLIC KEY" (.getEncoded (.getPublic kp))))
          input       (str (b64 (json/write-str {:alg "EdDSA"})) "."
                           (b64 (json/write-str (assoc (claims) :jti "x" :iat (now-secs) :exp (+ (now-secs) 60)))))
          sig         (doto (java.security.Signature/getInstance "Ed25519")
                        (.initSign (.getPrivate kp))
                        (.update (.getBytes input "UTF-8")))
          token       (str input "." (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) (.sign sig)))]
      (is (some? (jwt/verify token pub expected))))))

(deftest missing-key-file-test
  (is (thrown? Exception (jwt/private-key (str (io/file "does-not-exist.pem"))))))

(deftest kid-test
  (let [old-key (key-pair)
        new-key (key-pair)
        ring    {"behave-1" (:public old-key) "behave-2" (:public new-key)}]
    (testing "both kids verify while a rotation is under way"
      (is (some? (jwt/verify (jwt/sign (claims) (:private old-key) 60 "behave-1") ring expected)))
      (is (some? (jwt/verify (jwt/sign (claims) (:private new-key) 60 "behave-2") ring expected))))
    (testing "an unknown kid is rejected"
      (is (nil? (jwt/verify (jwt/sign (claims) (:private new-key) 60 "behave-9") ring expected))))
    (testing "a missing kid is rejected when keys are a map"
      (is (nil? (jwt/verify (jwt/sign (claims) (:private new-key) 60) ring expected))))
    (testing "a known kid with another key's signature is rejected"
      (is (nil? (jwt/verify (jwt/sign (claims) (:private new-key) 60 "behave-1") ring expected))))))
