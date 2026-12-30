(ns behave-cms.sync-logging-test
  "Responses are logged as status, size and time, never as bodies: an
  editor's /sync carries every user's email."
  (:require [behave-cms.auth.test-support :as ts :refer [request cookies]]
            [clojure.string               :as str]
            [clojure.test                 :refer [deftest is testing use-fixtures]]
            [logging.interface            :as log]))

(use-fixtures :each ts/with-env)

(defn- editor-session []
  (select-keys (cookies (ts/verify! (ts/login! "admin@example.com")
                                    (ts/last-code "admin@example.com")))
               ["behave_cms_session"]))

(defn- logged-sync
  "GETs /sync as an editor, accepting `accept`; returns `[response log-lines]`."
  [session accept]
  (let [lines (atom [])]
    (with-redefs [log/log-str (fn [& args] (swap! lines conj (apply str args)))]
      [(request :get "/sync" :cookies session :headers {"accept" accept})
       @lines])))

(deftest sync-response-bodies-are-not-logged-test
  (ts/create-user! "editor@example.com")
  (ts/create-user! "admin@example.com" :super-admin? true)
  (let [session (editor-session)]
    (doseq [accept ["application/edn" "application/json" "application/transit+json" "application/msgpack"]]
      (testing accept
        (let [[response lines] (logged-sync session accept)
              logged           (str/join "\n" lines)]
          (is (= 200 (:status response)))
          (is (str/includes? (ts/body response) "editor@example.com") "the body has the email")
          (is (not (str/includes? logged "@example.com")) "the log does not")
          (is (re-find #"Response\(200\): get \"/sync\" \d+ bytes in \d+ ms" logged)))))))
