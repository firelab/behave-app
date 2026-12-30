(ns jwt.service
  "Service tokens: short-lived JWTs one server sends another as an
  `Authorization: Bearer` header. Each is an EdDSA JWT of `typ` `service`
  with a `scope` claim and a lifetime of at most 60 seconds."
  (:require [clojure.string :as str]
            [jwt.core       :as jwt]))

(def max-ttl-secs
  "The longest lifetime a service token may have, and the one [[sign]] gives."
  60)

(defn sign
  "A service token with `claims` (`:iss`, `:aud`, `:sub` and `:scope`), signed
  with `signing-key` and naming it as `kid`. Expires in [[max-ttl-secs]]."
  [claims signing-key kid]
  (jwt/sign (assoc claims :typ "service") signing-key max-ttl-secs kid))

(defn verify
  "The claims of `token` when it is a service token from `iss` for `aud` with
  scope `scope`, a lifetime of at most [[max-ttl-secs]], and a signature by
  the key its `kid` names in `verifying-keys` (a map of kid to public key).
  Returns nil otherwise."
  [token verifying-keys {:keys [iss aud scope]}]
  (when-let [claims (jwt/verify token verifying-keys {:iss iss :aud aud :typ "service"})]
    (when (and (= scope (:scope claims))
               (<= (- (:exp claims) (:iat claims)) max-ttl-secs))
      claims)))

(defn bearer-token
  "The token in ring `request`'s `Authorization: Bearer` header, or nil."
  [request]
  (some->> (get-in request [:headers "authorization"])
           (re-matches #"(?i)Bearer\s+(\S+)")
           (second)))

(defn parse-kid-paths
  "`{\"kid\" \"path\"}` from `\"kid=path,kid=path\"`, the form an environment
  variable gives a set of key files in."
  [s]
  (into {}
        (keep #(let [[kid path] (map str/trim (str/split % #"=" 2))]
                 (when (and (seq kid) (seq path)) [kid path])))
        (str/split s #",")))
