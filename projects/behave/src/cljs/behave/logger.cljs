(ns behave.logger
  "Debug logging (e.g. the solver's `[:SOLVER …]` lines). Always on in dev
  builds (`goog.DEBUG`); release builds log only while enabled at runtime —
  in the desktop app via Help → Enable Solver Logging."
  (:require [clojure.string :as str]
            [re-frame.core  :as rf]))

(defonce ^:private enabled? (atom false))

(defn ^:export set-debug-log!
  "Turn debug logging on or off at runtime. Exported (survives :advanced
  renaming) so the desktop app can call `behave.logger.set_debug_log_BANG_`."
  [on?]
  (reset! enabled? (boolean on?)))

(defn log [& s]
  ;; console.log rather than println: release builds never set *print-fn*.
  (when (or js/goog.DEBUG @enabled?)
    (js/console.log (apply str ">> [Log - Debug] " (str/join " " s)))))

;;; re-frame loggers

(def ^:private max-arg-length
  "Longest EDN rendering of a single console argument (matches the server log)."
  500)

(defn- ->console-arg
  "CLJS values as (truncated) EDN; strings and plain JS values unchanged.
  The desktop log only receives console *text*, where a CLJS value would
  otherwise print as \"[object Object]\"."
  [x]
  (if (implements? IPrintWithWriter x)
    (let [s (pr-str x)]
      (if (> (count s) max-arg-length) (str (subs s 0 max-arg-length) "…") s))
    x))

(defn- edn-logger [method]
  (fn [& args]
    (.apply (aget js/console method) js/console (to-array (map ->console-arg args)))))

(defn install-re-frame-loggers!
  "Route re-frame's console output (and libraries that log through it, such
  as re-frame-utils) through loggers that print CLJS values as EDN."
  []
  (rf/set-loggers! {:log   (edn-logger "log")
                    :warn  (edn-logger "warn")
                    :error (edn-logger "error")
                    :debug (edn-logger "debug")}))

;;; Server forwarding (local JAR, browser mode)

(def ^:private flush-ms
  "How long messages wait before being sent, so bursts go in one request."
  1000)

(def ^:private max-queued
  "Most messages waiting to be sent; more are counted as dropped."
  200)

(def ^:private max-sent
  "Most messages one page sends, so an error loop can't flood the log."
  5000)

(defonce ^:private *forward (atom {:queue [] :sent 0 :dropped 0 :timer nil}))

(defn- error->text
  "`e`'s message and stack. Chromium's stack starts with the message;
  Firefox's is only the frames."
  [e]
  (let [message (str e)
        stack   (.-stack e)]
    (cond
      (not stack)                    message
      (str/includes? stack message)  stack
      :else                          (str message "\n" stack))))

(defn- ->text
  "Console argument `x` as log text: errors with their stack, CLJS values as
  EDN, JS objects as JSON where possible."
  [x]
  (cond
    (instance? js/Error x)          (error->text x)
    (string? x)                     x
    (implements? IPrintWithWriter x) (->console-arg x)
    (object? x)                     (try (js/JSON.stringify x) (catch :default _ (str x)))
    :else                           (str x)))

(defn- send-entries! [entries]
  (-> (js/fetch "/api/browser-log"
                #js {:method    "POST"
                     :headers   #js {"Content-Type" "application/edn"}
                     :body      (pr-str {:entries entries})
                     :keepalive true})
      (.catch (fn [_]))))

(defn- flush-forward!
  "Sends the queued messages (and a note of any dropped) to the server."
  []
  (let [{:keys [queue dropped]} @*forward
        entries                 (cond-> queue
                                  (pos? dropped) (conj {:level   "warn"                                     :source "logger"
                                                        :message (str dropped " console messages not sent")}))]
    (swap! *forward assoc :queue [] :dropped 0 :timer nil)
    (when (seq entries)
      (send-entries! entries))))

(defn- forward!
  "Queues `entry` (`{:level :source :line :message}`) for the server."
  [entry]
  (let [{:keys [queue sent timer]} @*forward]
    (if (or (>= (count queue) max-queued) (>= sent max-sent))
      (swap! *forward update :dropped inc)
      (swap! *forward #(-> %
                           (update :queue conj (assoc entry :source (or (:source entry)
                                                                        (.-pathname js/location))))
                           (update :sent inc))))
    (when-not timer
      (swap! *forward assoc :timer (js/setTimeout flush-forward! flush-ms)))))

(defn- forward-console! [method]
  (let [original (aget js/console method)]
    (aset js/console method
          (fn [& args]
            (.apply original js/console (to-array args))
            (forward! {:level method :message (str/join " " (map ->text args))})))))

(defn- on-error [e]
  (if (instance? js/ErrorEvent e)
    (forward! {:level   "error"
               :source  (.-filename e)
               :line    (.-lineno e)
               :message (str "Uncaught " (or (some-> (.-error e) ->text) (.-message e)))})
    ;; A resource (script, image, wasm) that failed to load.
    (let [target (.-target e)]
      (forward! {:level   "error"
                 :message (str "Failed to load " (or (.-src target) (.-href target) (.-tagName target)))}))))

(defn- on-rejection [e]
  (forward! {:level "error" :message (str "Unhandled rejection: " (->text (.-reason e)))}))

(defn- browser-info []
  (str "Page loaded: " (.-href js/location)
       " | " (.-userAgent js/navigator)
       " | window " (.-innerWidth js/window) "x" (.-innerHeight js/window)
       " | screen " (.. js/window -screen -width) "x" (.. js/window -screen -height)
       " | devicePixelRatio " (.-devicePixelRatio js/window)
       " | WebAssembly " (exists? js/WebAssembly)))

(defn forward-to-server!
  "Sends this page's console messages, uncaught errors and failed resource
  loads to the server log (`/api/browser-log`), starting with a line
  describing the browser. For a local JAR in browser mode, where the console
  is otherwise only visible in the browser's DevTools."
  []
  (run! forward-console! ["error" "warn" "info" "log"])
  (.addEventListener js/window "error" on-error true)
  (.addEventListener js/window "unhandledrejection" on-rejection)
  (.addEventListener js/window "pagehide" flush-forward!)
  (forward! {:level "info" :source "logger" :message (browser-info)}))

