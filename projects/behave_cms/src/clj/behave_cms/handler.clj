(ns behave-cms.handler
  (:require [behave-cms.auth.login              :as login]
            [behave-cms.auth.passkeys           :as passkeys]
            [behave-cms.auth.totp-enrol         :as totp-enrol]
            [behave-cms.authentication          :refer [invite-user-request! request-reset! set-email-request!]]
            [behave-cms.file-io                 :refer [file-handler]]
            [behave-cms.publish                 :refer [publish!]]
            [behave-cms.remote-api              :refer [api-handler clj-handler]]
            [behave-cms.routes                  :refer [app-routes api-routes public-routes]]
            [behave-cms.sync                    :refer [sync-handler]]
            [behave-cms.views                   :refer [data-response render-page]]
            [bidi.bidi                          :refer [match-route]]
            [clojure.edn                        :as edn]
            [clojure.stacktrace                 :as st]
            [clojure.string                     :as str]
            [cognitect.transit                  :as transit]
            [config.interface                   :refer [get-config]]
            [logging.interface                  :refer [log-str redact]]
            [ring.middleware.absolute-redirects :refer [wrap-absolute-redirects]]
            [ring.middleware.content-type       :refer [wrap-content-type]]
            [ring.middleware.cookies            :refer [wrap-cookies]]
            [ring.middleware.default-charset    :refer [wrap-default-charset]]
            [ring.middleware.gzip               :refer [wrap-gzip]]
            [ring.middleware.keyword-params     :refer [wrap-keyword-params]]
            [ring.middleware.multipart-params   :refer [wrap-multipart-params]]
            [ring.middleware.nested-params      :refer [wrap-nested-params]]
            [ring.middleware.not-modified       :refer [wrap-not-modified]]
            [ring.middleware.params             :refer [wrap-params]]
            [ring.middleware.reload             :refer [wrap-reload]]
            [ring.middleware.resource           :refer [wrap-resource]]
            [ring.middleware.ssl                :refer [wrap-hsts wrap-ssl-redirect]]
            [ring.middleware.x-headers          :refer [wrap-frame-options wrap-content-type-options wrap-xss-protection]]
            [ring.util.codec                    :refer [url-decode url-encode]]
            [ring.util.response                 :refer [redirect]])
  (:import [java.io ByteArrayInputStream File]
           [java.security MessageDigest]
           [java.util HexFormat]))

(defn- string-to-bytes [s] (.getBytes s))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Routing Handler
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn bad-uri? [uri] (str/includes? (str/lower-case uri) "php"))

(defn- unauthorized [_]
  (data-response {:error "Unauthorized"} {:status 401}))

(defn- user-or-service
  "`handler` when `request` comes from a signed-in user, or is a GET carrying a
  Behave service token. `/sync` and `/clj/*` no longer accept `auth-token`."
  [{:keys [session request-method] :as request} handler]
  (if (or (:user-uuid session)
          (and (= :get request-method) (login/service-request? request)))
    handler
    unauthorized))

(def ^:private service-clj-uris
  "The only `/clj/*` calls a Behave service token may make, always without
  arguments. Every other `/clj/*` function needs a signed-in user."
  #{"/clj/sync-images"})

(defn- without-clj-args [handler]
  (fn [request] (handler (update request :params dissoc :clj-args))))

(defn- clj-route
  "`clj-handler` for a signed-in user. For a Behave service token, only a GET of
  one of `service-clj-uris`, with any caller-supplied arguments dropped."
  [{:keys [session request-method uri] :as request}]
  (cond
    (:user-uuid session)
    clj-handler

    (and (= :get request-method)
         (contains? service-clj-uris uri)
         (login/service-request? request))
    (without-clj-args clj-handler)

    :else
    unauthorized))

(defn public-route? [uri]
  (when-let [route (or (match-route api-routes uri) (match-route app-routes uri))]
    (some? (public-routes (:handler route)))))

(defn authenticated-page [uri {:keys [user-uuid]} handler]
  (if (or (public-route? uri) user-uuid)
    handler
    (constantly (redirect (format "/login?redirect=%s" (url-encode uri))))))

(defn authenticated-api [uri {:keys [user-uuid]} handler]
  (if (or (public-route? uri) user-uuid)
    handler
    (constantly (data-response "Forbidden" {:status 403}))))

(def ^:private passkeys-off
  "Answers every passkey route while passkeys are turned off."
  (zipmap (keys passkeys/handlers)
          (repeat (constantly (data-response {:message "Not found."} {:status 404})))))

(defn- request-handlers
  "API handlers that take the whole Ring request and check auth themselves.
  Passkeys are on only when `:auth :webauthn` is set in config.edn."
  []
  (merge login/handlers
         (if (get-config :auth :webauthn) passkeys/handlers passkeys-off)
         totp-enrol/handlers
         {:api/publish     publish!
          :api/reset-key   request-reset!
          :api/set-email   set-email-request!
          :api/invite-user invite-user-request!}))

(defn- login-handler [uri]
  ((request-handlers) (:handler (match-route api-routes uri))))

(defn routing-handler [{:keys [uri session] :as request}]
  (let [next-handler (cond
                       (bad-uri? uri)                  (constantly (data-response "Forbidden" {:status 403}))
                       (login-handler uri)             (login-handler uri)
                       (str/starts-with? uri "/sync")  (user-or-service request sync-handler)
                       (match-route api-routes uri)    (authenticated-api uri session api-handler)
                       (str/starts-with? uri "/clj/")  (clj-route request)
                       (str/starts-with? uri "/file/") #'file-handler
                       :else                           (authenticated-page uri session (render-page (match-route app-routes uri))))]
    (next-handler request)))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Custom Middlewares
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn wrap-req-content-type+accept [handler]
  (fn [{:keys [headers] :as req}]
    (handler (assoc req
                    :content-type (get headers "content-type")
                    :accept       (get headers "accept")))))

(defn wrap-request-logging [handler]
  (fn [request]
    (let [{:keys [uri request-method params]} request
          param-str                           (pr-str (redact params))]
      (log-str "Request(" (name request-method) "): \"" uri "\" " param-str)
      (handler request))))

(defn- body-size
  "The size of a response `body` in bytes, or nil when it can't be told cheaply."
  [body]
  (cond
    (string? body)                        (alength (.getBytes ^String body "UTF-8"))
    (bytes? body)                         (alength ^bytes body)
    (instance? File body)                 (.length ^File body)
    (instance? ByteArrayInputStream body) (.available ^ByteArrayInputStream body)))

(defn wrap-response-logging
  "Logs each response's status, size and time. Never the body: an editor's
  /sync carries user data."
  [handler]
  (fn [{:keys [request-method uri] :as request}]
    (let [start                              (System/nanoTime)
          {:keys [status body] :as response} (handler request)]
      (log-str "Response(" status "): " (some-> request-method name) " \"" uri "\" "
               (or (body-size body) "?") " bytes in "
               (quot (- (System/nanoTime) start) 1000000) " ms")
      response)))

(defn parse-query-string [query-string]
  (let [keyvals (-> (url-decode query-string)
                    (str/split #"&"))]
    (reduce (fn [params keyval]
              (->> (str/split keyval #"=")
                   (map edn/read-string)
                   (apply assoc params)))
            {}
            keyvals)))

(defn wrap-edn-params [handler]
  (fn [{:keys [content-type request-method query-string body params] :as request}]
    (if (= content-type "application/edn")
      (let [get-params  (when (and (= request-method :get)
                                   (not (str/blank? query-string)))
                          (parse-query-string query-string))
            post-params (when (and (= request-method :post)
                                   (not (nil? body)))
                          (edn/read-string (slurp body)))]
        (handler (assoc request :params (merge params get-params post-params))))
      (handler request))))

(defn wrap-transit-params [handler]
  (fn [{:keys [content-type request-method query-string body params] :as request}]
    (if (= content-type "application/transit+json")
      (let [get-params  (when (and (= request-method :get)
                                   (not (str/blank? query-string)))
                          (parse-query-string query-string))
            post-params (when (and (= request-method :post)
                                   (not (nil? body)))
                          (transit/read (transit/reader body :json)))]
        (handler (assoc request :params (merge params get-params post-params))))
      (handler request))))

(defn- gravatar-hash
  "The hash Gravatar looks an account up by: SHA-256, hex, of the trimmed,
  lower-cased `email`. The page gets this, not the address."
  [email]
  (when (string? email)
    (.formatHex (HexFormat/of)
                (.digest (MessageDigest/getInstance "SHA-256")
                         (.getBytes (str/lower-case (str/trim email)) "UTF-8")))))

(defn- wrap-auth-session
  "Sets `:session` to `{:user-uuid :super-admin? :gravatar-hash}` when the
  request carries a valid session JWT cookie. Replaces Ring's server-side
  sessions. Pages receive these as params; the server still checks them itself."
  [handler]
  (fn [request]
    (handler (assoc request :session (when-let [user (login/session-user request)]
                                       {:user-uuid     (:user/uuid user)
                                        :super-admin?  (true? (:user/super-admin? user))
                                        :gravatar-hash (gravatar-hash (:user/email user))})))))

(def ^:private safe-methods #{:get :head :options})

(defn- wrap-csrf-header
  "Refuses state-changing requests that lack `X-Requested-With: XMLHttpRequest`.
  A cross-site form cannot set that header, and a cross-site script cannot
  send it without a CORS preflight, which the CMS never approves."
  [handler]
  (fn [{:keys [request-method headers] :as request}]
    (if (or (safe-methods request-method)
            (= "XMLHttpRequest" (get headers "x-requested-with")))
      (handler request)
      (data-response {:error "Missing X-Requested-With header."} {:status 403}))))

(defn wrap-session-params [handler]
  (fn [{:keys [session] :as request}]
    (handler (update request :params merge session))))

(defn wrap-exceptions [handler]
  (fn [request]
    (try
      (handler request)
      (catch Exception e
        (let [{:keys [data cause]} (Throwable->map e)
              status               (:status data)]
          (log-str "Error: " cause)
          (log-str (st/print-stack-trace e))
          (data-response cause {:status (or status 500)}))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Handler Stacks
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn optional-middleware [handler mw use?]
  (if use?
    (mw handler)
    handler))

(defn create-handler-stack [ssl? reload?]
  (-> routing-handler
      (optional-middleware wrap-ssl-redirect ssl?)
      wrap-csrf-header
      wrap-request-logging
      wrap-keyword-params
      wrap-edn-params
      wrap-transit-params
      wrap-nested-params
      wrap-multipart-params
      wrap-session-params
      wrap-req-content-type+accept
      wrap-params
      wrap-auth-session
      wrap-cookies
      wrap-absolute-redirects
      (wrap-resource (if reload? "projects/behave_cms/resources/public" "public"))
      wrap-content-type
      (wrap-default-charset "utf-8")
      wrap-not-modified
      (wrap-xss-protection true {:mode :block})
      (wrap-frame-options :sameorigin)
      (wrap-content-type-options :nosniff)
      (optional-middleware wrap-hsts ssl?)
      wrap-response-logging
      wrap-gzip
      wrap-exceptions
      (optional-middleware wrap-reload reload?)))

;; This is for Figwheel
(def development-app
  (create-handler-stack false true))
