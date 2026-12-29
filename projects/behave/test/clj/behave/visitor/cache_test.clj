(ns behave.visitor.cache-test
  "The visitor connection cache bounds open databases without closing one
  that a request is using."
  (:require [behave.schema.core     :refer [all-schemas]]
            [behave.visitor.cache   :as cache]
            [behave.visitor.storage :as vs]
            [clojure.test           :refer [deftest is testing]]
            [datom-store.main       :as s])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(def ^:private tx0 536870913)

(defn- temp-data-dir []
  (str (Files/createTempDirectory "visitor-cache-test" (make-array FileAttribute 0))))

(defn- test-cache [& {:as opts}]
  (let [now (atom 0)]
    [(cache/new-cache (merge {:data-dir (temp-data-dir)
                              :schemas  all-schemas
                              :clock    #(deref now)}
                             opts))
     now]))

(defn- write! [c id ws-uuid]
  (cache/with-context c id true
    (fn [ctx]
      (s/sync-datoms ctx @(:conn ctx) [[1 :worksheet/uuid ws-uuid tx0 true]])
      ctx)))

(defn- uuids [c id]
  (cache/with-context c id false
    (fn [ctx]
      (when ctx
        (set (keep (fn [[_ a v]] (when (= :worksheet/uuid a) v))
                   (s/export-datoms @(:conn ctx))))))))

(deftest reads-never-create-a-database-test
  (let [[c] (test-cache)
        id  (vs/new-id)]
    (is (nil? (uuids c id)))
    (is (nil? (vs/existing-db-file (:data-dir c) id)))
    (is (zero? (cache/open-count c)))))

(deftest lru-eviction-closes-storage-test
  (let [[c now] (test-cache :max-open 2)
        [a b d] (repeatedly 3 vs/new-id)
        ctx-a   (write! c a "a")]
    (swap! now inc)
    (write! c b "b")
    (swap! now inc)
    (write! c d "d")
    (is (= 2 (cache/open-count c)))
    (is (not (cache/open? c a)) "the least recently used is evicted")
    (is (nil? @(:storage ctx-a)) "its storage is closed")
    (is (nil? @(:conn ctx-a)))
    (testing "reopening after eviction restores the data"
      (is (= #{"a"} (uuids c a))))))

(deftest idle-contexts-close-after-idle-ms-test
  (let [[c now] (test-cache :idle-ms 1000)
        [a b]   (repeatedly 2 vs/new-id)
        ctx-a   (write! c a "a")]
    (reset! now 500)
    (write! c b "b")
    (reset! now 1200)
    (is (= 1 (cache/evict-idle! c)))
    (is (not (cache/open? c a)))
    (is (nil? @(:storage ctx-a)))
    (is (cache/open? c b))
    (is (= #{"a"} (uuids c a)))))

(deftest a-context-in-use-is-never-closed-test
  (let [[c now] (test-cache :idle-ms 1 :max-open 1)
        a       (vs/new-id)
        holding (promise)
        done    (promise)
        req     (future (cache/with-context c a true
                          (fn [ctx] (deliver holding ctx) @done ctx)))
        ctx     @holding]
    (reset! now 10000)
    (is (zero? (cache/evict-idle! c)))
    (write! c (vs/new-id) "other")
    (is (cache/open? c a) "not evicted over max-open while in use")
    (is (false? (cache/close! c a)))
    (is (some? @(:conn ctx)))
    (deliver done true)
    @req
    (is (true? (cache/close! c a)))
    (is (nil? @(:conn ctx)))))

(deftest concurrent-requests-share-one-context-test
  (let [[c]  (test-cache)
        a    (vs/new-id)
        n    40
        go   (promise)
        reqs (doall (for [i (range n)]
                      (future @go
                              (cache/with-context c a true
                                (fn [ctx]
                                  (s/sync-datoms ctx @(:conn ctx)
                                                 [[(inc i) :worksheet/uuid (str "ws-" i) (+ tx0 i) true]])
                                  ctx)))))]
    (deliver go true)
    (let [ctxs (map deref reqs)]
      (is (every? #(identical? (first ctxs) %) ctxs))
      (is (= 1 (cache/open-count c)))
      (is (= n (count (uuids c a)))))))

(deftest concurrent-eviction-and-use-is-safe-test
  (let [[c now] (test-cache :max-open 3 :idle-ms 0)
        ids     (vec (repeatedly 8 vs/new-id))
        errors  (atom [])
        workers (doall (for [w (range 8)]
                         (future
                           (dotimes [i 25]
                             (try
                               (swap! now inc)
                               (write! c (ids (mod (+ w i) 8)) (str "ws-" w "-" i))
                               (when (zero? (mod i 5)) (cache/evict-idle! c))
                               (catch Throwable t (swap! errors conj t)))))))]
    (run! deref workers)
    (is (empty? @errors))
    (is (<= (cache/open-count c) 3))
    (cache/close-all! c)
    (is (zero? (cache/open-count c)))
    (is (every? #(seq (uuids c %)) ids))))
