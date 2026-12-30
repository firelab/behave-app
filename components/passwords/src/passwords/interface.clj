(ns passwords.interface
  "Argon2id password hashing, as PHC strings, and the password length rules."
  (:require [passwords.core :as c]))

(def ^{:doc "Fewest characters a new password may have."}
  min-length c/min-length)

(def ^{:doc "Most characters a new password may have."}
  max-length c/max-length)

(def ^{:arglists '([password])
       :doc      "Returns an Argon2id PHC string for `password`, with a fresh
            16-byte salt."}
  hash-password c/hash-password)

(def ^{:arglists '([password stored])
       :doc      "True when `password` matches `stored`, an Argon2id PHC string.
            Anything else never matches, and takes as long to check."}
  valid? c/valid?)

(def ^{:arglists '([stored])
       :doc      "True when `stored` was made with other Argon2id settings than the
            current ones, so it should be replaced at the next login."}
  rehash? c/rehash?)

(def ^{:arglists '([password])
       :doc      "Returns why `password` can't be used as a new password, or nil."}
  problem c/problem)
