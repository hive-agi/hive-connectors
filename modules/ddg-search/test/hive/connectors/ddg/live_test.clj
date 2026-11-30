(ns ^:live hive.connectors.ddg.live-test
  "OPT-IN live test: real DuckDuckGo through the embedded CPython. Skipped
   by default (tests.edn :unit skips ^:live). Run it with
     clojure -M:test:live
   after provisioning the venv (README). It asserts the plumbing, and
   reports, rather than fails on, a DuckDuckGo challenge: whether the
   current exit IP is challenged is not this code's property."
  (:require [clojure.test :refer [deftest is]]
            [hive.connectors.ddg.adapter.ddg-html :as ddg-html]
            [hive.connectors.ddg.adapter.ddgs :as ddgs]
            [hive.connectors.ddg.boundary.python :as python]
            [hive.connectors.ddg.collect :as collect]
            [hive.connectors.ddg.port :as port]
            [hive.connectors.ddg.test-support :as ts]))

(deftest ^:live real-duckduckgo
  (let [settings (:ok (collect/settings {} (System/getProperty "user.home")))
        gw (python/gateway settings)
        st (python/probe! gw)
        html (port/search (ddg-html/provider gw) (ts/query))
        yahoo (port/search (ddgs/provider gw "yahoo") (ts/query))]
    (println "python:" st)
    (println "ddg-html:" (or (:error html) (count (get-in html [:ok :answer/hits]))) (:message html))
    (println "ddgs:yahoo:" (or (:error yahoo) (count (get-in yahoo [:ok :answer/hits]))))
    (is (= :ready (:python/state st)))
    (is (or (seq (get-in html [:ok :answer/hits])) (= :ddg/challenged (:error html))))
    (is (seq (get-in yahoo [:ok :answer/hits])))
    (python/close! gw)))
