(ns behave.schema.user
  (:require [behave.schema.utils :refer [uuid-string?]]
            [clojure.spec.alpha :as s]))

;;; Validation Fns

(defn email? [s]
  (re-find #"(?i)[A-Z0-9._%+-]+@[A-Z0-9.-]+\.[A-Z]{2,6}$" s))

(defn contains-num? [s]
  (re-find #"[0-9]" s))

(defn contains-special-char? [s]
  (re-find #"[!@#$%^&*?]" s))

;;; Spec

(s/def :user/uuid       uuid-string?)
(s/def :user/first-name string?)
(s/def :user/last-name  string?)
(s/def :user/email      (s/and string? email?))
(s/def :user/password   (s/and string?
                               #(< 8 (count %))
                               contains-num?
                               contains-special-char?))

(s/def :behave/user (s/keys :req [:user/uuid
                                  :user/first-name
                                  :user/last-name
                                  :user/email
                                  :user/password]))

;;; Schema

(def schema

  [{:db/ident       :user/uuid
    :db/doc         "User's UUID."
    :db/valueType   :db.type/string
    :db/unique      :db.unique/identity
    :db/cardinality :db.cardinality/one}

   {:db/ident       :user/name
    :db/doc         "User's name."
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one}

   {:db/ident       :user/email
    :db/doc         "User's email address."
    :db/valueType   :db.type/string
    :db/unique      :db.unique/identity
    :db/cardinality :db.cardinality/one}

   {:db/ident       :user/password
    :db/doc         "Hash of the user's password: an Argon2id PHC string, the only form accepted."
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one}

   {:db/ident       :user/reset-key
    :db/doc         "SHA-256 (hex) of the user's current password-reset or invitation key."
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one}

   {:db/ident       :user/reset-key-expires-at
    :db/doc         "When the user's reset key stops working."
    :db/valueType   :db.type/instant
    :db/cardinality :db.cardinality/one}

   {:db/ident       :user/verified?
    :db/doc         "User's verified status"
    :db/valueType   :db.type/boolean
    :db/cardinality :db.cardinality/one}

   {:db/ident       :user/super-admin?
    :db/doc         "User's super admin status"
    :db/valueType   :db.type/boolean
    :db/cardinality :db.cardinality/one}

   ;; Email changes

   {:db/ident       :user/pending-email
    :db/doc         "The address the user asked to change to; it takes effect once confirmed."
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one}

   {:db/ident       :user/email-change-hash
    :db/doc         "SHA-256 hash of the key in the link sent to the pending email."
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one}

   {:db/ident       :user/email-change-expires-at
    :db/doc         "When the pending email change's link stops working."
    :db/valueType   :db.type/instant
    :db/cardinality :db.cardinality/one}

   ;; Login codes and sessions

   {:db/ident       :user/otp-hash
    :db/doc         "Salted SHA-256 hash of the user's current emailed login code."
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one}

   {:db/ident       :user/otp-expires-at
    :db/doc         "When the user's current login code expires."
    :db/valueType   :db.type/instant
    :db/cardinality :db.cardinality/one}

   {:db/ident       :user/otp-attempts
    :db/doc         "Number of attempts made against the user's current login code."
    :db/valueType   :db.type/long
    :db/cardinality :db.cardinality/one}

   {:db/ident       :user/token-version
    :db/doc         "Version stamped into the user's session tokens. Bumping it revokes them all."
    :db/valueType   :db.type/long
    :db/cardinality :db.cardinality/one}

   ;; Passkeys (WebAuthn credentials). Additive only: an older CMS ignores these attributes.

   {:db/ident       :passkey/credential-id
    :db/doc         "The WebAuthn credential ID, base64url, as the authenticator reported it."
    :db/valueType   :db.type/string
    :db/unique      :db.unique/identity
    :db/cardinality :db.cardinality/one}

   {:db/ident       :passkey/user
    :db/doc         "The user the passkey signs in."
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one}

   {:db/ident       :passkey/public-key-cose
    :db/doc         "The credential's public key, COSE-encoded."
    :db/valueType   :db.type/bytes
    :db/cardinality :db.cardinality/one}

   {:db/ident       :passkey/sign-count
    :db/doc         "The last signature counter the authenticator reported."
    :db/valueType   :db.type/long
    :db/cardinality :db.cardinality/one}

   {:db/ident       :passkey/name
    :db/doc         "A label the user gave the passkey, such as \"Work laptop\"."
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one}

   {:db/ident       :passkey/created-at
    :db/doc         "When the passkey was registered."
    :db/valueType   :db.type/instant
    :db/cardinality :db.cardinality/one}

   {:db/ident       :passkey/last-used-at
    :db/doc         "When the passkey last signed the user in."
    :db/valueType   :db.type/instant
    :db/cardinality :db.cardinality/one}

   ;; Authenticator app (TOTP) and recovery codes. Additive only: an older CMS
   ;; ignores these attributes. Secrets are AES-256-GCM ciphertext (auth/crypto).

   {:db/ident       :user/totp-secret
    :db/doc         "Encrypted TOTP secret of the user's confirmed authenticator app. Ciphertext."
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one}

   {:db/ident       :user/totp-pending-secret
    :db/doc         "Encrypted TOTP secret being enrolled, before its first code is confirmed. Ciphertext."
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one}

   {:db/ident       :user/totp-pending-at
    :db/doc         "When the pending TOTP secret was issued. It expires after ten minutes."
    :db/valueType   :db.type/instant
    :db/cardinality :db.cardinality/one}

   {:db/ident       :user/totp-enrolled-at
    :db/doc         "When the user's authenticator app was confirmed."
    :db/valueType   :db.type/instant
    :db/cardinality :db.cardinality/one}

   {:db/ident       :user/totp-last-step
    :db/doc         "The last TOTP time step accepted for the user. Blocks replay of a code."
    :db/valueType   :db.type/long
    :db/cardinality :db.cardinality/one}

   {:db/ident       :recovery-code/user
    :db/doc         "The user a recovery code signs in."
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one}

   {:db/ident       :recovery-code/hash
    :db/doc         "Peppered HMAC of a recovery code, as salt:mac. Not the code."
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one}

   {:db/ident       :recovery-code/used-at
    :db/doc         "When the recovery code was used. Nil while it is unused."
    :db/valueType   :db.type/instant
    :db/cardinality :db.cardinality/one}

   ;; Trusted devices

   {:db/ident       :trusted-device/uuid
    :db/doc         "ID of a device the user chose to trust (the device token's jti)."
    :db/valueType   :db.type/string
    :db/unique      :db.unique/identity
    :db/cardinality :db.cardinality/one}

   {:db/ident       :trusted-device/user
    :db/doc         "The user who trusts this device."
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one}

   {:db/ident       :trusted-device/expires-at
    :db/doc         "When the device stops being trusted."
    :db/valueType   :db.type/instant
    :db/cardinality :db.cardinality/one}])

;;; Testing

(comment
  (s/valid? :behave/user {:user/uuid       (str (random-uuid))
                          :user/first-name "Smokey"
                          :user/last-name  "Bear"
                          :user/email      "smokey@sig-gis.com"
                          :user/password   "burnbabyburn9!"}))
