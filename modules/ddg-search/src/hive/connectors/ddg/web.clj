(ns hive.connectors.ddg.web
  "Stratum 8, facade: the seam into the host's `web search`.

   A runtime branch of hive-addon's command registry: `around!` over the path
   \"search\" of the tool \"web\", owned by this addon. The registry composes
   it into whatever answers `web search` (hive-mcp reads the composed tree on
   every call), so no host or sibling-addon namespace is named or changed
   here. The wrap receives `next`, the handler that answered before us
   (Firecrawl/SearXNG, or the core), and makes it ONE provider beside the
   DuckDuckGo ones: all are asked in parallel, merged and de-duplicated, and
   the answer says per result which providers returned it and which
   providers failed and why. A failing provider never fails the search.

   When the registry refuses the around (no host route and nobody
   contributed `search`), the addon contributes `search` itself: DuckDuckGo
   only, and health says so."
  (:require [clojure.data.json :as json]
            [hive-addon.registry.commands :as commands]
            [hive-dsl.result :as r]
            [hive.connectors.ddg.adapter.upstream :as upstream]
            [hive.connectors.ddg.collect :as collect]
            [hive.connectors.ddg.pipeline :as pipeline]
            [hive.connectors.ddg.promote.merge :as merge]
            [hive.connectors.ddg.port :as port]
            [hive.connectors.ddg.schema :as s]
            [malli.core :as m]))

;; SPDX-License-Identifier: MIT

(def tool-name "web")
(def path "search")

(defn- text-response [x]
  {:content [{:type "text" :text (json/write-str x :escape-slash false)}]})

(defn- error-response [text]
  {:isError true :content [{:type "text" :text text}]})

(def ^:private connector-params
  "Params this connector reads, advertised beside the upstream's."
  {"time_range" {:type "string" :enum ["day" "week" "month" "year"]
                 :description "Only pages from the past day, week, month or year"}
   "country" {:type "string" :pattern "^[A-Za-z]{2}$"
              :description "Search region, ISO 3166 two-letter code"}
   "lang" {:type "string" :pattern "^[A-Za-z]{2}$" :description "Result language, ISO 639 two-letter code"}})

(defn merged-handler
  "A `web search` handler: QUERY from the params, asked of
   (PROVIDERS-FN params) plus NEXT-HANDLER (nil when there is none), merged.
   TIMEOUT-MS bounds every provider."
  [providers-fn next-handler timeout-ms]
  (fn [params]
    (let [q (collect/query params)]
      (if (r/err? q)
        (error-response (:message q))
        (let [providers (cond-> (vec (providers-fn params))
                          next-handler (->> (cons (upstream/provider next-handler params)) vec))]
          (text-response (merge/->wire (pipeline/search providers (:ok q) timeout-ms))))))))

(m/=> merged-handler [:=> [:cat ifn? [:maybe ifn?] pos-int?] ifn?])

(defn wrap
  "The around! :wrap: (fn [next] handler)."
  [providers-fn timeout-ms]
  (fn [next-handler] (merged-handler providers-fn next-handler timeout-ms)))

(m/=> wrap [:=> [:cat ifn? pos-int?] ifn?])

(defn install!
  "Make OWNER's providers part of `web search`. Answers {:mode :around} or,
   when the registry refuses an around (no route to wrap), {:mode
   :contributed} after contributing `search` itself, DuckDuckGo only."
  [owner providers-fn timeout-ms]
  (let [verdict (commands/around! tool-name path {:owner owner :order 50
                                                  :wrap (wrap providers-fn timeout-ms)
                                                  :params connector-params})
        refused (some #(when (= owner (:owner %)) %) (commands/branch-refusals tool-name))]
    (if (and (:ok? verdict) (nil? refused) (seq (commands/get-commands tool-name)))
      {:mode :around}
      (do (commands/prune! tool-name path owner)
          (commands/contribute! tool-name owner
                                {path {:handler (merged-handler providers-fn nil timeout-ms)
                                       :description "Search the web through DuckDuckGo (no other search provider is mounted)."
                                       :params (merge {"query" {:type "string" :minLength 1}
                                                       "max_results" {:type "integer" :minimum 1 :maximum 25}}
                                                      connector-params)
                                       :required ["query"]}})
          {:mode :contributed :reason (or (:reason refused) (:reason verdict) :branch/no-route)}))))

(m/=> install! [:=> [:cat :string ifn? pos-int?] [:map [:mode [:enum :around :contributed]]]])

(defn uninstall!
  [owner]
  (commands/prune! tool-name path owner)
  (commands/retract! tool-name owner)
  nil)

(m/=> uninstall! [:=> [:cat :string] :nil])
