(ns hive.connectors.ddg.promote.url
  "Stratum 4, promote (pure): DuckDuckGo redirect links and URL identity.

   DuckDuckGo's HTML page links every result through its redirector,
   //duckduckgo.com/l/?uddg=<percent-encoded target>&rut=<token>.
   `unwrap` answers the target. `dedupe-key` is what two providers' URLs are
   compared by: the same page reached over http or https, with or without
   www., a default port, a trailing slash, a fragment or tracking params is
   ONE result."
  (:require [clojure.string :as str]
            [malli.core :as m])
  (:import (java.net URI URLDecoder)
           (java.nio.charset StandardCharsets)))

;; SPDX-License-Identifier: MIT

(defn- decode [s]
  (try (URLDecoder/decode ^String s StandardCharsets/UTF_8)
       (catch IllegalArgumentException _ s)))

(defn- query-params
  "The query string of HREF as [[k v] ...], undecoded, in order."
  [href]
  (when-let [i (str/index-of href "?")]
    (let [q (subs href (inc i))
          q (if-let [h (str/index-of q "#")] (subs q 0 h) q)]
      (for [pair (str/split q #"&")
            :when (seq pair)
            :let [[k v] (str/split pair #"=" 2)]]
        [k (or v "")]))))

(defn- redirector? [href]
  (boolean (re-find #"^(?:https?:)?(?://(?:html\.)?duckduckgo\.com)?/l/\?" href)))

(defn unwrap
  "The target of a DuckDuckGo redirect HREF (its uddg= param, decoded), else
   HREF itself, with a scheme-relative //host prefixed https:."
  [href]
  (let [href (str/trim (str href))
        target (when (redirector? href)
                 (some (fn [[k v]] (when (= "uddg" k) (decode v))) (query-params href)))
        url (or (not-empty target) href)]
    (if (str/starts-with? url "//") (str "https:" url) url)))

(m/=> unwrap [:=> [:cat :string] :string])

(def tracking-param?
  "Query params that never change which page a URL names."
  (some-fn #(str/starts-with? % "utm_") #{"fbclid" "gclid" "msclkid" "ref_src" "rut"}))

(defn- default-port? [scheme port]
  (or (= -1 port) (and (= "http" scheme) (= 80 port)) (and (= "https" scheme) (= 443 port))))

(defn dedupe-key
  "The identity of URL across providers: lower-case host without www., no
   scheme, no default port, no fragment, no tracking params, no trailing
   slash. Text that is not a URL is its own key, trimmed and lower-cased."
  [url]
  (let [raw (str/trim (str url))]
    (try
      (let [u (URI. raw)
            scheme (some-> (.getScheme u) str/lower-case)
            host (some-> (.getHost u) str/lower-case (str/replace #"^www\." ""))]
        (if-not (and host (#{"http" "https"} scheme))
          (str/lower-case raw)
          (let [port (.getPort u)
                path (str/replace (or (.getRawPath u) "") #"/+$" "")
                query (->> (query-params raw)
                           (remove (comp tracking-param? first))
                           (map (fn [[k v]] (str k "=" v)))
                           (str/join "&"))]
            (str host
                 (when-not (default-port? scheme port) (str ":" port))
                 path
                 (when (seq query) (str "?" query))))))
      (catch Exception _ (str/lower-case raw)))))

(m/=> dedupe-key [:=> [:cat :string] :string])

(defn host
  "The lower-case host of URL without www., or nil."
  [url]
  (try (some-> (URI. (str/trim (str url))) .getHost str/lower-case (str/replace #"^www\." ""))
       (catch Exception _ nil)))

(m/=> host [:=> [:cat :string] [:maybe :string]])

(defn on-domain?
  "Is URL's host DOMAIN or one of its subdomains?"
  [domain url]
  (let [d (str/replace (str/lower-case (str/trim domain)) #"^www\." "")
        h (host url)]
    (boolean (and h (or (= h d) (str/ends-with? h (str "." d)))))))

(m/=> on-domain? [:=> [:cat :string :string] :boolean])
