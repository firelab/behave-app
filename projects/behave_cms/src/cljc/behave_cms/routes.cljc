(ns behave-cms.routes
  (:require [bidi.bidi    :as bidi]
            [clojure.walk :as walk]))

(def admin-routes  #{:users :invite-user})

(def public-routes #{:login
                     :verify-code
                     :verify-email
                     :reset-password
                     :api/login
                     :api/verify-code
                     :api/resend-code
                     :api/logout
                     :api/verify-email
                     :api/reset-password
                     :api/reset-key
                     :api/passkey-sign-in-options
                     :api/passkey-sign-in})

(def singular       {:applications      :application
                     :classes           :class
                     :enum-members      :enum-member
                     :enums             :enum
                     :functions         :function
                     :groups            :group
                     :lists             :list
                     :domains           :domain
                     :group-variables   :group-variable
                     :help-pages        :help-page
                     :languages         :language
                     :modules           :module
                     :namespaces        :namespace
                     :parameters        :parameter
                     :permissions       :permission
                     :roles             :role
                     :subgroups         :subgroup
                     :submodules        :submodule
                     :translations      :translation
                     :tags              :tag
                     :tools             :tool
                     :subtools          :subtool
                     :subtool-variables :subtool-variable
                     :users             :user
                     :units             :unit
                     :variables         :variable})

;; From https://github.com/WorksHub/client/blob/master/common/src/wh/routes.cljc
;; The collection routes defined here are supposed to have trailing
;; slashes. If a URL without the trailing slash is requested,
;; there will be a server-side redirect to the correct one.
(defn- add-trailing-slashes-to-roots
  [routes]
  (walk/postwalk
   (fn [x]
     (if (and (vector? x)
              (some-> x second map?)
              (some-> x second (get "")))
       (update x 1 #(let [root (get % "")]
                      (assoc % "/" root)))
       x))
   routes))

(defn- ->kw [& s]
  (keyword (apply str s)))

(defn- entity-route [entity]
  (let [entity-str     (-> entity (singular) (name))
        entities-route (name entity)
        get-entity     (->kw "get-" entity-str)]
    [entities-route [["" (->kw entities-route)]
                     [["/" :nid] get-entity]]]))

(def api-routes
  (add-trailing-slashes-to-roots
   ["/api"
    [["" :api-index]
     ["/" [;; System API Methods
           ["login"          :api/login]
           ["verify-code"    :api/verify-code]
           ["resend-code"    :api/resend-code]
           ["logout"         :api/logout]
           ["publish"        :api/publish]
           ["verify-email"   :api/verify-email]
           ["set-email"      :api/set-email]
           ["set-password"   :api/set-password]
           ["reset-password" :api/reset-password]
           ["reset-key"      :api/reset-key]
           ["invite-user"    :api/invite-user]
           ["passkeys"       :api/passkey-list]
           ["passkeys/register-options" :api/passkey-register-options]
           ["passkeys/register"         :api/passkey-register]
           ["passkeys/delete"           :api/passkey-delete]
           ["passkeys/sign-in-options"  :api/passkey-sign-in-options]
           ["passkeys/sign-in"          :api/passkey-sign-in]
           ["second-factors"            :api/second-factors]
           ["totp/enrol/begin"          :api/totp-enrol-begin]
           ["totp/enrol/confirm"        :api/totp-enrol-confirm]
           ["totp/enrol/cancel"         :api/totp-enrol-cancel]
           ["totp/recovery-codes"       :api/totp-recovery-regenerate]
           ["totp/disable"              :api/totp-disable]
           ["totp/admin-reset"          :api/totp-admin-reset]

            ;; Custom API routes
           ["variables/search" :api/search-variables]]]]]))

(def app-routes
  (add-trailing-slashes-to-roots
   ["/"
    [;; App Routes
     ["" :dashboard]

      ;; Users/Auth
     (entity-route :users)
     (entity-route :roles)
     (entity-route :permissions)

      ;; I18n
     (entity-route :languages)
     (entity-route :translations)

      ;; App Entities
     (entity-route :applications)
     (entity-route :modules)
     (entity-route :submodules)
     (entity-route :groups)
     (entity-route :subgroups)
     (entity-route :group-variables)
     (entity-route :variables)
     (entity-route :domains)
     (entity-route :lists)
     (entity-route :help-pages)
     (entity-route :tags)
     (entity-route :tools)
     (entity-route :subtools)
     (entity-route :subtool-variables)
     (entity-route :units)

      ;; CPP
     (entity-route :namespaces)
     (entity-route :classes)
     (entity-route :enums)
     (entity-route :enum-members)
     (entity-route :functions)
     (entity-route :parameters)

      ;; System Routes
     ["login"          :login]
     ["verify-code"    :verify-code]
     ["verify-email"   :verify-email]
     ["set-password"   :set-password]
     ["reset-password" :reset-password]
     ["invite-user"    :invite-user]
     ["security"       :security]]]))

(defn admin-page?
  "True when `path` is a page only super-admins may open (see [[admin-routes]])."
  [path]
  (contains? admin-routes (:handler (bidi/match-route app-routes path))))

(defn visible-pages
  "The `pages` (maps with a `:path`) to show a user: all of them for a
  super-admin, and none of the [[admin-page?]] ones for anyone else."
  [pages super-admin?]
  (if super-admin?
    pages
    (vec (remove (comp admin-page? :path) pages))))
