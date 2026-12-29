(ns jwt.interface
  (:require [jwt.core :as c]))

(def ^{:arglists '([path])
       :doc      "Reads an Ed25519 private key from the PEM file at `path`."}
  private-key c/private-key)

(def ^{:arglists '([path])
       :doc      "Reads an Ed25519 public key from the PEM file at `path`."}
  public-key c/public-key)

(def ^{:arglists '([claims signing-key ttl-secs] [claims signing-key ttl-secs kid])
       :doc      "Signs `claims` with `signing-key` as an EdDSA JWT that expires in
            `ttl-secs`. Adds `iat` and `exp`, and a random `jti` unless
            `claims` has one. With `kid`, puts it in the header."}
  sign c/sign)

(def ^{:arglists '([token verifying-keys {:keys [iss aud typ]}])
       :doc      "Returns the claims of `token` when it is an EdDSA JWT whose `iss`,
            `aud` and `typ` match, that has not expired, and that was signed by
            `verifying-keys`: one public key, or a map of kid to public key
            (the header must then name a known `kid`). Returns nil otherwise,
            including for `alg` `none` and `HS*`."}
  verify c/verify)
