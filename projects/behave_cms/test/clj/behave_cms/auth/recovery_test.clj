(ns behave-cms.auth.recovery-test
  "Recovery codes: issue, single use, isolation between users, and re-issue."
  (:require [behave-cms.auth.recovery     :as recovery]
            [behave-cms.auth.store        :as store]
            [behave-cms.auth.test-support :as ts]
            [clojure.string               :as str]
            [clojure.test                 :refer [deftest is use-fixtures]]
            [datomic.api                  :as d]))

(use-fixtures :each ts/with-env)

(defn- issue! [email]
  (recovery/issue! (ts/conn) (ts/user email)))

(deftest issue-gives-ten-distinct-codes-test
  (ts/create-user! "a@example.com")
  (let [codes (issue! "a@example.com")]
    (is (= 10 (count codes)))
    (is (= 10 (count (set codes))))
    (is (every? #(re-matches #"[A-Z2-9]{5}-[A-Z2-9]{5}" %) codes))
    (is (= 10 (recovery/left (d/db (ts/conn)) (ts/user "a@example.com"))))))

(deftest each-code-works-once-test
  (ts/create-user! "a@example.com")
  (let [[c1 c2] (issue! "a@example.com")
        user    (ts/user "a@example.com")]
    (is (true? (recovery/use! (ts/conn) user c1)))
    (is (false? (recovery/use! (ts/conn) (ts/user "a@example.com") c1)) "second use")
    (is (= 9 (recovery/left (d/db (ts/conn)) (ts/user "a@example.com"))))
    (is (true? (recovery/use! (ts/conn) (ts/user "a@example.com") c2)) "another code still works")))

(deftest input-is-normalised-test
  (ts/create-user! "a@example.com")
  (let [[c1]  (issue! "a@example.com")
        loose (str (.toLowerCase ^String c1) " ")
        bare  (.replace ^String c1 "-" "")]
    (is (true? (recovery/use! (ts/conn) (ts/user "a@example.com") loose)))
    (is (false? (recovery/use! (ts/conn) (ts/user "a@example.com") bare)) "already used")))

(deftest another-users-code-does-not-work-test
  (ts/create-user! "a@example.com")
  (ts/create-user! "b@example.com")
  (let [[c1] (issue! "a@example.com")]
    (is (false? (recovery/use! (ts/conn) (ts/user "b@example.com") c1)))
    (is (= 10 (recovery/left (d/db (ts/conn)) (ts/user "a@example.com"))))))

(deftest wrong-input-is-false-test
  (ts/create-user! "a@example.com")
  (issue! "a@example.com")
  (doseq [bad ["" "NOTACODE00" "ABCDE-FGHIJ" nil "short"]]
    (is (false? (recovery/use! (ts/conn) (ts/user "a@example.com") bad)) (pr-str bad))))

(deftest reissue-invalidates-the-old-set-test
  (ts/create-user! "a@example.com")
  (let [[old] (issue! "a@example.com")
        _     (issue! "a@example.com")]
    (is (false? (recovery/use! (ts/conn) (ts/user "a@example.com") old)))
    (is (= 10 (recovery/left (d/db (ts/conn)) (ts/user "a@example.com"))))))

(deftest codes-are-stored-as-hashes-test
  (ts/create-user! "a@example.com")
  (let [codes  (issue! "a@example.com")
        plain  (set (map #(str/replace % "-" "") codes))
        stored (map :recovery-code/hash
                    (store/recovery-codes (d/db (ts/conn)) (ts/user "a@example.com")))]
    (is (seq stored))
    (is (not-any? plain stored) "no plaintext code is in the database")))
