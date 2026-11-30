(ns hive.connectors.ddg.adapter.ddg-html
  "Stratum 7, adapter: DuckDuckGo's HTML result page as a SearchProvider.

   One form POST per query page to html.duckduckgo.com/html/ (fields q, b,
   kl, plus df for a time range), fetched through the PythonGateway
   (curl_cffi, Firefox impersonation: DuckDuckGo rejects by TLS fingerprint).
   The page is parsed in Clojure (promote.html); Python only fetches."
  (:require [hive-dsl.result :as r]
            [hive.connectors.ddg.port :as port]
            [hive.connectors.ddg.promote.answer :as answer]
            [hive.connectors.ddg.schema :as s]
            [malli.core :as m]))

;; SPDX-License-Identifier: MIT

(def provider-id "ddg-html")

(def endpoint "https://html.duckduckgo.com/html/")

(def time-range->df {"day" "d" "week" "w" "month" "m" "year" "y"})

(defn form-request
  "The one FormRequest QUERY makes."
  [{:query/keys [text region time-range]}]
  {:url endpoint
   :fields (cond-> {"q" text "b" "" "kl" region}
             time-range (assoc "df" (time-range->df time-range)))
   :headers {"Referer" "https://html.duckduckgo.com/"}})

(m/=> form-request [:=> [:cat s/Query] s/FormRequest])

(defrecord DdgHtmlProvider [gateway]
  port/SearchProvider
  (-provider-id [_] provider-id)
  (-search [_ query]
    (r/bind (port/post-form gateway (form-request query))
            #(answer/page->answer provider-id %))))

(defn provider
  [gateway]
  (->DdgHtmlProvider gateway))

(m/=> provider [:=> [:cat port/Gateway] port/Provider])
