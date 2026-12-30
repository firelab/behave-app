(ns behave.visitor.token-test
  "Only a valid visitor token names a visitor; anything else is a new
  visitor. Successful writes renew the cookie; reads never do."
  (:require [behave.visitor.config       :as config]
            [behave.visitor.test-support :as ts]
            [behave.visitor.token        :as token]
            [buddy.sign.jwt              :as buddy]
            [clojure.data.json           :as json]
            [clojure.string              :as str]
            [clojure.test                :refer [deftest is testing]]
            [datom-store.visitor.storage :as vs]
            [jwt.interface               :as jwt])
  (:import [java.util Base64]))

(def ^:private keys* (:keys (config/resolve-config (ts/worksheets-config) false)))

(def ^:private other-keys (:keys (config/resolve-config (ts/worksheets-config) false)))

(defn- now [] (quot (System/currentTimeMillis) 1000))

(defn- request [token & {:as more}]
  (merge {:request-method :get
          :uri            "/api/sync"
          :headers        (if token {"cookie" (str "theme=dark; " token/cookie-name "=" token "; x=1")} {})}
         more))

(defn- visitor-of [token]
  (token/request-visitor-id (request token) (:verifying-keys keys*)))

(defn- claims-for [id & {:as overrides}]
  (merge {:iss "behave" :aud "behave"       :typ "visitor" :sub id
          :iat (now)    :exp (+ (now) 3600) :jti "j"}
         overrides))

(defn- signed [token-claims & {:keys [signing-key kid] :or {signing-key (:signing-key keys*)
                                                            kid         (:key-id keys*)}}]
  (buddy/sign token-claims signing-key {:alg :eddsa :header {:kid kid}}))

(defn- b64 [s]
  (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) (.getBytes ^String s "UTF-8")))

(defn- unsigned-token [header token-claims]
  (str (b64 (json/write-str header)) "." (b64 (json/write-str token-claims)) "."))

(deftest a-valid-token-names-its-visitor-test
  (let [id (vs/new-id)]
    (is (= id (visitor-of (token/issue keys* id 3600))))))

(deftest anything-else-is-a-new-visitor-test
  (let [id (vs/new-id)]
    (doseq [[label tok]
            [["no cookie"        nil]
             ["empty"            ""]
             ["garbage"          "not.a.jwt"]
             ["expired"          (signed (claims-for id :iat (- (now) 7200) :exp (- (now) 3600)))]
             ["wrong key"        (signed (claims-for id) :signing-key (:signing-key other-keys))]
             ["unknown kid"      (signed (claims-for id) :kid "someone-else")]
             ["no kid"           (buddy/sign (claims-for id) (:signing-key keys*) {:alg :eddsa})]
             ["alg none"         (unsigned-token {:alg "none" :kid (:key-id keys*)} (claims-for id))]
             ["HS256"            (buddy/sign (claims-for id) "secret" {:alg :hs256 :header {:kid (:key-id keys*)}})]
             ["wrong typ"        (signed (claims-for id :typ "session"))]
             ["wrong aud"        (signed (claims-for id :aud "cms"))]
             ["wrong iss"        (signed (claims-for id :iss "cms"))]
             ["traversal sub"    (signed (claims-for "../../../etc/passwd"))]
             ["short sub"        (signed (claims-for "abc"))]
             ["tampered payload" (let [[h _ s] (str/split (token/issue keys* id 3600) #"\.")]
                                   (str h "." (b64 (json/write-str (claims-for (vs/new-id)))) "." s))]]]
      (testing label
        (is (nil? (visitor-of tok)))))))

(deftest public-key-of-another-pair-cannot-verify-test
  (is (nil? (token/request-visitor-id (request (token/issue keys* (vs/new-id) 3600))
                                      (:verifying-keys other-keys)))))

(deftest issued-tokens-have-the-design-claims-test
  (let [id  (vs/new-id)
        tok (token/issue keys* id 86400)
        c   (jwt/verify tok (:verifying-keys keys*) {:iss "behave" :aud "behave" :typ "visitor"})]
    (is (= id (:sub c)))
    (is (= 86400 (- (:exp c) (:iat c))))
    (is (string? (:jti c)))))

;;; Middleware

(def ^:private opts {:keys keys* :ttl-secs 86400 :secure? true})

(defn- stack [handler]
  (token/wrap-visitor handler (constantly opts)))

(defn- cookie-token [response]
  (some->> (get-in response [:headers "Set-Cookie"])
           (re-find (re-pattern (str token/cookie-name "=([^;]+)")))
           (second)))

(defn- write-handler
  "A POST handler that writes for the request's visitor, or a new one."
  [req]
  {:status 201 :body "ok" :visitor/id (or (:visitor/id req) (vs/new-id))})

(deftest a-first-write-issues-a-cookie-test
  (let [res (stack write-handler)
        out (res (request nil :request-method :post))
        tok (cookie-token out)
        hdr (get-in out [:headers "Set-Cookie"])]
    (is (some? (visitor-of tok)))
    (is (nil? (:visitor/id out)) "the ID never leaks into the response")
    (doseq [attr ["Path=/" "Max-Age=86400" "HttpOnly" "SameSite=Strict" "Secure"]]
      (is (str/includes? hdr attr) attr))
    (is (not (str/includes? (token/set-cookie "t" 86400 false) "Secure")) "Secure is optional (dev)")))

(deftest writes-renew-the-cookie-reads-do-not-test
  (let [id  (vs/new-id)
        old (signed (claims-for id :iat (- (now) 3600) :exp (+ (now) 60)))]
    (testing "a successful write re-issues for the same visitor with a fresh exp"
      (let [tok (cookie-token ((stack write-handler) (request old :request-method :post)))
            c   (jwt/verify tok (:verifying-keys keys*) {:iss "behave" :aud "behave" :typ "visitor"})]
        (is (= id (:sub c)))
        (is (>= (:exp c) (+ (now) 86000)))))
    (testing "reads never set a cookie, even if the handler names the visitor"
      (let [read-handler (fn [req] {:status 200 :body "datoms" :visitor/id (:visitor/id req)})]
        (is (nil? (get-in ((stack read-handler) (request old)) [:headers "Set-Cookie"])))))
    (testing "a failed write doesn't renew"
      (let [failing (fn [req] {:status 413 :body "too big" :visitor/id (:visitor/id req)})]
        (is (nil? (get-in ((stack failing) (request old :request-method :post)) [:headers "Set-Cookie"])))))))

(deftest the-request-gets-the-verified-visitor-test
  (let [id   (vs/new-id)
        seen (atom ::unset)
        h    (stack (fn [req] (reset! seen (:visitor/id req)) {:status 200}))]
    (h (request (token/issue keys* id 3600)))
    (is (= id @seen))
    (h (request (signed (claims-for id) :signing-key (:signing-key other-keys))))
    (is (nil? @seen))))

(deftest desktop-mode-passes-through-test
  (let [h (token/wrap-visitor (fn [req] {:status 201 :seen (contains? req :visitor/id) :visitor/id "x"})
                              (constantly nil))
        r (h (request nil :request-method :post))]
    (is (false? (:seen r)))
    (is (nil? (get-in r [:headers "Set-Cookie"])))))
