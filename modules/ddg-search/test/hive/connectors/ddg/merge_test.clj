(ns hive.connectors.ddg.merge-test
  "Merge and de-duplication: examples and properties."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hive.connectors.ddg.promote.merge :as merge]
            [hive.connectors.ddg.promote.url :as url]
            [hive.connectors.ddg.schema :as s]
            [hive.connectors.ddg.test-support :as ts]
            [malli.core :as m]))

(deftest agreement-ranks-first
  (let [q (ts/query)
        out (merge/merge-answers
             q [["a" {:ok {:answer/provider "a" :answer/hits [(ts/hit "a" 1 "https://one.org/") (ts/hit "a" 2 "https://two.org")]}}]
                ["b" {:ok {:answer/provider "b" :answer/hits [(ts/hit "b" 1 "http://www.two.org/#x")]}}]
                ["c" {:error :ddg/challenged :message "challenge"}]])]
    (is (m/validate s/MergedAnswer out))
    (is (= ["https://two.org" "https://one.org/"] (mapv :url (:results out))))
    (is (= ["a" "b"] (:providers (first (:results out)))))
    (is (= ["a" "b"] (:answered out)))
    (is (= [{:failure/provider "c" :failure/reason :ddg/challenged :failure/message "challenge"}] (:failed out)))))

(deftest domain-filters
  (let [hits [(ts/hit "a" 1 "https://docs.clojure.org/x") (ts/hit "a" 2 "https://evil.com/y")]]
    (is (= ["https://docs.clojure.org/x"]
           (mapv :url (merge/merge-hits (ts/query {:query/allowed-domains ["clojure.org"]}) hits))))
    (is (= ["https://docs.clojure.org/x"]
           (mapv :url (merge/merge-hits (ts/query {:query/blocked-domains ["evil.com"]}) hits))))))

(def gen-url
  (gen/let [host (gen/elements ["a.org" "www.a.org" "b.net" "c.io"])
            scheme (gen/elements ["http" "https"])
            path (gen/elements ["" "/" "/x" "/x/" "/y"])
            frag (gen/elements ["" "#f"])]
    (str scheme "://" host path frag)))

(def gen-outcomes
  (gen/vector
   (gen/let [id (gen/elements ["p1" "p2" "p3"])
             ok? gen/boolean
             urls (gen/vector gen-url 0 6)]
     [id (if ok?
           {:ok {:answer/provider id
                 :answer/hits (vec (map-indexed (fn [i u] (ts/hit id (inc i) u)) urls))}}
           {:error :x/failed :message "down"})])
   0 4))

(defspec merged-urls-are-unique 200
  (prop/for-all [outcomes gen-outcomes]
    (let [out (merge/merge-answers (ts/query {:query/max-results 25}) outcomes)
          keys (map (comp url/dedupe-key :url) (:results out))]
      (and (m/validate s/MergedAnswer out)
           (= (count keys) (count (set keys)))))))

(defspec every-input-url-survives-once 200
  (prop/for-all [outcomes gen-outcomes]
    (let [out (merge/merge-answers (ts/query {:query/max-results 25}) outcomes)
          in (set (for [[_ res] outcomes h (get-in res [:ok :answer/hits])] (url/dedupe-key (:hit/url h))))]
      (= in (set (map (comp url/dedupe-key :url) (:results out)))))))

(defspec every-provider-is-answered-or-failed 200
  (prop/for-all [outcomes gen-outcomes]
    (let [out (merge/merge-answers (ts/query) outcomes)]
      (= (count outcomes) (+ (count (:answered out)) (count (:failed out)))))))

(defspec positions-are-1-to-n-and-capped 200
  (prop/for-all [outcomes gen-outcomes
                 n (gen/choose 1 25)]
    (let [{:keys [results]} (merge/merge-answers (ts/query {:query/max-results n}) outcomes)]
      (and (<= (count results) n)
           (= (range 1 (inc (count results))) (map :position results))))))

(defspec merge-is-deterministic-under-provider-order 100
  (prop/for-all [outcomes gen-outcomes]
    (let [q (ts/query {:query/max-results 25})]
      (testing "the same outcomes give the same answer twice"
        (= (merge/merge-answers q outcomes) (merge/merge-answers q outcomes))))))
