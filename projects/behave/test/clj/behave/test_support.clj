(ns behave.test-support
  "Fixtures for Behave's server tests: throwaway Ed25519 keys and temp files."
  (:require [config.interface :refer [load-config]]
            [jwt.interface    :as jwt])
  (:import [java.io File]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.security KeyPair KeyPairGenerator]
           [java.util Base64]))

(defn temp-file
  "The path of a new temp file holding `content`."
  [suffix content]
  (let [f (File/createTempFile "behave-test" suffix)]
    (.deleteOnExit f)
    (spit f content)
    (str f)))

;; `behave.handlers` reads the config when it loads, and a checkout has no
;; config.edn, so namespaces that need it require this one first.
(load-config (temp-file ".edn" (pr-str {:server {:mode "prod"} :client {:jar-local? false}})))

(defn temp-dir
  "A new, empty temp directory."
  ^File []
  (.toFile (Files/createTempDirectory "behave-test" (make-array FileAttribute 0))))

(defn- pem [label ^bytes der]
  (str "-----BEGIN " label "-----\n"
       (.encodeToString (Base64/getMimeEncoder) der)
       "\n-----END " label "-----\n"))

(defn key-pair
  "A fresh Ed25519 pair as PEM file paths: `{:private path :public path}`."
  []
  (let [^KeyPair kp (.generateKeyPair (KeyPairGenerator/getInstance "Ed25519"))]
    {:private (temp-file ".pem" (pem "PRIVATE KEY" (.getEncoded (.getPrivate kp))))
     :public  (temp-file ".pem" (pem "PUBLIC KEY" (.getEncoded (.getPublic kp))))}))

(defn publish-token
  "A token like the CMS's Publish button sends, signed with `pair`'s private
  key under `kid`."
  [pair kid & {:as overrides}]
  (jwt/sign (merge {:iss "cms" :aud "behave" :sub "editor@example.com" :typ "service" :scope "vms:sync"}
                   overrides)
            (jwt/private-key (:private pair))
            60
            kid))
