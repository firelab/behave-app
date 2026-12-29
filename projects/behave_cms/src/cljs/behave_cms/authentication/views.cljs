(ns behave-cms.authentication.views
  (:require [behave-cms.components.common :refer [simple-form]]
            [behave-cms.styles            :as $]
            [behave-cms.utils             :as u]
            [re-frame.core                :as rf]
            [reagent.core                 :as r]))

;;; Helpers

(defn- reset-link [forgot?]
  [:a {:style    ($/align :block :left)
       :href     "#"
       :on-click #(do (.preventDefault %) (reset! forgot? true))}
   "Forgot Password?"])

(defn- verify-message [loading? verify-success? verify-error?]
  (cond
    loading?        "Verification in Progress... Please wait."
    verify-success? "Verification Complete. Redirecting you to the dashboard."
    verify-error?   "Unable to verify your email. Please check your email for the verification link."))

(defn valid-password?
  "Returns why `pass` can't be used, or nil. The server checks the same
  length rule (behave-cms.auth.passwords/problem); length is what makes a
  password strong, so there are no character-class rules."
  [pass re-pass]
  (cond
    (< (count pass) 12)
    "Password must be at least 12 characters."

    (> (count pass) 128)
    "Password must be at most 128 characters."

    (not= pass re-pass)
    "Passwords do not match."))

;;; Public Views

(defn reset-password-page
  "The root component for the /set-password page.
  If the user's token is , then redirects them to the home page."
  [{:keys [email reset-key]}]
  (r/with-let [password        (r/atom nil)
               re-password     (r/atom nil)
               error           (r/atom nil)
               server-error    (rf/subscribe [:state :reset-error])
               reset-password! (fn []
                                 (reset! error (valid-password? @password @re-password))
                                 (when (nil? @error)
                                   (rf/dispatch [:auth/reset-password email reset-key @password])))]

    [:div.container
     [:div.row {:style {:display "flex" :justify-content "center" :margin "5rem"}}
      [:div.col-6
       [:form
        {:on-submit #(do (.preventDefault %) (.stopPropagation %) (reset-password!))}
        [:input {:type "hidden" :value email}]
        [:input {:type "hidden" :value reset-key}]
        [:div.mb-3
         [:label.form-label
          "Password"
          [:input.form-control
           {:type      "password"
            :name      "password"
            :required  true
            :on-change #(reset! password (u/input-value %))
            :value     @password}]]]
        [:div.mb-3
         [:label.form-label
          "Confirm Password"
          [:input.form-control
           {:type      "password"
            :name      "re-password"
            :required  true
            :on-change #(reset! re-password (u/input-value %))
            :value     @re-password}]]]
        (when-let [message (or @error @server-error)]
          [:div.invalid-feedback {:style {:display "block"}} message])
        [:button.btn.btn-primary {:type "submit"} "Reset Password"]]]]]))

(defn verify-email-page
  "The root component for the /verify-email page.
  Displays whether the user has been properly verified, then redirects them to the home page."
  [{:keys [email token]}]
  (rf/dispatch [:auth/verify-email email token])
  (r/with-let [loading?        (rf/subscribe [:state :loading?])
               verify-success? (rf/subscribe [:state :verify-success?])
               verify-error?   (rf/subscribe [:state :verify-error?])]
    [:div.container
     [:div.row {:style {:display "flex" :justify-content "center" :margin "5rem"}}
      [:div.col-6
       [:h3 (verify-message @loading? @verify-success? @verify-error?)]]]]))

(defn invite-user-page
  "The root component for the /invite-user page."
  []
  (let [full-name       (r/atom nil)
        email           (r/atom nil)
        loading?        (rf/subscribe [:state :loading?])
        invite-success? (rf/subscribe [:state :invite-success?])
        invite-error?   (rf/subscribe [:state :invite-error?])]
    [:div.container
     [:div.row {:style {:display "flex" :justify-content "center" :margin "5rem"}}
      [:div.col-6
       (if (or @loading? @invite-success? @invite-error?)
         [:h3
          (cond
            @loading?        "Invitation in progress..."
            @invite-error?   "Unable to send invitation. Please try again later."
            @invite-success? "Invitation sent!")]
         [simple-form
          "Invite User"
          "Submit"
          [["Name" full-name "text" "name"]
           ["Email" email "email" "email"]]
          #(rf/dispatch [:auth/invite-user @full-name @email])])]]]))

(defn verify-code-page
  "The root component for the /verify-code page. With an emailed code it asks
  for the 6-digit code we emailed. With an authenticator app (`method` is
  \"totp\") it asks for the app's code and offers a recovery code instead.
  The user may trust this device for 30 days."
  [{:keys [redirect method]}]
  (r/with-let [code          (r/atom "")
               trust-device? (r/atom false)
               recovery?     (r/atom false)
               loading?      (rf/subscribe [:state :loading?])
               code-error    (rf/subscribe [:state :code-error])
               app?          (= "totp" method)]
    [:div.container
     [:div.row {:style {:display "flex" :justify-content "center" :margin "5rem"}}
      [:div.col-6
       [:form
        {:on-submit #(do (.preventDefault %)
                         (.stopPropagation %)
                         (rf/dispatch [:auth/verify-code @code @trust-device? redirect
                                       (cond @recovery? "recovery"
                                             app?       "totp"
                                             :else      "email")]))}
        (cond
          @recovery? [:h3 "Use a recovery code"]
          app?       [:h3 "Authenticator app"]
          :else      [:h3 "Check your email"])
        [:p (cond
              @recovery? "Enter one of the recovery codes you saved when you set up your app. Each one works once."
              app?       "Enter the 6-digit code from your authenticator app."
              :else      "We sent a 6-digit code to your email address. It expires in 10 minutes.")]
        [:div.mb-3
         [:label.form-label
          (if @recovery? "Recovery code" "Code")
          [:input.form-control
           (cond-> {:type          "text"
                    :name          "code"
                    :auto-complete (if @recovery? "off" "one-time-code")
                    :auto-focus    true
                    :required      true
                    :value         @code
                    :on-change     #(reset! code (u/input-value %))}
             @recovery? (assoc :max-length 12)
             (not @recovery?) (assoc :inputmode "numeric"
                                     :pattern "[0-9]{6}"
                                     :max-length 6))]]]
        [:div.form-check.mb-3
         [:input.form-check-input
          {:type      "checkbox"
           :id        "trust-device"
           :checked   @trust-device?
           :on-change #(swap! trust-device? not)}]
         [:label.form-check-label {:for "trust-device"} "Trust this device for 30 days"]]
        (when @code-error
          [:div.invalid-feedback {:style {:display "block"}} @code-error])
        [:button.btn.btn-primary {:type "submit" :disabled @loading?} "Verify"]
        (cond
          @recovery? [:button.btn.btn-link {:type     "button"
                                            :on-click #(reset! recovery? false)}
                      "Use my app code instead"]
          app?       [:button.btn.btn-link {:type     "button"
                                            :on-click #(reset! recovery? true)}
                      "Use a recovery code instead"]
          :else      [:button.btn.btn-link {:type     "button"
                                            :on-click #(rf/dispatch [:auth/resend-code])}
                      "Send a new code"])
        [:div [:a {:href "/login"} "Back to log in"]]]]]]))

(defn login-page
  "The root component for the /login page.
  Displays either the login form or request new password form and a link to the register page."
  [{:keys [redirect]}]
  (r/with-let [forgot?     (r/atom false)
               email       (r/atom "")
               password    (r/atom "")
               login-error (rf/subscribe [:state :login-error])
               reset-msg   (rf/subscribe [:state :reset-message])]
    [:div.container
     [:div.row {:style {:display "flex" :justify-content "center" :margin "5rem"}}
      [:div.col-6
       (if @forgot?
         [simple-form
          "Request New Password"
          "Submit"
          [["Email" email "email" "email"]]
          #(rf/dispatch [:auth/request-reset @email])]
         [simple-form
          "Log in"
          "Log in"
          [["Email"    email    "email"    "email"]
           ["Password" password "password" "current-password"]]
          #(rf/dispatch [:auth/login @email @password redirect])
          #(reset-link forgot?)])
       (when (and @login-error (not @forgot?))
         [:div.invalid-feedback {:style {:display "block"}} @login-error])
       (when (and @reset-msg @forgot?)
         [:div.alert.alert-info {:style {:margin-top "1rem"}} @reset-msg])]]]))
