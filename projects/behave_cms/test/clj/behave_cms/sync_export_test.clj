(ns behave-cms.sync-export-test
  "GET /sync for Behave (a service token) has only the attributes Behave's
  schemas declare, and no CMS accounts; a signed-in editor gets everything."
  (:require [behave-cms.auth.test-support :as ts :refer [request cookies]]
            [behave.schema.core           :refer [all-schemas]]
            [clojure.edn                  :as edn]
            [clojure.test                 :refer [deftest is testing use-fixtures]]
            [datascript.core              :as ds]
            [datom-compressor.interface   :as c]
            [datom-utils.interface        :refer [datoms->map db-attrs]]
            [datomic.api                  :as d]
            [ds-schema-utils.interface    :refer [->ds-schema]])
  (:import [java.io InputStream]
           [java.util Date]))

(use-fixtures :each ts/with-env)

(defn- seed!
  "Two users, a trusted device, a language and an application whose
  `:application/modules` (a ref) points, wrongly, at a user."
  []
  (ts/create-user! "editor@example.com")
  (ts/create-user! "admin@example.com" :super-admin? true)
  (let [editor (:db/id (ts/user "editor@example.com"))]
    @(d/transact (ts/conn) [{:trusted-device/uuid       (str (random-uuid))
                             :trusted-device/user       editor
                             :trusted-device/expires-at (Date.)}
                            {:language/uuid      (str (random-uuid))
                             :language/name      "English"
                             :language/shortcode "en-US"}
                            {:application/uuid    (str (random-uuid))
                             :application/name    "BehavePlus"
                             :application/modules [editor]}])))

(defn- behave-export
  "What Behave's server downloads: msgpack, signed with its key."
  []
  (let [response (request :get "/sync"
                          :headers {"accept"        "application/msgpack"
                                    "authorization" (str "Bearer " (ts/service-token ts/behave-server-keys
                                                                                     "behave-server-2"))})]
    (is (= 200 (:status response)))
    (c/unpack (.readAllBytes ^InputStream (:body response)))))

(defn- editor-export []
  (let [session  (select-keys (cookies (ts/verify! (ts/login! "admin@example.com")
                                                   (ts/last-code "admin@example.com")))
                              ["behave_cms_session"])
        response (request :get "/sync" :cookies session)]
    (is (= 200 (:status response)))
    (edn/read-string (ts/body response))))

(defn- account-attr? [attr]
  (contains? #{"user" "trusted-device"} (some-> attr namespace)))

(deftest behave-export-has-no-accounts-test
  (seed!)
  (let [datoms (behave-export)
        attrs  (set (map second datoms))]
    (is (contains? attrs :language/name) "content is still exported")
    (is (empty? (filter account-attr? attrs)))
    (is (empty? (filter #(and (string? %) (re-find #"@" %)) (map #(nth % 2) datoms)))
        "no email addresses")
    (is (not (contains? attrs :application/modules)) "the ref to a user is dropped")))

(deftest editor-export-keeps-users-test
  (seed!)
  (let [datoms (editor-export)]
    (is (= #{"editor@example.com" "admin@example.com"}
           (set (keep (fn [[_ a v]] (when (= :user/email a) v)) datoms))))
    (is (some #(= :user/super-admin? (second %)) datoms))))

(deftest behave-loads-the-export-test
  (seed!)
  ;; As behave.vms.store/load-data-handler does.
  (let [raw    (behave-export)
        bad    (db-attrs raw)
        datoms (remove (fn [[_ a v]] (or (bad a) (nil? v))) raw)
        conn   (ds/create-conn (->ds-schema all-schemas))]
    (ds/transact! conn (datoms->map datoms))
    (is (= "English" (ds/q '[:find ?n . :where [_ :language/name ?n]] @conn)))
    (is (= "BehavePlus" (ds/q '[:find ?n . :where [_ :application/name ?n]] @conn)))
    (is (nil? (ds/q '[:find ?e . :where [?e :user/email]] @conn)))))

(deftest behave-export-leaves-out-unknown-attributes-test
  ;; An attribute no schema in behave.schema.core declares, as if someone added
  ;; account data under a new name without telling the export filter.
  @(d/transact (ts/conn) [{:db/ident       :api-key/secret
                           :db/valueType   :db.type/string
                           :db/cardinality :db.cardinality/one}])
  @(d/transact (ts/conn) [{:db/id "k" :api-key/secret "s3cr3t-value"}
                          {:application/uuid    (str (random-uuid))
                           :application/name    "BehavePlus"
                           :application/modules ["k"]}])
  (let [datoms (behave-export)
        attrs  (set (map second datoms))]
    (is (contains? attrs :application/name))
    (is (not (contains? attrs :api-key/secret)))
    (is (not-any? #{"s3cr3t-value"} (map #(nth % 2) datoms)))
    (is (not (contains? attrs :application/modules)) "the ref to the emptied entity is dropped"))
  (testing "editors still get it"
    (ts/create-user! "admin@example.com" :super-admin? true)
    (is (some #(= "s3cr3t-value" (nth % 2)) (editor-export)))))
