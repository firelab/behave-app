(ns behave-cms.publishing.views
  "The super-admin's Publish to Behave button and its per-target results."
  (:require [re-frame.core :as rf]))

(def ^:private outcome-text
  {:accepted        "Accepted: Behave is pulling the latest VMS."
   :already-running "Already running: Behave is still pulling a previous publish."
   :rejected        "Rejected: Behave refused the CMS's token."
   :unreachable     "Unreachable: could not connect."
   :timeout         "Timed out."
   :failed          "Failed."})

(defn publish-button
  "A menu item that asks every configured Behave to pull the latest VMS."
  []
  (let [publish (rf/subscribe [:state :publish])]
    [:li.nav-item
     [:a.nav-link {:href     "#"
                   :style    {:color "white" :cursor "pointer"}
                   :on-click #(do (.preventDefault %)
                                  (when-not (:loading? @publish)
                                    (rf/dispatch [:publish/start])))}
      (if (:loading? @publish) "Publishing..." "Publish to Behave")]]))

(defn- result-row [{:keys [target outcome status hint error]}]
  [:li
   [:strong target] ": " (get outcome-text outcome (str outcome))
   (when (and status (not (#{:accepted :already-running} outcome))) (str " (HTTP " status ")"))
   (when hint [:div.small hint])
   (when error [:div.small error])])

(defn publish-results
  "The outcome of the last publish, per target, until dismissed."
  []
  (let [{:keys [results error]} @(rf/subscribe [:state :publish])]
    (when (or results error)
      [:div.alert.alert-info {:style {:position  "fixed"
                                      :bottom    "1rem"
                                      :right     "1rem"
                                      :z-index   1000
                                      :max-width "40rem"}}
       [:button.btn-close {:type     "button"
                           :style    {:float "right"}
                           :on-click #(rf/dispatch [:publish/dismiss])}]
       [:strong "Publish to Behave"]
       (if error
         [:div error]
         [:ul (for [r results] ^{:key (:target r)} [result-row r])])])))
