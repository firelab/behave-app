(ns jwt.interface
  (:require [jwt.core    :as c]
            [jwt.service :as service]))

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

;;; Service tokens

(def ^{:doc "The longest lifetime a service token may have, in seconds."}
  service-max-ttl-secs service/max-ttl-secs)

(def ^{:arglists '([claims signing-key kid])
       :doc      "A service token with `claims` (`:iss`, `:aud`, `:sub` and
            `:scope`), signed with `signing-key` and naming it as `kid`. It
            has `typ` `service` and expires in 60 seconds."}
  sign-service service/sign)

(def ^{:arglists '([token verifying-keys {:keys [iss aud scope]}])
       :doc      "The claims of `token` when it is a service token from `iss` for
            `aud` with scope `scope`, a lifetime of at most 60 seconds, and
            a signature by the key its `kid` names in `verifying-keys` (a
            map of kid to public key). Returns nil otherwise."}
  verify-service service/verify)

(def ^{:arglists '([request])
       :doc      "The token in ring `request`'s `Authorization: Bearer` header, or
            nil."}
  bearer-token service/bearer-token)

(def ^{:arglists '([s])
       :doc      "`{\"kid\" \"path\"}` from `\"kid=path,kid=path\"`, the form an
            environment variable gives a set of key files in."}
  parse-kid-paths service/parse-kid-paths)
