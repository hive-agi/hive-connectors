(ns hive.connectors.ddg.addon
  "Stratum 8, facade: the IAddon `hive.connectors.ddg`.

   Construction is pure. `initialize!` reads settings, builds the providers
   (each behind its politeness decorator) over ONE PythonGateway and installs
   the `web search` branch (web/install!). Python is NOT started here: the
   first search starts it (boundary.python). `health` is honest: :degraded
   with the reason and the install command when Python, curl_cffi or ddgs is
   missing, :degraded while DuckDuckGo is in its challenge cooldown.

   Roll back: unmount the addon (shutdown! prunes the branch); `web search`
   answers exactly as before.

   Seams for tests and hosts: :ddg/gateway (a PythonGateway) and :ddg/clock
   ({:now-ms f :sleep! f}) in the runtime config replace the defaults."
  (:require [clojure.string :as str]
            [hive-addon.protocol :as addon]
            [hive-dsl.result :as r]
            [hive.connectors.ddg.adapter.ddg-html :as ddg-html]
            [hive.connectors.ddg.adapter.ddgs :as ddgs]
            [hive.connectors.ddg.boundary.python :as python]
            [hive.connectors.ddg.collect :as collect]
            [hive.connectors.ddg.pipeline :as pipeline]
            [hive.connectors.ddg.port :as port]
            [hive.connectors.ddg.web :as web]))

;; SPDX-License-Identifier: MIT

(def addon-id-value "hive.connectors.ddg")

(defn- provider-for [gateway id]
  (cond
    (= id ddg-html/provider-id) (ddg-html/provider gateway)
    (str/starts-with? id "ddgs:") (let [b (subs id 5)]
                                    (when (contains? ddgs/backends b) (ddgs/provider gateway b)))))

(defn- site-of [id]
  (if (= id ddg-html/provider-id) "duckduckgo" id))

(defn build-providers
  "The polite providers SETTINGS names over GATEWAY. Providers hitting the
   same site share one politeness state. Unknown ids are reported."
  [settings gateway {:keys [now-ms sleep!]}]
  (let [ids (:ddg/providers settings)
        states (into {} (map (fn [id] [(site-of id) (atom {})])) ids)]
    {:providers (vec (for [id ids :let [p (provider-for gateway id)] :when p]
                       (pipeline/polite p settings (states (site-of id))
                                        (or now-ms #(System/currentTimeMillis))
                                        (or sleep! #(Thread/sleep (long %))))))
     :states states
     :unknown (vec (remove #(provider-for gateway %) ids))}))

(defn status
  [{:keys [state]}]
  (let [{:keys [lifecycle settings gateway install states unknown errors now-ms]} @state]
    (cond-> {:lifecycle (or lifecycle :new)}
      errors (assoc :errors errors)
      settings (assoc :providers (:ddg/providers settings)
                      :web-search (:mode install)
                      :python (port/status gateway)
                      :cooldowns (into {} (keep (fn [[site st]]
                                                  (when-let [c (pipeline/cooldown st ((or now-ms #(System/currentTimeMillis))))]
                                                    [site c])))
                                       states))
      (seq unknown) (assoc :unknown-providers unknown)
      (= :contributed (:mode install)) (assoc :web-search-note
                                              (str "no `web search` route to wrap (" (:reason install)
                                                   "): answering it with DuckDuckGo only")))))

(defn health*
  "Health from STATUS: :down unless active; :degraded on a missing/broken
   Python, a cooldown, unknown providers or a DuckDuckGo-only install."
  [{:keys [lifecycle python cooldowns unknown-providers web-search] :as st}]
  (if (not= :active lifecycle)
    {:status :down :details (select-keys st [:lifecycle :errors])}
    (let [py-state (:python/state python)
          problems (cond-> []
                     (#{:degraded :unavailable} py-state)
                     (conj (str (:python/reason python)
                                (when (seq (:python/missing python))
                                  (str ": " (str/join ", " (:python/missing python))))
                                ". Install: " (:python/install python)))
                     (seq cooldowns) (conj (str "cooling down: " (pr-str cooldowns)))
                     (seq unknown-providers) (conj (str "unknown providers ignored: " unknown-providers))
                     (= :contributed web-search) (conj (:web-search-note st)))]
      {:status (if (seq problems) :degraded :ok)
       :details (cond-> (select-keys st [:providers :web-search :python :cooldowns])
                  (seq problems) (assoc :problems problems)
                  (= :not-started py-state) (assoc :note "Python starts on the first search"))})))

(defn- initialize-addon! [{:keys [state seed]} runtime-config]
  (locking state
    (if (= :active (:lifecycle @state))
      {:success? true :already-initialized? true}
      (let [cfg (merge (:addon/config seed) seed (:addon/config runtime-config) runtime-config)
            parsed (collect/settings cfg (System/getProperty "user.home"))]
        (if (r/err? parsed)
          (do (swap! state assoc :lifecycle :error :errors [(:message parsed)])
              {:success? false :errors [(str "invalid hive.connectors.ddg config: " (:message parsed))]})
          (let [settings (:ok parsed)
                clock (:ddg/clock cfg)
                gateway (or (:ddg/gateway cfg) (python/gateway settings))
                {:keys [providers states unknown]} (build-providers settings gateway clock)
                install (web/install! addon-id-value (constantly providers) (:ddg/timeout-ms settings))]
            (swap! state assoc :lifecycle :active :settings settings :gateway gateway
                   :owned-gateway? (nil? (:ddg/gateway cfg))
                   :states states :unknown unknown :install install :now-ms (:now-ms clock))
            {:success? true :errors [] :metadata {:web-search (:mode install)
                                                  :providers (:ddg/providers settings)}}))))))

(defn- shutdown-addon! [{:keys [state]}]
  (locking state
    (when (= :active (:lifecycle @state))
      (web/uninstall! addon-id-value)
      (when (:owned-gateway? @state) (python/close! (:gateway @state))))
    (swap! state #(-> % (dissoc :gateway :states :install) (assoc :lifecycle :stopped))))
  nil)

(defrecord DdgSearchAddon [state seed]
  addon/IAddon
  (addon-id [_] addon-id-value)
  (addon-type [_] :native)
  (capabilities [_] #{:health-reporting})
  (initialize! [this runtime-config] (initialize-addon! this runtime-config))
  (shutdown! [this] (shutdown-addon! this))
  (tools [_] [])
  (schema-extensions [_] {})
  (health [this] (health* (status this)))
  (excluded-tools [_] #{})
  (hooks [this]
    {:connectors.ddg/status (fn [] (status this))
     :connectors.ddg/probe-python! (fn [] (some-> (:gateway @(:state this)) python/probe!))}))

(defn make-addon
  "Uninitialized IAddon. No thread, interpreter or request."
  ([] (make-addon {}))
  ([seed] (->DdgSearchAddon (atom {:lifecycle :new}) (or seed {}))))

(defn addon-ctor
  "hive-addon.mount constructor: config -> uninitialized IAddon."
  [config]
  (make-addon config))
