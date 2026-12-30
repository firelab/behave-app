(ns migrations.2026-07-01-rename-mortality-region-to-gacc
  (:require [datomic.api              :as d]
            [schema-migrate.interface :as sm]))

;; ===========================================================================================================
;; Overview
;; ===========================================================================================================

;; SIGMortality's region API was renamed in the C++ source: `Region` became `GACCRegion` in function names, and
;; the `RegionCode` enum type became `GACC`. `behave.lib.mortality` already uses the new names. The solver looks
;; a function up by the name stored in the VMS, so with the old `setRegion` it finds nothing and solving a
;; mortality worksheet that includes a region throws an error.
;;
;; This migration renames the existing entities in place. They keep their `:bp/uuid`, so every group variable
;; stays linked. It looks for the old names, so it changes nothing where the rename was already done by hand.
;;
;; Afterwards, export layout.msgpack again so the Behave app picks up the new names.

;; ===========================================================================================================
;; Payload
;; ===========================================================================================================

(def ^:private class-name "SIGMortality")

(def ^:private fn-renames
  {"setRegion"                                      "setGACCRegion"
   "getRegion"                                      "getGACCRegion"
   "checkIsInRegionAtSpeciesTableIndex"             "checkIsInGACCRegionAtSpeciesTableIndex"
   "checkIsInRegionFromSpeciesCode"                 "checkIsInGACCRegionFromSpeciesCode"
   "getSpeciesRecordVectorForRegion"                "getSpeciesRecordVectorForGACCRegion"
   "getSpeciesRecordVectorForRegionAndEquationType" "getSpeciesRecordVectorForGACCRegionAndEquationType"})

(defn- rename-fns [db]
  (for [[eid old-name] (d/q '[:find ?f ?name
                              :in $ ?class [?name ...]
                              :where
                              [?c :cpp.class/name ?class]
                              [?c :cpp.class/function ?f]
                              [?f :cpp.function/name ?name]]
                            db class-name (keys fn-renames))]
    {:db/id eid :cpp.function/name (fn-renames old-name)}))

(defn- retype-params [db]
  (for [eid (d/q '[:find [?p ...]
                   :in $ ?class
                   :where
                   [?c :cpp.class/name ?class]
                   [?c :cpp.class/function ?f]
                   [?f :cpp.function/parameter ?p]
                   [?p :cpp.parameter/type "RegionCode"]]
                 db class-name)]
    {:db/id eid :cpp.parameter/type "GACC"}))

(defn- retype-returns [db]
  (for [eid (d/q '[:find [?f ...]
                   :in $ ?class
                   :where
                   [?c :cpp.class/name ?class]
                   [?c :cpp.class/function ?f]
                   [?f :cpp.function/return-type "RegionCode"]]
                 db class-name)]
    {:db/id eid :cpp.function/return-type "GACC"}))

#_{:clj-kondo/ignore [:missing-docstring]}
(defn payload-fn [db]
  (concat (rename-fns db) (retype-params db) (retype-returns db)))

;; ===========================================================================================================
;; Manual REPL usage
;; ===========================================================================================================

#_{:clj-kondo/ignore [:duplicate-require :missing-docstring :unresolved-namespace]}
(comment
  (require '[behave-cms.server :as cms])
  (cms/init-db!)

  (def conn (behave-cms.store/default-conn))

  (payload-fn (d/db conn))

  (def tx-data @(d/transact conn (vec (payload-fn (d/db conn))))))

;; ===========================================================================================================
;; Rollback.
;; ===========================================================================================================

(comment
  (sm/rollback-tx! conn tx-data))
