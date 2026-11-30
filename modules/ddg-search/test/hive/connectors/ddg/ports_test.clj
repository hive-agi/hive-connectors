(ns hive.connectors.ddg.ports-test
  "Port contract tests: every SearchProvider answers a Result of a
   ProviderAnswer and never throws; adapters over a stub gateway; politeness;
   the fan-out never lets one provider fail the search; collect's params."
  (:require [clojure.test :refer [deftest is testing]]
            [hive.connectors.ddg.adapter.ddg-html :as ddg-html]
            [hive.connectors.ddg.adapter.ddgs :as ddgs]
            [hive.connectors.ddg.adapter.upstream :as upstream]
            [hive.connectors.ddg.collect :as collect]
            [hive.connectors.ddg.pipeline :as pipeline]
            [hive.connectors.ddg.port :as port]
            [hive.connectors.ddg.schema :as s]
            [hive.connectors.ddg.test-support :as ts]
            [malli.core :as m]))

(defn- contract-holds? [provider]
  (let [res (port/search provider (ts/query))]
    (and (m/validate s/AnswerResult res)
         (m/validate s/ProviderId (port/provider-id provider)))))

(deftest every-adapter-meets-the-provider-contract
  (let [ok-gw (ts/stub-gateway {:post (constantly {:ok {:status 200 :body (ts/fixture "results.html")}})
                                :ddgs (constantly {:ok [{"title" "T" "href" "https://a.org" "body" "B"}]})})
        bad-gw (ts/stub-gateway {:post (constantly {:ok {:status 202 :body (ts/fixture "anomaly.html")}})
                                 :ddgs (constantly {:error :ddgs/failed :message "boom"})})]
    (doseq [p [(ddg-html/provider ok-gw) (ddgs/provider ok-gw "yahoo")
               (ddg-html/provider bad-gw) (ddgs/provider bad-gw "yahoo")
               (upstream/provider (constantly {:content [{:type "text" :text "{\"provider\":\"firecrawl\",\"results\":[{\"url\":\"https://x.org\",\"title\":\"X\"}]}"}]}) {})
               (upstream/provider (constantly {:isError true :content [{:type "text" :text "Firecrawl request failed."}]}) {})
               (upstream/provider (fn [_] (throw (ex-info "kaput" {}))) {})
               (ts/stub-provider "thrower" (fn [_] (throw (RuntimeException. "x"))))]]
      (is (contract-holds? p) (str (port/provider-id p))))))

(deftest ddg-html-sends-one-polite-form
  (let [gw (ts/stub-gateway {:post (constantly {:ok {:status 200 :body (ts/fixture "results.html")}})})
        res (port/search (ddg-html/provider gw) (ts/query {:query/time-range "week" :query/region "de-de"}))]
    (is (= 3 (count (get-in res [:ok :answer/hits]))))
    (is (= [[:post-form {:url "https://html.duckduckgo.com/html/"
                         :fields {"q" "clojure transducers" "b" "" "kl" "de-de" "df" "w"}
                         :headers {"Referer" "https://html.duckduckgo.com/"}}]]
           @(:calls gw)))))

(deftest ddgs-maps-filters
  (let [gw (ts/stub-gateway {:ddgs (constantly {:ok [{"title" "T" "href" "https://a.org" "body" "B"} {"href" ""}]})})
        res (port/search (ddgs/provider gw "yahoo") (ts/query {:query/time-range "month"}))]
    (is (= ["https://a.org"] (mapv :hit/url (get-in res [:ok :answer/hits]))))
    (is (= "ddgs:yahoo" (get-in res [:ok :answer/provider])))
    (is (= {:query "clojure transducers" :backend "yahoo" :region "wt-wt" :timelimit "m" :max-results 10}
           (second (first @(:calls gw)))))))

(deftest upstream-names-itself-and-reports-errors
  (let [ok (port/search (upstream/provider (constantly {:content [{:type "text" :text "{\"provider\":\"firecrawl\",\"warnings\":[\"w\"],\"results\":[{\"url\":\"https://x.org\"}]}"}]}) {}) (ts/query))]
    (is (= "firecrawl" (get-in ok [:ok :answer/provider])))
    (is (= ["firecrawl: w"] (get-in ok [:ok :answer/warnings]))))
  (is (= {:error :upstream/failed :message "No core web search backend."}
         (port/search (upstream/provider (constantly {:isError true :content [{:type "text" :text "No core web search backend.\nmore"}]}) {}) (ts/query)))))

(deftest a-failing-provider-never-fails-the-search
  (let [slow (ts/stub-provider "slow" (fn [_] (Thread/sleep 2000) {:ok {:answer/provider "slow" :answer/hits []}}))
        good (ts/stub-provider "good" (constantly {:ok {:answer/provider "good" :answer/hits [(ts/hit "good" 1 "https://a.org")]}}))
        boom (ts/stub-provider "boom" (fn [_] (throw (ex-info "boom" {}))))
        out (pipeline/search [slow good boom] (ts/query) 300)]
    (is (= ["https://a.org"] (mapv :url (:results out))))
    (is (= ["good"] (:answered out)))
    (is (= {"slow" :provider/timeout "boom" :provider/threw}
           (into {} (map (juxt :failure/provider :failure/reason)) (:failed out))))))

(deftest politeness-gap-and-cooldown
  (let [now (atom 0)
        slept (atom [])
        policy {:ddg/min-gap-ms 2000 :ddg/max-wait-ms 4000 :ddg/cooldown-ms 600000
                :ddg/cooldown-reasons #{:ddg/challenged}}
        answers (atom [{:ok {:answer/provider "p" :answer/hits []}}
                       {:error :ddg/challenged :message "202"}])
        inner (ts/stub-provider "p" (fn [_] (let [a (first @answers)] (swap! answers rest) a)))
        p (pipeline/polite inner policy (atom {}) #(deref now) #(do (swap! slept conj %) (swap! now + %)))]
    (is (contains? (port/search p (ts/query)) :ok))
    (swap! now + 500)
    (testing "the second request waits out the gap"
      (is (= :ddg/challenged (:error (port/search p (ts/query)))))
      (is (= [1500] @slept)))
    (testing "after a challenge the provider is skipped, not asked"
      (swap! now + 1000)
      (is (= :provider/cooling-down (:error (port/search p (ts/query)))))
      (is (= 2 (count @(:calls inner)))))
    (testing "the cooldown ends"
      (swap! now + 600000)
      (reset! answers [{:ok {:answer/provider "p" :answer/hits []}}])
      (is (contains? (port/search p (ts/query)) :ok)))))

(deftest collect-accepts-lists-as-text
  (doseq [v [["w3.org" "mdn.io"] "[\"w3.org\",\"mdn.io\"]" "w3.org, mdn.io" "w3.org mdn.io"]]
    (is (= ["w3.org" "mdn.io"] (get-in (collect/query {"query" "x" "allowed_domains" v}) [:ok :query/allowed-domains]))
        (pr-str v)))
  (is (= ["w3.org"] (get-in (collect/query {:query "x" :blocked_domains "w3.org"}) [:ok :query/blocked-domains])))
  (is (= :params/invalid-list (:error (collect/query {"query" "x" "allowed_domains" 3}))))
  (is (= :params/invalid (:error (collect/query {"query" ""}))))
  (is (= {:query/text "x" :query/max-results 5 :query/region "de-de" :query/time-range "day"
          :query/allowed-domains [] :query/blocked-domains []}
         (:ok (collect/query {"query" "x" "max_results" "5" "country" "DE" "lang" "de" "time_range" "day"})))))

(deftest settings-defaults-and-validation
  (let [{:keys [ok]} (collect/settings {} "/home/u")]
    (is (= "/home/u/.local/share/hive-connectors/ddg-venv/bin/python" (:ddg/python ok)))
    (is (m/validate s/Settings ok)))
  (is (= "/v/bin/python" (get-in (collect/settings {:ddg/venv "/v"} "/h") [:ok :ddg/python])))
  (is (= :config/invalid (:error (collect/settings {:ddg/min-gap-ms -1} "/h")))))
