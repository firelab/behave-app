(ns behave-cms.credentials-test
  "No password is built in: the Datomic SQL and keystore passwords come from
  config or the environment, and a missing one stops startup."
  (:require [behave-cms.server  :as server]
            [clojure.string     :as str]
            [clojure.test       :refer [deftest is testing]]
            [config.interface   :refer [load-config]]
            [datomic-store.main :as s])
  (:import [java.io File]))

(defn- load-temp-config! [m]
  (let [f (File/createTempFile "credentials-test" ".edn")]
    (.deleteOnExit f)
    (spit f (pr-str m))
    (load-config (str f))))

(deftest datomic-uri-has-no-default-credentials-test
  (testing "configured credentials are used"
    (is (str/ends-with? (s/->datomic-uri {:project "behave" :user "u1" :password "p1"})
                        "?user=u1&password=p1")))
  (when-not (or (System/getenv "DATOMIC_SQL_USER") (System/getenv "DATOMIC_SQL_PASSWORD"))
    (testing "a missing password or user is an error, not datomic/datomic"
      (is (thrown-with-msg? Exception #"DATOMIC_SQL_PASSWORD"
                            (s/->datomic-uri {:project "behave" :user "datomic"})))
      (is (thrown-with-msg? Exception #"DATOMIC_SQL_USER"
                            (s/->datomic-uri {:project "behave" :password "p1"}))))))

(deftest keystore-password-comes-from-config-test
  (testing "configured"
    (load-temp-config! {:server {:keystore-password "from-config"}})
    (is (= "from-config" (:key-password (#'server/ssl-options 8443)))))
  (when-not (System/getenv "CMS_KEYSTORE_PASSWORD")
    (testing "missing: HTTPS does not start"
      (load-temp-config! {:server {}})
      (is (thrown-with-msg? Exception #"keystore password" (#'server/ssl-options 8443))))))
