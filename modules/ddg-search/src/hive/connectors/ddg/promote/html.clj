(ns hive.connectors.ddg.promote.html
  "Stratum 4, promote (pure): DuckDuckGo's HTML result page as data.

   The page html.duckduckgo.com/html/ answers a form POST with. Read here,
   in Clojure, from the string the Python boundary fetched: Python never
   parses. Four kinds of page, decided from the markup alone:

     :anomaly       the bot challenge (anomaly-modal), answered with HTTP 202
     :results       one or more organic result rows
     :empty         a results page with none (the no-results block)
     :unrecognized  none of the above: DuckDuckGo changed its markup

   Ads (result--ad, or a y.js click link) are dropped: they are not results."
  (:require [clojure.string :as str]
            [hive.connectors.ddg.promote.url :as url]
            [hive.connectors.ddg.schema :as s]
            [malli.core :as m])
  (:import (org.jsoup Jsoup)
           (org.jsoup.nodes Document Element)))

;; SPDX-License-Identifier: MIT

(defn- text-of [^Element el]
  (if el (str/trim (.text el)) ""))

(defn- anomaly? [^Document doc]
  (boolean (or (.selectFirst doc ".anomaly-modal__modal, .anomaly-modal__puzzle, #challenge-form")
               (.selectFirst doc "form[action*=anomaly]"))))

(defn- ad? [^Element row]
  (or (.hasClass row "result--ad")
      (boolean (.selectFirst row "a[href*=duckduckgo.com/y.js]"))))

(defn- row [^Element el]
  (when-let [^Element a (.selectFirst el "a.result__a")]
    (let [href (str/trim (.attr a "href"))]
      (when (seq href)
        {:title (text-of a)
         :href (url/unwrap href)
         :snippet (text-of (.selectFirst el ".result__snippet"))}))))

(defn parse-page
  "HTML, DuckDuckGo's result page, as {:page/kind :page/rows}."
  [html]
  (let [doc (Jsoup/parse (str html))]
    (if (anomaly? doc)
      {:page/kind :anomaly :page/rows []}
      (let [rows (into [] (comp (remove ad?) (keep row)) (.select doc "div.result"))]
        (cond
          (seq rows) {:page/kind :results :page/rows rows}
          (or (.selectFirst doc ".no-results")
              (.selectFirst doc "div.results, #links"))
          {:page/kind :empty :page/rows []}
          :else {:page/kind :unrecognized :page/rows []})))))

(m/=> parse-page [:=> [:cat :string] s/ParsedPage])
