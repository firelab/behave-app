(ns behave.visitor.close-test
  "`/api/close` counts the desktop app down; on the website it doesn't exist."
  (:require [behave.init            :refer [active-clients]]
            [behave.visitor.core    :as visitor]
            [behave.visitor.harness :as h :refer [browser request!]]
            [clojure.test           :refer [deftest is testing]]
            [config.interface       :refer [load-config]])
  (:import [java.io File]))

(deftest close-is-404-in-per-visitor-mode-test
  (h/start!)
  (try
    (reset! active-clients 1)
    (doseq [uri ["/api/close" "/api/close?cancel=true"]]
      (testing uri
        (is (= 404 (:status (request! (browser) :get uri))))))
    (is (= 1 @active-clients) "the counter is untouched")
    (finally (visitor/stop!))))

(deftest close-is-unchanged-on-the-desktop-test
  (visitor/stop!)
  (let [f (File/createTempFile "close-test" ".edn")]
    (.deleteOnExit f)
    (spit f (pr-str {:server {:mode "prod"} :client {:jar-local? false}}))
    (load-config (str f))
    (let [handler ((requiring-resolve 'behave.handlers/server-handler-stack) {:reload? false :figwheel? false})]
      ;; Several windows open, so closing one doesn't arm the kill timer.
      (reset! active-clients 5)
      (let [{:keys [status body]} (handler {:request-method :get :uri "/api/close" :headers {}})]
        (is (= 200 status))
        (is (= "OK" body))
        (is (= 4 @active-clients))))))
