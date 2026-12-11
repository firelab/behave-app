(ns behave.client-log
  "Writes browser console messages and errors, sent by a page running against
  a local JAR (`:jar-local?`), to the server log. The desktop app gets the same
  lines from JCEF instead (see `behave.core`)."
  (:require [config.interface  :refer [get-config]]
            [logging.interface :refer [log-str]]))

(def ^:private max-entries
  "Most entries logged from one request."
  200)

(def ^:private max-message-length
  "Longest message logged; longer ones are truncated."
  4000)

(defn- truncate [s]
  (let [s (str s)]
    (if (> (count s) max-message-length)
      (str (subs s 0 max-message-length) "…")
      s)))

(defn- log-entry! [{:keys [level source line message]}]
  (log-str "[BROWSER " (truncate level) "] " (truncate source) ":" (or line 0)
           " - " (truncate message)))

(defn client-log-handler
  "Logs the `:entries` (`{:level :source :line :message}`) a page sent."
  [{{:keys [entries]} :params}]
  (when (and (get-config :client :jar-local?) (sequential? entries))
    (run! log-entry! (take max-entries (filter map? entries))))
  {:status 204})
