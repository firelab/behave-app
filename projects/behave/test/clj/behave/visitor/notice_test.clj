(ns behave.visitor.notice-test
  "The website tells visitors their worksheets last 24 hours; the desktop
  app doesn't."
  (:require [behave.visitor.core    :as visitor]
            [behave.visitor.harness :as h :refer [browser request!]]
            [clojure.string         :as str]
            [clojure.test           :refer [deftest is]]
            [config.interface       :refer [load-config]])
  (:import [java.io File]))

(defn- page [res]
  (str (:body res)))

(deftest shown-in-per-visitor-mode-test
  (h/start!)
  (try
    (let [res  (request! (browser) :get "/")
          html (page res)]
      (is (= 200 (:status res)))
      (is (str/includes? html "id=\"visitor-notice\""))
      (is (str/includes? html "kept for 24 hours after your last change"))
      (is (str/includes? html "Use Save to keep a copy")))
    (finally (visitor/stop!))))

(deftest hidden-in-desktop-mode-test
  (visitor/stop!)
  (let [f (File/createTempFile "notice-test" ".edn")]
    (.deleteOnExit f)
    (spit f (pr-str {:server {:mode "prod"} :client {:jar-local? true}}))
    (load-config (str f))
    (let [handler ((requiring-resolve 'behave.handlers/server-handler-stack) {:reload? false :figwheel? false})
          res     (handler {:request-method :get :uri "/" :headers {}})]
      (is (= 200 (:status res)))
      (is (str/includes? (page res) "id=\"app\"") "the page itself renders")
      (is (not (str/includes? (page res) "visitor-notice"))))))
