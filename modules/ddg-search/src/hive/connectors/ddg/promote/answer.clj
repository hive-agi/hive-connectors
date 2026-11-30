(ns hive.connectors.ddg.promote.answer
  "Stratum 4, promote (pure): each provider's raw output as a ProviderAnswer.

     page->answer      a fetched DuckDuckGo HTML page (status + body)
     ddgs->answer      ddgs text() rows
     upstream->answer  the MCP response of whatever answered `web search`
                       before this addon (Firecrawl/SearXNG)

   Every function answers a hive-dsl Result: a challenge, an unreadable page
   or an upstream error is an Err with a :reason the pipeline reports, never
   an exception and never a silent []."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [hive-dsl.result :as r]
            [hive.connectors.ddg.promote.html :as html]
            [hive.connectors.ddg.schema :as s]
            [malli.core :as m]))

;; SPDX-License-Identifier: MIT

(def max-message-chars 300)

(defn trim-message
  "TEXT as one caller-facing line: first non-blank line, capped."
  [text]
  (let [line (or (first (remove str/blank? (str/split-lines (str text)))) "")
        line (str/trim line)]
    (if (> (count line) max-message-chars)
      (str (subs line 0 (dec max-message-chars)) "…")
      line)))

(m/=> trim-message [:=> [:cat [:maybe :string]] :string])

(defn- hits [provider rows]
  (into []
        (map-indexed (fn [i {:keys [title href snippet]}]
                       {:hit/title (str title) :hit/url (str href) :hit/snippet (str snippet)
                        :hit/provider provider :hit/position (inc i)}))
        rows))

(defn page->answer
  "PROVIDER's answer from DuckDuckGo's RESPONSE {:status :body}. HTTP 202 or
   the anomaly page is :ddg/challenged; any other non-200 is :ddg/http-status;
   a page with no recognisable result block is :ddg/unrecognized-page."
  [provider {:keys [status body]}]
  (let [{:page/keys [kind rows]} (html/parse-page body)]
    (cond
      (or (= 202 status) (= :anomaly kind))
      (r/err :ddg/challenged
             {:message (str "DuckDuckGo answered its bot challenge (HTTP " status ")")})

      (not= 200 status)
      (r/err :ddg/http-status {:message (str "DuckDuckGo answered HTTP " status)})

      (= :unrecognized kind)
      (r/err :ddg/unrecognized-page
             {:message "DuckDuckGo's page has no result block this parser knows (markup changed?)"})

      :else
      (r/ok {:answer/provider provider :answer/hits (hits provider rows)}))))

(m/=> page->answer [:=> [:cat s/ProviderId s/HttpResponse] s/AnswerResult])

(defn ddgs->answer
  "PROVIDER's answer from ddgs text() ROWS ({\"title\" \"href\" \"body\"})."
  [provider rows]
  (r/ok {:answer/provider provider
         :answer/hits (hits provider
                            (for [row rows
                                  :let [href (get row "href")]
                                  :when (and (string? href) (not (str/blank? href)))]
                              {:title (get row "title" "") :href href :snippet (get row "body" "")}))}))

(m/=> ddgs->answer [:=> [:cat s/ProviderId [:sequential s/DdgsRow]] s/AnswerResult])

(defn response-text
  "The text of an MCP RESPONSE: its :text, else its :content text items."
  [response]
  (cond
    (string? (:text response)) (:text response)
    (sequential? (:content response))
    (str/join "\n" (keep #(when (string? (:text %)) (:text %)) (:content response)))
    :else ""))

(m/=> response-text [:=> [:cat :any] :string])

(defn upstream->answer
  "The answer of the `web search` handler this addon wraps, from its MCP
   RESPONSE. Its JSON :provider names it (\"firecrawl\"), else DEFAULT-ID.
   An error response is :upstream/failed with its first line; a body that is
   not the {:results [...]} JSON is :upstream/unrecognized."
  [default-id response]
  (let [text (response-text response)]
    (if (and (map? response) (:isError response))
      (r/err :upstream/failed {:message (trim-message text)})
      (let [parsed (try (json/read-str text :key-fn keyword) (catch Exception _ nil))
            rows (:results parsed)]
        (if-not (and (map? parsed) (sequential? rows))
          (r/err :upstream/unrecognized
                 {:message (str "the upstream web search answered text that is not a result set: "
                                (trim-message text))})
          (let [id (let [p (:provider parsed)] (if (and (string? p) (seq p)) p default-id))]
            (r/ok (cond-> {:answer/provider id
                           :answer/hits (hits id (for [{:keys [url title snippet]} rows
                                                       :when (and (string? url) (seq url))]
                                                   {:title (or title "") :href url :snippet (or snippet "")}))}
                    (seq (:warnings parsed))
                    (assoc :answer/warnings (mapv #(str id ": " %) (filter string? (:warnings parsed))))))))))))

(m/=> upstream->answer [:=> [:cat s/ProviderId :any] s/AnswerResult])
