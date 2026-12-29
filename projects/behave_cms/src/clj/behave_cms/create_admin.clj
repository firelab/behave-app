(ns behave-cms.create-admin
  "Adds the first super-admin from the command line. It works once per
  database: after that, the super-admin invites everyone else.

  `clojure -M -m behave-cms.create-admin EMAIL \"FULL NAME\"`

  It prints a set-password link that works for an hour. If it expires, use
  Forgot password on the login page."
  (:require [behave-cms.authentication :refer [default-conn first-super-admin!]]
            [behave-cms.store          :as store]
            [clojure.java.io           :as io]
            [config.interface          :refer [get-config load-config]]))

(defn- create! [email full-name]
  (load-config (io/resource "config.edn"))
  (store/connect! (get-config :database))
  (let [{:keys [link error]} (first-super-admin! (default-conn) email full-name)]
    (if error
      (do (binding [*out* *err*] (println "create-admin:" error)) 1)
      (do (println "Added super-admin" email)
          (println "Set the password within an hour at:")
          (println link)
          0))))

(defn -main
  "Adds the super-admin `EMAIL` named `FULL NAME`; exits 1 if it cannot."
  [& args]
  (System/exit
   (if (= 2 (count args))
     (apply create! args)
     (do (println "usage: create-admin EMAIL \"FULL NAME\"") 2))))
