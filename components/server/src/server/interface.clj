(ns server.interface
  (:require [server.core   :as core]
            [server.limits :as limits]))

(def ^{:argslist '([config])
       :doc "Starts the ring server with configuration.

            Configuration should include:
            - `:port`       Which port to bind to.
            - `:handler`    The ring handler which the server wraps.
            - `:reload?`    Whether to reload the application on every request.
            - `:defaults?`  Whether to use the default middleware."}
  start-server! core/start-server!)

(def ^{:argslist '([])
       :doc "Stops the ring server, if one has been started."}
  stop-server! core/stop-server!)

(def ^{:argslist '([])
       :doc "Creates the ring handler stack. (Mostly used development with Figwheel)."}
  create-handler-stack core/create-handler-stack)

(def ^{:arglists '([handler max-bytes-fn])
       :doc      "Ring middleware: when `(max-bytes-fn)` returns a number, a request
            body over that many bytes gets 413 before anything reads it.
            Otherwise the body is buffered and its size put on the request
            as `:body-bytes`. Multipart bodies are left to the multipart
            store. When `(max-bytes-fn)` is nil, requests pass through."}
  wrap-body-limit limits/wrap-body-limit)

(def ^{:arglists '([dir-fn max-bytes-fn])
       :doc      "A ring multipart `:store` that writes each upload to an owner-only
            (0600) temp file in the directory `(dir-fn)` returns. An upload
            over `(max-bytes-fn)` bytes is deleted and comes back as
            `{:filename .. :too-large? true}`."}
  capped-store limits/capped-store)
