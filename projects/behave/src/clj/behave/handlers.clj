(ns behave.handlers
  (:require [behave-routing.main               :refer [routes]]
            [behave.download-vms               :refer [export-from-vms export-images-from-vms config->signer]]
            [behave.init                       :refer [active-clients init-handler]]
            [behave.open                       :refer [open-handler]]
            [behave.publish                    :as publish]
            [behave.request-log                :as request-log]
            [behave.save                       :refer [save-handler]]
            [behave.sync                       :refer [sync-handler]]
            [behave.views                      :refer [render-headless-tests-page render-page render-tests-page]]
            [behave.visitor.core               :as visitor]
            [behave.visitor.handlers           :as visitor-handlers]
            [behave.visitor.limits             :refer [wrap-body-limit]]
            [behave.visitor.token              :refer [wrap-visitor]]
            [behave.visitor.upload             :refer [capped-store]]
            [bidi.bidi                         :refer [match-route]]
            [clojure.core.async                :refer [<! alts! chan go-loop put! timeout]]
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

;;; Constants

(def ^:private KILL-TIMEOUT-MS 5000) ;; 5 seconds

;;; State

(def ^:private kill-channel (atom nil))
(def ^:private cancel-channel (atom nil))
(def ^:private close-time (atom 0))

;;; Helpers

(defn- now-in-ms
  "Returns the current time since Jan. 1, 1970 in milliseconds."
  []
  (inst-ms (java.util.Date.)))

(defn- kill-app!
  "Use Runtime exit to kill entire JVM Process."
  []
  (.exit (Runtime/getRuntime) 0))

(defn watch-kill-signal!
  "Creates a channel to listen on for a 'kill' signal. Once a message is put on the kill channel, waits 10 seconds to cancel the kill."
  []
  (let [kill-chan   (chan)
        cancel-chan (chan)]
    (go-loop []
      (<! kill-chan)
      (let [[_ ch] (alts! [cancel-chan (timeout KILL-TIMEOUT-MS)])]
        (if (not= ch cancel-chan)
          (kill-app!)
          (recur))))
    (reset! kill-channel kill-chan)
    (reset! cancel-channel cancel-chan)))

(defn vms-sync!
  "Downloads the layout and images from the VMS, signing with the key in the
  `:vms` config. Blocks until both downloads finish."
  []
  (let [{:keys [url] :as vms} (get-config :vms)
        key-signer            (config->signer vms)]
    (doall (pmap #(% key-signer url) [export-from-vms export-images-from-vms]))))

(defn- vms-sync-handler
  "`POST /api/vms-sync`, for the CMS's Publish button. See [[publish/handler]]."
  [request]
  (publish/handler vms-sync! request))

;;; Handlers

(defn- close-handler
  "The desktop app's shutdown counter. Not on the website: in per-visitor
  mode it is 404, so no visitor can count the server down."
  [{:keys [params]}]
  (log-str "Got /close request:" params)
  (if (and (= (get-config :server :mode) "prod")
           (not (visitor/per-visitor?)))
    (let [{:keys [cancel]} params]
      (cond
        cancel
        (do
          (swap! active-clients inc)
          (log-str [:CLIENTS :cancel-close @active-clients])
          (put! @cancel-channel true))

        :else
        (let [n (swap! active-clients dec)]
          (log-str [:CLIENTS :close n])
          (reset! close-time (now-in-ms))
          (when (<= n 0)
            (put! @kill-channel true))))
      {:status 200 :body "OK"})
    {:status 404 :body "Not Found"}))

(defn- bad-uri?
  [uri]
  (str/includes? (str/lower-case uri) "php"))

(defn- routing-handler [{:keys [uri] :as request}]
  (let [next-handler (cond
                       (bad-uri? uri)                         (constantly (not-found "404 Not Found"))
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
                       (str/starts-with? uri "/api/close")    #'close-handler
                       (match-route routes uri)              (render-page (match-route routes uri))
                       :else                                 (constantly (not-found "404 Not Found")))]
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

(defn- wrap-exceptions
  "Answers an unhandled exception with a generic 500 and a reference id. The
  log gets the same id, the exception classes and the stack frames, but never
  the message, which can quote worksheet values or internals."
  [handler]
  (fn [request]
    (try
      (handler request)
      (catch Exception e
        (let [ref-id (str (random-uuid))]
          (log-str "Error" ref-id (request-log/failure e) (request-log/summary request))
          (log-str (:trace (Throwable->map e)))
          {:status  500
           :headers {"Content-Type" "text/plain; charset=utf-8"}
           :body    (str "Internal server error (reference " ref-id ")")})))))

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

(defn- wrap-multipart
  "Ring's multipart params on the desktop, exactly as before. In per-visitor
  mode, uploads go to private, size-capped files instead (see
  [[capped-store]])."
  [handler]
  (let [desktop (wrap-multipart-params handler)
        website (wrap-multipart-params handler {:store (capped-store #(:data-dir (visitor/config))
                                                                     visitor-handlers/max-bytes)})]
    (fn [request]
      (if (visitor/per-visitor?)
        (website request)
        (desktop request)))))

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
      (wrap-visitor visitor/token-opts)
      (wrap-body-limit #(when (visitor/per-visitor?) (visitor-handlers/max-bytes)))
      (optional-middleware #(wrap-resource % "public" {:allow-symlinks? true}) (not cef?))
      (optional-middleware #(wrap-content-type % {:mime-types {"wasm" "application/wasm"}}) (not cef?))
      (optional-middleware wrap-multipart (not cef?))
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
