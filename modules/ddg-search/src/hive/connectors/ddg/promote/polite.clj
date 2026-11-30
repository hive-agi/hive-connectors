(ns hive.connectors.ddg.promote.polite
  "Stratum 4, promote (pure): the politeness decisions toward a provider.

   One request per query page, at least :ddg/min-gap-ms between two
   requests to the same provider, and a cooldown of :ddg/cooldown-ms after
   an answer whose :error is in :ddg/cooldown-reasons (the challenge), during
   which the provider is SKIPPED instead of asked again. The state is a
   PoliteState; the clock is a number handed in, so this is testable as
   plain data. The decorator that holds the state is pipeline/polite."
  (:require [hive.connectors.ddg.schema :as s]
            [malli.core :as m]))

;; SPDX-License-Identifier: MIT

(def Policy
  [:map [:ddg/min-gap-ms :int] [:ddg/max-wait-ms :int]
   [:ddg/cooldown-ms :int] [:ddg/cooldown-reasons [:set :keyword]]])

(defn admit
  "Whether a request may go out at NOW-MS: :go, :wait (sleep :wait-ms
   first, within the policy's max wait) or :skip (with :reason)."
  [{:ddg/keys [min-gap-ms max-wait-ms]} {:keys [last-request-ms cooldown-until-ms cooldown-reason]} now-ms]
  (cond
    (and cooldown-until-ms (< now-ms cooldown-until-ms))
    {:decision :skip :reason :provider/cooling-down
     :message (str "skipped: cooling down for " (quot (- cooldown-until-ms now-ms) 1000)
                   " s more after " (some-> cooldown-reason name))}

    (and last-request-ms (< (- now-ms last-request-ms) min-gap-ms))
    (let [wait (- min-gap-ms (- now-ms last-request-ms))]
      (if (<= wait max-wait-ms)
        {:decision :wait :wait-ms wait}
        {:decision :skip :reason :provider/rate-limited
         :message (str "skipped: next request allowed in " wait " ms")}))

    :else {:decision :go}))

(m/=> admit [:=> [:cat Policy s/PoliteState :int] s/Admission])

(defn sent
  "STATE after a request went out at NOW-MS."
  [state now-ms]
  (assoc state :last-request-ms now-ms))

(m/=> sent [:=> [:cat s/PoliteState :int] s/PoliteState])

(defn answered
  "STATE after the provider answered RESULT at NOW-MS: a cooldown starts when
   RESULT's :error is a cooldown reason."
  [{:ddg/keys [cooldown-ms cooldown-reasons]} state result now-ms]
  (if (contains? cooldown-reasons (:error result))
    (assoc state :cooldown-until-ms (+ now-ms cooldown-ms) :cooldown-reason (:error result))
    state))

(m/=> answered [:=> [:cat Policy s/PoliteState :map :int] s/PoliteState])
