(ns behave-cms.auth.recovery
  "Recovery codes: ten single-use codes a user can sign in with when their
  authenticator app is lost.

  A code is ten characters from a 32-symbol alphabet with no look-alikes
  (no 0, O, 1 or I), so it is about 50 bits. Only a peppered hash is stored,
  the same scheme as emailed codes (see [[otp/code-hash]]). Using a code
  is a compare-and-swap, so a code signs in once even under a race."
  (:require [behave-cms.auth.store  :as store]
            [behave-cms.auth.tokens :as tokens]
            [clojure.string         :as str]
            [datomic.api            :as d]
            [otp.interface          :as otp])
  (:import [java.security SecureRandom]
           [java.util Date]))

(def count-per-user
  "How many codes a user gets each time a set is issued."
  10)

(def ^:private alphabet "ABCDEFGHJKLMNPQRSTUVWXYZ23456789")

(def ^:private code-length
  "Characters in a code, not counting the dash in its display form."
  10)

(defonce ^:private ^SecureRandom rng (SecureRandom.))

(defn- normalise
  "`input` as a code is compared: upper case, with spaces and dashes removed."
  [input]
  (-> (str input) (str/upper-case) (str/replace #"[\s-]" "")))

(defn- display
  "`code` in two halves, for reading out: ABCDE-FGHIJ."
  [code]
  (str (subs code 0 5) "-" (subs code 5)))

(defn new-codes
  "`count-per-user` fresh plaintext codes, from `SecureRandom`, for display once."
  []
  (vec (for [_ (range count-per-user)]
         (display (apply str (repeatedly code-length
                                         #(nth alphabet (.nextInt rng (count alphabet)))))))))

(defn hashes
  "The stored form of each code in `codes`: `salt:mac` with the server pepper."
  [codes]
  (let [pepper (tokens/otp-pepper)]
    (mapv #(otp/code-hash pepper (normalise %)) codes)))

(defn issue!
  "Replaces `user`'s recovery codes with a new set. Returns the plaintext
  codes, which are shown once and never stored."
  [conn user]
  (let [codes (new-codes)]
    (store/replace-recovery-codes! conn user (hashes codes))
    codes))

(defn left
  "How many unused recovery codes `user` has, as seen in `db`."
  [db user]
  (count (store/recovery-codes db user)))

(defn use!
  "True when `input` is one of `user`'s unused recovery codes, and that code
  is now marked used. Other users' codes never match."
  [conn user input]
  (let [code (normalise input)
        db   (d/db conn)]
    (boolean
     (when (= code-length (count code))
       (let [pepper (tokens/otp-pepper)
             match  (first (filter #(otp/code-matches? pepper (:recovery-code/hash %) code)
                                   (store/recovery-codes db user)))]
         (and match
              (store/consume-recovery-code! conn (:db/id match) (Date.))))))))
