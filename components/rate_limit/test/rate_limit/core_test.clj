(ns rate-limit.core-test
  (:require [clojure.test        :refer [deftest is use-fixtures]]
            [rate-limit.interface :as rl]))

(use-fixtures :each (fn [f] (rl/reset-all!) (f)))

(deftest allows-up-to-limit-test
  (is (= [true true true false false]
         (mapv (fn [_] (rl/allow! "k" 3 1000 0)) (range 5)))))

(deftest window-resets-test
  (dotimes [_ 3] (rl/allow! "k" 3 1000 0))
  (is (not (rl/allow! "k" 3 1000 999)))
  (is (rl/allow! "k" 3 1000 1000)))

(deftest keys-are-independent-test
  (dotimes [_ 3] (rl/allow! "a" 3 1000 0))
  (is (not (rl/allow! "a" 3 1000 0)))
  (is (rl/allow! "b" 3 1000 0)))
