(ns rate-limit.interface
  "Fixed-window rate limits, and the client address to count them by."
  (:require [rate-limit.client-ip :as client-ip]
            [rate-limit.core      :as core]))

(def ^{:arglists '([k limit window-ms] [k limit window-ms now-ms])
       :doc      "Records a hit on `k` and returns true while `k` has had at most
            `limit` hits in its current window of `window-ms`."}
  allow! core/allow!)

(def ^{:arglists '([])
       :doc      "Forgets every window. For tests and the REPL."}
  reset-all! core/reset-all!)

(def ^{:arglists '([request trusted-proxies])
       :doc      "The client address of ring `request`. When its socket peer is one of
            `trusted-proxies` (IPs or CIDRs), the right-most `X-Forwarded-For`
            entry that is not itself a trusted proxy; otherwise the peer, and
            the header is ignored. Never does a DNS lookup."}
  client-ip client-ip/client-ip)
