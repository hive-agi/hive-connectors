(ns hive.connectors.ddg.promote.merge
  "Stratum 4, promote (pure): many providers' Results as one answer.

   De-duplicated by `url/dedupe-key`. Ranked by agreement first (how many
   providers returned the URL), then by the best position any provider gave
   it, then by first appearance in provider order, so the order is total
   and does not depend on which provider answered first in wall time.
   Domain filters are applied here, after the merge, because not every
   provider can express them."
  (:require [hive-dsl.result :as r]
            [hive.connectors.ddg.promote.url :as url]
            [hive.connectors.ddg.schema :as s]
            [malli.core :as m]))

;; SPDX-License-Identifier: MIT

(defn failure
  "The Failure of PROVIDER for an Err RESULT."
  [provider result]
  {:failure/provider provider
   :failure/reason (:error result)
   :failure/message (or (:message result) (str (:error result)))})

(m/=> failure [:=> [:cat s/ProviderId s/Err] s/Failure])

(defn- fold-hit [acc [order {:hit/keys [url title snippet provider position]}]]
  (let [k (url/dedupe-key url)]
    (if-let [{:keys [providers] :as seen} (get-in acc [:by-key k])]
      (assoc-in acc [:by-key k]
                (cond-> (assoc seen :best (min (:best seen) position))
                  (not (some #{provider} providers)) (update :providers conj provider)
                  (and (empty? (:snippet seen)) (seq snippet)) (assoc :snippet snippet)
                  (and (empty? (:title seen)) (seq title)) (assoc :title title)))
      (-> acc
          (update :order conj k)
          (assoc-in [:by-key k] {:title title :url url :snippet snippet :providers [provider]
                                 :best position :first order})))))

(defn- allowed? [{:query/keys [allowed-domains blocked-domains]} u]
  (and (or (empty? allowed-domains) (some #(url/on-domain? % u) allowed-domains))
       (not-any? #(url/on-domain? % u) blocked-domains)))

(defn merge-hits
  "HITS (provider order) de-duplicated, filtered by QUERY's domains, ranked
   and cut to its :query/max-results, positions renumbered from 1."
  [query hits]
  (let [{:keys [order by-key]} (reduce fold-hit {:order [] :by-key {}} (map-indexed vector hits))]
    (->> order
         (map by-key)
         (filter #(allowed? query (:url %)))
         (sort-by (juxt (comp - count :providers) :best :first))
         (take (:query/max-results query))
         (map-indexed (fn [i h] (-> (select-keys h [:title :url :snippet :providers])
                                    (assoc :position (inc i)))))
         vec)))

(m/=> merge-hits [:=> [:cat s/Query [:sequential s/Hit]] [:vector s/MergedHit]])

(defn merge-answers
  "OUTCOMES, [[provider-id Result] ...] in provider order, as the
   MergedAnswer for QUERY: every Ok's hits merged, every Err a Failure."
  [query outcomes]
  (let [oks (keep (fn [[_ res]] (when (r/ok? res) (:ok res))) outcomes)
        results (merge-hits query (mapcat :answer/hits oks))]
    {:query (:query/text query)
     :count (count results)
     :results results
     :answered (mapv :answer/provider oks)
     :failed (into [] (keep (fn [[id res]] (when (r/err? res) (failure id res)))) outcomes)
     :warnings (into [] (mapcat :answer/warnings) oks)}))

(defn ->wire
  "ANSWER as the JSON the caller reads: each failure as {provider reason
   message}, the reason as \"ns/name\" text; :warnings only when there are."
  [answer]
  (let [failed (mapv (fn [{:failure/keys [provider reason message]}]
                       {:provider provider
                        :reason (if (namespace reason) (str (namespace reason) "/" (name reason)) (name reason))
                        :message message})
                     (:failed answer))]
    (cond-> (assoc answer :failed failed)
      (empty? (:warnings answer)) (dissoc :warnings))))

(m/=> ->wire [:=> [:cat s/MergedAnswer]
              [:map [:failed [:vector [:map [:provider :string] [:reason :string] [:message :string]]]]]])

(m/=> merge-answers [:=> [:cat s/Query [:sequential [:tuple s/ProviderId s/AnswerResult]]] s/MergedAnswer])
