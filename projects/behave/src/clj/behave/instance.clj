(ns behave.instance
  "Lets JARs of different versions run side by side: a JAR joins a running
  server of its own version, and otherwise serves on a free port."
  (:require [clojure.edn     :as edn]
            [clojure.java.io :as io]
            [clojure.string  :as str])
  (:import [java.io IOException]
           [java.net HttpURLConnection InetSocketAddress ServerSocket Socket URL]))

(def ^:private PORTS
  "Where JARs look for each other, and where they serve."
  (range 4000 5000))

(def ^:private CONNECT-MS 500)
(def ^:private READ-MS 2000)

(defn app-version
  "The version in `version.edn` (e.g. \"v7.1.5\"), or nil."
  []
  (some-> (io/resource "version.edn") slurp edn/read-string :version str))

(defn version-handler
  "Answers with this JAR's version, for [[running-port]] in other JARs."
  [_request]
  {:status  200
   :headers {"Content-Type" "text/plain"}
   :body    (str (app-version))})

(defn- port-free?
  "True when this process could listen on `port`. Binding is instant, where
  connecting to a closed port takes a second or more on Windows."
  [port]
  (try
    (with-open [_ (ServerSocket. (int port))] true)
    (catch IOException _ false)))

(defn- running-version
  "The version served on `port`, or nil when it is not a Behave that reports one."
  [port]
  (try
    (let [url  (URL. (format "http://localhost:%s/api/version" port))
          conn (doto ^HttpURLConnection (.openConnection url)
                 (.setConnectTimeout CONNECT-MS)
                 (.setReadTimeout READ-MS))]
      (when (= 200 (.getResponseCode conn))
        (str/trim (slurp (.getInputStream conn)))))
    (catch IOException _ nil)))

(defn running-port
  "The port of a running server of this JAR's version, or nil."
  []
  (when-let [version (app-version)]
    (->> PORTS
         (remove port-free?)
         (filter #(= version (running-version %)))
         first)))

(defn- accepting?
  "True when something answers on localhost `port`. Catches an IPv4-only service,
  which [[port-free?]] misses on macOS and Linux."
  [port]
  (try
    (with-open [socket (Socket.)]
      (.connect socket (InetSocketAddress. "localhost" (int port)) CONNECT-MS)
      true)
    (catch IOException _ false)))

(defn free-port
  "`preferred` when free, otherwise the first free port in [[PORTS]]. Falls
  back to `preferred`, so the server reports the failure if all are taken."
  [preferred]
  (or (->> (cons preferred PORTS)
           (filter #(and (port-free? %) (not (accepting? %))))
           first)
      preferred))
