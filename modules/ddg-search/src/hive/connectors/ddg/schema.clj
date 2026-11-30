(ns hive.connectors.ddg.schema
  "Stratum 1, value objects. Every value that crosses a stratum boundary of
   the DuckDuckGo connector has a named malli schema here, and every public
   function names these schemas in its `m/=>` contract.

   Nothing here calls anything: schemas only.")

;; SPDX-License-Identifier: MIT

(def ProviderId
  "Who answered: \"ddg-html\", \"ddgs:<backend>\", \"firecrawl\", \"upstream\"."
  [:string {:min 1 :max 64}])

(def TimeRange [:enum "day" "week" "month" "year"])

(def Domain [:string {:min 1 :max 253}])

(def Query
  "One search, as every provider reads it. :query/region is a DDG kl code
   (\"us-en\", \"wt-wt\" = no region)."
  [:map
   [:query/text [:string {:min 1 :max 400}]]
   [:query/max-results [:int {:min 1 :max 25}]]
   [:query/region [:re #"^[a-z]{2}-[a-z]{2}$"]]
   [:query/time-range {:optional true} [:maybe TimeRange]]
   [:query/allowed-domains [:vector Domain]]
   [:query/blocked-domains [:vector Domain]]])

(def Hit
  "One result row from one provider. :hit/position is the provider's rank."
  [:map
   [:hit/title :string]
   [:hit/url [:string {:min 1}]]
   [:hit/snippet :string]
   [:hit/provider ProviderId]
   [:hit/position [:int {:min 1}]]])

(def ProviderAnswer
  [:map
   [:answer/provider ProviderId]
   [:answer/hits [:vector Hit]]
   [:answer/warnings {:optional true} [:vector :string]]])

(def Failure
  "Why a provider gave no answer. Shown to the caller, so :failure/message
   is fixed or trimmed text, never a stack trace."
  [:map
   [:failure/provider ProviderId]
   [:failure/reason :keyword]
   [:failure/message :string]])

(def Err
  "A hive-dsl Result error as the ports answer it."
  [:map [:error :keyword] [:message {:optional true} :string]])

(defn result-of
  "The Result schema whose :ok is SCHEMA."
  [schema]
  [:or [:map [:ok schema]] Err])

(def AnswerResult (result-of ProviderAnswer))

(def MergedHit
  "One de-duplicated result in the final answer. :providers lists every
   provider that returned it, in provider order."
  [:map
   [:title :string]
   [:url [:string {:min 1}]]
   [:snippet :string]
   [:position [:int {:min 1}]]
   [:providers [:vector {:min 1} ProviderId]]])

(def MergedAnswer
  [:map
   [:query :string]
   [:count [:int {:min 0}]]
   [:results [:vector MergedHit]]
   [:answered [:vector ProviderId]]
   [:failed [:vector Failure]]
   [:warnings [:vector :string]]])

(def DdgRow
  "One result row parsed out of DuckDuckGo's HTML page."
  [:map [:title :string] [:href [:string {:min 1}]] [:snippet :string]])

(def PageKind [:enum :results :empty :anomaly :unrecognized])

(def ParsedPage
  [:map [:page/kind PageKind] [:page/rows [:vector DdgRow]]])

(def HttpResponse
  "What the Python boundary answers for one form POST."
  [:map [:status :int] [:body :string]])

(def FormRequest
  [:map
   [:url [:string {:min 1}]]
   [:fields [:map-of :string :string]]
   [:headers [:map-of :string :string]]])

(def DdgsRequest
  [:map
   [:query :string]
   [:backend [:string {:min 1}]]
   [:region :string]
   [:timelimit {:optional true} [:maybe [:enum "d" "w" "m" "y"]]]
   [:max-results [:int {:min 1}]]])

(def DdgsRow
  "A ddgs text() row as libpython-clj hands it over (string keys)."
  [:map-of :string :any])

(def PoliteState
  [:map
   [:last-request-ms {:optional true} [:maybe :int]]
   [:cooldown-until-ms {:optional true} [:maybe :int]]
   [:cooldown-reason {:optional true} [:maybe :keyword]]])

(def Admission
  [:map
   [:decision [:enum :go :wait :skip]]
   [:wait-ms {:optional true} :int]
   [:reason {:optional true} :keyword]
   [:message {:optional true} :string]])

(def Settings
  [:map
   [:ddg/python :string]
   [:ddg/venv :string]
   [:ddg/providers [:vector [:string {:min 1}]]]
   [:ddg/impersonate [:string {:min 1}]]
   [:ddg/request-timeout-s [:int {:min 1 :max 120}]]
   [:ddg/timeout-ms [:int {:min 100 :max 120000}]]
   [:ddg/min-gap-ms [:int {:min 0}]]
   [:ddg/max-wait-ms [:int {:min 0}]]
   [:ddg/cooldown-ms [:int {:min 0}]]
   [:ddg/cooldown-reasons [:set :keyword]]])

(def PythonStatus
  "What health says about the embedded interpreter."
  [:map
   [:python/state [:enum :not-started :ready :degraded :unavailable]]
   [:python/executable {:optional true} [:maybe :string]]
   [:python/version {:optional true} [:maybe :string]]
   [:python/reused? {:optional true} :boolean]
   [:python/missing {:optional true} [:vector :string]]
   [:python/reason {:optional true} :string]
   [:python/install {:optional true} :string]])

(def McpResponse
  "A tool answer: {:content [{:type \"text\" :text ..}]} or {:type :text}."
  [:map-of :keyword :any])
