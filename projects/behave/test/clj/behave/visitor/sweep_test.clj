(ns behave.visitor.sweep-test
  "Behave runs the sweep at startup and on demand. The sweep itself is tested
  in `datom-store.visitor.sweep-test`."
  (:require [behave.schema.core          :refer [all-schemas]]
            [behave.visitor.core         :as visitor]
            [behave.visitor.test-support :as ts]
            [clojure.test                :refer [deftest is testing]]
            [datom-store.main            :as s]
            [datom-store.visitor.cache   :as cache]
            [datom-store.visitor.storage :as vs]))

(def ^:private ttl-ms (* 24 60 60 1000))

(defn- write! [c id]
  (cache/with-context c id true
    (fn [ctx]
      (s/sync-datoms ctx @(:conn ctx) [[1 :worksheet/uuid (str "ws-" id) 536870913 true]])
      ctx)))

(defn- backdate! [data-dir id ms-ago]
  (.setLastModified (vs/db-file data-dir id) (- (System/currentTimeMillis) ms-ago)))

(deftest the-sweep-runs-at-startup-and-forgets-opened-files-test
  (let [cfg (ts/worksheets-config)
        id  (vs/new-id)
        ctx (s/new-context)]
    (vs/open! ctx (:data-dir cfg) id all-schemas)
    (s/release-conn! ctx)
    (backdate! (:data-dir cfg) id (* 2 ttl-ms))
    (try
      (visitor/start! cfg false)
      (loop [n 0]
        (when (and (vs/existing-db-file (:data-dir cfg) id) (< n 50))
          (Thread/sleep 100)
          (recur (inc n))))
      (is (nil? (vs/existing-db-file (:data-dir cfg) id)) "deleted by the startup sweep")
      (testing "a swept visitor's opened-file flag is forgotten"
        (let [id2 (vs/new-id)]
          (write! (visitor/visitor-cache) id2)
          (visitor/mark-opened! id2)
          (backdate! (:data-dir cfg) id2 (* 2 ttl-ms))
          (is (= 1 (:deleted (visitor/sweep-now!))))
          (is (not (visitor/opened? id2)))))
      (finally (visitor/stop!)))))
