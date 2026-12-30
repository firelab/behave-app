(ns totp.interface
  "Time-based one-time passwords for authenticator apps (RFC 6238), with
  base32 secrets and `otpauth://` URIs."
  (:require [totp.core :as c]))

(def ^{:doc "Length of one time step, in seconds."}
  step-secs c/step-secs)

(def ^{:doc "Digits in a code."}
  digits c/digits)

(def ^{:arglists '([key-bytes counter n])
       :doc      "The `n`-digit HOTP value (RFC 4226) for `key-bytes` and `counter`."}
  hotp c/hotp)

(def ^{:arglists '([key-bytes step])
       :doc      "The 6-digit code for `key-bytes` at time `step`."}
  code c/code)

(def ^{:arglists '([now-secs])
       :doc      "The time step that `now-secs` (seconds since the epoch) falls in."}
  current-step c/current-step)

(def ^{:arglists '([key-bytes now-secs last-step input])
       :doc      "Checks `input` (a 6-digit code) against `key-bytes` at `now-secs`.
            `last-step` is the last step accepted for this user, or nil.
            Returns `[:ok step]`, `:replay` when the matching step is not
            after `last-step`, or `:wrong`. Never throws on bad input."}
  check c/check)

(def ^{:arglists '([])
       :doc      "A fresh random secret of 32 bytes, from `SecureRandom`."}
  new-secret c/new-secret)

(def ^{:arglists '([bs])
       :doc      "`bs` as RFC 4648 base32, upper case and without padding."}
  base32-encode c/base32-encode)

(def ^{:arglists '([s])
       :doc      "The bytes of the base32 string `s`, or nil when it has a character
            outside base32. Case, spaces, dashes and padding are ignored."}
  base32-decode c/base32-decode)

(def ^{:arglists '([secret])
       :doc      "`secret` (base32 text) in groups of four, for reading out by hand."}
  secret-groups c/secret-groups)

(def ^{:arglists '([issuer label secret-bytes])
       :doc      "The `otpauth://totp/` URI an authenticator app reads from a QR
            code, for `secret-bytes` under `issuer` and `label`."}
  otpauth-uri c/otpauth-uri)
