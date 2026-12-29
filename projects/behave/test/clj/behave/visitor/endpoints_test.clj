(ns behave.visitor.endpoints-test
  "Per-visitor mode, through Behave's real handler stack: one visitor's
  worksheets are invisible to, and unchangeable by, another."
  (:require [behave.visitor.config       :as config]
            [behave.visitor.harness      :as h :refer [browser init jwt-claims
                                                       request! read-body sync!
                                                       sync-all tx0 values
                                                       worksheet]]
            [behave.visitor.storage      :as vs]
            [behave.visitor.test-support :as ts]
            [behave.visitor.token        :as token]
            [clojure.test                :refer [deftest is testing use-fixtures]]))

(use-fixtures :each h/fixture)

;;; Tests

(deftest a-new-visitor-sees-nothing-and-creates-nothing-test
  (let [b (browser)]
    (is (= [] (init b)))
    (is (= [] (sync-all b)))
    (is (nil? @b) "reads issue no cookie")
    (is (empty? (h/files-in "visitors"))
        "reads create no database")))

(deftest a-visitors-writes-are-theirs-alone-test
  (let [a (browser)
        b (browser)]
    (is (= 201 (:status (sync! a (worksheet "ws-a" "A's worksheet" "A's secret note" tx0)))))
    (is (vs/valid-id? (:sub (jwt-claims @a))) "A now has a cookie")
    (testing "A sees A's worksheet"
      (is (= #{"A's secret note"} (values (init a) :note/content)))
      (is (= #{"ws-a"} (values (sync-all a) :worksheet/uuid))))
    (testing "B sees none of it on init or sync"
      (is (= [] (init b)))
      (is (= [] (sync-all b)))
      (is (= [] (read-body (request! b :get "/api/sync?tx=0")))))
    (testing "B's writes go to B's own database"
      (sync! b (worksheet "ws-a" "B overwrote it" "B's note" tx0))
      (is (= #{"B overwrote it"} (values (init b) :worksheet/name)))
      (is (= #{"A's worksheet"} (values (init a) :worksheet/name)) "A's data is unchanged")
      (is (= #{"A's secret note"} (values (init a) :note/content))))
    (testing "incremental syncs don't mix visitors"
      (is (= #{"A's secret note"} (values (read-body (request! a :get "/api/sync?tx=0")) :note/content))))))

(deftest a-forged-cookie-is-a-new-visitor-test
  (let [a      (browser)
        _      (sync! a (worksheet "ws-a" "A" "A's note" tx0))
        a-id   (:sub (jwt-claims @a))
        other  (:keys (config/resolve-config (ts/worksheets-config) false))
        forger (atom (token/issue other a-id 3600))]
    (is (= [] (init forger)))
    (sync! forger (worksheet "ws-x" "forged" "forged note" tx0))
    (is (= #{"A"} (values (init a) :worksheet/name)))
    (is (not= a-id (:sub (jwt-claims @forger))) "the forger got a fresh ID")))

(deftest isolation-holds-under-concurrent-requests-test
  (let [a    (browser)
        b    (browser)
        _    (sync! a (worksheet "ws-a" "A" "A0" tx0))
        _    (sync! b (worksheet "ws-b" "B" "B0" tx0))
        go   (promise)
        work (fn [jar who]
               (future @go
                       (doall (for [i (range 1 16)]
                                (do (sync! jar [[(+ 10 i) :note/content (str who i) (+ tx0 i) true]])
                                    (values (init jar) :note/content))))))
        fa   (work a "A")
        fb   (work b "B")]
    (deliver go true)
    (let [seen-a (apply concat @fa)
          seen-b (apply concat @fb)]
      (is (every? #(= \A (first %)) seen-a) "A never saw B's notes")
      (is (every? #(= \B (first %)) seen-b) "B never saw A's notes")
      (is (= 16 (count (values (init a) :note/content))))
      (is (= 16 (count (values (init b) :note/content)))))))

(deftest a-post-without-the-csrf-header-is-refused-test
  (doseq [[label headers] [["no headers"     {}]
                           ["text/plain"     {"content-type" "text/plain"}]
                           ["form"           {"content-type" "application/x-www-form-urlencoded"}]
                           ["multipart"      {"content-type" "multipart/form-data; boundary=x"}]
                           ["wrong XRW"      {"content-type" "text/plain" "x-requested-with" "fetch"}]]]
    (testing label
      (let [b   (browser)
            res (sync! b (worksheet "ws" "n" "note" tx0) :headers headers)]
        (is (= 403 (:status res)))
        (is (nil? @b) "no cookie")
        (is (empty? (h/files-in "visitors"))))))
  (testing "a beacon's application/edn body passes without the header"
    (is (= 201 (:status (sync! (browser) (worksheet "ws" "n" "note" tx0)
                               :headers {"content-type" "application/edn"}))))))

(deftest no-global-reset-in-per-visitor-mode-test
  (let [a (browser)]
    (sync! a (worksheet "ws-a" "A" "A's note" tx0))
    (dotimes [_ 3] (init (browser)))
    (is (= #{"A"} (values (init a) :worksheet/name)) "other visitors' page loads don't reset A")
    (is (nil? @@(requiring-resolve 'datom-store.main/conn)) "the shared connection is never opened")))
