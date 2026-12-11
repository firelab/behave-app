(ns behave.handlers
  (:require [behave-routing.main               :refer [routes]]
            [behave.client-log                 :refer [client-log-handler]]
            [behave.download-vms               :refer [export-from-vms export-images-from-vms]]
            [behave.init                       :refer [init-handler]]
            [behave.instance                   :as instance]
            [behave.open                       :refer [open-handler]]
            [behave.save                       :refer [save-handler]]
            [behave.shutdown                   :as shutdown]
            [behave.sync                       :refer [sync-handler]]
            [behave.views                      :refer [render-headless-tests-page render-page render-tests-page]]
            [bidi.bidi                         :refer [match-route]]
            [clojure.edn                       :as edn]
            [clojure.string                    :as str]
            [config.interface                  :refer [get-config]]
            [logging.interface                 :as l :refer [log-str]]
            [ring.middleware.content-type      :refer [wrap-content-type]]
            [ring.middleware.keyword-params    :refer [wrap-keyword-params]]
            [ring.middleware.multipart-params  :refer [wrap-multipart-params]]
            [ring.middleware.reload            :refer [wrap-reload]]
            [ring.middleware.resource          :refer [wrap-resource]]
            [ring.util.codec                   :refer [url-decode]]
            [ring.util.response                :refer [not-found]]
            [transport.interface               :refer [->clj mime->type]]))

;;; Helpers

(defn vms-sync!
  "Sync to the VMS"
  []
  (let [{:keys [secret-token url]} (get-config :vms)]
    (pmap #(% secret-token url) [export-from-vms export-images-from-vms])))

(defn- vms-sync-handler [req]
  (log-str "Request Received:" (select-keys req [:uri :request-method :params]))
  (vms-sync!)
  {:status 200 :body "OK"})

;;; Handlers

(defn- bad-uri?
  [uri]
  (str/includes? (str/lower-case uri) "php"))

(defn- routing-handler [{:keys [uri] :as request}]
  (let [next-handler (cond
                       (bad-uri? uri)                         (not-found "404 Not Found")
                       (str/starts-with? uri "/api/init")     #'init-handler
                       (str/starts-with? uri "/api/vms-sync") #'vms-sync-handler
                       (str/starts-with? uri "/api/sync")     #'sync-handler
                       (str/starts-with? uri "/api/save")     #'save-handler
                       (str/starts-with? uri "/api/open")     #'open-handler
                       ;; Test pages: dev/figwheel only. -headless first (prefix).
                       (and (:figwheel? request)
                            (str/starts-with? uri "/api/test-headless"))
                       #'render-headless-tests-page
                       (and (:figwheel? request)
                            (str/starts-with? uri "/api/test"))
                       #'render-tests-page
                       (str/starts-with? uri "/api/version")   #'instance/version-handler
                       (str/starts-with? uri "/api/heartbeat") #'shutdown/heartbeat-handler
                       (str/starts-with? uri "/api/close")    #'shutdown/close-handler
                       (str/starts-with? uri "/api/browser-log") #'client-log-handler
                       (match-route routes uri)              (render-page (match-route routes uri))
                       :else                                 (not-found "404 Not Found"))]
    (next-handler request)))

(defn- wrap-query-params [handler]
  (fn [{:keys [params query-string] :or {params {}} :as req}]
    (if (empty? query-string)
      (handler req)
      (let [keyvals (-> (url-decode query-string)
                        (str/split #"&"))
            params  (reduce (fn [params keyval]
                              (let [[k v] (str/split keyval #"=")]
                                (assoc params (keyword k) (edn/read-string v))))
                            params keyvals)]
        (handler (assoc req :params params))))))

(defn- wrap-params [handler]
  (fn [{:keys [content-type body query-string] :as req}]
    (if-let [req-type (mime->type content-type)]
      (let [query-params (->clj query-string req-type)
            body-params  (when body (->clj (slurp body) req-type))]
        (handler (update req :params merge query-params body-params)))
      (handler req))))

(defn- wrap-req-content-type+accept [handler]
  (fn [{:keys [headers] :as req}]
    (handler (assoc req
                    :content-type (get headers "content-type")
                    :accept       (get headers "accept")))))

(defn- wrap-exceptions [handler]
  (fn [request]
    (try
      (handler request)
      (catch Exception e
        (let [{:keys [via cause trace]} (Throwable->map e)]
          (log-str "Error: " cause "via" via)
          (log-str request)
          (log-str trace)
          {:status 503 :body cause})))))

(defn- reloadable-clj-files
  "Creates a list of files that can be fed to the ring-wrap-reload interceptor."
  []
  (if (get-config :client :jar-local?)
    ["src"]
    (let [m        (meta #'reloadable-clj-files)
          n-spaces (:ns m)
          ns-file  (-> n-spaces
                       (str/replace "-" "_")
                       (str/replace "." "/")
                       (->> (format "/%s.clj")))
          path     (:file m)]
      [(str/replace path #"/projects/.*" "/components")
       (str/replace path #"/projects/.*" "/bases")
       (str/replace path ns-file "")])))

(defn- optional-middleware [handler mw use?]
  (if use?
    (mw handler)
    handler))

(defn- wrap-figwheel [handler figwheel?]
  (fn [request]
    (handler (assoc request :figwheel? figwheel?))))

(defn handler-stack
  "Unified handler stack. Options:
   - `:cef?`      Skip resource serving and multipart (CEF handles these)
   - `:reload?`   Enable hot-reload middleware
   - `:figwheel?` Attach figwheel context to requests"
  [{:keys [cef? reload? figwheel?]}]
  (-> routing-handler
      (wrap-figwheel figwheel?)
      wrap-params
      wrap-keyword-params
      wrap-query-params
      wrap-req-content-type+accept
      (optional-middleware #(wrap-resource % "public" {:allow-symlinks? true}) (not cef?))
      (optional-middleware #(wrap-content-type % {:mime-types {"wasm" "application/wasm"}}) (not cef?))
      (optional-middleware wrap-multipart-params (not cef?))
      wrap-exceptions
      (optional-middleware #(wrap-reload % {:dirs (reloadable-clj-files)}) reload?)))

(defn server-handler-stack
  "Server handler stack."
  [{:keys [reload? figwheel?]}]
  (handler-stack {:reload? reload? :figwheel? figwheel?}))

(defn create-cef-handler-stack
  "Handler stack for Chrome Embedded Framework."
  []
  (handler-stack {:cef? true}))

;; This is for Figwheel
(def ^{:doc "Figwheel handler."}
  development-app
  (server-handler-stack {:figwheel? true :reload? true}))
