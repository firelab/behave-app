(ns ^:figwheel-hooks behave-cms.client
  (:require [behave-cms.applications.views       :refer [list-applications-page]]
            [behave-cms.authentication.core]
            [behave-cms.authentication.security  :refer [security-page]]
            [behave-cms.authentication.views     :refer [invite-user-page
                                                         login-page
                                                         reset-password-page
                                                         verify-code-page
                                                         verify-email-page]]
            [behave-cms.components.menu          :refer [menu]]
            [behave-cms.components.sidebar.views :refer [sidebar]]
            [behave-cms.domains.views            :refer [domains-page]]
            [behave-cms.events]
            [behave-cms.group-variables.views    :refer [group-variable-page]]
            [behave-cms.groups.views             :refer [list-groups-page]]
            [behave-cms.languages.views          :refer [list-languages-page]]
            [behave-cms.lists.views              :refer [list-lists-page]]
            [behave-cms.modules.views            :refer [list-modules-page]]
            [behave-cms.pages.dashboard          :as dashboard]
            [behave-cms.publishing.views         :refer [publish-button publish-results]]
            [behave-cms.routes                   :refer [admin-page? app-routes visible-pages]]
            [behave-cms.store                    :as s]
            [behave-cms.subgroups.views          :refer [list-subgroups-page]]
            [behave-cms.submodules.views         :refer [submodules-page]]
            [behave-cms.subs]
            [behave-cms.subtool-variables.views  :refer [subtool-variable-page]]
            [behave-cms.subtools.views           :refer [subtools-page]]
            [behave-cms.tags.views               :refer [tags-page]]
            [behave-cms.tools.views              :refer [tools-page]]
            [behave-cms.units.views              :refer [units-page]]
            [behave-cms.variables.views          :refer [list-variables-page]]
            [bidi.bidi                           :refer [match-route]]
            [re-frame.core                       :as rf]
            [reagent.core                        :as r]
            [reagent.dom                         :refer [render]]))

(declare render-page!)

(defonce original-params (atom {}))
(defonce history         (atom []))
(defonce *current-path   (atom nil))

(def menu-pages
  [{:page "Applications" :path "/applications"}
   {:page "Variables" :path "/variables"}
   {:page "Variable  Domains" :path "/domains"}
   {:page "Lists" :path "/lists"}
   {:page "Tags" :path "/tags"}
   {:page "Units" :path "/units"}
   {:page "Languages" :path "/languages"}])

(def account-pages
  "Pages in the account menu under the user's Gravatar, above Log out."
  [{:page "Invite User" :path "/invite-user"}
   {:page "Security" :path "/security"}])

(def app-pages {:applications         list-applications-page
                :dashboard            dashboard/root-component
                :domains              domains-page
                :get-application      list-modules-page
                :get-group            list-subgroups-page
                :get-group-variable   group-variable-page
                :get-module           submodules-page
                :get-submodule        list-groups-page
                :get-subtool          subtools-page
                :get-subtool-variable subtool-variable-page
                :get-tool             tools-page
                :languages            list-languages-page
                :lists                list-lists-page
                :security             security-page
                :units                units-page
                :tags                 tags-page
                :variables            list-variables-page})

(def system-pages {:login          login-page
                   :verify-code    verify-code-page
                   :verify-email   verify-email-page
                   :invite-user    invite-user-page
                   :reset-password reset-password-page})

(def system-page-handlers (set (keys system-pages)))

(def handler->root-component (merge app-pages system-pages))

(defn not-found
  "The root component for the 404 page."
  [_]
  [:div {:style {:margin-top "100px"}}
   [:div {:style {:align-content   "center"
                  :display         "flex"
                  :justify-content "center"
                  :margin-bottom   "6rem"}}
    [:h1 {:style {:text-align "center"}}
     "404 - Page Not Found"]]])

(defn page-component [_params]
  (fn [params]
    (let [current-route                  (rf/subscribe [:route])
          {:keys [handler route-params]} (match-route app-routes @current-route)
          system-route?                  (system-page-handlers handler)
          loaded?                        (r/track #(or system-route? @(rf/subscribe [:state :loaded?])))
          component                      (if (and (admin-page? @current-route) (not (:super-admin? params)))
                                           not-found
                                           (get handler->root-component handler not-found))]
      (if (not @loaded?)
        [:div "Loading..."]
        [:div [component (merge params route-params)]]))))

(defn- app-sidebar []
  (let [current-route (rf/subscribe [:route])
        loaded?       (rf/subscribe [:state :loaded?])
        handler       (:handler (match-route app-routes @current-route))]
    (when (and @loaded? (not (system-page-handlers handler)))
      [sidebar])))

(defn render-page! [path & [params]]
  (let [dirty-state? (rf/subscribe [:dirty-state?])]
    (rf/dispatch [:navigate path])
    (when-not (#{"/login" "/verify-code"} path) (s/load-store!))
    (render (cond
              (match-route app-routes path)
              [:div
               (when (:user-uuid @original-params)
                 [menu (visible-pages menu-pages (:super-admin? @original-params))
                  #(if @dirty-state?
                     (when (js/confirm (str "Your work in progress will be lost. Are you sure you want to continue?"))
                       (rf/dispatch [:navigate %])
                       (rf/dispatch [:state/update :selected {}])
                       (rf/dispatch [:state/update :editors {}]))
                     (rf/dispatch [:navigate %]))
                  (when (:super-admin? @original-params) [publish-button])
                  {:gravatar-hash (:gravatar-hash @original-params)
                   :pages         (visible-pages account-pages (:super-admin? @original-params))}])
               [publish-results]
               [app-sidebar]
               [page-component (or params @original-params)]]

              :else
              (not-found @original-params))
            (.getElementById js/document "app"))))

(defn- render-root
  "Renders the root component for the current URI."
  [params]
  (let [path (-> js/window .-location .-pathname)]
    (reset! *current-path {:path path :position 0})
    (swap! history conj @*current-path)
    (render-page! path params)))

(defn- ^:export init
  "Defines the init function to be called from window.onload()."
  [params]
  (.addEventListener js/window "popstate" #(rf/dispatch [:popstate %]))
  (let [clj-params (js->clj params :keywordize-keys true)
        cur-params (if (seq clj-params)
                     (reset! original-params
                             (js->clj params :keywordize-keys true))
                     @original-params)]
    (render-root cur-params)
    (rf/dispatch-sync [:initialize])))

(defn ^:after-load mount-root!
  "A hook for figwheel to call the init function again."
  []
  (init {}))
