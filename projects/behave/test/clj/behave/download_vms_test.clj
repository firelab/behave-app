(ns behave.download-vms-test
  (:require [behave.download-vms  :as vms]
            [behave.test-support  :as ts]
            [behave.views         :as views]
            [clj-http.client      :as client]
            [clojure.java.io      :as io]
            [clojure.string       :as str]
            [clojure.test         :refer [deftest is testing use-fixtures]]
            [file-utils.interface :as file-utils]
            [jwt.interface        :as jwt])
  (:import [java.io ByteArrayOutputStream File]
           [java.net ConnectException]
           [java.util.zip ZipEntry ZipOutputStream]))

(def ^:private build-keys (ts/key-pair))

(def ^:private signer {:key-path (:private build-keys) :key-id "behave-build-1"})

(def ^:private ^:dynamic *public* nil)

(def ^:private version-resets (atom 0))

(defn- layout-file ^File [] (io/file *public* "layout.msgpack"))

(defn- image-file ^File [file-name] (io/file *public* "files" file-name))

(use-fixtures :each
  (fn [f]
    (binding [*public* (ts/temp-dir)]
      (spit (layout-file) "old layout")
      (io/make-parents (image-file "old.png"))
      (spit (image-file "old.png") "old image")
      (reset! version-resets 0)
      (with-redefs [file-utils/resource-file (fn [_] *public*)
                    views/reset-vms-version! #(swap! version-resets inc)]
        (f)))))

(defn- zip-bytes [entries]
  (let [out (ByteArrayOutputStream.)]
    (with-open [zip (ZipOutputStream. out)]
      (doseq [[entry-name content] entries]
        (.putNextEntry zip (ZipEntry. ^String entry-name))
        (.write zip (.getBytes ^String content))
        (.closeEntry zip)))
    (.toByteArray out)))

(defn- answering
  "Runs `f` with the CMS replaced by `respond`, a function of the request's
  URL and options. Returns the requests made."
  [respond f]
  (let [requests (atom [])]
    (with-redefs [client/get (fn [url opts]
                               (swap! requests conj {:url url :opts opts})
                               (respond url opts))]
      (f))
    @requests))

(defn- failure-message [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-message e))))

(defn- public-files []
  (set (map #(.getName ^File %) (.listFiles ^File *public*))))

(deftest signer-test
  (testing "from the options"
    (is (= signer (vms/config->signer (assoc signer :url "http://cms.test")))))
  (testing "blank values count as missing"
    (with-redefs [vms/env-signer (constantly {:key-path nil :key-id nil})]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No key to sign"
                            (vms/config->signer {:key-path "" :key-id ""})))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"BEHAVE_JWT_PRIVATE_KEY_PATH"
                            (vms/config->signer {:key-id "behave-build-1"})))))
  (testing "from the environment, when the options have none"
    (with-redefs [vms/env-signer (constantly {:key-path "/run/key.pem" :key-id "behave-build-1"})]
      (is (= {:key-path "/run/key.pem" :key-id "behave-build-1"} (vms/config->signer {})))
      (is (= signer (vms/config->signer signer)) "the options win"))))

(deftest layout-download-test
  (let [requests           (answering (constantly {:status 200 :body (.getBytes "new layout")})
                                      #(vms/export-from-vms signer "http://cms.test"))
        {:keys [url opts]} (first requests)]
    (is (= "new layout" (slurp (layout-file))))
    (is (= 1 @version-resets))
    (is (= #{"layout.msgpack" "files"} (public-files)) "no temp file is left")
    (is (= "http://cms.test/sync" url) "the key is not in the URL")
    (testing "the request carries a service token signed with the key"
      (let [[_ token] (re-matches #"Bearer (\S+)" (get-in opts [:headers "Authorization"]))
            claims    (jwt/verify-service token
                                          {"behave-build-1" (jwt/public-key (:public build-keys))}
                                          {:iss "behave" :aud "cms" :scope "vms:export"})]
        (is (= "behave" (:sub claims)))
        (is (= 60 (- (:exp claims) (:iat claims))))))))

(deftest images-download-test
  (answering (constantly {:status 200 :body (zip-bytes {"new.png" "new image" "sub/deep.png" "deep"})})
             #(vms/export-images-from-vms signer "http://cms.test"))
  (is (= "new image" (slurp (image-file "new.png"))))
  (is (= "deep" (slurp (image-file "sub/deep.png"))))
  (is (not (.exists (image-file "old.png"))) "the old images are replaced")
  (is (= #{"layout.msgpack" "files"} (public-files)) "no archive or temp directory is left"))

(deftest failures-keep-the-files-on-disk-test
  (doseq [[label respond pattern]
          [["the CMS refuses the key" (constantly {:status 401 :body (.getBytes "no")}) #"refused the key \"behave-build-1\""]
           ["the CMS fails" (constantly {:status 500 :body (.getBytes "oops")}) #"answered HTTP 500"]
           ["the CMS sends nothing" (constantly {:status 200 :body (byte-array 0)}) #"sent nothing"]
           ["the CMS is down" (fn [& _] (throw (ConnectException. "Connection refused"))) #"Could not reach the CMS at http://cms.test"]]]
    (testing label
      (doseq [download! [vms/export-from-vms vms/export-images-from-vms]]
        (let [message (failure-message #(answering respond (fn [] (download! signer "http://cms.test"))))]
          (is (some? message) "the download throws")
          (is (re-find pattern (str message)))))
      (is (= "old layout" (slurp (layout-file))))
      (is (= "old image" (slurp (image-file "old.png"))))
      (is (= #{"layout.msgpack" "files"} (public-files)))))
  (is (zero? @version-resets)))

(deftest a-bad-image-archive-keeps-the-old-images-test
  (is (re-find #"did not send a zip archive"
               (str (failure-message
                     #(answering (constantly {:status 200 :body (.getBytes "<html>not a zip</html>")})
                                 (fn [] (vms/export-images-from-vms signer "http://cms.test")))))))
  (is (= "old image" (slurp (image-file "old.png"))))
  (is (= #{"layout.msgpack" "files"} (public-files))))

(deftest a-cms-with-no-images-test
  (answering (constantly {:status 200 :body (zip-bytes {})})
             #(vms/export-images-from-vms signer "http://cms.test"))
  (is (empty? (.list (io/file *public* "files"))))
  (is (= #{"layout.msgpack" "files"} (public-files))))

(deftest no-request-without-a-key-or-an-address-test
  (let [requests (atom nil)]
    (testing "a key file that is not a key"
      (let [message (failure-message
                     #(reset! requests (answering (constantly {:status 200 :body (.getBytes "x")})
                                                  (fn [] (vms/export-from-vms (assoc signer :key-path (ts/temp-file ".pem" "not a key"))
                                                                              "http://cms.test")))))]
        (is (re-find #"Could not read the signing key" (str message)))
        (is (not (str/includes? (str message) "not a key")) "the file's content is not quoted")))
    (testing "no CMS address"
      (is (re-find #"No CMS address"
                   (str (failure-message
                         #(reset! requests (answering (constantly {:status 200 :body (.getBytes "x")})
                                                      (fn [] (vms/export-from-vms signer nil)))))))))
    (is (nil? @requests))
    (is (= "old layout" (slurp (layout-file))))))

(deftest the-build-stops-when-the-download-fails-test
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"refused the key"
                        (answering (constantly {:status 401 :body (.getBytes "no")})
                                   #(vms/exec-export-from-vms (assoc signer :url "http://cms.test")))))
  (testing "a URL given without quotes is read as a symbol"
    (answering (constantly {:status 200 :body (.getBytes "built layout")})
               #(vms/exec-export-from-vms (assoc signer :url (symbol "http://cms.test"))))
    (is (= "built layout" (slurp (layout-file))))))
