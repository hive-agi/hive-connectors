(ns hive.connectors.ddg.adapter.upstream
  "Stratum 7, adapter: whatever answered `web search` before this addon
   (the `next` handler of the around! branch: Firecrawl/SearXNG when that
   addon is mounted, else the core's answer) as a SearchProvider.

   It is called with the caller's ORIGINAL params, so every param this
   connector does not read (categories, scrape_results, ...) still reaches
   it. The result set is cut to max_results later, by the merge."
  (:require [hive.connectors.ddg.port :as port]
            [hive.connectors.ddg.promote.answer :as answer]
            [malli.core :as m]))

;; SPDX-License-Identifier: MIT

(def default-id "upstream")

(defrecord UpstreamProvider [next-handler params]
  port/SearchProvider
  (-provider-id [_] default-id)
  (-search [_ _query]
    (answer/upstream->answer default-id (next-handler params))))

(defn provider
  "NEXT-HANDLER (an MCP tool handler) asked with PARAMS."
  [next-handler params]
  (->UpstreamProvider next-handler params))

(m/=> provider [:=> [:cat ifn? [:maybe :map]] port/Provider])
