(ns behave.visitor.example-config-test
  "The example web config is valid per-visitor config once its key paths
  and data dir point at real files."
  (:require [behave.visitor.config       :as config]
            [behave.visitor.test-support :as ts]
            [clojure.edn                 :as edn]
            [clojure.test                :refer [deftest is]]))

(def ^:private example (edn/read-string (slurp "config.web.example.edn")))

(deftest the-example-web-config-is-valid-test
  (is (false? (get-in example [:client :jar-local?])))
  (is (= "prod" (get-in example [:server :mode])))
  (let [keys* (ts/key-files)
        raw   (-> (:worksheets example)
                  (assoc :data-dir (ts/temp-dir "example-config"))
                  (update :visitor-key merge keys*))
        cfg   (config/resolve-config raw (get-in example [:client :jar-local?]))]
    (is (:per-visitor? cfg))
    (is (= "behave-visitor-1" (get-in cfg [:keys :key-id])))
    (is (= (select-keys config/defaults (keys (dissoc config/defaults :per-visitor? :trusted-proxies)))
           (select-keys (:worksheets example) (keys (dissoc config/defaults :per-visitor? :trusted-proxies))))
        "the defaults it shows are the real defaults")))
