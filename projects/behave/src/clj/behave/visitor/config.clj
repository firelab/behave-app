(ns behave.visitor.config
  "The `:worksheets` config, which turns per-visitor databases on for the
  website:

  ```clojure
  {:worksheets {:per-visitor? true
                :data-dir     \"/var/lib/behave/worksheets\"
                :visitor-key  {:private-key \"/etc/behave/keys/behave-visitor.pem\"
                               :public-key  \"/etc/behave/keys/behave-visitor.pub.pem\"
                               :key-id      \"behave-visitor-1\"}}}
  ```

  Everything else has a default (see [[defaults]]). With `:per-visitor?`
  false, the default, nothing here is read and no key is needed: the desktop
  app keeps one worksheet database, as always."
  (:require [clojure.java.io      :as io]
            [clojure.string       :as str]
            [file-utils.interface :refer [os-path]]
            [jwt.interface        :as jwt]))

(def defaults
  "Defaults for every `:worksheets` key but `:data-dir` and `:visitor-key`."
  {:per-visitor?          false
   :max-db-mb             50
   :ttl-hours             24
   :sweep-minutes         60
   :max-open              200
   :idle-minutes          10
   :new-visitors-per-hour 100   ; per client address; a classroom shares one
   :min-free-mb           1024  ; refuse new databases below this free space
   :trusted-proxies       []})  ; IPs or CIDRs whose X-Forwarded-For is believed

(def ^:private positive-keys
  [:max-db-mb :ttl-hours :sweep-minutes :max-open :idle-minutes :new-visitors-per-hour])

(defn- readable-file? [path]
  (and (string? path) (.canRead (io/file path)) (.isFile (io/file path))))

(defn- problems
  "Human-readable problems with per-visitor config `cfg`, or nil."
  [{:keys [data-dir visitor-key] :as cfg} jar-local?]
  (let [{:keys [private-key public-key key-id]} visitor-key]
    (seq
     (concat
      (when jar-local?
        [":client :jar-local? must be false when :worksheets :per-visitor? is true"])
      (when (str/blank? (str data-dir))
        [":worksheets :data-dir is required"])
      (for [k     positive-keys
            :when (not (pos-int? (get cfg k)))]
        (str ":worksheets " k " must be a positive integer"))
      (when-not (nat-int? (:min-free-mb cfg))
        [":worksheets :min-free-mb must be a non-negative integer"])
      (when-not (and (sequential? (:trusted-proxies cfg)) (every? string? (:trusted-proxies cfg)))
        [":worksheets :trusted-proxies must be a vector of IPs or CIDRs"])
      (when-not (readable-file? private-key)
        [":worksheets :visitor-key :private-key must name a readable PEM file"])
      (when-not (readable-file? public-key)
        [":worksheets :visitor-key :public-key must name a readable PEM file"])
      (when (str/blank? (str key-id))
        [":worksheets :visitor-key :key-id is required"])))))

(defn- load-keys [{:keys [private-key public-key key-id]}]
  (try
    {:key-id         key-id
     :signing-key    (jwt/private-key private-key)
     :verifying-keys {key-id (jwt/public-key public-key)}}
    (catch Exception e
      (throw (ex-info "Unable to read the :worksheets :visitor-key PEM files"
                      {:type ::invalid-config}
                      e)))))

(defn resolve-config
  "The `:worksheets` config `raw` with [[defaults]] filled in. In per-visitor
  mode it is validated, `:data-dir` is expanded, and the visitor key pair is
  loaded into `:keys` (`{:key-id :signing-key :verifying-keys}`); any problem
  throws, so the server fails at startup. `jar-local?` is
  `:client :jar-local?`, which per-visitor mode forbids."
  [raw jar-local?]
  (let [cfg (merge defaults raw)]
    (if-not (:per-visitor? cfg)
      cfg
      (if-let [ps (problems cfg jar-local?)]
        (throw (ex-info (str "Invalid :worksheets config: " (str/join "; " ps))
                        {:type ::invalid-config :problems (vec ps)}))
        (-> cfg
            (update :data-dir os-path)
            (assoc :keys (load-keys (:visitor-key cfg))))))))
