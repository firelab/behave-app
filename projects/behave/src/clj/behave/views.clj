(ns behave.views
  (:require [behave.visitor.core :as visitor]
            [clojure.data.json  :as json]
            [clojure.string     :as str]
            [clojure.edn        :as edn]
            [config.interface   :refer [get-config]]
            [hiccup.page        :refer [html5] :as p]
            [clj-commons.digest :as digest]))

;;; Macros

(defn resource
  "Retrieve resource from SystemClassLoader."
  [path]
  (.getResource (ClassLoader/getSystemClassLoader) path))

(defmacro inline-resource
  "Inlines a file from the /resources directory."
  [resource-path]
  (slurp (resource resource-path)))

;;; State

(def ^:private *vms-version (atom nil))
(def ^:private *app-version (atom nil))

;;; Helpers

(declare reset-vms-version!)
(declare reset-app-version!)

(defn- get-vms-version []
  {:vms-version (if @*vms-version @*vms-version (reset-vms-version!))})

(defn- get-app-version []
  {:app-version (if @*app-version @*app-version (reset-app-version!))})

(defn- add-v-query [paths]
 (let [{:keys [vms-version]} (get-vms-version)]
    (map #(str % "?v=" vms-version) paths)))

(defn- include-css [& paths]
  (apply p/include-css (add-v-query paths)))

(defn- include-js [& paths]
  (apply p/include-js (add-v-query paths)))

(defn- find-app-js []
  (if-let [manifest (resource "public/cljs/manifest.edn")]
    (as-> (slurp manifest) app
      (edn/read-string app)
      (get app "resources/public/cljs/app.js" "resources/public/cljs/app.js")
      (str/split app #"/")
      (last app)
      (str "/cljs/" app))
    "/cljs/app.js"))

(defn- head-meta-css
  "Specifies head tag elements."
  []
  [:head
   [:title (if (:app-version (get-app-version))
            (format "%s (%s)"  (get-config :site :title) (:app-version (get-app-version)))
            (get-config :site :title))]
   [:meta {:name    "description"
           :content (get-config :site :description)}]
   [:meta {:name "apple-mobile-web-app-title" :content (get-config :site :title)}]
   [:meta {:name "robots" :content "index, follow"}]
   [:meta {:charset "utf-8"}]
   [:meta {:name    "viewport"
           :content "width=device-width, initial-scale=1, shrink-to-fit=no"}]
   [:link {:rel "icon" :type "image/png" :href "/images/favicon-96x96.png" :sizes "96x96"}]
   [:link {:rel "icon" :type "image/svg+xml" :href "/images/favicon.svg"}]
   [:link {:rel "shortcut icon" :type "image/png" :href "/images/favicon.ico"}]
   [:link {:rel "apple-touch-icon" :href "/images/apple-touch-icon.png" :type "image/png" :sizes "180x180"}]
   [:link {:rel "manifest" :href "/manifest.json"}]
   (include-css "/css/roboto-font.css" "/css/component-style.css" "/css/app-style.css")])

(defn- cljs-init
  "A JavaScript script that calls the `init` function in `client.cljs`.
  Provides the entry point for rendering the content on a page."
  [params & [figwheel?]]
  (if figwheel?
    [:script {:type "text/javascript"}
     (str/join "\n" ["createModule().then(instance => { window.Module = instance; });"
                     (str "window.onAppLoaded = function () { behave.client.init(" (json/write-str params) "); };")
                     "function waitForClient() { console.log('waiting for behave...', window.behave); (typeof behave !== 'undefined' && behave.client && behave.client.init) ? window.onAppLoaded() : setTimeout(waitForClient, 500); };"
                     "waitForClient();"])]
    (let [app-js (find-app-js)]
      [:script {:type "text/javascript"}
       (->> [(str "window.onWASMModuleLoadedPath =\"" app-js "\";")
             (str "window.onAppLoaded = function () { behave.client.init(" (json/write-str params) "); };")
             (inline-resource "onload.js")]
            (str/join "\n"))])))

(defn- announcement-banner []
  (let [a11t-file    (resource "public/announcement.txt")
        announcement (if (nil? a11t-file)
                         []
                         (-> a11t-file
                             (slurp)
                             (str/split #"\n")))]
    (when-not (empty? (first announcement))
      [:div#banner {:style {:background-color "#082233"
                            :box-shadow       "3px 1px 4px 0 rgb(0, 0, 0, 0.25)"
                            :color            "#ffffff"
                            :display          (if (pos? (count announcement)) "block" "none")
                            :margin           "0px"
                            :padding          "5px"
                            :position         "fixed"
                            :text-align       "center"
                            :top              "0"
                            :right            "0"
                            :left             "0"
                            :width            "100vw"
                            :z-index          "10000"}}
       (map (fn [line]
              [:p {:style {:color       "#ffffff"
                           :font-size   "18px"
                           :font-weight "bold"
                           :margin      "0 30px 0 0"}
                   :key   line}
               line])
            announcement)
       [:button {:style   {:align-items      "center"
                           :background-color "transparent"
                           :border-color     "#ffffff"
                           :border-radius    "50%"
                           :border-style     "solid"
                           :border-width     "2px"
                           :cursor           "pointer"
                           :display          "flex"
                           :height           "25px"
                           :padding          "0"
                           :position         "fixed"
                           :right            "10px"
                           :top              "5px"
                           :width            "25px"}
                 :onClick "document.getElementById('banner').style.display='none'"}
        [:svg {:width "24px" :height "24px" :viewBox "0 0 48 48" :fill "#ffffff"}
         [:path {:d "M38 12.83l-2.83-2.83-11.17 11.17-11.17-11.17-2.83 2.83 11.17 11.17-11.17 11.17 2.83 2.83
                     11.17-11.17 11.17 11.17 2.83-2.83-11.17-11.17z"}]]]])))

(defn- visitor-notice
  "On the website (per-visitor mode), a small, dismissible note that
  worksheets are kept for `:ttl-hours` and Save keeps a copy. Nothing on the
  desktop."
  []
  (when-let [{:keys [ttl-hours]} (visitor/config)]
    [:div#visitor-notice {:role  "note"
                          :style {:background-color "rgba(8, 34, 51, 0.9)"
                                  :border-radius    "4px"
                                  :bottom           "8px"
                                  :color            "#ffffff"
                                  :font-size        "13px"
                                  :left             "8px"
                                  :max-width        "360px"
                                  :padding          "6px 28px 6px 10px"
                                  :position         "fixed"
                                  :z-index          "9999"}}
     (format "Worksheets on this site are kept for %d hours after your last change. Use Save to keep a copy."
             ttl-hours)
     [:button {:aria-label "Dismiss"
               :style      {:background "transparent"
                            :border     "none"
                            :color      "#ffffff"
                            :cursor     "pointer"
                            :position   "absolute"
                            :right      "6px"
                            :top        "4px"}
               :onClick    "document.getElementById('visitor-notice').style.display='none'"}
      "\u00d7"]]))

;;; Public Fns

(defn reset-vms-version!
  "Resets the VMS version based on the file hash."
  []
  (reset! *vms-version (digest/md5 (slurp (resource "public/layout.msgpack")))))

(defn reset-app-version!
  "Resets the App version based on the file hash."
  []
  (reset! *app-version (some->> "version.edn"
                                resource
                                slurp
                                edn/read-string
                                :version)))

(defn- tests-page
  "Host page for a browser test `bundle`. Instantiates the WASM module inline so
  `window.Module` is set before `bundle` loads -- otherwise the `behave.lib.*`
  namespaces read `js/Module` at load time and every WASM call fails."
  [title bundle]
  {:status  200
   :headers {"Content-Type" "text/html"}
   :body    (html5
             [:meta
              [:title title]]
             [:body
              [:div#app-testing]
              (include-js "/js/behave-min.js")
              [:script {:type "text/javascript"}
               "createModule().then(function (instance) { window.Module = instance; });"]
              (include-js bundle)])})

(defn render-tests-page
  "Renders the interactive test host page. `behave.test-runner` self-runs on load."
  [_request]
  (tests-page "BehavePlus Tests" "/cljs/app-testing.js"))

(defn render-headless-tests-page
  "Renders the headless test host page. Loads the `test-headless` build, whose
  `behave.headless-test-runner/-main` runs the suite via `run-tests-async`."
  [_request]
  (tests-page "BehavePlus Tests (headless)" "/cljs-test/headless.js"))

(defn render-page
  "Renders a page."
  [{:keys [route-params] :as match}]
  (fn [{:keys [params figwheel?]}]
    (let [init-params
          (merge route-params
                 params
                 (get-config :client)
                 (get-config :server)
                 (get-vms-version)
                 (get-app-version))]
      {:status  (if (some? match) 200 404)
       :headers {"Content-Type" "text/html"}
       :body    (html5
                  (head-meta-css)
                  [:body
                   (when (not (:ws-uuid route-params)) (announcement-banner))
                   (visitor-notice)
                   [:div#app]
                   (include-js "/js/behave-min.js")
                   (cljs-init init-params figwheel?)
                   (include-js "/js/katex.min.js" "/js/bodymovin.js")
                   (when figwheel? (include-js (find-app-js)))])})))
