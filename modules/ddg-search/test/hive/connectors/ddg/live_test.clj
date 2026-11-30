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
        ddgs-answers (into {} (for [b ["yahoo" "brave" "mojeek"]]
                                [b (port/search (ddgs/provider gw b) (ts/query))]))
        n #(or (:error %) (count (get-in % [:ok :answer/hits])))]
    (println "python:" st)
    (println "ddg-html:" (n html) (or (:message html) ""))
    (doseq [[b res] ddgs-answers] (println (str "ddgs:" b ":") (n res) (or (:message res) "")))
    (is (= :ready (:python/state st)))
    (is (or (seq (get-in html [:ok :answer/hits])) (= :ddg/challenged (:error html)))
        "ddg-html answers results, or reports the challenge")
    (is (some #(seq (get-in % [:ok :answer/hits])) (vals ddgs-answers))
        "at least one ddgs backend answers (single engines are intermittent upstream)")
    (python/close! gw)))
