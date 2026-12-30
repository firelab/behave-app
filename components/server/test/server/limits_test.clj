(ns server.limits-test
  (:require [clojure.test         :refer [deftest is testing]]
            [file-utils.interface :refer [posix-mode]]
            [server.interface     :refer [capped-store wrap-body-limit]])
  (:import [java.io ByteArrayInputStream File]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- stream [^String s]
  (ByteArrayInputStream. (.getBytes s "UTF-8")))

(deftest body-limit-test
  (let [seen    (atom nil)
        handler (wrap-body-limit (fn [req] (reset! seen req) {:status 200}) (constantly 10))
        req     (fn [s & {:as headers}]
                  {:request-method :post
                   :headers        (or headers {})
                   :body           (stream s)})]
    (is (= 200 (:status (handler (req "0123456789")))))
    (is (= 10 (:body-bytes @seen)))
    (is (= "0123456789" (slurp (:body @seen))) "the handler still gets the body")
    (is (= 413 (:status (handler (req "0123456789a")))) "no Content-Length (chunked or beacon)")
    (is (= 413 (:status (handler (req "x" "content-length" "11")))) "declared too large")
    (testing "multipart bodies are left to the multipart store"
      (is (= 200 (:status (handler (req "0123456789abcdef" "content-type" "multipart/form-data; boundary=x"))))))
    (testing "no limit: untouched"
      (let [unlimited (wrap-body-limit (fn [r] {:status 200 :n (:body-bytes r)}) (constantly nil))]
        (is (nil? (:n (unlimited (req "0123456789abcdef")))))))))

(deftest capped-store-test
  (let [dir   (.toFile (Files/createTempDirectory "capped-store-test" (make-array FileAttribute 0)))
        store (capped-store (constantly dir) (constantly 10))
        part  (fn [s] {:filename "a.bin" :content-type "application/octet-stream" :stream (stream s)})]
    (testing "an upload under the cap is kept in an owner-only file"
      (let [{:keys [filename size ^File tempfile]} (store (part "0123456789"))]
        (is (= "a.bin" filename))
        (is (= 10 size))
        (is (= "0123456789" (slurp tempfile)))
        (is (= dir (.getParentFile tempfile)))
        (is (= "rw-------" (posix-mode tempfile)))
        (.delete tempfile)))
    (testing "an upload over the cap is deleted"
      (is (= {:filename "a.bin" :too-large? true} (store (part "0123456789a"))))
      (is (empty? (.listFiles dir))))))
