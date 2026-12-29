(ns behave.visitor.sweep-test
  "The sweep deletes visitor databases 24 h after their last write, closing
  them first, and logs no visitor IDs."
  (:require [behave.schema.core          :refer [all-schemas]]
            [behave.visitor.cache        :as cache]
            [behave.visitor.core         :as visitor]
            [behave.visitor.storage      :as vs]
            [behave.visitor.sweep        :as sweep]
            [behave.visitor.test-support :as ts]
            [clojure.java.io             :as io]
            [clojure.string              :as str]
            [clojure.test                :refer [deftest is testing]]
            [datom-store.main            :as s]
            [logging.interface           :as log])
  (:import [java.io File]))

(def ^:private hour-ms (* 60 60 1000))
(def ^:private ttl-ms (* 24 hour-ms))

(defn- write! [c id]
  (cache/with-context c id true
    (fn [ctx]
      (s/sync-datoms ctx @(:conn ctx) [[1 :worksheet/uuid (str "ws-" id) 536870913 true]])
      ctx)))

(defn- backdate! [data-dir id ms-ago]
  (.setLastModified (vs/db-file data-dir id) (- (System/currentTimeMillis) ms-ago)))

(defn- setup []
  (let [data-dir (ts/temp-dir "sweep-test")]
    {:data-dir data-dir
     :cache    (cache/new-cache {:data-dir data-dir :schemas all-schemas})}))

(defn- sweep-at! [{:keys [data-dir cache]} now-ms & {:as opts}]
  (sweep/sweep! (merge {:data-dir data-dir :ttl-ms ttl-ms :now-ms now-ms :cache cache} opts)))

(deftest old-databases-go-new-ones-stay-test
  (let [{:keys [data-dir cache] :as env} (setup)
        [old fresh day]                  (repeatedly 3 vs/new-id)
        ctx-old                          (write! cache old)]
    (write! cache fresh)
    (write! cache day)
    (backdate! data-dir old (+ ttl-ms hour-ms))
    (backdate! data-dir day (- ttl-ms hour-ms))
    (let [{:keys [deleted] freed :bytes} (sweep-at! env (System/currentTimeMillis))]
      (is (= 1 deleted))
      (is (pos? freed)))
    (is (nil? (vs/existing-db-file data-dir old)))
    (is (some? (vs/existing-db-file data-dir fresh)))
    (is (some? (vs/existing-db-file data-dir day)) "23 h old: kept")
    (testing "its cached connection was closed first"
      (is (not (cache/open? cache old)))
      (is (nil? @(:storage ctx-old))))))

(deftest the-clock-is-injectable-test
  (let [{:keys [data-dir cache] :as env} (setup)
        ids                              (vec (repeatedly 3 vs/new-id))]
    (run! #(write! cache %) ids)
    (is (zero? (:deleted (sweep-at! env (+ (System/currentTimeMillis) ttl-ms (- hour-ms))))))
    (is (= 3 (:deleted (sweep-at! env (+ (System/currentTimeMillis) ttl-ms hour-ms)))))
    (is (empty? (filter #(vs/existing-db-file data-dir %) ids)))
    (is (zero? (cache/open-count cache)))))

(deftest a-database-in-use-waits-for-the-next-sweep-test
  (let [{:keys [data-dir cache] :as env} (setup)
        id                               (vs/new-id)
        _                                (write! cache id)
        holding                          (promise)
        done                             (promise)
        req                              (future (cache/with-context cache id false (fn [_] (deliver holding true) @done)))]
    @holding
    (backdate! data-dir id (* 2 ttl-ms))
    (is (zero? (:deleted (sweep-at! env (System/currentTimeMillis)))))
    (is (some? (vs/existing-db-file data-dir id)))
    (deliver done true)
    @req
    (backdate! data-dir id (* 2 ttl-ms))
    (is (= 1 (:deleted (sweep-at! env (System/currentTimeMillis)))))))

(deftest stray-temp-files-go-too-test
  (let [{:keys [data-dir] :as env} (setup)
        tmp                        (vs/ensure-temp-dir! data-dir)
        stale                      (doto (File. tmp "upload-1.bp7") (spit "x") (.setLastModified (- (System/currentTimeMillis) (* 2 hour-ms))))
        live                       (doto (File. tmp "save-2.bp7") (spit "y"))
        other                      (doto (io/file (vs/ensure-dir! data-dir) "README") (spit "not a visitor database"))]
    (is (= 1 (:temp-files (sweep-at! env (System/currentTimeMillis)))))
    (is (not (.exists stale)))
    (is (.exists live) "an upload or download in flight is kept")
    (is (.exists other) "files that aren't visitor databases are left alone")))

(deftest the-log-has-counts-not-visitor-ids-test
  (let [{:keys [data-dir cache] :as env} (setup)
        ids                              (vec (repeatedly 2 vs/new-id))
        logged                           (atom [])]
    (run! #(write! cache %) ids)
    (run! #(backdate! data-dir % (* 2 ttl-ms)) ids)
    (with-redefs [log/log-str (fn [& xs] (swap! logged conj (apply str xs)))]
      (sweep-at! env (System/currentTimeMillis)))
    (is (= 1 (count @logged)))
    (is (str/includes? (first @logged) "deleted 2 databases"))
    (is (not-any? (fn [line] (some #(str/includes? line %) ids)) @logged))))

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
