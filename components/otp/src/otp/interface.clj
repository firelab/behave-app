(ns otp.interface
  "One-time login codes: random 6-digit codes, stored only as a peppered,
  salted HMAC."
  (:require [otp.core :as c]))

(def ^{:doc "How long a code stays valid, in seconds."}
  ttl-secs c/ttl-secs)

(def ^{:doc "How many guesses a single code allows."}
  max-attempts c/max-attempts)

(def ^{:doc "The minimum time between two codes for the same user, in seconds."}
  resend-cooldown-secs c/resend-cooldown-secs)

(def ^{:arglists '([])
       :doc      "Returns a random 6-digit code, drawn from `SecureRandom`."}
  new-code c/new-code)

(def ^{:arglists '([pepper code])
       :doc      "Returns `salt:mac` (hex) for `code` under the secret `pepper`
            (bytes), with a fresh random 16-byte salt."}
  code-hash c/code-hash)

(def ^{:arglists '([pepper stored-hash code])
       :doc      "True when `code` under `pepper` gives `stored-hash`. Compares in
            constant time."}
  code-matches? c/code-matches?)

(def ^{:arglists '([now])
       :doc      "When a code issued at `now` (a `Date`) expires."}
  expires-at c/expires-at)

(def ^{:arglists '([pepper {:keys [hash expires-at attempts]} code now])
       :doc      "The outcome of trying `code` at `now` against a stored code under
            `pepper`: `:ok`, `:wrong`, `:expired`, `:locked` (no attempts
            left) or `:missing`."}
  check c/check)

(def ^{:arglists '([{:keys [hash expires-at]} now])
       :doc      "True when there is no stored code, or it is older than the
            cooldown."}
  resend-allowed? c/resend-allowed?)

(def ^{:arglists '([path])
       :doc      "The pepper (bytes) in the file at `path`, trimmed. Throws when it
            is shorter than 32 bytes."}
  read-pepper c/read-pepper)
