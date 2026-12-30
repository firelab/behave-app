(ns behave-cms.routes-test
  (:require [behave-cms.routes :refer [admin-page? visible-pages]]
            [clojure.test      :refer [deftest is]]))

(def ^:private pages
  [{:page "Variables" :path "/variables"}
   {:page "Invite User" :path "/invite-user"}])

(deftest admin-page-test
  (is (admin-page? "/invite-user"))
  (is (not (admin-page? "/variables")))
  (is (not (admin-page? "/no-such-page"))))

(deftest invite-user-only-shows-to-super-admins-test
  (is (= ["Variables"] (map :page (visible-pages pages false))))
  (is (= ["Variables"] (map :page (visible-pages pages nil))))
  (is (= ["Variables" "Invite User"] (map :page (visible-pages pages true)))))
