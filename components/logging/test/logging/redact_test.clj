(ns logging.redact-test
  (:require [clojure.test     :refer [deftest is]]
            [logging.interface :refer [redact]]))

(deftest redacts-private-keys-at-any-depth-test
  (is (= {:uri      "/api/login"
          :api-args {:email "a@example.com" :password "[REDACTED]"}
          :items    [{:code "[REDACTED]"}]}
         (redact {:uri      "/api/login"
                  :api-args {:email "a@example.com" :password "hunter2!"}
                  :items    [{:code "123456"}]}))))

(deftest redacts-string-keys-ignoring-case-test
  (is (= {"Authorization" "[REDACTED]" "Set-Cookie" "[REDACTED]" "Accept" "text/html"}
         (redact {"Authorization" "Bearer abc" "Set-Cookie" "s=1" "Accept" "text/html"}))))

(deftest leaves-non-maps-alone-test
  (is (= "plain" (redact "plain")))
  (is (nil? (redact nil))))

(deftest redacts-authenticator-app-secrets-test
  (is (= {:secret         "[REDACTED]"
          :otpauth-uri    "[REDACTED]"
          :recovery-codes "[REDACTED]"
          :qr-svg         "<svg/>"}
         (redact {:secret         "ABCD EFGH"
                  :otpauth-uri    "otpauth://totp/x?secret=ABCD"
                  :recovery-codes ["ABCDE-FGHIJ"]
                  :qr-svg         "<svg/>"}))))
