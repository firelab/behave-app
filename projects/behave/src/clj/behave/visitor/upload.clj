(ns behave.visitor.upload
  "Uploads in per-visitor mode. Ring's default multipart store writes every
  upload, whatever its size, to a temp file anyone on the host can read.
  [[capped-store]] instead writes each upload owner-only (0600) under
  `<data-dir>/tmp` and stops at the size cap, so an oversized upload is
  never kept."
  (:require [behave.visitor.storage :as vs])
  (:import [java.io File InputStream OutputStream]
           [java.nio.file Files]))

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

(defn capped-store
  "A ring multipart `:store` that writes each upload to a private temp file
  in [[vs/temp-dir]] of `(data-dir-fn)`. An upload over `(max-bytes-fn)`
  bytes is deleted and comes back as `{:filename .. :too-large? true}`."
  [data-dir-fn max-bytes-fn]
  (fn [{:keys [filename content-type ^InputStream stream]}]
    (let [f  (vs/private-temp-file! (vs/ensure-temp-dir! (data-dir-fn)) "upload-" ".bp7")
          ok (with-open [out (Files/newOutputStream (.toPath ^File f) (make-array java.nio.file.OpenOption 0))]
               (copy-at-most! stream out (max-bytes-fn)))]
      (if ok
        {:filename filename :content-type content-type :tempfile f :size (.length f)}
        (do (.delete f)
            {:filename filename :too-large? true})))))
