(ns behave.visitor.desktop-test
  "With `:per-visitor?` off (the default, and the desktop app), Behave keeps
  one worksheet database that every client shares, exactly as before:
  init resets it, open swaps it, save returns the opened file, and no
  cookie, CSRF header or visitor directory is involved."
  (:require [behave.init            :as init]
            [behave.open            :refer [current-worksheet-atom]]
            [behave.schema.core     :refer [all-schemas]]
            [behave.visitor.core    :as visitor]
            [behave.visitor.harness :as h :refer [tx0 values worksheet]]
            [behave.visitor.test-support :as ts]
            [clojure.edn            :as edn]
            [clojure.java.io        :as io]
            [clojure.test           :refer [deftest is testing]]
            [config.interface       :refer [load-config]]
            [datom-store.main       :as s])
  (:import [java.io ByteArrayInputStream File]))

(defn- desktop-app
  "Behave's handler stack on a desktop-style config whose database is
  `db-path`. Returns `[handler config-url]`."
  [db-path]
  (let [f (File/createTempFile "desktop-test" ".edn")]
    (.deleteOnExit f)
    (spit f (pr-str {:server   {:mode "prod"}
                     :client   {:jar-local? false}
                     :database {:config {:store {:backend :file :path db-path}}}}))
    (load-config (str f))
    (visitor/start! nil false)
    [((requiring-resolve 'behave.handlers/server-handler-stack) {:reload? false :figwheel? false})
     (io/as-url f)]))

(defn- send! [handler method uri & {:keys [body headers]}]
  (let [bs (if (string? body) (.getBytes ^String body "UTF-8") body)]
    (handler (cond-> {:request-method method
                      :uri            uri
                      :remote-addr    "127.0.0.1"
                      :headers        (merge {"accept" "application/edn"} headers)}
               bs (assoc :body (ByteArrayInputStream. bs) :content-length (alength ^bytes bs))))))

(defn- datoms [res]
  (edn/read-string (let [b (:body res)] (if (string? b) b (slurp b)))))

(defn- reset-desktop-state! []
  (s/release-conn!)
  (reset! s/tx-index (sorted-map))
  (reset! current-worksheet-atom nil))

(deftest desktop-mode-uses-one-global-database-test
  (reset-desktop-state!)
  (let [db-path       (str (File. ^String (ts/temp-dir "desktop-test") "db.sqlite"))
        [app cfg-url] (desktop-app db-path)]
    (try
      (with-redefs [init/resource (constantly cfg-url)]
        (is (not (visitor/per-visitor?)))
        (testing "init connects the one global database"
          (is (= [] (datoms (send! app :get "/api/init"))))
          (is (some? @s/conn)))
        (testing "one client's write, without cookie or CSRF header, is every client's"
          (let [res (send! app :post "/api/sync"
                           :body (pr-str {:tx-data (worksheet "ws-a" "A's" "A's note" tx0)})
                           :headers {"content-type" "application/edn"})]
            (is (= 201 (:status res)))
            (is (nil? (get-in res [:headers "Set-Cookie"])) "no visitor cookie"))
          (is (= #{"A's"} (values (datoms (send! app :get "/api/sync")) :worksheet/name)))
          (is (= #{"A's note"} (values (datoms (send! app :get "/api/sync?tx=0")) :note/content))
              "incremental sync reads the shared index"))
        (testing "init reconnects the same file, keeping its worksheets"
          (is (= #{"A's"} (values (datoms (send! app :get "/api/init")) :worksheet/name))))
        (testing "open swaps the global connection to the uploaded file"
          (let [[ct body] (h/multipart "w.bp7" (h/bp7-bytes all-schemas (worksheet "ws-f" "From file" "f" tx0)))
                res       (send! app :post "/api/open" :body body :headers {"content-type" ct})]
            (is (= 200 (:status res)))
            (is (some? @current-worksheet-atom))
            (is (= #{"From file"} (values (datoms (send! app :get "/api/sync")) :worksheet/name)))))
        (testing "save then returns the opened file itself"
          (let [res (send! app :post "/api/save" :body (pr-str {:ws-uuid "ws-f"})
                           :headers {"content-type" "application/edn"})]
            (is (= 200 (:status res)))
            (is (instance? File (:body res)))
            (is (= (str @current-worksheet-atom) (str (:body res))))))
        (testing "no per-visitor state anywhere"
          (is (nil? (visitor/visitor-cache)))
          (is (not (.exists (io/file (.getParent (io/file db-path)) "visitors"))))))
      (finally
        (when-let [f @current-worksheet-atom] (io/delete-file (str f) true))
        (reset-desktop-state!)))))
