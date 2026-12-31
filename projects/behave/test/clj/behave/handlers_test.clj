(ns behave.handlers-test
  (:require [behave.download-vms :as vms]
            [behave.test-support :as ts]
            [clojure.test        :refer [deftest is testing use-fixtures]]
            [config.interface    :refer [load-config]]))

(def ^:private cms (ts/key-pair))
(def ^:private server (ts/key-pair))

(use-fixtures :each
  (fn [f]
    (load-config (ts/temp-file ".edn" (pr-str {:server {:mode "prod"}
                                               :client {:jar-local? false}
                                               :vms    {:url             "http://cms.test"
                                                        :key-path        (:private server)
                                                        :key-id          "behave-server-1"
                                                        :cms-public-keys {"cms-1" (:public cms)}}})))
    (f)))

(defn- handlers-var
  "A var of `behave.handlers`, which is loaded on first use: it reads the
  config as it loads, and `behave.test-support` has loaded one by then."
  [sym]
  (requiring-resolve (symbol "behave.handlers" (name sym))))

(defn- app []
  ((handlers-var 'server-handler-stack) {:reload? false :figwheel? false}))

(defn- vms-sync! []
  ((handlers-var 'vms-sync!)))

(deftest vms-sync-endpoint-test
  (let [ran  (promise)
        post (fn [token]
               ((app) (cond-> {:uri "/api/vms-sync" :request-method :post :headers {}}
                        token (assoc-in [:headers "authorization"] (str "Bearer " token)))))]
    (with-redefs-fn {(handlers-var 'vms-sync!) #(deliver ran true)}
      (fn []
        (testing "GET, as the old toolbar button sent"
          (is (= 405 (:status ((app) {:uri "/api/vms-sync" :request-method :get :headers {}})))))
        (testing "no token"
          (is (= 401 (:status (post nil)))))
        (testing "a token signed by another key"
          (is (= 401 (:status (post (ts/publish-token server "cms-1"))))))
        (is (not (realized? ran)))
        (testing "the CMS's token starts a sync"
          (is (= 202 (:status (post (ts/publish-token cms "cms-1")))))
          (is (deref ran 2000 false)))))
    (Thread/sleep 200)))

(deftest vms-sync-runs-both-downloads-to-the-end-test
  (testing "both downloads have finished when it returns"
    (let [done (atom #{})]
      (with-redefs [vms/export-from-vms        (fn [signer url]
                                                 (Thread/sleep 200)
                                                 (swap! done conj [:layout (:key-id signer) url]))
                    vms/export-images-from-vms (fn [signer url]
                                                 (Thread/sleep 100)
                                                 (swap! done conj [:images (:key-id signer) url]))]
        (vms-sync!)
        (is (= #{[:layout "behave-server-1" "http://cms.test"]
                 [:images "behave-server-1" "http://cms.test"]}
               @done)))))
  (testing "one failing download is reported after the other has finished"
    (let [images-done? (atom false)]
      (with-redefs [vms/export-from-vms        (fn [& _] (throw (ex-info "layout failed" {})))
                    vms/export-images-from-vms (fn [& _] (Thread/sleep 200) (reset! images-done? true))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"layout failed" (vms-sync!)))
        (is @images-done?))))
  (testing "no key in the config"
    (load-config (ts/temp-file ".edn" (pr-str {:vms {:url "http://cms.test"}})))
    (with-redefs [vms/env-signer (constantly {:key-path nil :key-id nil})]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No key to sign" (vms-sync!))))))
