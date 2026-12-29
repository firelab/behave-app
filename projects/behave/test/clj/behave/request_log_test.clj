(ns behave.request-log-test
  "Behave's logs never hold worksheet content. Logs outlive the 24 h visitor
  databases, so a note, an uploaded filename or a failed payload must not
  reach them, whether a request succeeds or fails."
  (:require [behave.init            :as init]
            [behave.request-log     :as request-log]
            [behave.schema.core     :refer [all-schemas]]
            [behave.visitor.harness :as h :refer [browser bp7-bytes init
                                                  request! sync! tx0 worksheet]]
            [clojure.string         :as str]
            [clojure.test           :refer [deftest is testing use-fixtures]]
            [datom-store.main       :as s]
            [logging.interface      :as log]))

(use-fixtures :each h/fixture)

(def ^:private secret "NOTE-MUST-NOT-BE-LOGGED-7f3a")

(defn- logged-during
  "Runs `f`, returning every line passed to `log-str` meanwhile."
  [f]
  (let [lines (atom [])]
    (with-redefs [log/log-str (fn [& xs] (swap! lines conj (str/join " " (map str xs))))]
      (f))
    @lines))

(defn- leaks [lines & needles]
  (filter (fn [line] (some #(str/includes? line %) needles)) lines))

(deftest sync-and-init-log-no-worksheet-content-test
  (let [a     (browser)
        lines (logged-during
               #(do (sync! a (worksheet "ws-log" (str "name " secret) (str "note " secret) tx0))
                    (init a)))]
    (is (some #(str/includes? % "/api/sync") lines) "the request is still logged")
    (is (empty? (leaks lines secret)))))

(deftest open-logs-neither-content-nor-filename-test
  (let [a         (browser)
        filename  (str "Fire plan for " secret ".bp7")
        [ct body] (h/multipart filename (bp7-bytes all-schemas
                                                   (worksheet "ws-open" "opened" (str "note " secret) tx0)))
        lines     (logged-during
                   #(request! a :post "/api/open" :body body
                              :headers {"content-type" ct "x-requested-with" "XMLHttpRequest"}))]
    (is (some #(str/includes? % "/api/open") lines))
    (is (empty? (leaks lines secret "Fire plan")))))

(deftest a-failed-sync-logs-no-payload-test
  (let [a     (browser)
        bad   [[1 :worksheet/name (str "name " secret) "not-a-transaction-id" true]]
        lines (logged-during #(sync! a bad))]
    (is (some #(str/includes? % "Unable to sync") lines) "the failure is logged")
    (is (empty? (leaks lines secret)))))

(deftest summary-and-failure-carry-no-values-test
  (testing "summary keeps the route and param names, not their values"
    (let [s (request-log/summary {:uri            "/api/sync"
                                  :request-method :post
                                  :params         {:tx-data [[1 :note/content secret 1 true]]}
                                  :headers        {"content-length" "42"}})]
      (is (= {:uri "/api/sync" :request-method :post :param-keys ["tx-data"] :content-length "42"} s))
      (is (not (str/includes? (pr-str s) secret)))))
  (testing "failure keeps exception classes, not messages"
    (let [f (request-log/failure (ex-info (str "bad value " secret) {}
                                          (IllegalStateException. (str "cause " secret))))]
      (is (= ["clojure.lang.ExceptionInfo" "java.lang.IllegalStateException"] f))
      (is (not (str/includes? (pr-str f) secret))))))

(deftest an-unhandled-exception-answers-generically-test
  (let [a        (browser)
        response (atom nil)
        lines    (logged-during
                  #(with-redefs [init/init-handler (fn [_] (throw (ex-info (str "boom " secret) {})))]
                     (reset! response (request! a :get "/api/init"))))
        body     (let [b (:body @response)] (if (string? b) b (slurp b)))
        ref-id   (second (re-find #"reference ([0-9a-f-]{36})" body))]
    (is (= 500 (:status @response)))
    (is (not (str/includes? body secret)) "no exception message in the response")
    (is (some? ref-id) "the response carries a reference id")
    (is (some #(str/includes? % ref-id) lines) "the log has the same reference id")
    (is (empty? (leaks lines secret)) "nor in the log")))

(deftest a-failed-visitor-sync-logs-no-exception-message-test
  (let [a     (browser)
        lines (logged-during
               #(with-redefs [s/sync-datoms (fn [& _] (throw (ex-info (str "bad value " secret) {})))]
                  (is (= 500 (:status (sync! a (worksheet "ws-x" "x" "x" tx0)))))))]
    (is (some #(str/includes? % "Unable to sync") lines))
    (is (empty? (leaks lines secret)))))
