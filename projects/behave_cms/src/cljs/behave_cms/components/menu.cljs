(ns behave-cms.components.menu
  (:require [re-frame.core :as rf]
            [reagent.core  :as r]))

(defn- nav-link [label path navigate!]
  [:li.nav-item
   [:a.nav-link
    {:on-click #(do (.preventDefault %)
                    (navigate! path))
     :href     path
     :style    {:color  "white"
                :cursor "pointer"}}
    label]])

(defn- gravatar-url
  "The signed-in user's Gravatar at 64 px (shown at 32 px), or Gravatar's
  plain silhouette (`d=mp`) when they have none or `gravatar-hash` is nil."
  [gravatar-hash]
  (str "https://gravatar.com/avatar/" (or gravatar-hash "0") "?s=64&d=mp"))

(defn- account-item [label path on-select close!]
  [:li
   [:a.dropdown-item
    {:href     path
     :on-click #(do (.preventDefault %)
                    (close!)
                    (on-select path))}
    label]])

(defn- account-menu
  "The user's Gravatar, at the right of the bar, with `pages` and Log out in a
  dropdown. It opens on hover, and on click or keyboard focus for touch screens
  and keyboards; Escape or leaving it closes it."
  [{:keys [gravatar-hash pages navigate!]}]
  (r/with-let [open?  (r/atom false)
               close! #(reset! open? false)]
    [:ul.nav
     [:li.nav-item.dropdown
      {:on-mouse-enter #(reset! open? true)
       :on-mouse-leave close!
       :on-focus       #(reset! open? true)
       :on-blur        #(when-not (.contains (.-currentTarget %) (.-relatedTarget %)) (close!))
       :on-key-down    #(when (= "Escape" (.-key %)) (close!))}
      [:button.nav-link.btn.btn-link
       {:type          "button"
        :aria-haspopup "true"
        :aria-expanded (str @open?)
        :aria-label    "Account menu"
        :on-click      #(swap! open? not)
        :style         {:padding "9px 16px"}}
       [:img.rounded-circle
        {:src             (gravatar-url gravatar-hash)
         :alt             ""
         :width           32
         :height          32
         :referrer-policy "no-referrer"
         :style           {:border "1px solid #888" :background-color "#ddd"}}]]
      [:ul.dropdown-menu.dropdown-menu-end
       {:class (when @open? "show")
        ;; Flush with the bar, so the pointer never crosses a gap and closes it.
        :style {:right 0 :top "100%" :margin-top 0}}
       (for [{:keys [page path]} pages]
         ^{:key path}
         [account-item page path navigate! close!])
       [:li [:hr.dropdown-divider]]
       [account-item "Log out" "/login" (fn [_] (rf/dispatch [:auth/logout])) close!]]]]))

(defn menu
  "The top bar: `pages` as links, then `extra`, and on the right the
  `account` menu (`{:gravatar-hash :pages}`)."
  [pages navigate! & [extra account]]
  [:div.navbar {:style {:height   "50px"   :padding "0px" :background-color "#3f3f3f"
                        :position "sticky" :top     0     :z-index          1000}}
   [:ul.nav
    [nav-link "FireLab VMS" "/" navigate!]
    (for [{:keys [page path]} pages]
      ^{:key path}
      [nav-link page path navigate!])
    extra]
   [account-menu (assoc account :navigate! navigate!)]])
