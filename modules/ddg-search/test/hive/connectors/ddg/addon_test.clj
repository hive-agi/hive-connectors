(ns hive.connectors.ddg.addon-test
  "The addon end to end over stub gateways: the around! seam merges the
   upstream `web search` with the DuckDuckGo providers, health is honest,
   unmount restores the upstream answer."
  (:require [clojure.data.json :as json]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [hive-addon.protocol :as addon]
            [hive-addon.registry.commands :as commands]
            [hive.connectors.ddg.addon :as sut]
            [hive.connectors.ddg.test-support :as ts]))

(use-fixtures :each (fn [t] (commands/clear!) (commands/clear-branches!) (t) (commands/clear!) (commands/clear-branches!)))

(def firecrawl-answer
  {:content [{:type "text" :text (json/write-str {:provider "firecrawl" :results [{:url "https://clojure.org/reference/transducers/" :title "T" :snippet "s"}
                                                                                    {:url "https://only-firecrawl.org" :title "F" :snippet ""}]})}]})

(defn- contribute-upstream! [answer]
  (commands/contribute! "web" "hive.ingestor-firecrawl" {"search" {:handler (fn [_] answer)}}))

(defn- call [params] ((get-in (commands/get-commands "web") ["search" :handler]) params))

(defn- body [resp] (json/read-str (get-in resp [:content 0 :text]) :key-fn keyword))

(defn- mount [gw]
  (let [a (sut/make-addon)]
    (addon/initialize! a {:ddg/gateway gw :ddg/providers ["ddg-html" "ddgs:yahoo"]
                          :ddg/clock {:now-ms (constantly 1000000) :sleep! (fn [_])}})
    a))

(deftest merges-upstream-and-ddg
  (contribute-upstream! firecrawl-answer)
  (let [gw (ts/stub-gateway {:post (constantly {:ok {:status 200 :body (ts/fixture "results.html")}})
                             :ddgs (constantly {:ok [{"title" "Y" "href" "https://clojure.org/reference/transducers" "body" ""}]})})
        a (mount gw)
        out (body (call {"query" "clojure transducers" "max_results" 10}))]
    (is (= :around (get-in (sut/status a) [:web-search])))
    (is (= ["firecrawl" "ddg-html" "ddgs:yahoo"] (:answered out)))
    (is (= "https://clojure.org/reference/transducers/" (:url (first (:results out)))))
    (is (= ["firecrawl" "ddg-html" "ddgs:yahoo"] (:providers (first (:results out)))))
    (is (= 4 (:count out)))
    (is (= :ok (:status (addon/health a))))
    (testing "unmount restores the upstream answer"
      (addon/shutdown! a)
      (is (= firecrawl-answer (call {"query" "x"}))))))

(deftest challenged-ddg-is-reported-not-fatal
  (contribute-upstream! firecrawl-answer)
  (let [gw (ts/stub-gateway {:post (constantly {:ok {:status 202 :body (ts/fixture "anomaly.html")}})
                             :ddgs (constantly {:error :ddgs/failed :message "rate limited"})})
        a (mount gw)
        out (body (call {"query" "clojure"}))]
    (is (= ["firecrawl"] (:answered out)))
    (is (= {"ddg-html" "ddg/challenged" "ddgs:yahoo" "ddgs/failed"}
           (into {} (map (juxt :provider :reason)) (:failed out))))
    (testing "the challenged provider cools down and health says so"
      (is (= :degraded (:status (addon/health a))))
      (let [again (body (call {"query" "clojure"}))]
        (is (= "provider/cooling-down" (:reason (first (filter #(= "ddg-html" (:provider %)) (:failed again))))))))
    (addon/shutdown! a)))

(deftest missing-python-is-degraded-with-install-command
  (contribute-upstream! firecrawl-answer)
  (let [gw (ts/stub-gateway {:status {:python/state :degraded :python/executable "/x/python" :python/reused? true
                                      :python/missing ["ddgs (ModuleNotFoundError)"]
                                      :python/reason "Python modules missing" :python/install "uv pip install ..."}})
        a (mount gw)
        h (addon/health a)]
    (is (= :degraded (:status h)))
    (is (re-find #"uv pip install" (first (get-in h [:details :problems]))))
    (addon/shutdown! a)))

(deftest without-a-route-it-contributes-search-itself
  (let [gw (ts/stub-gateway {:post (constantly {:ok {:status 200 :body (ts/fixture "results.html")}})
                             :ddgs (constantly {:ok []})})
        a (mount gw)]
    (is (= :contributed (get-in (sut/status a) [:web-search])))
    (is (= 3 (:count (body (call {"query" "clojure"})))))
    (is (= :degraded (:status (addon/health a))))
    (addon/shutdown! a)
    (is (nil? (get (commands/get-commands "web") "search")))))

(deftest bad-params-answer-an-error
  (contribute-upstream! firecrawl-answer)
  (let [a (mount (ts/stub-gateway {}))]
    (is (:isError (call {"query" "x" "allowed_domains" 7})))
    (addon/shutdown! a)))
