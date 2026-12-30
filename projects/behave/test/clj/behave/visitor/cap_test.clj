(ns behave.visitor.cap-test
  "A visitor database stays under `:max-db-mb`: a write that would cross it
  gets 413 and changes nothing."
  (:require [behave.visitor.core         :as visitor]
            [behave.visitor.harness      :as h :refer [browser init jwt-claims
                                                       request! sync! tx0 values
                                                       worksheet]]
            [clojure.test                :refer [deftest is testing use-fixtures]]
            [datom-store.visitor.storage :as vs]))

(use-fixtures :each (fn [t]
                      (h/start! :max-db-mb 1)
                      (try (t) (finally (visitor/stop!)))))

(def ^:private cap (* 1024 1024))

(defn- big-note [eid tx]
  [[eid :note/content (apply str eid "-" (repeat (* 300 1024) "x")) tx true]])

(deftest under-the-cap-works-crossing-it-gets-413-test
  (let [a (browser)]
    (is (= 201 (:status (sync! a (worksheet "ws-a" "A" "small" tx0)))))
    (let [statuses (vec (for [i (range 1 8)]
                          (:status (sync! a (big-note (+ 10 i) (+ tx0 i))))))
          ok       (count (take-while #{201} statuses))]
      (is (<= 1 ok 3) (str "some 300 KB writes fit under 1 MB: " statuses))
      (is (every? #{413} (drop ok statuses)) "then every write is refused")
      (let [id     (:sub (jwt-claims @a))
            before (values (init a) :note/content)]
        (is (= (inc ok) (count before)))
        (testing "a refused write leaves the database unchanged"
          (is (= 413 (:status (sync! a (big-note 99 (+ tx0 99))))))
          (is (= before (values (init a) :note/content))))
        (testing "small writes past the cap are refused too, the database stays put"
          (let [size (vs/db-size (h/data-dir) id)]
            (is (<= size (+ cap (* 400 1024))) "at most one write over")
            (when (> size cap)
              (is (= 413 (:status (sync! a (worksheet "ws-x" "x" "x" (+ tx0 200))))))))))
      (testing "another visitor is unaffected"
        (is (= 201 (:status (sync! (browser) (worksheet "ws-b" "B" "b" tx0)))))))))

(deftest an-oversized-body-gets-413-before-it-is-read-test
  (let [a    (browser)
        body (pr-str {:tx-data (big-note 1 tx0)})
        huge (apply str body (repeat (* 2 cap) " "))]
    (is (= 413 (:status (request! a :post "/api/sync" :body huge :headers h/edn-post))))
    (is (nil? @a))
    (is (empty? (h/files-in "visitors")) "no database was created")))
