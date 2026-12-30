(ns behave-cms.authentication.security
  "The Security page: the signed-in user's authenticator app and recovery codes,
  and, for super-admins, a reset of someone else's second factors.

  Server state lives under `[:state :security]`: `:status` (from
  `GET /api/second-factors`), `:enrol` (the set-up in progress, with its
  `:step`), and `:message`."
  (:require [behave-cms.routes :refer [api-routes]]
            [behave-cms.utils  :as u]
            [bidi.bidi         :refer [path-for]]
            [re-frame.core     :as rf]
            [reagent.core      :as r]))

;;; Events

(defn- api [uri] (path-for api-routes uri))

(defn- error-text [response]
  (or (get-in response [:response :message]) "Something went wrong. Please try again."))

(rf/reg-event-fx
 :security/load
 (fn [{db :db} _]
   {:db (assoc-in db [:state :security :message] nil)
    :fx [[:dispatch [:security/load-status]]]}))

(rf/reg-event-fx
 :security/load-status
 (fn [_ _]
   {:api/request {:method     :get
                  :uri        (api :api/second-factors)
                  :on-success :security/status-loaded
                  :on-error   :security/error}}))

(rf/reg-event-db
 :security/status-loaded
 (fn [db [_ body]]
   (assoc-in db [:state :security :status] body)))

(rf/reg-event-db
 :security/error
 (fn [db [_ response]]
   (-> db
       (assoc-in [:state :security :message] (error-text response))
       (assoc-in [:state :loading?] false))))

(defn- post-then-load
  "A request whose success shows `message` and reloads the page's state."
  [uri data message]
  {:api/request {:method     :post
                 :uri        uri
                 :data       data
                 :on-success :security/changed
                 :on-error   :security/error
                 :fn-args    [message]}})

(rf/reg-event-fx
 :security/changed
 (fn [{db :db} [_ _ [message]]]
   {:db (assoc-in db [:state :security :message] message)
    :fx [[:dispatch [:security/load]]]}))

(rf/reg-event-fx
 :security/enrol-begin
 (fn [{db :db} [_ password]]
   {:db          (assoc-in db [:state :security :message] nil)
    :api/request {:method     :post
                  :uri        (api :api/totp-enrol-begin)
                  :data       {:password password}
                  :on-success :security/enrol-begun
                  :on-error   :security/error}}))

(rf/reg-event-db
 :security/enrol-begun
 (fn [db [_ body]]
   (assoc-in db [:state :security :enrol]
             {:step   :confirm
              :secret (:secret body)
              :qr-svg (:qr-svg body)})))

(rf/reg-event-fx
 :security/enrol-confirm
 (fn [_ [_ code]]
   {:api/request {:method     :post
                  :uri        (api :api/totp-enrol-confirm)
                  :data       {:code code}
                  :on-success :security/enrol-confirmed
                  :on-error   :security/error}}))

(rf/reg-event-db
 :security/enrol-confirmed
 (fn [db [_ body]]
   (assoc-in db [:state :security :enrol]
             {:step  :codes
              :codes (:recovery-codes body)})))

(rf/reg-event-fx
 :security/enrol-cancel
 (fn [{db :db} _]
   {:db          (assoc-in db [:state :security :enrol] nil)
    :api/request {:method     :post
                  :uri        (api :api/totp-enrol-cancel)
                  :on-success :security/load-after
                  :on-error   :security/error}}))

(rf/reg-event-fx
 :security/load-after
 (fn [_ _]
   {:fx [[:dispatch [:security/load]]]}))

(rf/reg-event-fx
 :security/codes-saved
 (fn [{db :db} _]
   {:db (-> db
            (assoc-in [:state :security :enrol] nil)
            (assoc-in [:state :security :message] "Recovery codes saved."))
    :fx [[:dispatch [:security/load]]]}))

(rf/reg-event-db
 :security/codes-shown
 (fn [db [_ body]]
   (assoc-in db [:state :security :enrol]
             {:step  :codes
              :codes (:recovery-codes body)})))

(rf/reg-event-fx
 :security/regenerate
 (fn [_ [_ password code]]
   {:api/request {:method     :post
                  :uri        (api :api/totp-recovery-regenerate)
                  :data       {:password password :code code}
                  :on-success :security/codes-shown
                  :on-error   :security/error}}))

(rf/reg-event-fx
 :security/disable
 (fn [_ [_ password code]]
   (post-then-load (api :api/totp-disable)
                   {:password password :code code}
                   "Your authenticator app is turned off.")))

(rf/reg-event-fx
 :security/admin-reset
 (fn [_ [_ email]]
   (post-then-load (api :api/totp-admin-reset) {:email email}
                   (str "Second factors reset for " email "."))))

;;; Views

(defn- date-text [d]
  (if (instance? js/Date d)
    (.toLocaleDateString d)
    ""))

(defn- field
  "A labelled input whose value is kept in `form` at `path`."
  [form path label input-type]
  [:div.mb-3
   [:label.form-label
    label
    [:input.form-control
     {:type      input-type
      :value     (get-in @form path "")
      :on-change #(swap! form assoc-in path (u/input-value %))}]]])

(defn- section [title & children]
  (into [:div.card.mb-4 [:div.card-body [:h4.card-title title]]] children))

(defn- codes-list [codes]
  [:div.alert.alert-info
   [:p "Save these recovery codes somewhere safe. Each works once, in place of your app code, if you lose your phone. They are not shown again."]
   [:ul {:style {:columns 2 :font-family "monospace"}}
    (for [c codes]
      ^{:key c} [:li c])]])

(defn- app-setup
  "The steps to confirm a new authenticator app: the QR code, the secret as text
  and a code to check it. The SVG comes from this CMS's server."
  [form {:keys [qr-svg secret]}]
  [:div
   [:p "Scan this code with your authenticator app (Google Authenticator or any app that supports TOTP). Or type the secret in by hand."]
   [:div {:style                   {:max-width "220px"}
          :dangerouslySetInnerHTML {:__html qr-svg}}]
   [:p "Secret: " [:code secret]]
   [field form [:setup :code] "Six-digit code from the app" "text"]
   [:button.btn.btn-primary
    {:type     "button"
     :on-click #(rf/dispatch [:security/enrol-confirm (get-in @form [:setup :code])])}
    "Confirm"]
   " "
   [:button.btn.btn-link {:type "button" :on-click #(rf/dispatch [:security/enrol-cancel])}
    "Cancel"]])

(defn- enrolled-actions
  "Make new recovery codes, or turn the app off. Both need the password and a
  current app code."
  [form]
  [:div
   [:h5.mt-4 "New recovery codes"]
   [:p "This replaces your existing recovery codes."]
   [field form [:regen :password] "Password" "password"]
   [field form [:regen :code] "Six-digit code from the app" "text"]
   [:button.btn.btn-outline-secondary
    {:type     "button"
     :on-click #(rf/dispatch [:security/regenerate
                              (get-in @form [:regen :password])
                              (get-in @form [:regen :code])])}
    "Make new recovery codes"]
   [:h5.mt-4 "Turn off the authenticator app"]
   [:p "Your sign-in will then use an emailed code. Your recovery codes are cleared."]
   [field form [:off :password] "Password" "password"]
   [field form [:off :code] "Six-digit code from the app" "text"]
   [:button.btn.btn-outline-danger
    {:type     "button"
     :on-click #(when (js/confirm "Turn off your authenticator app?")
                  (rf/dispatch [:security/disable
                                (get-in @form [:off :password])
                                (get-in @form [:off :code])]))}
    "Turn off"]])

(defn- app-section [form {:keys [status enrol]}]
  (section
   "Authenticator app"
   (cond
     (= :codes (:step enrol))
     [:div
      [codes-list (:codes enrol)]
      [:button.btn.btn-primary {:type "button" :on-click #(rf/dispatch [:security/codes-saved])}
       "I have saved these codes"]]

     (= :confirm (:step enrol))
     [app-setup form enrol]

     (:app-enrolled? status)
     [:div
      [:p "On since " (date-text (:app-enrolled-at status)) ". "
       (str (:recovery-codes-left status) " recovery codes left.")]
      [enrolled-actions form]]

     :else
     [:div
      [:p "Not set up. Sign-in uses an emailed code until you set one up."]
      [field form [:setup :password] "Your password" "password"]
      [:button.btn.btn-primary
       {:type     "button"
        :on-click #(rf/dispatch [:security/enrol-begin (get-in @form [:setup :password])])}
       "Set up authenticator app"]])))

(defn- admin-section [form]
  (section
   "Reset someone's second factors (super-admins)"
   [:p "Signs the user out everywhere, clears their app and recovery codes, and returns them to the emailed code."]
   [field form [:admin :email] "Email" "email"]
   [:button.btn.btn-outline-danger
    {:type     "button"
     :on-click #(let [email (get-in @form [:admin :email])]
                  (when (js/confirm (str "Reset the second factors of " email "?"))
                    (rf/dispatch [:security/admin-reset email])))}
    "Reset"]))

(defn security-page
  "The root component for /security. `setup` and `recovery` come from the
  URL after sign-in, asking for an app or for new recovery codes. The state is
  loaded once, when the page mounts."
  [{:keys [setup recovery super-admin?]}]
  (r/with-let [form  (r/atom {})
               state (rf/subscribe [:state :security])
               _     (rf/dispatch [:security/load])]
    (let [{:keys [status enrol message]} @state]
      [:div.container {:style {:margin-top "2rem" :max-width "760px"}}
       [:h2 "Security"]
       (when setup
         [:div.alert.alert-warning
          "Set up an authenticator app now. Your next sign-in will ask for its code, not an email."])
       (when recovery
         [:div.alert.alert-warning "You have no recovery codes left. Make a new set now."])
       (when message
         [:div.alert.alert-info message])
       [app-section form {:status status :enrol enrol}]
       (when super-admin? [admin-section form])])))
