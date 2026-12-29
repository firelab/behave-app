(ns behave.visitor.config-test
  "Per-visitor mode refuses to start without a usable key and data dir;
  desktop mode needs neither."
  (:require [behave.visitor.config       :as config]
            [behave.visitor.core         :as visitor]
            [behave.visitor.test-support :as ts]
            [clojure.string              :as str]
            [clojure.test                :refer [deftest is testing use-fixtures]]))

(use-fixtures :each (fn [t] (visitor/stop!) (t) (visitor/stop!)))

(defn- problems-of [raw & [jar-local?]]
  (try
    (config/resolve-config raw jar-local?)
    nil
    (catch clojure.lang.ExceptionInfo e
      (:problems (ex-data e)))))

(deftest desktop-mode-needs-no-key-test
  (doseq [raw [nil {} {:per-visitor? false}]]
    (testing (pr-str raw)
      (let [cfg (config/resolve-config raw true)]
        (is (false? (:per-visitor? cfg)))
        (is (nil? (:keys cfg)))
        (is (= 50 (:max-db-mb cfg)))
        (is (= 24 (:ttl-hours cfg)))
        (is (= 60 (:sweep-minutes cfg))))))
  (is (false? (:per-visitor? (visitor/start! nil true))))
  (is (not (visitor/per-visitor?))))

(deftest valid-per-visitor-config-loads-the-key-test
  (let [cfg (config/resolve-config (ts/worksheets-config) false)]
    (is (:per-visitor? cfg))
    (is (= "behave-visitor-test" (get-in cfg [:keys :key-id])))
    (is (some? (get-in cfg [:keys :signing-key])))
    (is (= #{"behave-visitor-test"} (set (keys (get-in cfg [:keys :verifying-keys])))))))

(deftest missing-key-fails-startup-test
  (doseq [[label raw] [["no key"          (ts/worksheets-config :visitor-key nil)]
                       ["missing private" (assoc-in (ts/worksheets-config) [:visitor-key :private-key] "/nonexistent.pem")]
                       ["missing public"  (assoc-in (ts/worksheets-config) [:visitor-key :public-key] "/nonexistent.pem")]
                       ["no key id"       (assoc-in (ts/worksheets-config) [:visitor-key :key-id] "")]]]
    (testing label
      (is (seq (problems-of raw)))
      (is (thrown? clojure.lang.ExceptionInfo (visitor/start! raw false)))
      (is (not (visitor/per-visitor?))))))

(deftest a-key-that-is-not-a-pem-fails-startup-test
  (let [junk (str (java.io.File/createTempFile "junk" ".pem"))]
    (is (thrown? clojure.lang.ExceptionInfo
                 (config/resolve-config (assoc-in (ts/worksheets-config) [:visitor-key :private-key] junk)
                                        false)))))

(deftest other-invalid-config-test
  (testing "no data dir"
    (is (some #(str/includes? % ":data-dir") (problems-of (ts/worksheets-config :data-dir nil)))))
  (testing "limits must be positive integers"
    (doseq [k [:max-db-mb :ttl-hours :sweep-minutes :max-open :idle-minutes]
            v [0 -1 "50" 1.5]]
      (is (some #(str/includes? % (str k)) (problems-of (ts/worksheets-config k v)))
          (str k " " (pr-str v)))))
  (testing "not with the desktop app's jar-local mode"
    (is (some #(str/includes? % ":jar-local?") (problems-of (ts/worksheets-config) true)))))

(deftest start-turns-per-visitor-mode-on-test
  (visitor/start! (ts/worksheets-config) false)
  (is (visitor/per-visitor?))
  (is (some? (visitor/visitor-cache)))
  (is (= 50 (:max-db-mb (visitor/config))))
  (visitor/stop!)
  (is (not (visitor/per-visitor?))))
