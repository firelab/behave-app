(ns jwt.core
  "Ed25519-signed JSON Web Tokens. Verification accepts only `EdDSA`."
  (:require [buddy.core.keys   :as keys]
            [buddy.sign.jwt    :as jwt]
            [clojure.data.json :as json]
            [clojure.string    :as str])
  (:import [java.util Base64 UUID]))

(def ^:private clock-skew-secs 30)

(def ^:private required-claims [:iss :aud :sub :iat :exp :jti :typ])

(defn- now-secs []
  (quot (System/currentTimeMillis) 1000))

(defn private-key
  "Reads an Ed25519 private key from the PEM file at `path`."
  [path]
  (keys/private-key path))

(defn public-key
  "Reads an Ed25519 public key from the PEM file at `path`."
  [path]
  (keys/public-key path))

(defn sign
  "Signs `claims` with `signing-key` as an EdDSA JWT that expires in
  `ttl-secs`. Adds `iat` and `exp`, and a random `jti` unless `claims` has one.
  With `kid`, puts it in the header so verifiers can pick the key."
  ([claims signing-key ttl-secs]
   (sign claims signing-key ttl-secs nil))
  ([claims signing-key ttl-secs kid]
   {:pre [(pos-int? ttl-secs)]}
   (let [now (now-secs)]
     (jwt/sign (merge {:jti (str (UUID/randomUUID))}
                      claims
                      {:iat now :exp (+ now ttl-secs)})
               signing-key
               (cond-> {:alg :eddsa}
                 kid (assoc :header {:kid kid}))))))

(defn- header [token]
  (try
    (-> (str/split token #"\." 2)
        (first)
        (->> (.decode (Base64/getUrlDecoder)))
        (String. "UTF-8")
        (json/read-str :key-fn keyword))
    (catch Exception _ nil)))

(defn- unsign [token verifying-key {:keys [aud iss]}]
  (try
    (jwt/unsign token verifying-key {:alg    :eddsa
                                     :aud    aud
                                     :iss    iss
                                     :leeway clock-skew-secs})
    (catch Exception _ nil)))

(defn- valid-claims? [claims typ]
  (and (every? #(some? (get claims %)) required-claims)
       (= typ (:typ claims))
       (<= (:iat claims) (+ (now-secs) clock-skew-secs))))

(defn- pick-key
  "`verifying-keys` itself when it is one key. When it is a map of kid to key,
  the key named by the header's `kid`, or nil when that kid is absent or unknown."
  [verifying-keys {:keys [kid]}]
  (if (map? verifying-keys)
    (when (string? kid) (get verifying-keys kid))
    verifying-keys))

(defn verify
  "Returns the claims of `token` when it is an EdDSA JWT whose `iss`, `aud`
  and `typ` match `expected`, that has not expired, and that was signed by
  `verifying-keys`: one public key, or a map of kid to public key (the token's
  header must then name a known `kid`). Returns nil otherwise, including for
  `alg` `none` and `HS*`."
  [token verifying-keys {:keys [iss aud typ] :as expected}]
  {:pre [(string? iss) (string? aud) (string? typ)]}
  (let [hdr (when (string? token) (header token))]
    (when (= "EdDSA" (:alg hdr))
      (when-let [verifying-key (pick-key verifying-keys hdr)]
        (when-let [claims (unsign token verifying-key expected)]
          (when (valid-claims? claims typ)
            claims))))))
