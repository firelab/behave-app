(ns behave.instance
  "Lets JARs of different versions run side by side: each version has its own
  port, and a JAR joins a running server of its own version."
  (:require [clojure.edn     :as edn]
            [clojure.java.io :as io]
            [clojure.string  :as str])
  (:import [java.io IOException]
           [java.net HttpURLConnection InetSocketAddress ServerSocket Socket URL]))

(def ^:private FIRST-PORT 4000)
(def ^:private LAST-PORT 4999)

(def ^:private CONNECT-MS 500)
(def ^:private READ-MS 2000)

(defn app-version
  "The version in `version.edn` (e.g. \"v7.1.5\"), or nil."
  []
  (some-> (io/resource "version.edn") slurp edn/read-string :version str))

(defn version-handler
  "Answers with this JAR's version, for [[find-port]] in other JARs."
  [_request]
  {:status  200
   :headers {"Content-Type" "text/plain"}
   :body    (str (app-version))})

(defn- version-port
  "The port for `version`: v7.1.3 is 4103. Nil when `version` is not vX.Y.Z."
  [version]
  (when-let [[_ minor patch] (re-find #"^v\d+\.(\d+)\.(\d+)" (str version))]
    (+ FIRST-PORT (* 100 (parse-long minor)) (parse-long patch))))

(defn- ports-from
  "Every port in the range, walking up from `start` and wrapping around."
  [start]
  (let [start (if (<= FIRST-PORT start LAST-PORT) start FIRST-PORT)]
    (concat (range start (inc LAST-PORT)) (range FIRST-PORT start))))

(defn- bindable?
  "True when this process could listen on `port`."
  [port]
  (try
    (with-open [_ (ServerSocket. (int port))] true)
    (catch IOException _ false)))

(defn- accepting?
  "True when something answers on localhost `port`. Catches an IPv4-only service,
  which [[bindable?]] misses on macOS and Linux."
  [port]
  (try
    (with-open [socket (Socket.)]
      (.connect socket (InetSocketAddress. "localhost" (int port)) CONNECT-MS)
      true)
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

(defn find-port
  "Walks up from this version's port, or from `fallback` when the version has
  none. Returns `{:running port}` on reaching a server of this version, or
  `{:free port}` on reaching a free port. Passes over anything else."
  [fallback]
  (let [version (app-version)
        check   (fn [port]
                  (cond
                    (and (bindable? port) (not (accepting? port)))  {:free port}
                    (and version (= version (running-version port))) {:running port}))]
    (or (some check (ports-from (or (version-port version) fallback)))
        {:free fallback})))
