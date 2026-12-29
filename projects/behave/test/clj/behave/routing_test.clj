(ns behave.routing-test
  "Unknown paths get a plain 404, not a 500."
  (:require [clojure.string   :as str]
            [clojure.test     :refer [deftest is testing]]
            [config.interface :refer [load-config]])
  (:import [java.io File]))

(defn- app
  "Behave's server handler stack. `behave.handlers` reads the config when it
  loads, so a minimal config is loaded first."
  []
  (let [f (File/createTempFile "routing-test" ".edn")]
    (.deleteOnExit f)
    (spit f (pr-str {:server {:mode "prod"} :client {:jar-local? false}}))
    (load-config (str f))
    ((requiring-resolve 'behave.handlers/server-handler-stack) {:reload? false :figwheel? false})))

(deftest unknown-paths-are-404-test
  (let [handler (app)]
    (doseq [uri ["/nope" "/foo/bar" "/api/nope" "/worksheets/abc/xyz" "/x.php"]]
      (testing uri
        (let [{:keys [status body]} (handler {:uri uri :request-method :get :headers {}})]
          (is (= 404 status))
          (is (= "404 Not Found" body))
          (is (not (str/includes? (str body) "Exception"))))))))
