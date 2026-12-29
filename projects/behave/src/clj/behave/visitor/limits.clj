(ns behave.visitor.limits
  "Size limits in per-visitor mode."
  (:require [clojure.string :as str])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream InputStream]))

(defn- read-at-most
  "The bytes of `in`, or nil when it holds more than `max-bytes`."
  ^bytes [^InputStream in max-bytes]
  (let [out (ByteArrayOutputStream.)
        buf (byte-array 65536)]
    (loop [total 0]
      (let [n (.read in buf)]
        (cond
          (neg? n)                  (.toByteArray out)
          (> (+ total n) max-bytes) nil
          :else                     (do (.write out buf 0 n)
                                        (recur (+ total n))))))))

(def ^:private too-large
  {:status 413 :headers {"Content-Type" "text/plain"} :body "Too large."})

(defn- multipart? [{:keys [headers]}]
  (str/starts-with? (str/lower-case (str (get headers "content-type"))) "multipart/"))

(defn wrap-body-limit
  "Ring middleware: when `(max-bytes-fn)` returns a number, a request body
  over that many bytes gets 413 before anything reads it, whether or not it
  declares a Content-Length. Otherwise the body is buffered, and its size
  put on the request as `:visitor/body-bytes`. Multipart bodies are left to
  the multipart store, which caps them itself. When `(max-bytes-fn)` is nil
  (desktop mode), requests pass through untouched."
  [handler max-bytes-fn]
  (fn [{:keys [body] :as request}]
    (let [max-bytes (max-bytes-fn)]
      (if (or (nil? max-bytes) (nil? body) (multipart? request))
        (handler request)
        (let [declared (some-> (get-in request [:headers "content-length"]) parse-long)]
          (if (and declared (> declared max-bytes))
            too-large
            (if-let [bs (read-at-most body max-bytes)]
              (handler (assoc request
                              :body (ByteArrayInputStream. bs)
                              :visitor/body-bytes (alength bs)))
              too-large)))))))
