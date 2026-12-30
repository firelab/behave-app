(ns behave.visitor.token
  "The anonymous visitor cookie, `behave_visitor`: an EdDSA JWT (`iss` and
  `aud` `behave`, `typ` `visitor`, `sub` the visitor ID) signed with the
  `behave-visitor` key and naming its `kid`.

  [[wrap-visitor]] puts the ID of a valid token on the request as
  `:visitor/id`. A missing, expired, forged or otherwise invalid token just
  means no visitor yet, never an error. The token is issued, or re-issued
  with a fresh expiry, only when a write succeeds: a handler returns the
  visitor ID it wrote to as the response's `:visitor/id`. Reads never extend
  it."
  (:require [clojure.string              :as str]
            [datom-store.visitor.storage :as vs]
            [jwt.interface               :as jwt]))

(def cookie-name
  "The visitor cookie's name."
  "behave_visitor")

(def ^:private expected {:iss "behave" :aud "behave" :typ "visitor"})

(defn- cookie-value
  "The value of cookie `cookie-name` in `request`'s Cookie header, or nil.
  Parsed here, not by ring's cookie middleware, so the token never lands in
  a request key that the log redaction doesn't know."
  [request]
  (some->> (get-in request [:headers "cookie"])
           (#(str/split % #";"))
           (map str/trim)
           (keep #(let [[k v] (str/split % #"=" 2)]
                    (when (= cookie-name k) v)))
           (first)))

(defn request-visitor-id
  "The visitor ID in `request`'s valid visitor cookie, verified with
  `verifying-keys` (a map of kid to public key), or nil."
  [request verifying-keys]
  (when-let [token (cookie-value request)]
    (let [sub (:sub (jwt/verify token verifying-keys expected))]
      (when (vs/valid-id? sub)
        sub))))

(defn issue
  "A visitor token for `visitor-id`, valid for `ttl-secs`."
  [{:keys [signing-key key-id]} visitor-id ttl-secs]
  {:pre [(vs/valid-id? visitor-id)]}
  (jwt/sign (assoc expected :sub visitor-id) signing-key ttl-secs key-id))

(defn set-cookie
  "The Set-Cookie header value carrying `token` for `max-age-secs`."
  [token max-age-secs secure?]
  (str cookie-name "=" token
       "; Path=/; Max-Age=" max-age-secs
       "; HttpOnly; SameSite=Strict"
       (when secure? "; Secure")))

(defn- write? [{:keys [request-method]} {:keys [status]}]
  (and (= :post request-method) (number? status) (<= 200 status 299)))

(defn wrap-visitor
  "Ring middleware for per-visitor mode, configured by `opts-fn`, a no-arg fn
  returning `{:keys :ttl-secs :secure?}`, or nil when per-visitor mode is off
  (then requests pass through untouched). Adds `:visitor/id` to the request,
  and after a successful POST whose response names a `:visitor/id`, sets a
  fresh cookie for it. `:visitor/id` is always removed from the response."
  [handler opts-fn]
  (fn [request]
    (if-let [{visitor-keys :keys :keys [ttl-secs secure?]} (opts-fn)]
      (let [request  (assoc request :visitor/id
                            (request-visitor-id request (:verifying-keys visitor-keys)))
            response (handler request)
            id       (:visitor/id response)]
        (cond-> (dissoc response :visitor/id)
          (and id (write? request response))
          (assoc-in [:headers "Set-Cookie"]
                    (set-cookie (issue visitor-keys id ttl-secs) ttl-secs secure?))))
      (handler request))))
