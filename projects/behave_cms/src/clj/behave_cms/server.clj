(ns behave-cms.server
  (:require [behave-cms.auth.tokens :refer [check-keys!]]
            [behave-cms.auth.totp-enrol :refer [check-config!]]
            [behave-cms.handler     :refer [create-handler-stack]]
            [behave-cms.store       :as store]
            [clojure.core.server    :refer [start-server]]
            [clojure.java.io        :as io]
            [clojure.string         :as str]
            [clojure.tools.cli      :refer [parse-opts]]
            [config.interface       :refer [load-config get-config]]
            [logging.interface      :refer [log-str start-logging!]]
            [ring.adapter.jetty     :refer [run-jetty]])
  (:gen-class))

(defonce server           (atom nil))
(defonce repl-server      (atom nil))
(defonce clean-up-service (atom nil))

(def ^:private expiration-time "1 hour in msecs" (* 1000 60 60))
(def ^:private keystore-scan-interval 60)

;; Helper functions

(defn expand-home [s]
  (str/replace s #"^~" (System/getProperty "user.home")))

(defn init-db! [& [config-file]]
  (load-config (or (io/resource "config.edn") config-file))
  (store/connect! (get-config :database)))

(defn- expired? [last-mod-time]
  (let [current-time (System/currentTimeMillis)]
    (> (- current-time last-mod-time) expiration-time)))

(defn- delete-tmp []
  (log-str "Removing temp files.")
  (let [tmp-dir (System/getProperty "java.io.tmpdir")
        dirs    (filter #(and (.isDirectory %)
                              (str/includes? (.getPath %) "behave-cms-tmp")
                              (expired? (.lastModified %)))
                        (.listFiles (io/file tmp-dir)))]
    (doseq [dir  dirs
            file (reverse (file-seq dir))]
      (io/delete-file file))))

(defn- start-clean-up-service! []
  (log-str "Starting temp file removal service.")
  (future
    (while true
      (Thread/sleep expiration-time)
      (try (delete-tmp)
           (catch Exception _)))))

(def ^:private cli-options
  {:http-port  ["-p" "--http-port PORT"  "Port for http, default 8080"
                :parse-fn #(if (int? %) % (Integer/parseInt %))]
   :https-port ["-P" "--https-port PORT" "Port for https (e.g. 8443)"
                :parse-fn #(if (int? %) % (Integer/parseInt %))]
   :mode       ["-m" "--mode MODE" "Production (prod) or development (dev) mode, default prod"
                :default "prod"
                :validate [#{"prod" "dev"} "Must be \"prod\" or \"dev\""]]
   :log-dir    ["-l" "--log-dir DIR" "Directory for log files. When a directory is not provided, output will be to stdout."
                :default ""]})

(defn- get-option-default [option]
  (loop [cur    (first option)
         tail   (next option)
         result []]
    (cond
      (nil? cur)
      {:option result :default nil}

      (= :default cur)
      {:option  (vec (concat result (next tail)))
       :default (first tail)}

      :else
      (recur (first tail)
             (next tail)
             (conj result cur)))))

(defn- separate-options-defaults [options]
  (reduce (fn [acc [k v]]
            (let [{:keys [option default]} (get-option-default v)]
              (-> acc
                  (assoc-in [:options k] option)
                  (assoc-in [:defaults k] default))))
          {:options {} :defaults {}}
          options))

;; HTTPS

(def ^:private keystore-path "./.key/keystore.pkcs12")

(defn- ssl-options
  "Jetty's HTTPS options. The keystore password comes from `:server
  :keystore-password` or env CMS_KEYSTORE_PASSWORD; there is no default."
  [https-port]
  (let [password (or (get-config :server :keystore-password)
                     (System/getenv "CMS_KEYSTORE_PASSWORD"))]
    (when (str/blank? password)
      (throw (ex-info (str "HTTPS needs the keystore password: set :server :keystore-password"
                           " in config.edn or CMS_KEYSTORE_PASSWORD.")
                      {})))
    {:ssl?                   true
     :ssl-port               https-port
     :keystore               keystore-path
     :keystore-type          "pkcs12"
     :keystore-scan-interval keystore-scan-interval
     :key-password           password}))

;; Public functions

(defn start-server! [{:keys [http-port https-port mode log-dir repl]}]
  (let [has-key? (.exists (io/file keystore-path))
        ssl?     (and has-key? https-port)
        handler  (create-handler-stack ssl? (= mode "dev"))
        config   (merge
                  {:port  http-port
                   :join? false}
                  (when ssl?
                    (ssl-options https-port)))]
    (if (and (not has-key?) https-port)
      (log-str "ERROR:\n"
               "  An SSL key is required if an HTTPS port is specified.\n"
               "  Create an SSL key for HTTPS or run without the --https-port (-P) option.")
      (do
        (when repl
          (println "Starting REPL server on port 5555")
          (reset! repl-server (start-server {:name :pyr-repl :port 5555 :accept 'clojure.core.server/repl})))
        (init-db!)
        (check-keys!)
        (check-config!)
        (reset! server (run-jetty handler config))
        (reset! clean-up-service (start-clean-up-service!))
        (start-logging! {:log-dir log-dir})))))

(defn -main [& args]
  (let [{:keys [options defaults]}       (separate-options-defaults cli-options)
        {:keys [summary errors options]} (->> options
                                              (vals)
                                              (parse-opts args))]
    (if (nil? errors)
      (start-server! (merge defaults (get-config :server) options))
      (println summary errors))))

(comment
  (-main nil))
