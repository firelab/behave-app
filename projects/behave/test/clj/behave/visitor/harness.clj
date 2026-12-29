(ns behave.visitor.harness
  "Behave's real handler stack in per-visitor mode, and browsers with cookie
  jars to drive it."
  (:require [behave.visitor.core         :as visitor]
            [behave.visitor.test-support :as ts]
            [behave.visitor.token        :as token]
            [clojure.data.json           :as json]
            [clojure.edn                 :as edn]
            [clojure.java.io             :as io]
            [clojure.string              :as str]
            [config.interface            :refer [load-config]]
            [datom-store.main            :as s]
            [rate-limit.interface        :as rl])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream File]
           [java.util Base64]))

;;; The app

(def ^:private app (atom nil))

(defn start!
  "Loads a prod-like config and starts per-visitor mode with
  `worksheets-overrides` on a fresh data dir."
  [& {:as worksheets-overrides}]
  (let [f (File/createTempFile "harness" ".edn")]
    (.deleteOnExit f)
    (spit f (pr-str {:server {:mode "prod"} :client {:jar-local? false}}))
    (load-config (str f))
    (rl/reset-all!)
    (visitor/start! (ts/worksheets-config worksheets-overrides) false)
    (reset! app ((requiring-resolve 'behave.handlers/server-handler-stack)
                 {:reload? false :figwheel? false}))))

(defn fixture
  "A `use-fixtures` fn running each test against a fresh per-visitor app."
  [t]
  (start!)
  (try (t) (finally (visitor/stop!))))

(defn data-dir
  "The running app's data dir."
  []
  (:data-dir (visitor/config)))

(defn files-in
  "Names of the files in `sub` (e.g. \"visitors\") of the data dir."
  [sub]
  (set (map #(.getName ^File %) (.listFiles (io/file (data-dir) sub)))))

;;; Browsers

(defn browser
  "A browser: an atom holding its visitor cookie's token, or nil."
  []
  (atom nil))

(defn- remember-cookie! [jar {:keys [headers] :as res}]
  (when-let [tok (some->> (get headers "Set-Cookie")
                          (re-find (re-pattern (str token/cookie-name "=([^;]+)")))
                          (second))]
    (reset! jar tok))
  res)

(defn request!
  "Sends `method` `uri` from browser `jar`, with `:body` (a string or bytes),
  extra `:headers` and the socket peer `:remote-addr`; keeps any cookie the
  response sets."
  [jar method uri & {:keys [body headers remote-addr] :or {remote-addr "192.0.2.10"}}]
  (let [bs  (if (string? body) (.getBytes ^String body "UTF-8") body)
        res (@app (cond-> {:request-method method
                           :uri            uri
                           :remote-addr    remote-addr
                           :headers        (merge {"accept" "application/edn"}
                                                  (when @jar {"cookie" (str token/cookie-name "=" @jar)})
                                                  headers)}
                    bs (assoc :body (ByteArrayInputStream. bs)
                              :content-length (alength ^bytes bs))))]
    (remember-cookie! jar res)))

(defn read-body
  "A response's EDN body."
  [{:keys [body]}]
  (edn/read-string (if (string? body) body (slurp body))))

(def edn-post
  "Headers of the client's EDN POSTs."
  {"content-type" "application/edn" "x-requested-with" "XMLHttpRequest"})

(defn sync!
  "POSTs `tx-data` to /api/sync."
  [jar tx-data & {:keys [headers remote-addr] :or {headers edn-post remote-addr "192.0.2.10"}}]
  (request! jar :post "/api/sync"
            :body (pr-str {:tx-data tx-data}) :headers headers :remote-addr remote-addr))

(defn init
  "The datoms /api/init returns to `jar`."
  [jar]
  (read-body (request! jar :get "/api/init")))

(defn sync-all
  "The datoms GET /api/sync returns to `jar`."
  [jar]
  (read-body (request! jar :get "/api/sync")))

;;; Data

(def tx0
  "The first transaction id."
  536870913)

(defn worksheet
  "Datoms for one worksheet with one note."
  [ws-uuid ws-name note tx]
  [[1 :worksheet/uuid ws-uuid tx true]
   [1 :worksheet/name ws-name tx true]
   [2 :note/content note tx true]
   [1 :worksheet/notes 2 tx true]])

(defn values
  "The values of `attr` in `datoms`."
  [datoms attr]
  (set (keep (fn [[_ a v]] (when (= attr a) v)) datoms)))

(defn jwt-claims
  "The unverified claims of JWT `tok`, to see which visitor a cookie names."
  [tok]
  (when tok
    (-> (str/split tok #"\.")
        (second)
        (->> (.decode (Base64/getUrlDecoder)))
        (String. "UTF-8")
        (json/read-str :key-fn keyword))))

(defn bp7-bytes
  "The bytes of a Behave worksheet file holding `tx-data`."
  [schemas tx-data]
  (let [f   (File/createTempFile "harness" ".bp7")
        ctx (s/new-context)]
    (.delete f)
    (try
      (s/sync-datoms ctx (s/context-conn ctx schemas {:store {:path (str f)}}) tx-data)
      (s/release-conn! ctx)
      (let [out (ByteArrayOutputStream.)]
        (io/copy f out)
        (.toByteArray out))
      (finally (.delete f)))))

(defn multipart
  "A multipart/form-data body with one `file` field: `[content-type bytes]`."
  [filename ^bytes file-bytes]
  (let [boundary "----behave-visitor-test-boundary"
        out      (ByteArrayOutputStream.)
        w        #(.write out (.getBytes ^String % "UTF-8"))]
    (w (str "--" boundary "\r\n"
            "Content-Disposition: form-data; name=\"file\"; filename=\"" filename "\"\r\n"
            "Content-Type: application/octet-stream\r\n\r\n"))
    (.write out file-bytes)
    (w (str "\r\n--" boundary "--\r\n"))
    [(str "multipart/form-data; boundary=" boundary) (.toByteArray out)]))

(defn open!
  "POSTs `file-bytes` to /api/open as the client does, plus `headers`."
  [jar file-bytes & {:keys [headers] :or {headers {"x-requested-with" "XMLHttpRequest"}}}]
  (let [[ct body] (multipart "worksheet.bp7" file-bytes)]
    (request! jar :post "/api/open" :body body :headers (merge {"content-type" ct} headers))))
