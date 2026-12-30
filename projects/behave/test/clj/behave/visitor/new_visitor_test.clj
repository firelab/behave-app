(ns behave.visitor.new-visitor-test
  "New visitor databases are rate-limited per client address, and refused
  when the disk is nearly full."
  (:require [behave.visitor.core    :as visitor]
            [behave.visitor.harness :as h :refer [browser sync! tx0 worksheet]]
            [clojure.string         :as str]
            [clojure.test           :refer [deftest is testing]]
            [logging.interface      :as log]))

(defmacro ^:private with-app [overrides & body]
  `(do (apply h/start! (mapcat identity ~overrides))
       (try ~@body (finally (visitor/stop!)))))

(defn- first-write! [jar & {:as opts}]
  (:status (apply sync! jar (worksheet "ws" "n" "note" tx0) (mapcat identity opts))))

(deftest the-limit-triggers-after-n-new-visitors-from-one-address-test
  (with-app {:new-visitors-per-hour 3}
    (let [regular (browser)]
      (is (= 201 (first-write! regular :remote-addr "203.0.113.9")))
      (is (= [201 201] (vec (repeatedly 2 #(first-write! (browser) :remote-addr "203.0.113.9")))))
      (let [blocked (browser)]
        (is (= 429 (first-write! blocked :remote-addr "203.0.113.9")))
        (is (nil? @blocked) "no cookie")
        (is (= 3 (count (h/files-in "visitors"))) "no database"))
      (testing "an existing visitor at that address still writes"
        (is (= 201 (first-write! regular :remote-addr "203.0.113.9"))))
      (testing "another address is counted apart"
        (is (= 201 (first-write! (browser) :remote-addr "198.51.100.4")))))))

(deftest a-spoofed-forwarded-for-from-an-untrusted-peer-is-ignored-test
  (with-app {:new-visitors-per-hour 3 :trusted-proxies ["127.0.0.1"]}
    (let [statuses (vec (for [i (range 4)]
                          (first-write! (browser)
                                        :remote-addr "203.0.113.9"
                                        :headers (assoc h/edn-post "x-forwarded-for" (str "10.0.0." i)))))]
      (is (= [201 201 201 429] statuses)))))

(deftest clients-behind-a-trusted-proxy-are-counted-apart-test
  (with-app {:new-visitors-per-hour 2 :trusted-proxies ["127.0.0.1"]}
    (let [via-proxy (fn [client]
                      (first-write! (browser)
                                    :remote-addr "127.0.0.1"
                                    :headers (assoc h/edn-post "x-forwarded-for" client)))]
      (is (= [201 201 429] (vec (repeatedly 3 #(via-proxy "198.51.100.66")))) "one client is limited")
      (is (= 201 (via-proxy "198.51.100.77")) "another behind the same proxy is not"))))

(deftest the-disk-guard-refuses-new-databases-test
  (with-app {:min-free-mb Integer/MAX_VALUE}
    (let [logged (atom [])]
      (with-redefs [log/log-str (fn [& xs] (swap! logged conj (apply str xs)))]
        (let [b (browser)]
          (is (= 503 (first-write! b)))
          (is (nil? @b))
          (is (empty? (h/files-in "visitors")) "no database")))
      (is (some #(str/includes? % "Refusing a new visitor database") @logged) "and it is logged")))
  (testing "an existing database keeps working when the disk fills"
    (with-app {}
      (let [a (browser)]
        (is (= 201 (first-write! a)))
        (swap! @#'visitor/state assoc-in [:config :min-free-mb] Integer/MAX_VALUE)
        (is (= 201 (first-write! a)))))))
