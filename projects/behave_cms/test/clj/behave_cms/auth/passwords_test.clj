(ns behave-cms.auth.passwords-test
  "Argon2id hashing (the only scheme accepted) and the password rules."
  (:require [behave-cms.auth.passwords :as passwords]
            [clojure.string            :as str]
            [clojure.test              :refer [deftest is testing]]))

(def ^:private known-hash
  "Made by argon2-cffi 23 (Python), an independent implementation:
  hash_secret(b\"correct horse battery staple\", bytes(range(16)),
  time_cost=2, memory_cost=65536, parallelism=1, hash_len=32, type=ID)."
  "$argon2id$v=19$m=65536,t=2,p=1$AAECAwQFBgcICQoLDA0ODw$wFzkxN1+DkXuYBHMWdBoreR98bAfwM+c1GeL32ilt7A")

(deftest ^:parallel argon2id-matches-another-implementation-test
  (testing "the same bytes as argon2-cffi for the same input"
    (is (= "c05ce4c4dd7e0e45ee6011cc59d068ade47df1b01fc0cf9cd4678bdf68a5b7b0"
           (.formatHex (java.util.HexFormat/of)
                       (#'passwords/argon2 "correct horse battery staple"
                                           (byte-array (range 16))
                                           {:m 65536 :t 2 :p 1})))))
  (testing "a hash made elsewhere verifies"
    (is (passwords/valid? "correct horse battery staple" known-hash))
    (is (not (passwords/valid? "correct horse battery stapler" known-hash)))))

(deftest ^:parallel hash-password-test
  (let [h (passwords/hash-password "a long enough password")]
    (is (str/starts-with? h "$argon2id$v=19$m=65536,t=2,p=1$"))
    (is (passwords/valid? "a long enough password" h))
    (is (not (passwords/valid? "a long enough passwore" h)))
    (is (not= h (passwords/hash-password "a long enough password")) "a fresh salt each time")
    (is (not (passwords/rehash? h)) "current settings need no rehash")))

(deftest ^:parallel no-cut-off-test
  (let [base (apply str (repeat 72 "a"))
        h    (passwords/hash-password (str base "right"))]
    (is (not (passwords/valid? (str base "wrong") h)) "bytes past 72 count, unlike bcrypt")))

(def ^:private bcrypt-hash
  "A real bcrypt hash (jBCrypt 0.4, cost 4) of \"Correct-horse-9!\"."
  "$2a$04$ciILySPO/uhU8pMb94.o1uvKNW1Pcimj/M3WcAkF6S9OgnYajaOk.")

(deftest ^:parallel only-argon2id-test
  (testing "a bcrypt hash never matches, even with the right password"
    (is (not (passwords/valid? "Correct-horse-9!" bcrypt-hash))))
  (testing "nor does Argon2i or Argon2d"
    (is (not (passwords/valid? "correct horse battery staple"
                               (str/replace known-hash "$argon2id$" "$argon2i$"))))
    (is (not (passwords/valid? "correct horse battery staple"
                               (str/replace known-hash "$argon2id$" "$argon2d$"))))))

(deftest ^:parallel bad-stored-hashes-test
  (testing "no hash, or junk, never matches"
    (doseq [stored [nil "" "plaintext" "$argon2id$v=19$m=65536,t=2,p=1$$" "$2a$xx"]]
      (is (not (passwords/valid? "anything" stored)) (pr-str stored))))
  (testing "a tampered hash can't ask for unbounded memory"
    (is (not (passwords/valid? "correct horse battery staple"
                               (str/replace known-hash "m=65536" "m=9999999")))))
  (testing "older Argon2id settings are rehashed"
    (is (passwords/rehash? (str/replace known-hash "t=2" "t=3")))))

(deftest ^:parallel problem-test
  (is (nil? (passwords/problem (apply str (repeat 12 "x")))))
  (is (nil? (passwords/problem (apply str (repeat 128 "x")))))
  (is (some? (passwords/problem (apply str (repeat 11 "x")))))
  (is (some? (passwords/problem (apply str (repeat 129 "x")))))
  (is (some? (passwords/problem nil)))
  (is (some? (passwords/problem (apply str (repeat 12 " ")))))
  (testing "characters, not UTF-16 units: 12 emoji are 12 characters"
    (is (nil? (passwords/problem (apply str (repeat 12 "🔥")))))
    (is (some? (passwords/problem (apply str (repeat 11 "🔥")))))))
