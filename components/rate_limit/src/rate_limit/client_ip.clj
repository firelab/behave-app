(ns rate-limit.client-ip
  "The client address that rate limits count.

  Behind nginx, every request's socket peer is nginx. When the peer is one of
  the trusted proxies (IPs or CIDRs, e.g. `[\"127.0.0.1\" \"172.16.0.0/12\"]`),
  the client is the right-most address in `X-Forwarded-For` that is not itself
  a trusted proxy; nginx must set the header with
  `proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;`. Entries to the
  left of that are supplied by the client and ignored. With no trusted proxies
  (the default), the socket peer is the client and the header is ignored."
  (:require [clojure.string :as str])
  (:import [java.net InetAddress]))

(defn- ip-bytes
  "The address bytes of the IP literal `s`, or nil. Never does a DNS lookup."
  [s]
  (when (and (string? s)
             (or (re-matches #"\d{1,3}(\.\d{1,3}){3}" s)
                 (re-matches #"[0-9a-fA-F:]*:[0-9a-fA-F:.]*" s)))
    (try (.getAddress (InetAddress/getByName s))
         (catch Exception _ nil))))

(defn- parse-cidr [s]
  (let [[addr bits] (str/split (str/trim s) #"/" 2)]
    (when-let [b (ip-bytes addr)]
      {:bytes b :bits (if bits (parse-long bits) (* 8 (count b)))})))

(defn- in-cidr? [^bytes ip {^bytes net :bytes bits :bits}]
  (and (= (alength ip) (alength net))
       (every? (fn [i]
                 (let [n    (min 8 (- bits (* 8 i)))
                       mask (bit-and 0xff (bit-shift-left 0xff (- 8 n)))]
                   (= (bit-and (aget ip i) mask) (bit-and (aget net i) mask))))
               (range (quot (+ bits 7) 8)))))

(defn- trusted? [cidrs addr]
  (let [b (ip-bytes addr)]
    (boolean (and b (some #(in-cidr? b %) cidrs)))))

(defn- forwarded-for [request]
  (some->> (get-in request [:headers "x-forwarded-for"])
           (#(str/split % #","))
           (map str/trim)
           (remove str/blank?)))

(defn client-ip
  "The client address of `request`, given `trusted-proxies` (IPs or CIDRs)."
  [request trusted-proxies]
  (let [cidrs (keep parse-cidr trusted-proxies)
        peer  (:remote-addr request)]
    (if-not (trusted? cidrs peer)
      peer
      (or (->> (forwarded-for request)
               (reverse)
               (remove #(trusted? cidrs %))
               (first))
          peer))))
