#!/usr/bin/env bb
;; Headless CI cucumber run (optionally sharded in parallel).
;;
;; The BehavePlus app is single-session (behave.init/init! reloads config.edn and, in cucumber
;; config, deletes+reconnects a single global store on every /api/init), so N browsers cannot
;; share one server. This orchestrator instead:
;;   1. compiles the CLJS once (advanced build via `clojure -M:compile-cljs`) — fast SPA boot,
;;   2. starts N isolated app servers (scripts/shard_server.clj), each on its own port + DB,
;;   3. splits the feature files round-robin across the shards,
;;   4. runs N cucumber drivers (scripts/cucumber_run_driver.clj) in parallel, one per shard,
;;      each with its feature subset (`:feature-files`) and its own Chrome,
;;   5. merges the per-shard reports and tears every server down.
;;
;; Sharding is a flag feature: --shards defaults to 2, so `--shards 1` runs a single
;; unsharded server + driver.
;;
;; Usage:
;;   bb cucumber:ci [opts]   (or: bb scripts/cucumber_ci.clj [opts])
;;   --shards N          number of parallel shards           (default 2 with --headless;
;;                       forced to 1 in the default visible mode unless set)
;;   --feature F         run only this one feature file      (rel path, nested path, or bare
;;                       (forces 1 shard; runs all its scenarios unless --query given)
;;   --query <edn>       tegere query-tree                   (default core, not extended)
;;   --features-dir D    features root                       (default features)
;;   --serve-timeout S   secs to wait per server             (default 300)
;;   --db-prefix P       per-shard sqlite path prefix        (default cucumber-shard-db)
;;   --base-port N       first shard's port (i uses N+i)     (default 8091)
;;   --skip-compile      reuse the existing compiled build (skip step 1)
;;   --headless          run headless (no visible browser); enables parallel sharding and
;;                       auto-closes on finish. DEFAULT is a visible browser: 1 shard, and
;;                       browser + server stay open until Ctrl-C. Visible mode needs a
;;                       display (WSLg on WSL2).
;;   --stop              halt at the first failing scenario; forces 1 shard unless
;;                       --shards given
;;   --sync-vms          before anything else, download the latest layout.msgpack from the VMS
;;                       (CMS) over the tracked copy, with a service JWT signed by a Behave
;;                       key. URL, key path and key ID come from env CUCUMBER_VMS_URL /
;;                       CUCUMBER_VMS_KEY_PATH / CUCUMBER_VMS_KEY_ID, else config.edn
;;                       :vms {:url :key-path :key-id}.
;;                       Any failure aborts the run (no silent fallback to a stale layout).
;;   --repeat N          run the driver pass N times against the same build + servers
;;                       (default 1). N > 1 writes each pass to <run-dir>/iter-NN/ and a
;;                       tally to cucumber_repeat_summary.org — for reproducing flakes.
;;   --until-fail        with --repeat, stop after the first failing pass
;;
;; Examples:
;;   bb cucumber:ci
;;       Default dev run: one visible Chrome, 1 shard, core (non-extended) scenarios.
;;       On failure the browser + server stay open for inspection (Ctrl-C to close);
;;       on success everything tears down.
;;
;;   bb cucumber:ci --headless
;;       CI run: headless, 2 parallel shards, core scenarios; auto-closes on finish.
;;
;;   bb cucumber:ci --headless --shards 4
;;       Same, but split the feature files across 4 parallel servers/drivers.
;;
;;   bb cucumber:ci --feature surface-input_fuel-model_special-case_chaparral-upland_direct-fuel-load.feature
;;       Run a single feature file (bare name, nested path, or full rel path all resolve),
;;       visible, ALL its scenarios (a lone --feature ignores the core/extended query).
;;
;;   bb cucumber:ci --headless --feature crown-input_weather_wind-and-slope-are_wind-direction.feature \
;;                  --query '(and "core" (not "extended"))'
;;       Single feature, headless, restricted to a tegere query.
;;
;;   bb cucumber:ci --headless --query '(or "core" "extended")'
;;       Full suite, headless — the query the GitHub Actions `all` scope uses
;;       (the default/PR scope uses '(and "core" (not "extended"))', shown above).
;;
;;   bb cucumber:ci --headless --skip-compile
;;       Reuse the CLJS build from a previous run — fast iteration when only steps/features changed.
;;
;;   bb cucumber:ci --stop
;;       Stop at the first failing scenario (single shard) — quickest way to triage a break.
;;
;;   bb cucumber:ci --headless --sync-vms
;;       Pull the latest layout.msgpack from the VMS first — what GitHub Actions does, so VMS
;;       changes no longer need a re-exported layout.msgpack committed to the branch.
;;
;;   bb cucumber:ci --headless --feature crown-input_spot_downwind-canopy-fuel.feature \
;;                  --repeat 20 --until-fail
;;       Hunt a flake: compile + boot once, run the feature up to 20 times, stop at the first
;;       failure and report which pass failed and why.
;;
;;   bb cucumber:ci --headless --features-dir features --base-port 8091 --db-prefix cucumber-shard-db
;;       Explicit defaults shown; shard i listens on 8091+i with its own sqlite <db-prefix>-i.sqlite.
;;
;; Outputs land in logs/cucumber/cucumber_test_results_<timestamp>/ : a combined
;; cucumber_test_summary.org, plus per-shard *_results.org and *_{server,run}.log files.
(ns cucumber-ci
  (:require [babashka.fs          :as fs]
            [babashka.http-client :as http]
            [babashka.process     :as p]
            [browser              :as browser]
            [cheshire.core        :as json]
            [clojure.edn          :as edn]
            [clojure.java.io      :as io]
            [clojure.string       :as str]))

(def default-shards        2)
(def default-serve-timeout 300)
(def default-base-port     8091)
(def steps-dir             "steps")
(def cljs-dir              "projects/behave/resources/public/cljs")

;; config.edn is gitignored (dev-local), so it's absent on a fresh checkout / CI. Each shard
;; server loads it via behave.server/init-config!, so it must exist before the JVMs boot.
(def app-config    "projects/behave/resources/config.edn")
(def ci-config-src "projects/behave/resources/config.ci.edn")
(def layout-file   "projects/behave/resources/public/layout.msgpack")

;;; ---------------------------------------------------------------------------
;;; Arg helpers
;;; ---------------------------------------------------------------------------

(defn flag-val [args flag default]
  (loop [in (seq args)]
    (cond
      (empty? in)                                        default
      (= (first in) flag)                                (second in)
      (str/starts-with? (str (first in)) (str flag "=")) (subs (first in) (inc (count flag)))
      :else                                              (recur (rest in)))))

(defn flag-set? [args flag] (boolean (some #(= % flag) args)))

;;; ---------------------------------------------------------------------------
;;; Build
;;; ---------------------------------------------------------------------------

(defn compile-once! []
  (println "▶ compiling advanced CLJS build (clojure -M:compile-cljs)…")
  (let [{:keys [exit]} (p/shell {:dir "projects/behave" :continue true} "clojure" "-M:compile-cljs")]
    (when-not (zero? exit)
      (println "ERROR: CLJS compile failed") (System/exit 1))))

(defn ensure-config! []
  ;; Provision config.edn from the tracked config.ci.edn when absent (fresh checkout / CI).
  ;; Never clobbers a dev's real config.
  (when-not (fs/exists? app-config)
    (fs/copy ci-config-src app-config)
    (println (format "cucumber:ci: provisioned %s from %s (was absent)" app-config ci-config-src))))

(defn- vms-credentials
  "{:url :key-path :key-id} from env CUCUMBER_VMS_URL / CUCUMBER_VMS_KEY_PATH /
  CUCUMBER_VMS_KEY_ID, else config.edn :vms."
  []
  (let [env {:url      (System/getenv "CUCUMBER_VMS_URL")
             :key-path (System/getenv "CUCUMBER_VMS_KEY_PATH")
             :key-id   (System/getenv "CUCUMBER_VMS_KEY_ID")}]
    (if (every? (comp not str/blank?) (vals env))
      (assoc env :source "env")
      (-> (some-> app-config io/file slurp edn/read-string :vms)
          (select-keys [:url :key-path :key-id])
          (assoc :source app-config)))))

(defn- b64url [^bytes bs]
  (.encodeToString (.withoutPadding (java.util.Base64/getUrlEncoder)) bs))

(defn- service-token
  "A 60-second EdDSA service JWT for the CMS (same claims as
   behave.download-vms), signed with the PKCS#8 PEM private key at `key-path`."
  [key-path key-id]
  (let [der   (.decode (java.util.Base64/getMimeDecoder)
                       (str/replace (slurp key-path) #"-----[A-Z ]+-----" ""))
        pk    (.generatePrivate (java.security.KeyFactory/getInstance "Ed25519")
                                (java.security.spec.PKCS8EncodedKeySpec. der))
        now   (quot (System/currentTimeMillis) 1000)
        part  #(b64url (.getBytes (json/generate-string %) "UTF-8"))
        input (str (part {:alg "EdDSA" :kid key-id})
                   "."
                   (part {:iss "behave"            :aud "cms" :sub "behave"   :typ "service" :scope "vms:export"
                          :jti (str (random-uuid)) :iat now   :exp (+ now 60)}))
        sig   (doto (java.security.Signature/getInstance "Ed25519")
                (.initSign pk)
                (.update (.getBytes input "UTF-8")))]
    (str input "." (b64url (.sign sig)))))

(defn- sha256-short [^bytes bs]
  (let [digest (.digest (java.security.MessageDigest/getInstance "SHA-256") bs)]
    (subs (apply str (map #(format "%02x" %) digest)) 0 12)))

(defn sync-vms!
  "Download the latest layout.msgpack from the VMS (same request as
   behave.download-vms/export-from-vms) over the tracked copy. Exits non-zero on any failure so
   the suite never runs against a stale layout. Never logs the token or full URL."
  []
  (let [{:keys [url key-path key-id source]} (vms-credentials)]
    (when (some str/blank? [url key-path key-id])
      (println "ERROR: --sync-vms needs CUCUMBER_VMS_URL + CUCUMBER_VMS_KEY_PATH + CUCUMBER_VMS_KEY_ID (or :vms :url/:key-path/:key-id in config.edn)")
      (System/exit 1))
    (let [base                                                                                       (str/replace url #"/+$" "")
          host                                                                                       (.getHost (java.net.URI. base))
          _                                                                                          (println (format "▶ syncing layout.msgpack from VMS %s (credentials: %s)…" host source))
          {:keys [status body]}
          (try (http/get (str base "/sync")
                         {:headers {"Accept"        "application/msgpack"
                                    "Authorization" (str "Bearer " (service-token key-path key-id))}
                          :as      :bytes
                          :throw   false
                          :timeout 120000})
               (catch Exception e
                 (println (format "ERROR: VMS sync request to %s failed: %s" host (.getMessage e)))
                 (System/exit 1)))]
      (when-not (and (= 200 status) (pos? (alength ^bytes body)))
        (println (format "ERROR: VMS sync from %s returned status %s with %d bytes — aborting"
                         host status (if body (alength ^bytes body) 0)))
        (System/exit 1))
      ;; write beside the target then move, so a failure never leaves a truncated layout
      (let [tmp (fs/create-temp-file {:dir (fs/parent layout-file) :prefix "layout-" :suffix ".msgpack.tmp"})]
        (fs/write-bytes tmp body)
        (fs/move tmp layout-file {:replace-existing true :atomic-move true}))
      (println (format "• layout.msgpack synced: %d bytes, sha256 %s" (alength ^bytes body) (sha256-short body))))))

(defn ensure-manifest! []
  ;; The advanced build is fingerprinted (app-<hash>.js) but the -M:compile-cljs path writes no
  ;; manifest.edn, so behave.views/find-app-js would fall back to a non-existent /cljs/app.js.
  ;; Map the logical name to the built file so the served HTML references the right script.
  (let [fp (->> (fs/glob cljs-dir "app-*.js")
                (map str)
                (remove #(str/ends-with? % ".map"))
                sort first)]
    (if fp
      (let [base (fs/file-name fp)]
        (spit (str cljs-dir "/manifest.edn")
              (pr-str {"resources/public/cljs/app.js" (str "resources/public/cljs/" base)}))
        (println "✓ manifest.edn →" base))
      (when-not (fs/exists? (str cljs-dir "/app.js"))
        (println "ERROR: no compiled app.js in" cljs-dir "— run without --skip-compile")
        (System/exit 1)))))

;;; ---------------------------------------------------------------------------
;;; Feature discovery + sharding (mirrors cucumber_run_driver/all-feature-files)
;;; ---------------------------------------------------------------------------

(defn feature-files [features-dir]
  (->> (file-seq (io/file features-dir))
       (filter #(.isFile %))
       (filter #(str/ends-with? (.getName %) ".feature"))
       (map #(str/replace (.getPath %) (str features-dir "/") ""))
       sort vec))

(defn resolve-feature
  "Resolve a user-supplied --feature value to a features-dir-relative path from
   `discovered`. Accepts an exact relative path, a features-dir-prefixed path, a
   nested-path suffix, or a bare filename. Returns nil when nothing matches."
  [input discovered features-dir]
  (let [input  (str/replace (str input) #"^\./" "")
        prefix (str features-dir "/")
        norm   (if (str/starts-with? input prefix) (subs input (count prefix)) input)
        base   (str (fs/file-name norm))]
    (or (some #{norm} discovered)                                      ; exact relative path
        (first (filter #(str/ends-with? % (str "/" norm)) discovered)) ; nested-path suffix
        (first (filter #(= (str (fs/file-name %)) base) discovered))))) ; bare filename

(defn shard-split [files n]
  ;; Round-robin so heavy (results-page / extended) files spread evenly across shards.
  (->> (map-indexed vector files)
       (group-by #(mod (first %) n))
       (into (sorted-map))
       vals
       (mapv #(mapv second %))))

;;; ---------------------------------------------------------------------------
;;; Readiness poll
;;; ---------------------------------------------------------------------------

(defn http-status [url]
  (try (str/trim (:out (p/shell {:out :string :err :string}
                                "curl" "-s" "-o" "/dev/null" "-w" "%{http_code}"
                                "--max-time" "5" url)))
       (catch Exception _ "000")))

(defn wait-ready! [url proc timeout-secs label]
  (let [deadline (+ (System/currentTimeMillis) (* 1000 timeout-secs))]
    (loop []
      (cond
        (not (.isAlive ^Process (:proc proc)))
        (do (println (format "ERROR: %s exited before becoming reachable" label)) false)
        (= "200" (http-status url))
        (do (println (format "✓ %s reachable at %s" label url)) true)
        (> (System/currentTimeMillis) deadline)
        (do (println (format "ERROR: %s not reachable within %ds" label timeout-secs)) false)
        :else (do (Thread/sleep 2000) (recur))))))

;;; ---------------------------------------------------------------------------
;;; Merge
;;; ---------------------------------------------------------------------------

(defn read-summary [edn-file]
  (when (fs/exists? edn-file)
    (try (:summary (edn/read-string (slurp edn-file))) (catch Exception _ nil))))

(defn read-elapsed [edn-file]
  (when (fs/exists? edn-file)
    (try (:elapsed-seconds (edn/read-string (slurp edn-file))) (catch Exception _ nil))))

(defn fmt-elapsed [secs]
  (if secs
    (let [s (long secs)] (format "%dm %02ds" (quot s 60) (rem s 60)))
    "?"))

(defn results-body
  "The file-list section of a shard's org, re-indented +2 spaces so it nests under
   a `- Results` bullet (file items → col 2, failure-detail lines → col 4)."
  [org]
  (when (fs/exists? org)
    (let [content (slurp org)
          marker  "* Results\n"
          idx     (str/index-of content marker)]
      (when idx
        (->> (str/split-lines (subs content (+ idx (count marker))))
             (remove str/blank?)
             (map #(str "  " %))
             (str/join "\n"))))))

(defn merge-summaries [summaries]
  (reduce (fn [acc s]
            (-> acc
                (update :passed           + (:passed s 0))
                (update :failed           + (:failed s 0))
                (update :skipped          + (:skipped s 0))
                (update :pending          + (:pending s 0))
                (update :scenarios-passed + (:scenarios-passed s 0))
                (update :scenarios-failed + (:scenarios-failed s 0))
                (update :failed-files     into (:failed-files s []))))
          {:passed 0 :failed 0 :skipped 0 :pending 0 :scenarios-passed 0 :scenarios-failed 0 :failed-files []}
          summaries))

;;; ---------------------------------------------------------------------------
;;; One pass (drivers → merge → report)
;;; ---------------------------------------------------------------------------

(defn run-pass!
  "Run one driver per shard against the already-running `servers`, each on its slice of
   `groups`, writing per-shard org/run logs + the combined summary org into `out-dir`.
   Returns {:code 0|1 :failed-files [...]}."
  [{:keys [servers groups out-dir features-dir headless? stop? query chrome keep-open?]}]
  (let [n            (count servers)
        driver-procs (doall
                      (for [{:keys [port i]} servers]
                        (let [subset (nth groups i)
                              org    (str out-dir "/" (format "cucumber_shard_%d_results.org" i))
                              edn    (str out-dir "/" (format "cucumber_shard_%d_results.edn" i))
                              cfg    {:features-dir features-dir                                   :steps-dir     steps-dir
                                      :url          (format "http://localhost:%d/worksheets" port)
                                      :headless     headless?                                      :stop          stop?     :query        query
                                      :org          org                                            :edn           edn       :retry-failed 0
                                      :browser-path chrome                                         :feature-files subset
                                      :keep-open    keep-open?}
                              cfg-f  (str (fs/create-temp-file {:prefix (format "shard-%d-cfg-" i) :suffix ".edn"}))
                              logf   (io/file out-dir (format "cucumber_shard_%d_run.log" i))]
                          (spit cfg-f (pr-str cfg))
                          (spit logf "")
                          (println (format "▶ shard-%d: %d feature(s) → %s (log: %s)" i (count subset) org logf))
                          {:i    i                                                                                 :edn edn :org org
                           :proc (p/process {:out :append :out-file logf :err :append :err-file logf}
                                            "clojure" "-M:dev:behave/cms" "scripts/cucumber_run_driver.clj" cfg-f)})))]
    ;; wait for all shards
    (doseq [{:keys [proc]} driver-procs] @proc)

    (let [summaries (mapv (comp read-summary :edn) driver-procs)
          merged    (merge-summaries (keep identity summaries))
          missing   (keep-indexed (fn [idx s] (when (nil? s) idx)) summaries)]
      (println "\n==== SHARDED RUN COMPLETE ====")
      (doseq [{:keys [i edn org]} driver-procs]
        (let [s (read-summary edn)]
          (println (format "  shard-%d: %s  (org: %s)" i
                           (if s (format "%d passed, %d failed, %d skipped | scenarios %d/%d pass/fail"
                                         (:passed s) (:failed s) (:skipped s)
                                         (:scenarios-passed s) (:scenarios-failed s))
                               "NO SUMMARY (crashed?)")
                           org))))
      (println (format "  TOTAL: %d files passed, %d failed, %d skipped | Scenarios: %d passed, %d failed"
                       (:passed merged) (:failed merged) (:skipped merged)
                       (:scenarios-passed merged) (:scenarios-failed merged)))
      (when (seq (:failed-files merged))
        (println "  Failing files:") (doseq [f (:failed-files merged)] (println "    -" f)))
      ;; combined org (concatenate the per-shard bodies)
      (let [combined    (str out-dir "/cucumber_test_summary.org")
            max-elapsed (apply max 0.0 (keep read-elapsed (map :edn driver-procs)))
            total-files (+ (:passed merged) (:failed merged) (:skipped merged) (:pending merged))]
        (spit combined
              (str "#+TITLE: Cucumber Test Summary\n"
                   "# Sharded cucumber run — " n " shards\n\n"
                   "* Summary\n"
                   (format "- Feature files: %d passed, %d failed, %d skipped%s (%d total)\n"
                           (:passed merged) (:failed merged) (:skipped merged)
                           (if (pos? (:pending merged)) (format ", %d pending" (:pending merged)) "")
                           total-files)
                   (format "- Scenarios: %d passed, %d failed\n"
                           (:scenarios-passed merged) (:scenarios-failed merged))
                   (format "- Max shard runtime: %s\n\n" (fmt-elapsed max-elapsed))
                   (str/join "\n"
                             (for [{:keys [i org edn]} driver-procs]
                               (let [s       (read-summary edn)
                                     elapsed (read-elapsed edn)
                                     summary (if s
                                               (format " — %d passed, %d failed, %d skipped | scenarios %d/%d pass/fail | %s"
                                                       (:passed s) (:failed s) (:skipped s)
                                                       (:scenarios-passed s) (:scenarios-failed s) (fmt-elapsed elapsed))
                                               " — NO SUMMARY")]
                                 (str "* shard-" i summary "\n"
                                      "- Results\n"
                                      (results-body org) "\n"))))))
        (println "  Combined org:" combined))
      ;; per-shard EDNs are intermediate — their summaries are now folded into the
      ;; combined org above, so drop them once everything's been read.
      (doseq [{:keys [edn]} driver-procs]
        (try (fs/delete-if-exists edn) (catch Exception _ nil)))
      ;; non-zero on any failure or missing summary
      {:code         (if (and (empty? missing)
                              (zero? (:failed merged))
                              (zero? (:scenarios-failed merged)))
                       0 1)
       :failed-files (:failed-files merged)
       :out-dir      out-dir})))

;;; ---------------------------------------------------------------------------
;;; Repeat summary
;;; ---------------------------------------------------------------------------

(defn failure-details
  "Map of failing feature file → its scenario failure lines, read from the per-shard
   results orgs in `out-dir` (a failing file is a `- [ ] f` item; its scenario lines
   follow it, indented)."
  [out-dir]
  (->> (fs/glob out-dir "cucumber_shard_*_results.org")
       (mapcat (fn [org]
                 (:acc (reduce (fn [{:keys [file] :as st} line]
                                 (cond
                                   (re-find #"^- \[ \] " line) (assoc st :file (subs line 6))
                                   (re-find #"^- \[" line)     (assoc st :file nil)
                                   (and file (re-find #"^\s+- " line))
                                   (update st :acc conj [file (str/trim (subs (str/trim line) 2))])
                                   :else                       st))
                               {:file nil :acc []}
                               (str/split-lines (slurp (str org)))))))
       (reduce (fn [m [f d]] (update m f (fnil conj []) d)) {})))

(defn print-repeat-summary!
  "Print + write run-dir/cucumber_repeat_summary.org: per-iteration pass/fail, the pass
   tally, and how often each feature failed with its first failure detail."
  [run-dir planned results]
  (let [passed   (count (filter (comp zero? :code) results))
        failures (for [[k r] (map-indexed vector results)
                       :when (pos? (:code r))]
                   [(inc k) r (failure-details (:out-dir r))])
        by-file  (reduce (fn [m [k r details]]
                           (reduce (fn [m f]
                                     (-> m
                                         (update-in [f :iters] (fnil conj []) k)
                                         (update-in [f :detail] #(or % (first (get details f))))))
                                   m
                                   (:failed-files r)))
                         {}
                         failures)
        lines    (concat
                  [(format "- Iterations: %d/%d passed%s" passed (count results)
                           (if (< (count results) planned)
                             (format " (stopped early of %d planned)" planned)
                             ""))]
                  (for [[k r] (map-indexed vector results)]
                    (format "- iter %02d: %s%s" (inc k)
                            (if (zero? (:code r)) "PASS" "FAIL")
                            (if (seq (:failed-files r))
                              (str " — " (str/join ", " (:failed-files r)))
                              "")))
                  (when (seq by-file) ["" "Flaky features:"])
                  (for [[f {:keys [iters detail]}] (sort-by (comp - count :iters val) by-file)]
                    (format "- %s — failed %d/%d (iters %s)%s" f (count iters) (count results)
                            (str/join "," iters)
                            (if detail (str "\n  - first: " detail) ""))))
        org      (str run-dir "/cucumber_repeat_summary.org")]
    (println "\n==== REPEAT SUMMARY ====")
    (doseq [l lines] (println (str "  " l)))
    (spit org (str "#+TITLE: Cucumber Repeat Summary\n\n* Summary\n" (str/join "\n" lines) "\n"))
    (println "  Repeat org:" org)))

;;; ---------------------------------------------------------------------------
;;; Main
;;; ---------------------------------------------------------------------------

(defn -main [args]
  (let [headless?     (flag-set? args "--headless")
        ;; Visible browser is the DEFAULT now; --headless opts into the headless/CI path.
        headed?       (not headless?)
        stop?         (flag-set? args "--stop")
        sync-vms?     (flag-set? args "--sync-vms")
        shards-given? (or (flag-set? args "--shards")
                          (boolean (some #(str/starts-with? (str %) "--shards=") args)))
        ;; Each shard opens its own maximized Chrome, and each shard stops at its OWN first
        ;; failure — so a visible or stop-on-failure run defaults to a single shard (one
        ;; window, one global stop point) unless the user asked for a specific --shards.
        shards        (if (and (or headed? stop?) (not shards-given?))
                        1
                        (Integer/parseInt (str (flag-val args "--shards" (str default-shards)))))
        features-dir  (flag-val args "--features-dir" "features")
        feature       (flag-val args "--feature" nil)
        query-given?  (or (flag-set? args "--query")
                          (boolean (some #(str/starts-with? (str %) "--query=") args)))
        ;; A single --feature run defaults to "all scenarios in that file" (query nil) so
        ;; the file runs regardless of its core/extended tags — override with --query.
        query         (let [q (flag-val args "--query" "(and \"core\" (not \"extended\"))")]
                        (if (and feature (not query-given?)) nil q))
        timeout       (Integer/parseInt (str (flag-val args "--serve-timeout" (str default-serve-timeout))))
        db-prefix     (flag-val args "--db-prefix" "cucumber-shard-db")
        base-port     (Integer/parseInt (str (flag-val args "--base-port" (str default-base-port))))
        skip-compile  (flag-set? args "--skip-compile")
        repeat-n      (Integer/parseInt (str (flag-val args "--repeat" "1")))
        until-fail?   (flag-set? args "--until-fail")
        chrome        (browser/find-browser)
        discovered    (feature-files features-dir)
        all-files     (if feature
                        (if-let [f (resolve-feature feature discovered features-dir)]
                          [f]
                          (do (println (format "ERROR: no feature file matching '%s' under %s" feature features-dir))
                              (System/exit 1)))
                        discovered)
        n             (max 1 (min shards (count all-files)))
        groups        (shard-split all-files n)
        ts            (.format (java.time.LocalDateTime/now)
                               (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd_HH-mm-ss"))
        run-dir       (str "logs/cucumber/cucumber_test_results_" ts)]
    (fs/create-dirs run-dir)
    (println (format "▶ cucumber:ci — %d shard(s) | %d feature files | mode: %s | Chrome: %s"
                     n (count all-files) (if headed? "headed" "headless") chrome))
    (when feature
      (println (format "▶ single feature: %s | query: %s" (first all-files) (or query "all scenarios"))))
    (when (< repeat-n 1)
      (println "ERROR: --repeat must be >= 1") (System/exit 1))
    (when stop?
      (println "▶ --stop: halting at first failure"))
    (when (or (> repeat-n 1) until-fail?)
      (println (format "▶ --repeat %d%s: servers boot once, each pass writes to %s/iter-NN/"
                       repeat-n (if until-fail? " (until first failure)" "") run-dir)))
    (when headed?
      (println "▶ visible browser: 1 shard; on failure the browser + server stay open for inspection (Ctrl-C to close), on success everything tears down (use --headless for a headless, sharded run)"))
    (println "▶ run outputs →" run-dir)
    (when (empty? all-files)
      (println "ERROR: no .feature files under" features-dir) (System/exit 1))
    (ensure-config!)                           ; provision config.edn before any server JVM boots
    (when sync-vms?
      (sync-vms!))                             ; latest layout.msgpack before servers serve it
    (if skip-compile
      (println "• --skip-compile: reusing existing build")
      (compile-once!))
    (ensure-manifest!)

    (let [servers                                                                                                  (atom [])
          ;; Compute the exit code inside the try so the finally can tear the servers down
          ;; FIRST — System/exit skips finally blocks, so it must come after.
          code
          (try
            ;; 1. start N isolated servers
            (doseq [i (range n)]
              (let [port (+ base-port i)
                    db   (str (fs/absolutize (str db-prefix "-" i ".sqlite")))
                    logf (io/file run-dir (format "cucumber_shard_%d_server.log" i))]
                (fs/delete-if-exists db)
                (spit logf "")
                (let [proc (p/process {:out :append :out-file logf :err :append :err-file logf}
                                      "clojure" (str "-J-Dbehave.store.path=" db) (str "-J-Dshard.port=" port)
                                      "-M:dev:behave/app" "scripts/shard_server.clj")]
                  (swap! servers conj {:proc proc :port port :i i :log logf :db db}))))
        ;; wait for all to be reachable
            (let [ready? (every? (fn [{:keys [proc port i]}]
                                   (wait-ready! (format "http://localhost:%d/worksheets" port)
                                                proc timeout (format "shard-%d server" i)))
                                 @servers)]
              (when-not ready?
                (println "ERROR: not all shard servers came up; see" (str run-dir "/cucumber_shard_*_server.log"))
                (throw (ex-info "server startup failed" {}))))

            ;; 2. run the driver pass --repeat times against the same servers. With N > 1
            ;; each pass gets its own iter-NN dir; a single pass keeps the flat layout CI uses.
            ;; A visible run's keep-open blocks on failure, so only allow it when that failure
            ;; ends the loop anyway (last pass, or --until-fail).
            (loop [k 1, results []]
              (let [out-dir (if (= repeat-n 1) run-dir (format "%s/iter-%02d" run-dir k))
                    _       (fs/create-dirs out-dir)
                    _       (when (> repeat-n 1)
                              (println (format "\n━━━ iteration %d/%d ━━━" k repeat-n)))
                    r       (run-pass! {:servers      @servers
                                        :groups       groups
                                        :out-dir      out-dir
                                        :features-dir features-dir
                                        :headless?    headless?
                                        :stop?        stop?
                                        :query        query
                                        :chrome       chrome
                                        :keep-open?   (and headed? (or until-fail? (= k repeat-n)))})
                    results (conj results r)]
                (if (or (= k repeat-n) (and until-fail? (pos? (:code r))))
                  (do (when (> repeat-n 1)
                        (print-repeat-summary! run-dir repeat-n results))
                      (if (every? (comp zero? :code) results) 0 1))
                  (recur (inc k) results))))
            (catch Throwable t
              (println "ERROR: sharded run failed —" (.getMessage t))
              1)
            (finally
              (println "\nStopping shard servers…")
              (doseq [{:keys [proc port db]} @servers]
                (p/destroy-tree proc)
                ;; destroy-tree kills the `clojure` wrapper, but it forks a java child that
                ;; re-parents and outlives it — SIGKILL anything still holding this shard's
                ;; unique -Dshard.port marker so no JVM leaks between runs.
                (try (p/shell {:out :string :err :string :continue true}
                              "pkill" "-9" "-f" (str "Dshard.port=" port))
                     (catch Exception _ nil))
                (try @proc (catch Exception _ nil))
                ;; remove this shard's sqlite store (+ WAL/SHM/journal sidecars) now the
                ;; JVM holding it is dead — they're throwaway per-run scratch DBs.
                (doseq [suffix ["" "-wal" "-shm" "-journal"]]
                  (try (fs/delete-if-exists (str db suffix)) (catch Exception _ nil))))))]
      (System/exit code))))

(-main *command-line-args*)
