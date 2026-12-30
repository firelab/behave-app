(ns behave-cms.auth.totp-key-test
  "The key file that seals authenticator-app secrets."
  (:require [behave-cms.auth.test-support :as ts]
            [behave-cms.auth.tokens       :as tokens]
            [clojure.test                 :refer [deftest is use-fixtures]])
  (:import [java.io File]
           [java.util Base64]))

(use-fixtures :each ts/with-env)

(deftest totp-key-file-must-be-32-bytes-test
  (let [short-file (File/createTempFile "totp-short" ".key")
        _          (.deleteOnExit short-file)
        _          (spit short-file (.encodeToString (Base64/getEncoder) (byte-array 16)))
        path       (str short-file)]
    (with-redefs [tokens/key-source (fn [k]
                                      (when (= k :totp-key-path) path))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"32 bytes"
                            (tokens/totp-key))))))

(deftest totp-key-file-is-read-with-the-current-kid-test
  (let [[kid k] (tokens/totp-key)]
    (is (= "k1" kid))
    (is (= 32 (alength ^bytes k)))
    (is (= 32 (alength ^bytes (get (tokens/totp-keyring) kid))))))
