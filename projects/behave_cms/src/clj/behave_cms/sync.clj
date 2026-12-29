(ns behave-cms.sync
  (:require [behave-cms.views           :refer [data-response]]
            [behave.schema.core         :refer [all-schemas]]
            [behave.schema.user         :as user]
            [data-utils.interface       :refer [parse-int]]
            [datom-compressor.interface :as c]
            [datom-utils.interface      :refer [ref-attrs unsafe-attrs]]
            [datomic-store.main         :as s]
            [datomic.api                :as d]
            [transport.interface        :refer [clj-> mime->type]])
  (:import  [java.io ByteArrayInputStream]))

(defn- attribute->value-type [attr]
  (d/q '[:find ?value-type .
         :in $ ?attr
         :where
         [?e :db/ident ?attr]
         [?e :db/valueType ?v]
         [?v :db/ident ?value-type]]
       (d/db @s/datomic-conn)
       attr))

(def ^:private account-attrs
  "Attributes of CMS accounts (users and trusted devices)."
  (set (map :db/ident user/schema)))

(def ^:private protected-attrs
  "Attributes browsers may not write through /sync: those they may not read
  (passwords, login codes, token versions, trusted devices) and every other
  account attribute (emails, super-admin flags). Accounts change only through
  the auth API, which checks who is asking."
  (into (unsafe-attrs all-schemas) account-attrs))

(defn- touches-protected-attr? [tx-data]
  (some #(protected-attrs (first (filter keyword? %))) tx-data))

(def ^:private behave-attrs
  "The only attributes Behave receives: those of the schemas its DataScript
  loads, minus accounts. An attribute not declared there (a new one, or one
  only the CMS knows) is left out until someone adds it on purpose."
  (into #{} (comp (map :db/ident) (remove account-attrs)) all-schemas))

(def ^:private schema-refs (ref-attrs all-schemas))

(defn- for-behave
  "`datoms` with only [[behave-attrs]]: no datom about an entity that has an
  account attribute, and no reference to an entity this leaves with no datoms.
  Applied after the DataScript id mapping, so the mapping CMS editors rely on
  is unchanged."
  [datoms]
  (let [accounts (into #{} (comp (filter (comp account-attrs second)) (map first)) datoms)
        kept     (filterv (fn [[e a]] (and (behave-attrs a) (not (accounts e)))) datoms)
        emptied  (apply disj (into #{} (map first) datoms) (map first kept))]
    (filterv (fn [[_ a v]] (not (and (schema-refs a) (emptied v)))) kept)))

(defn sync-handler
  "`GET` exports datoms (all of them for a signed-in editor; only
  [[behave-attrs]] for a Behave service token); `POST` writes an editor's datoms."
  [{:keys [request-method params accept session]}]
  (let [res-type (or (mime->type accept) :edn)]
    (condp = request-method
      :get
      (let [tx     (:tx params)
            datoms (cond-> (if (nil? tx)
                             (s/export-datoms s/datomic-conn true all-schemas)
                             (s/latest-datoms s/datomic-conn (parse-int tx) true all-schemas))
                     (not (:user-uuid session)) (for-behave))]
        {:status  200
         :body    (if (= res-type :msgpack)
                    (ByteArrayInputStream. (c/pack datoms))
                    (clj-> datoms res-type))
         :headers {"Content-Type" accept}})

      :post
      (cond
        (not (:user-uuid session))
        (data-response {:error (str "You must be logged in to perform that operation.")} {:status 403})

        (touches-protected-attr? (:tx-data params))
        (data-response {:error "Those attributes cannot be changed through /sync."} {:status 403})

        :else
        (let [clean-tx-data (mapv
                             (fn [[id attr value tx op :as datom]]
                               (let [attribute     (first (filter keyword? datom))
                                     attr-type     (attribute->value-type attribute)
                                     updated-value (case attr-type
                                                     :db.type/double (double value)
                                                     :db.type/long   (long value)
                                                     value)]
                                 [id attr updated-value tx op]))
                             (:tx-data params))
              _             (s/sync-datoms s/datomic-conn clean-tx-data true all-schemas)]
          {:status  201
           :body    (clj-> {:success true} res-type)
           :headers {"Content-Type" accept}})))))
