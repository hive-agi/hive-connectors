(ns hive.connectors.ddg.promote-html-test
  "The pure parser over saved HTML fixtures: results, anomaly (a real
   capture), empty, and markup it does not know."
  (:require [clojure.test :refer [deftest is testing]]
            [hive.connectors.ddg.promote.answer :as answer]
            [hive.connectors.ddg.promote.html :as html]
            [hive.connectors.ddg.promote.url :as url]
            [hive.connectors.ddg.schema :as s]
            [hive.connectors.ddg.test-support :as ts]
            [malli.core :as m]))

(deftest results-page
  (let [{:page/keys [kind rows] :as page} (html/parse-page (ts/fixture "results.html"))]
    (is (m/validate s/ParsedPage page))
    (is (= :results kind))
    (testing "the ad row is dropped, organic rows keep page order"
      (is (= ["https://clojure.org/reference/transducers"
              "https://www.braveclojure.com/core-async/?utm_source=ddg"
              "https://stackoverflow.com/questions/26317325/can-someone-explain-clojure-transducers-to-me-in-simple-terms"]
             (mapv :href rows))))
    (testing "title and snippet are the visible text"
      (is (= "Clojure - Transducers" (:title (first rows))))
      (is (re-find #"^Transducers are composable" (:snippet (first rows))))
      (is (= "Channels accept a transducer & more." (:snippet (second rows)))))))

(deftest captured-results-page
  (testing "a real page fetched 2026-11-30 through curl_cffi (Firefox), q=clojure transducers"
    (let [{:page/keys [kind rows] :as page} (html/parse-page (ts/fixture "results-capture.html"))]
      (is (m/validate s/ParsedPage page))
      (is (= :results kind))
      (is (= 9 (count rows)))
      (is (= "https://clojure.org/reference/transducers" (:href (first rows))))
      (is (not-any? #(re-find #"duckduckgo\.com/(l|y\.js)" (:href %)) rows)
          "every redirect is unwrapped and no ad survives"))))

(deftest anomaly-page
  (let [page (html/parse-page (ts/fixture "anomaly.html"))]
    (is (= {:page/kind :anomaly :page/rows []} page)))
  (testing "a 202 or an anomaly body is a challenge, never an empty result set"
    (is (= :ddg/challenged (:error (answer/page->answer "ddg-html" {:status 202 :body (ts/fixture "anomaly.html")}))))
    (is (= :ddg/challenged (:error (answer/page->answer "ddg-html" {:status 200 :body (ts/fixture "anomaly.html")}))))))

(deftest empty-page
  (is (= {:page/kind :empty :page/rows []} (html/parse-page (ts/fixture "empty.html"))))
  (is (= {:ok {:answer/provider "ddg-html" :answer/hits []}}
         (answer/page->answer "ddg-html" {:status 200 :body (ts/fixture "empty.html")}))))

(deftest unrecognized-page
  (is (= :unrecognized (:page/kind (html/parse-page "<html><body><p>hello</p></body></html>"))))
  (is (= :ddg/unrecognized-page (:error (answer/page->answer "ddg-html" {:status 200 :body "<p>x</p>"}))))
  (is (= :ddg/http-status (:error (answer/page->answer "ddg-html" {:status 500 :body ""})))))

(deftest results-become-hits
  (let [{:keys [ok]} (answer/page->answer "ddg-html" {:status 200 :body (ts/fixture "results.html")})]
    (is (m/validate s/ProviderAnswer ok))
    (is (= [1 2 3] (mapv :hit/position (:answer/hits ok))))
    (is (every? #(= "ddg-html" (:hit/provider %)) (:answer/hits ok)))))

(deftest unwrap-redirects
  (is (= "https://clojure.org/a b?x=1"
         (url/unwrap "//duckduckgo.com/l/?uddg=https%3A%2F%2Fclojure.org%2Fa%20b%3Fx%3D1&rut=abc")))
  (is (= "https://e.org/x" (url/unwrap "https://duckduckgo.com/l/?rut=1&uddg=https%3A%2F%2Fe.org%2Fx")))
  (is (= "https://e.org/plain" (url/unwrap "https://e.org/plain")))
  (is (= "https://e.org/rel" (url/unwrap "//e.org/rel")))
  (is (= "https://e.org/l/?uddg=keep" (url/unwrap "https://e.org/l/?uddg=keep"))
      "only DuckDuckGo's redirector is unwrapped"))

(deftest dedupe-keys
  (is (= (url/dedupe-key "https://www.Clojure.org/reference/transducers/")
         (url/dedupe-key "http://clojure.org/reference/transducers#top")
         (url/dedupe-key "https://clojure.org:443/reference/transducers?utm_source=x")))
  (is (not= (url/dedupe-key "https://clojure.org/a?page=1") (url/dedupe-key "https://clojure.org/a?page=2")))
  (is (= "not a url" (url/dedupe-key " Not a URL "))))
