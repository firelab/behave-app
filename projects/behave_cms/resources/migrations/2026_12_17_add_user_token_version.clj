(ns migrations.2026-12-17-add-user-token-version
  (:require [datomic.api :as d]))

;; ===========================================================================================================
;; Overview
;; ===========================================================================================================

;; Login now uses JWTs plus an emailed code. Every session token carries the user's
;; `:user/token-version`, and logout or a password reset bumps it to revoke the user's
;; tokens. The new attributes (in behave.schema.user) are installed by `migrate!` at
;; startup; this migration gives every existing user a starting version of 0.

;; ===========================================================================================================
;; Payload
;; ===========================================================================================================

(defn payload-fn [db]
  (->> (d/q '[:find [?e ...]
              :where
              [?e :user/email]
              (not [?e :user/token-version])]
            db)
       (mapv (fn [e] {:db/id e :user/token-version 0}))))

;; ===========================================================================================================
;; Manual REPL usage
;; ===========================================================================================================

(comment
  (require '[behave-cms.server :as cms])
  (cms/init-db!)

  (def conn (behave-cms.store/default-conn))

  (try (def tx-data @(d/transact conn (payload-fn (d/db conn))))
       (catch Exception e (str "caught exception: " (.getMessage e)))))

;; ===========================================================================================================
;; Rollback.
;; ===========================================================================================================

(comment
  (schema-migrate.interface/rollback-tx! conn tx-data))
