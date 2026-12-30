(ns server.limits
  "Size limits for request bodies and uploads."
  (:require [clojure.string       :as str]
            [file-utils.interface :refer [private-temp-file!]])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream File InputStream OutputStream]
           [java.nio.file Files OpenOption]))

(defn- copy-at-most!
  "Copies `in` to `out` and returns true, or returns false as soon as more
  than `max-bytes` have been read."
  [^InputStream in ^OutputStream out max-bytes]
  (let [buf (byte-array 65536)]
    (loop [total 0]
      (let [n (.read in buf)]
        (cond
          (neg? n)                  true
          (> (+ total n) max-bytes) false
          :else                     (do (.write out buf 0 n)
                                        (recur (+ total n))))))))

;;; Request bodies

(defn- read-at-most
  "The bytes of `in`, or nil when it holds more than `max-bytes`."
  ^bytes [^InputStream in max-bytes]
  (let [out (ByteArrayOutputStream.)]
    (when (copy-at-most! in out max-bytes)
      (.toByteArray out))))

(def ^:private too-large
  {:status 413 :headers {"Content-Type" "text/plain"} :body "Too large."})

(defn- multipart? [{:keys [headers]}]
  (str/starts-with? (str/lower-case (str (get headers "content-type"))) "multipart/"))

(defn wrap-body-limit
  "Ring middleware: when `(max-bytes-fn)` returns a number, a request body
  over that many bytes gets 413 before anything reads it, whether or not it
  declares a Content-Length. Otherwise the body is buffered, and its size
  put on the request as `:body-bytes`. Multipart bodies are left to the
  multipart store, which can cap them itself (see [[capped-store]]). When
  `(max-bytes-fn)` is nil, requests pass through untouched."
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
                              :body-bytes (alength bs)))
              too-large)))))))

;;; Uploads

(defn capped-store
  "A ring multipart `:store` that writes each upload to a temp file only its
  owner can read (0600), in the directory `(dir-fn)` returns. An upload over
  `(max-bytes-fn)` bytes is deleted and comes back as
  `{:filename .. :too-large? true}`. Ring's default store instead keeps
  every upload, whatever its size, in a file anyone on the host can read."
  [dir-fn max-bytes-fn]
  (fn [{:keys [filename content-type ^InputStream stream]}]
    (let [^File f (private-temp-file! (dir-fn) "upload-" ".tmp")
          ok?     (with-open [out (Files/newOutputStream (.toPath f) (make-array OpenOption 0))]
                    (copy-at-most! stream out (max-bytes-fn)))]
      (if ok?
        {:filename filename :content-type content-type :tempfile f :size (.length f)}
        (do (.delete f)
            {:filename filename :too-large? true})))))
