(ns behave.request-log
  "What Behave may log about a request or failure, without worksheet content.

  Worksheet datoms, notes and uploaded files arrive in `:params`, and
  exception messages can quote them. Logs outlive the 24 h visitor
  databases, so they get only shapes: the route, the param names, sizes and
  exception classes.")

(defn summary
  "A loggable description of `request`: its URI, method, the names (not
  values) of its params, and its declared body size."
  [{:keys [uri request-method params headers]}]
  {:uri            uri
   :request-method request-method
   :param-keys     (sort (map name (keys params)))
   :content-length (get headers "content-length")})

(defn failure
  "A loggable description of exception `e`: the classes in its cause chain,
  never their messages, which can quote worksheet values."
  [^Throwable e]
  (->> (iterate #(.getCause ^Throwable %) e)
       (take-while some?)
       (take 5)
       (mapv #(.getName (class %)))))
