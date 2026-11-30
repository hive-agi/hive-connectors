(ns hive.connectors.ddg.test-support
  "Stubs and recording decorators for the two ports. No with-redefs: every
   seam is a constructor argument."
  (:require [clojure.java.io :as io]
            [hive.connectors.ddg.port :as port]))

(defn fixture [name]
  (slurp (io/file "test-resources/fixtures/ddg" name)))

(defrecord StubGateway [status post ddgs calls]
  port/PythonGateway
  (-status [_] status)
  (-post-form [_ req] (swap! calls conj [:post-form req]) (post req))
  (-ddgs-text [_ req] (swap! calls conj [:ddgs-text req]) (ddgs req)))

(defn stub-gateway
  "A PythonGateway answering POST with (POST req) and ddgs with (DDGS req)."
  [{:keys [status post ddgs]}]
  (->StubGateway (or status {:python/state :ready :python/executable "/stub/python" :python/reused? false})
                 (or post (constantly {:error :stub/no-post :message "no post stub"}))
                 (or ddgs (constantly {:error :stub/no-ddgs :message "no ddgs stub"}))
                 (atom [])))

(defrecord StubProvider [id answer calls]
  port/SearchProvider
  (-provider-id [_] id)
  (-search [_ q] (swap! calls conj q) (answer q)))

(defn stub-provider [id answer]
  (->StubProvider id answer (atom [])))

(defn hit [provider position url]
  {:hit/title (str "t " url) :hit/url url :hit/snippet "" :hit/provider provider :hit/position position})

(defn query
  ([] (query {}))
  ([over]
   (merge {:query/text "clojure transducers" :query/max-results 10 :query/region "wt-wt"
           :query/allowed-domains [] :query/blocked-domains []}
          over)))
