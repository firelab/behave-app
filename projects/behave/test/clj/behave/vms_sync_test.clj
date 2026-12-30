(ns behave.vms-sync-test
  "`/api/vms-sync` downloads from the VMS with the `:vms` config's URL and
  token, the same with per-visitor mode on or off."
  (:require [behave.download-vms         :as download-vms]
            [behave.visitor.core         :as visitor]
            [behave.visitor.test-support :as ts]
            [clojure.test                :refer [deftest is testing]]
            [config.interface            :refer [load-config]])
  (:import [java.io File]))

(defn- app
  "Behave's handler stack on a config with a `:vms` section."
  []
  (let [f (File/createTempFile "vms-sync-test" ".edn")]
    (.deleteOnExit f)
    (spit f (pr-str {:server {:mode "prod"}
                     :client {:jar-local? false}
                     :vms    {:url "http://vms.test" :secret-token "vms-token"}}))
    (load-config (str f))
    ((requiring-resolve 'behave.handlers/server-handler-stack) {:reload? false :figwheel? false})))

(defn- sync-calls
  "Sends `GET /api/vms-sync` to `handler` with the downloads stubbed out.
  Returns the response and the arguments each download got."
  [handler]
  (let [layout (promise)
        images (promise)]
    (with-redefs [download-vms/export-from-vms        (fn [& args] (deliver layout args))
                  download-vms/export-images-from-vms (fn [& args] (deliver images args))]
      (let [response (handler {:request-method :get :uri "/api/vms-sync" :headers {}})]
        {:response response
         :layout   (deref layout 5000 :not-called)
         :images   (deref images 5000 :not-called)}))))

(defn- check-sync! [handler]
  (let [{:keys [response layout images]} (sync-calls handler)]
    (is (= 200 (:status response)))
    (is (= "OK" (:body response)))
    (is (= ["vms-token" "http://vms.test"] layout))
    (is (= ["vms-token" "http://vms.test"] images))
    (is (nil? (get-in response [:headers "Set-Cookie"])) "no visitor cookie")))

(deftest vms-sync-is-the-same-in-both-modes-test
  (testing "per-visitor mode off"
    (visitor/stop!)
    (check-sync! (app)))
  (testing "per-visitor mode on"
    (let [handler (app)]
      (visitor/start! (ts/worksheets-config) false)
      (try
        (is (visitor/per-visitor?))
        (check-sync! handler)
        (finally (visitor/stop!))))))
