(ns behave-cms.auth.client-ip
  "The client address that the CMS's rate limits count: see
  `rate-limit.interface/client-ip`. nginx must set the header with
  `proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;`, and its
  address must be in `:auth :trusted-proxies`. With no trusted proxies (the
  default), the socket peer is the client and the header is ignored."
  (:require [config.interface     :refer [get-config]]
            [rate-limit.interface :refer [client-ip]]))

(defn request-ip
  "The client address of `request` under the configured `:auth :trusted-proxies`."
  [request]
  (client-ip request (get-config :auth :trusted-proxies)))
