(ns behave-cms.auth.client-ip-test
  "The CMS counts login attempts by the client address under
  `:auth :trusted-proxies`. The address logic itself is tested in
  `components/rate_limit`."
  (:require [behave-cms.auth.test-support :as ts :refer [request]]
            [clojure.test                 :refer [deftest is use-fixtures]]
            [config.interface             :refer [merge-config!]]))

;;; Through the login endpoint

(use-fixtures :each ts/with-env)

(defn- bad-login [ip xff n]
  (:status (request :post "/api/login"
                    :ip ip
                    :headers (when xff {"x-forwarded-for" xff})
                    :body {:api-args {:email (str "user" n "@example.com") :password "nope"}})))

(deftest spoofed-header-does-not-dodge-the-ip-limit-test
  (let [statuses (mapv #(bad-login "203.0.113.9" (str "10.0.0." %) %) (range 21))]
    (is (= 429 (last statuses)) "the 21st attempt from one peer is limited, despite 21 different headers")))

(deftest clients-behind-a-trusted-proxy-are-counted-apart-test
  (merge-config! {:auth {:trusted-proxies ["172.16.0.0/12"]}})
  (let [attacker (mapv #(bad-login "172.18.0.2" "198.51.100.66" %) (range 21))]
    (is (= 429 (last attacker)) "the attacker's own address is limited")
    (is (= 401 (bad-login "172.18.0.2" "198.51.100.77" 99))
        "another client behind the same nginx is not locked out")))
