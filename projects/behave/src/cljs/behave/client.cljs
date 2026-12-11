(ns ^:figwheel-hooks behave.client
  (:require [behave.components.core          :as c]
            [behave.components.modal         :refer [modal]]
            [behave.components.sidebar.views :refer [sidebar]]
            [behave.components.toolbar       :refer [toolbar]]
            [behave.demo.views               :refer [demo-output-diagram-page]]
            [behave.events]
            [behave.help.views               :refer [help-area]]
            [behave.logger                   :as logger]
            [behave.print.views              :refer [print-page]]
            [behave.settings.views           :as settings]
            [behave.store                    :refer [flush-sync-beacon! load-store!]]
            [behave.subs]
            [behave.tools                    :as tools]
            [behave.translate                :refer [<t bp]]
            [behave.vms.store                :refer [load-vms!]]
            [behave.wizard.views             :as wizard]
            [behave.worksheet.views          :refer [home-page
                                                     import-worksheet-page
                                                     module-selection-page
                                                     workflow-selection-page]]
            [clojure.string                  :as str]
            [day8.re-frame.http-fx]
            [re-frame.core                   :as rf]
            [reagent.dom                     :refer [render]]))

(def ^:private HEARTBEAT-MS 10000)

(defn not-found []
  [:div
   [:h1 (str @(<t "notfound") " :(")]])

(def handler->page {:home                  home-page
                    :demo/diagram          demo-output-diagram-page
                    :ws/home               home-page
                    :ws/import             import-worksheet-page
                    :ws/module-selection   module-selection-page
                    :ws/workflow-selection workflow-selection-page
                    :ws/wizard-standard    wizard/wizard-standard-page
                    :ws/wizard-guided      wizard/root-component
                    :ws/review             wizard/wizard-review-page
                    :ws/results-settings   wizard/wizard-results-settings-page
                    :ws/results            wizard/wizard-results-page
                    :ws/print              print-page
                    :settings/all          settings/settings-page
                    :settings/page         settings/settings-page
                    :tools/all             tools/root-component
                    :tools/page            tools/root-component})

(defn load-scripts! [{:keys [issue-collector sentry]}]
  (when issue-collector
    (rf/dispatch [:system/add-script issue-collector]))
  (when sentry
    (rf/dispatch [:system/add-script sentry])))

(defn- before-unload-fn [e]
  (when-not (str/includes? (.-pathname (.-location js/window)) "print")
    (.preventDefault e)))

(defn add-before-unload-event! [{:keys [mode]}]
  (when (= mode "prod")
    (.addEventListener js/window "beforeunload" before-unload-fn)))

(defn- report-tab! [tab-id event]
  (.sendBeacon js/navigator (str "/api/" event "?id=" tab-id)))

(defn- heartbeat-worker
  "Starts a worker that reports tab `tab-id` in now and every `HEARTBEAT-MS`.
  The page's own timers pause while a \"Leave page?\" prompt is open and slow
  down in a background tab; a worker's timers are meant not to."
  [tab-id]
  (let [url  (str (.-origin js/location) "/api/heartbeat?id=" tab-id)
        src  (str "const beat = () => fetch('" url "', {method: 'POST'}).catch(() => {});"
                  "beat(); setInterval(beat, " HEARTBEAT-MS ");")
        blob (js/Blob. #js [src] #js {:type "text/javascript"})]
    (js/Worker. (js/URL.createObjectURL blob))))

(defn- start-heartbeat!
  "Reports in as a new tab now and every `HEARTBEAT-MS`."
  [*tab]
  (let [tab-id (rand-int 1000000000)]
    (reset! *tab {:id tab-id :worker (heartbeat-worker tab-id)})))

(defn- stop-heartbeat!
  "Stops the heartbeat and reports the tab closed."
  [*tab]
  (let [{:keys [id worker]} @*tab]
    (.terminate worker)
    (report-tab! id "close")))

(defn- watch-tab!
  "Keeps the JAR's server running while this tab is open (see
  `behave.shutdown`). A page restored from the back/forward cache reports in
  as a new tab."
  [{:keys [jar-local?]}]
  (when jar-local?
    (let [*tab (atom nil)]
      (start-heartbeat! *tab)
      (.addEventListener js/window "pagehide" #(stop-heartbeat! *tab))
      (.addEventListener js/window "pageshow" #(when (.-persisted %) (start-heartbeat! *tab))))))

(defn- image-modal []
  (let [*image-modal   (rf/subscribe [:state [:help-area :image-modal]])
        close-modal-fn #(rf/dispatch [:state/set [:help-area :image-modal] nil])]
    [:div {:style {:display (if @*image-modal "block" "none")}}
     [modal {:title          (:title @*image-modal)
             :close-on-click close-modal-fn
             :content        [:div.image-viewer
                              [:img.image-viewer__image {:src (:src @*image-modal)}]
                              [:p.image-viewer__description (:alt @*image-modal)]]}]]))

(defn- table-modal []
  (let [*table-modal   (rf/subscribe [:state [:help-area :table-modal]])
        close-modal-fn #(rf/dispatch [:state/set [:help-area :table-modal] nil])]
    [:div {:style {:display (if @*table-modal "block" "none")}}
     [modal {:close-on-click close-modal-fn
             :content        [:div.table-viewer @*table-modal]}]]))

(defn app-shell [{:keys [app-version] :as params}]
  (rf/dispatch-sync
   [:state/set :show-disclaimer? @(rf/subscribe [:settings/show-disclaimer?])])
  (let [route              (rf/subscribe [:handler])
        sync-loaded?       (rf/subscribe [:state :sync-loaded?])
        vms-loaded?        (rf/subscribe [:state :vms-loaded?])
        vms-export-results (rf/subscribe [:state :vms-export-http-results])
        page               (get handler->page (:handler @route) not-found)
        params             (-> (merge params (:route-params @route))
                               (assoc :route-handler (:handler @route)))
        show-disclaimer?   @(rf/subscribe [:state :show-disclaimer?])]
    [:div.app-shell
     [image-modal]
     [table-modal]
     (if (= (:handler @route) :ws/print)
       (if (and @vms-loaded? @sync-loaded?)
         [page params]
         [:h3 "Loading..."])
       [:div.page
        (when @vms-export-results
          [modal {:title                "Vms Sync"
                  :close-on-click       #(do (rf/dispatch [:state/set :vms-export-http-results nil])
                                             (rf/dispatch [:app/reload]))
                  :dismiss-on-backdrop? false
                  :content              [:div
                                         {:style {:width "400px"}}
                                         @vms-export-results]}])
        [:table.page__top
         [:tr
          [:td.page__top__logo
           [:div.behave-identity
            {:href     "#"
             :on-click #(rf/dispatch [:wizard/navigate-home])
             :tabindex 0}
            [:div
             [:img {:src "/images/logo.svg"}]
             [:div app-version]]]]
          [:td.page__top__toolbar-container
           [toolbar params]]]]
        [:div.page__main
         [sidebar params]
         [:div {:class ["working-area"
                        (when @(rf/subscribe [:state [:sidebar :hidden?]])
                          "working-area--sidebar-hidden")
                        (when @(rf/subscribe [:state [:help-area :hidden?]])
                          "working-area--help-area-hidden")]}
          (when show-disclaimer?
            [c/modal
             {:title          "Disclaimer"
              :close-on-click #(rf/dispatch [:wizard/toggle-disclaimer])
              :content        [:div.disclaimer
                               [:div.disclaimer__paragraph @(<t (bp "disclaimer-paragraph-1"))]
                               [:div.disclaimer__paragraph @(<t (bp "disclaimer-paragraph-2"))]
                               [:div.disclaimer__paragraph @(<t (bp "disclaimer-paragraph-3"))]]}])
          (if (and @vms-loaded? @sync-loaded?)
            [page params]
            [:h3 "Loading..."])]
         [help-area params]]
        [:div.page__footer
         [:div.page__footer__disclaimer
          [:span
           {:on-click #(rf/dispatch [:wizard/toggle-disclaimer])}
           "Disclaimer"]]]])]))

(def ^:private route-params-atom (atom nil))

(defn- ^:export init
  "Defines the init function to be called from window.onload()."
  [params]
  (let [params (js->clj params :keywordize-keys true)]
    (logger/install-re-frame-loggers!)
    (when (:jar-local? params)
      (logger/forward-to-server!))
    (reset! route-params-atom params)
    (rf/dispatch-sync [:initialize])
    (rf/dispatch-sync [:state/set :app-version (:app-version params)])
    (rf/dispatch-sync [:navigate (-> js/window .-location .-pathname)])
    (.addEventListener js/window "popstate" #(rf/dispatch [:popstate %]))
    ;; Flush pending tx-data on teardown (reload/close).
    (.addEventListener js/window "pagehide" (fn [_] (flush-sync-beacon!)))
    (load-vms! (:vms-version params))
    (load-store!)
    (load-scripts! params)
    (add-before-unload-event! params)
    (watch-tab! params)
    (render [app-shell params] (.getElementById js/document "app"))))

#_{:clj-kondo/ignore [:unused-private-var]}
(defn- ^:after-load mount-root!
  "A hook for figwheel to call the init function again."
  []
  (init (or @route-params-atom {})))
