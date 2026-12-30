(ns logging.request-test
  (:require [clojure.string    :as str]
            [clojure.test      :refer [deftest is testing]]
            [logging.interface :refer [exception-classes request-summary]]))

(def ^:private secret "NOTE-MUST-NOT-BE-LOGGED-7f3a")

(deftest summary-and-failure-carry-no-values-test
  (testing "the summary keeps the route and param names, not their values"
    (let [s (request-summary {:uri            "/api/sync"
                              :request-method :post
                              :params         {:tx-data [[1 :note/content secret 1 true]]}
                              :headers        {"content-length" "42"}})]
      (is (= {:uri "/api/sync" :request-method :post :param-keys ["tx-data"] :content-length "42"} s))
      (is (not (str/includes? (pr-str s) secret)))))
  (testing "exception classes, not messages"
    (let [f (exception-classes (ex-info (str "bad value " secret) {}
                                        (IllegalStateException. (str "cause " secret))))]
      (is (= ["clojure.lang.ExceptionInfo" "java.lang.IllegalStateException"] f))
      (is (not (str/includes? (pr-str f) secret))))))
