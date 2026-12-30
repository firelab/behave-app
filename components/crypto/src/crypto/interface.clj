(ns crypto.interface
  "AES-256-GCM sealing of secrets, with key ids so keys can rotate."
  (:require [crypto.core :as c]))

(def ^{:arglists '([[kid k] plaintext])
       :doc      "Seals `plaintext` (a string) under `[kid k]`, where `k` is a 32-byte
            key. Returns `v1:<kid>:<iv-hex>:<ct-and-tag-hex>`, with a fresh
            random IV each call."}
  encrypt c/encrypt)

(def ^{:arglists '([keyring ciphertext])
       :doc      "The plaintext of `ciphertext`, or nil. `keyring` maps key ids to
            32-byte keys. Returns nil, and logs the key id, when the id is
            unknown, the format is wrong, or the data was altered."}
  decrypt c/decrypt)

(def ^{:arglists '([path])
       :doc      "The 32-byte key in the file at `path`, which holds it
            base64-encoded. Throws when the file is not base64 or the key is
            not 32 bytes."}
  read-key c/read-key)
