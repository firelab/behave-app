(ns behave.visitor.test-support
  "Keys, directories and config for the per-visitor tests."
  (:import [java.io File]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.security KeyPair KeyPairGenerator]
           [java.util Base64]))

(defn temp-dir
  "A new temp directory's path."
  [prefix]
  (str (Files/createTempDirectory prefix (make-array FileAttribute 0))))

(defn- temp-file [suffix content]
  (let [f (File/createTempFile "visitor-test" suffix)]
    (.deleteOnExit f)
    (spit f content)
    (str f)))

(defn- pem [label ^bytes der]
  (str "-----BEGIN " label "-----\n"
       (.encodeToString (Base64/getMimeEncoder) der)
       "\n-----END " label "-----\n"))

(defn key-files
  "A fresh Ed25519 pair as PEM files: `{:private-key path :public-key path}`."
  []
  (let [^KeyPair kp (.generateKeyPair (KeyPairGenerator/getInstance "Ed25519"))]
    {:private-key (temp-file ".pem" (pem "PRIVATE KEY" (.getEncoded (.getPrivate kp))))
     :public-key  (temp-file ".pem" (pem "PUBLIC KEY" (.getEncoded (.getPublic kp))))}))

(defn worksheets-config
  "A valid per-visitor `:worksheets` config with a fresh data dir and key,
  merged with `overrides`."
  [& {:as overrides}]
  (merge {:per-visitor? true
          :data-dir     (temp-dir "visitor-data")
          :visitor-key  (assoc (key-files) :key-id "behave-visitor-test")
          ;; Independent of this machine's free space; the disk guard test sets its own.
          :min-free-mb  0}
         overrides))
