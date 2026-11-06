(ns behave.init
  (:require [behave.instance            :as instance]
            [behave.open                :refer [current-worksheet-atom]]
            [behave.store               :as store]
            [clojure.java.io            :as io]
            [clojure.string             :as str]
            [config.interface           :refer [get-config]]
            [datom-compressor.interface :as c]
            [datom-store.main           :as s]
            [file-utils.interface       :refer [os-path]]
            [logging.interface          :refer [log-str]]
            [transport.interface        :refer [clj-> mime->type]])
  (:import (java.io ByteArrayInputStream)))

;;; Helpers

(defn- versioned-db-path
  "Puts the database file in a folder named for `version`, so JARs of
  different versions never share one: `~/.behave/db.sqlite` becomes
  `~/.behave/v7.1.5/db.sqlite`."
  [path version]
  (let [f (io/file path)]
    (str (io/file (.getParent f) (str/replace version #"[^A-Za-z0-9._-]" "_") (.getName f)))))

(defn versioned-database-config
  "The configured database, moved to a per-version folder when run as a JAR."
  []
  (let [db-config (get-config :database :config)
        version   (instance/app-version)]
    (if (and version (get-config :client :jar-local?))
      (update-in db-config [:store :path] versioned-db-path version)
      db-config)))

(defn init! []
  (let [config (update-in (versioned-database-config)
                          [:store :path]
                          os-path)]
    (log-str "LOADED CONFIG" config)
    (io/make-parents (get-in config [:store :path]))
    (store/connect! config)))

(defn init-handler [{:keys [request-method accept] :as req}]
  (log-str "Request Received:" (select-keys req [:uri :request-method :params]))
  (let [res-type (or (mime->type accept) :edn)]
    (when (= request-method :get)
      (s/release-conn!)
      (reset! current-worksheet-atom nil)
      (init!)
      (let [datoms (s/export-datoms @s/conn)]
        {:status  200
         :body    (if (= res-type :msgpack)
                    (ByteArrayInputStream. (c/pack datoms))
                    (clj-> datoms res-type))
         :headers {"Content-Type" accept}}))))
