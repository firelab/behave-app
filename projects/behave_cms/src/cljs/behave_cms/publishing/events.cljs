(ns behave-cms.publishing.events
  (:require [behave-cms.routes :refer [api-routes]]
            [bidi.bidi         :refer [path-for]]
            [re-frame.core     :as rf]))

(rf/reg-event-fx
 :publish/start
 (fn [{db :db} _]
   {:db          (assoc-in db [:state :publish] {:loading? true})
    :api/request {:method     :post
                  :uri        (path-for api-routes :api/publish)
                  :on-success :publish/done
                  :on-error   :publish/failed}}))

(rf/reg-event-db
 :publish/done
 (rf/path [:state :publish])
 (fn [_ [_ body]]
   {:results (:results body)}))

(rf/reg-event-db
 :publish/failed
 (rf/path [:state :publish])
 (fn [_ [_ response]]
   {:error (or (get-in response [:response :message]) "Publish failed. Please try again.")}))

(rf/reg-event-db
 :publish/dismiss
 (rf/path [:state])
 (fn [state _]
   (dissoc state :publish)))
