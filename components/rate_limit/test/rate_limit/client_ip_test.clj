(ns rate-limit.client-ip-test
  (:require [clojure.test         :refer [deftest is testing]]
            [rate-limit.interface :refer [client-ip]]))

(defn- req [peer xff]
  {:remote-addr peer :headers (cond-> {} xff (assoc "x-forwarded-for" xff))})

(def ^:private proxies ["127.0.0.1" "172.16.0.0/12" "::1"])

(deftest untrusted-peer-test
  (testing "no proxies configured: the socket peer, whatever the header says"
    (is (= "203.0.113.9" (client-ip (req "203.0.113.9" "1.2.3.4") []))))
  (testing "a spoofed header from an untrusted peer is ignored"
    (is (= "203.0.113.9" (client-ip (req "203.0.113.9" "1.2.3.4") proxies)))))

(deftest trusted-proxy-test
  (testing "the right-most address that is not a proxy"
    (is (= "198.51.100.7" (client-ip (req "127.0.0.1" "198.51.100.7") proxies)))
    (is (= "198.51.100.7" (client-ip (req "172.18.0.5" "10.9.9.9, 198.51.100.7, 172.17.0.1") proxies))
        "a client-supplied entry on the left is ignored"))
  (testing "CIDR edges"
    (is (= "172.32.0.1" (client-ip (req "172.32.0.1" "1.2.3.4") proxies)) "172.32/16 is outside 172.16/12")
    (is (= "1.2.3.4" (client-ip (req "172.31.255.255" "1.2.3.4") proxies))))
  (testing "IPv6 proxy"
    (is (= "2001:db8::1" (client-ip (req "::1" "2001:db8::1") proxies))))
  (testing "a trusted proxy that sent no header"
    (is (= "127.0.0.1" (client-ip (req "127.0.0.1" nil) proxies))))
  (testing "host names are never resolved"
    (is (= "example.com" (client-ip (req "127.0.0.1" "example.com") proxies)))))
