(ns hive.connectors.ddg.collect
  "Stratum 3, collect (pure): settings from the addon config, and the
   `web search` params as a Query.

   List params accept text as well as lists (the `web` contract: a client
   holding a compact schema sends an undeclared list as text): a real list,
   a JSON array as text, comma- or space-separated text, or one value."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [hive-dsl.result :as r]
            [hive.connectors.ddg.schema :as s]
            [malli.core :as m]
            [malli.error :as me]))

;; SPDX-License-Identifier: MIT

(def default-venv "~/.local/share/hive-connectors/ddg-venv")

(def default-settings
  {:ddg/venv default-venv
   :ddg/python (str default-venv "/bin/python")
   :ddg/providers ["ddg-html" "ddgs:yahoo"]
   :ddg/impersonate "firefox"
   :ddg/request-timeout-s 15
   :ddg/timeout-ms 20000
   :ddg/min-gap-ms 2000
   :ddg/max-wait-ms 4000
   :ddg/cooldown-ms 600000
   :ddg/cooldown-reasons #{:ddg/challenged}})

(defn- expand-home [home p]
  (if (and (string? p) (str/starts-with? p "~/")) (str home (subs p 1)) p))

(defn settings
  "Result of the Settings for CFG (the addon config map, keys :ddg/*) over
   `default-settings`, ~ expanded against HOME. :ddg/venv alone also moves
   :ddg/python to its bin/python."
  [cfg home]
  (let [own (into {} (filter (fn [[k _]] (= "ddg" (namespace k)))) cfg)
        own (cond-> own
              (and (:ddg/venv own) (not (:ddg/python own)))
              (assoc :ddg/python (str (:ddg/venv own) "/bin/python")))
        merged (-> (merge default-settings own)
                   (update :ddg/venv #(expand-home home %))
                   (update :ddg/python #(expand-home home %))
                   (update :ddg/providers vec)
                   (update :ddg/cooldown-reasons set))]
    (if (m/validate s/Settings merged)
      (r/ok merged)
      (r/err :config/invalid {:message (pr-str (me/humanize (m/explain s/Settings merged)))}))))

(m/=> settings [:=> [:cat :map :string] (s/result-of s/Settings)])

(defn- param [params k]
  (let [v (get params k (get params (keyword k)))]
    (when-not (and (string? v) (str/blank? v)) v)))

(defn coerce-list
  "Result of VALUE, list param NAME, as a vector of trimmed non-blank strings."
  [pname value]
  (let [refuse #(r/err :params/invalid-list
                       {:message (str pname " must be a list of strings (got " % "), e.g. "
                                      "[\"w3.org\", \"mdn.io\"], \"[\\\"w3.org\\\"]\", \"w3.org,mdn.io\" or \"w3.org\".")})
        clean (fn [xs] (when (every? string? xs)
                         (into [] (comp (map str/trim) (remove str/blank?)) xs)))]
    (cond
      (nil? value) (r/ok [])
      (sequential? value) (if-let [xs (clean value)] (r/ok xs) (refuse "a non-string item"))
      (string? value)
      (let [t (str/trim value)]
        (if (str/starts-with? t "[")
          (let [v (try (json/read-str t) (catch Exception _ ::bad))]
            (if-let [xs (and (sequential? v) (clean v))] (r/ok xs) (refuse "text that is not a JSON array of strings")))
          (r/ok (clean (str/split t #"[\s,]+")))))
      :else (refuse (str (type value))))))

(m/=> coerce-list [:=> [:cat :string :any] (s/result-of [:vector :string])])

(def default-max-results 10)

(defn- int-param [v]
  (cond (integer? v) v
        (and (string? v) (re-matches #"\s*\d{1,3}\s*" v)) (parse-long (str/trim v))
        :else v))

(defn- region [params]
  (let [country (some-> (param params "country") str str/lower-case str/trim)
        lang (or (some-> (param params "lang") str str/lower-case str/trim) "en")]
    (if (and country (re-matches #"[a-z]{2}" country) (re-matches #"[a-z]{2}" lang))
      (str country "-" lang)
      "wt-wt")))

(defn query
  "Result of the Query the `web search` PARAMS (string or keyword keys) ask:
   query, max_results, allowed_domains, blocked_domains, time_range,
   country, lang. Unknown params are ignored (the wrapped handler reads them)."
  [params]
  (r/let-ok [allowed (coerce-list "allowed_domains" (param params "allowed_domains"))
             blocked (coerce-list "blocked_domains" (param params "blocked_domains"))]
    (let [q (cond-> {:query/text (some-> (param params "query") str str/trim)
                     :query/max-results (or (int-param (param params "max_results")) default-max-results)
                     :query/region (region params)
                     :query/allowed-domains allowed
                     :query/blocked-domains blocked}
              (param params "time_range") (assoc :query/time-range (param params "time_range")))]
      (if (m/validate s/Query q)
        (r/ok q)
        (r/err :params/invalid {:message (str "invalid web search params: "
                                              (pr-str (me/humanize (m/explain s/Query q))))})))))

(m/=> query [:=> [:cat [:maybe :map]] (s/result-of s/Query)])
