#!/usr/bin/env bash
# Signs a CMS super-admin in while no email is set up: prints what the CMS
# would have emailed.
# Usage (on the VM):
#   sudo scripts/admin-sign-in.sh password EMAIL   a set-password link, for an hour
#   sudo scripts/admin-sign-in.sh code EMAIL       a sign-in code, for 10 minutes
#
# Ask for the code after entering the password, on the page that wants it.
# Once an authenticator app is set up, its codes are the only ones accepted,
# and "code" refuses. For the very first super-admin, see create-admin.sh.
#
# Whoever runs this can take over the account, but they are already root on
# the CMS's server. Don't run it where the output is recorded.
set -euo pipefail
usage="usage: sudo $0 password|code EMAIL"
(( $# == 2 )) && [[ $1 == password || $1 == code ]] || { echo "$usage" >&2; exit 2; }
[[ $(id -u) == 0 ]] || { echo "run with sudo" >&2; exit 1; }

live=$(basename "$(readlink /etc/nginx/behave/active.conf)" .conf)
cms=$(docker ps -q --filter "label=com.docker.compose.project=behave-$live" \
                   --filter "label=com.docker.compose.service=behave-cms")
[[ -n $cms ]] || { echo "no CMS is running for $live; deploy first" >&2; exit 1; }

# A second JVM next to the CMS's own, with its config, so keep its heap small.
exec docker exec -i -e JAVA_TOOL_OPTIONS=-Xmx384m "$cms" java \
  -cp /tmp/app-config:/app/resources:/app/app.jar clojure.main - "$@" 2> >(grep -vE '^(Picked up|WARNING|SLF4J)' >&2) <<'CLJ'
(ns admin-sign-in
  (:require [behave-cms.authentication :as authentication]
            [behave-cms.auth.otp       :as otp]
            [behave-cms.auth.store     :as auth-store]
            [behave-cms.auth.tokens    :as tokens]
            [behave-cms.store          :as store]
            [clojure.java.io           :as io]
            [config.interface          :refer [get-config load-config]]
            [datomic.api               :as d]))

(defn- set-password-link! [conn {:keys [db/id user/email]}]
  (let [k (#'authentication/new-reset-key)]
    @(d/transact conn [{:db/id                     id
                        :user/reset-key            (#'authentication/key-hash k)
                        :user/reset-key-expires-at (#'authentication/expires-in 3600000)}])
    (str "Set the password within an hour at:\n" (#'authentication/set-password-url email k))))

(defn- sign-in-code! [conn user]
  (let [code (otp/new-code)]
    (auth-store/save-code! conn user (otp/code-hash (tokens/otp-pepper) code) (java.util.Date.))
    (str "Sign-in code, for 10 minutes: " code)))

(let [[mode email] *command-line-args*
      _            (load-config (io/resource "config.edn"))
      _            (store/connect! (get-config :database))
      conn         (authentication/default-conn)
      user         (auth-store/user-by-email (d/db conn) email)
      problem      (cond
                     (not (:user/super-admin? user))
                     (str email " is not a super-admin here.")
                     (and (= "code" mode) (auth-store/totp-enrolled? user))
                     (str email " has an authenticator app: use its code, or a recovery code."))]
  (if problem
    (binding [*out* *err*] (println "admin-sign-in:" problem))
    (println (if (= "code" mode) (sign-in-code! conn user) (set-password-link! conn user))))
  (flush)
  (System/exit (if problem 1 0)))
CLJ
