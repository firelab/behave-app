(ns behave-cms.authentication.events
  (:require [behave-cms.routes :refer [api-routes]]
            [bidi.bidi         :refer [path-for]]
            [re-frame.core     :as rf]))

;;; Login

(rf/reg-event-fx
 :auth/login
 (fn [cofx [_ email password redirect-to]]
   {:db          (assoc-in (:db cofx) [:state :loading?] true)
    :api/request {:method     :post
                  :uri        (path-for api-routes :api/login)
                  :data       {:email email :password password}
                  :fn-args    [(or redirect-to "/")]
                  :on-success :auth/login-success
                  :on-error   :auth/login-error}}))

(defn- verify-code-url
  "The second-factor page. `method` is \"totp\" for an authenticator-app user,
  and anything else (or nil) for the emailed code."
  [redirect-to method]
  (str "/verify-code?redirect=" (js/encodeURIComponent redirect-to)
       (when (= "totp" method) "&method=totp")))

(rf/reg-event-fx
 :auth/login-success
 (fn [cofx [_ body [redirect-to]]]
   {:db (assoc-in (:db cofx) [:state :loading?] false)
    :fx [[:dispatch [:refresh (if (:mfa-required? body)
                                (verify-code-url redirect-to (:method body))
                                redirect-to)]]]}))

(defn- error-message [response fallback]
  (or (get-in response [:response :message]) fallback))

(rf/reg-event-db
 :auth/login-error
 (rf/path :state)
 (fn [db [_ response]]
   (assoc db
          :loading? false
          :login-error (error-message response "Unable to log in. Please try again."))))

;;; Emailed Code

(rf/reg-event-fx
 :auth/verify-code
 (fn [{db :db} [_ code trust-device? redirect-to method]]
   {:db          (-> db
                     (assoc-in [:state :loading?] true)
                     (assoc-in [:state :code-error] nil))
    :api/request {:method     :post
                  :uri        (path-for api-routes :api/verify-code)
                  :data       {:code code :trust-device? trust-device? :method method}
                  :fn-args    [(or redirect-to "/applications")]
                  :on-success :auth/verify-code-success
                  :on-error   :auth/verify-code-error}}))

(defn- after-second-factor
  "Where a user goes once their second factor is accepted. Someone who has
  not set up an authenticator app is sent to set one up; someone who used
  their last recovery code is sent to make new ones."
  [body redirect-to]
  (cond
    (:enrol-prompt? body)                  "/security?setup=1"
    (= 0 (:recovery-codes-left body))      "/security?recovery=1"
    :else                                  redirect-to))

(rf/reg-event-fx
 :auth/verify-code-success
 (fn [_ [_ body [redirect-to]]]
   {:fx [[:dispatch [:refresh (after-second-factor body redirect-to)]]]}))

(rf/reg-event-db
 :auth/verify-code-error
 (rf/path :state)
 (fn [db [_ response]]
   (assoc db
          :loading? false
          :code-error (error-message response "That code is invalid or has expired."))))

(rf/reg-event-fx
 :auth/resend-code
 (fn [{db :db} _]
   {:db          (assoc-in db [:state :code-error] nil)
    :api/request {:method     :post
                  :uri        (path-for api-routes :api/resend-code)
                  :on-success :auth/resend-code-done
                  :on-error   :auth/verify-code-error}}))

(rf/reg-event-db
 :auth/resend-code-done
 (rf/path :state)
 (fn [db [_ response]]
   (assoc db :code-error (:message response))))

;;; Logout

(rf/reg-event-fx
 :auth/logout
 (fn [_ _]
   {:api/request {:method     :post
                  :uri        (path-for api-routes :api/logout)
                  :on-success :auth/logged-out
                  :on-error   :auth/logged-out}}))

(rf/reg-event-fx
 :auth/logged-out
 (fn [_ _]
   {:fx [[:dispatch [:refresh "/login"]]]}))

;;; Verify Email

(rf/reg-event-fx
 :auth/verify-email
 (fn [{db :db} [_ email reset-key]]
   {:db          (assoc-in db [:state :loading?] true)
    :api/request {:method     :post
                  :uri        (path-for api-routes :api/verify-email)
                  :data       {:email email :reset-key reset-key}
                  :on-success :auth/verify-success
                  :on-error   :auth/verify-error}}))

(rf/reg-event-fx
 :auth/verify-success
 (fn [{db :db} _]
   {:db (-> db
            (assoc-in [:state :loading?] false)
            (assoc-in [:state :verify-success?] true))
    :fx [[:dispatch [:navigate "/login"]]]}))

(rf/reg-event-db
 :auth/verify-error
 (rf/path :state)
 (fn [db _]
   (assoc db :loading? false :verify-error? true)))

;;; Invite User

(rf/reg-event-fx
 :auth/invite-user
 (fn [{db :db} [_ name email]]
   {:db          (assoc-in db [:state :loading?] true)
    :api/request {:method     :post
                  :uri        (path-for api-routes :api/invite-user)
                  :data       {:name name :email email}
                  :on-success :auth/invite-success
                  :on-error   :auth/invite-error}}))

(rf/reg-event-db
 :auth/invite-success
 (rf/path :state)
 (fn [db _]
   (assoc db :loading? false :invite-success? true)))

(rf/reg-event-db
 :auth/invite-error
 (rf/path :state)
 (fn [db _]
   (assoc db :loading? false :invite-error? true)))

;;; Forgot Password

(rf/reg-event-fx
 :auth/request-reset
 (fn [{db :db} [_ email]]
   {:db          (assoc-in db [:state :reset-message] nil)
    :api/request {:method     :post
                  :uri        (path-for api-routes :api/reset-key)
                  :data       {:email email}
                  :on-success :auth/reset-requested
                  :on-error   :auth/reset-request-error}}))

(rf/reg-event-db
 :auth/reset-requested
 (rf/path :state)
 (fn [db [_ body]]
   (assoc db :reset-message (:message body))))

(rf/reg-event-db
 :auth/reset-request-error
 (rf/path :state)
 (fn [db [_ response]]
   (assoc db :reset-message (error-message response "Unable to send a reset link. Please try again."))))

;;; Reset Password
(rf/reg-event-fx
 :auth/reset-password
 (fn [{db :db} [_ email reset-key password]]
   {:db          (-> db
                     (assoc-in [:state :loading?] true)
                     (update :state dissoc :reset-error))
    :api/request {:method     :post
                  :uri        (path-for api-routes :api/reset-password)
                  :data       {:email     email
                               :reset-key reset-key
                               :password  password}
                  :on-success :auth/reset-success
                  :on-error   :auth/reset-error}}))

(rf/reg-event-fx
 :auth/reset-success
 (fn [{db :db} _]
   {:db (-> db
            (assoc-in [:state :loading?] false)
            (assoc-in [:state :reset-success?] true))
    :fx [[:dispatch [:navigate "/login"]]]}))

(rf/reg-event-db
 :auth/reset-error
 (rf/path :state)
 (fn [db [_ response]]
   (assoc db
          :loading? false
          :reset-error (error-message response "Unable to set the password. Please try again."))))
