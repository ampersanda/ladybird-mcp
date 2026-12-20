(ns ladybird-mcp.cookie-jar
  "Cookies kept in a file, because Ladybird saves none while it is automated."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]))

(defn parse-url
  "The parts of an http(s) URL that decide about cookies. nil for any other URL."
  [url]
  ;; Not java.net.URI, which refuses characters that browsers allow in a path.
  (when-let [[_ scheme host path] (re-find #"^(https?)://(?:[^/?#@]*@)?(\[[^\]]+\]|[^/:?#]+)(?::\d+)?([^?#]*)" (or url ""))]
    {:scheme scheme :host host :path (if (= path "") "/" path)}))

(defn on-domain? [host domain]
  (let [site (str/replace domain #"^\." "")]
    (or (= host site) (str/ends-with? host (str "." site)))))

(defn applies-to?
  "Whether a page at this URL would be sent the cookie."
  [{:keys [domain path secure expiry]} url]
  (let [{:keys [scheme host] page :path} (parse-url url)
        path (or path "/")]
    (boolean
     (and host
          (on-domain? host domain)
          (or (= page path) (str/starts-with? page (if (str/ends-with? path "/") path (str path "/"))))
          (or (not secure) (= scheme "https"))
          (or (not expiry) (zero? expiry) (> expiry (/ (System/currentTimeMillis) 1000)))))))

(def ^:private key-of (juxt :name :domain :path))
(defn- by-key [cookies] (into {} (map (juxt key-of identity)) cookies))

(defn open
  "A jar: :cookies are the saved ones, :waiting those of them the browser does not have yet."
  [file]
  (let [cookies (try
                  (if (fs/exists? file) (by-key (json/parse-string (slurp file) true)) {})
                  (catch Exception e
                    (throw (ex-info (str "Could not read " file ": " (ex-message e)) {}))))]
    {:file file :state (atom {:cookies cookies :waiting {}})}))

(defn reset
  "A new browser starts with none of them."
  [{:keys [state]}]
  (swap! state #(assoc % :waiting (:cookies %))))

(defn take-for
  "The saved cookies to put back at this URL, each once per browser."
  [{:keys [state]} url]
  (let [found (filterv #(applies-to? % url) (vals (:waiting @state)))]
    (swap! state update :waiting #(apply dissoc % (map key-of found)))
    found))

(defn- save! [file cookies]
  ;; Logins: for the owner's eyes only, and never half written.
  (let [tmp (str file ".tmp")]
    (fs/create-dirs (fs/parent file))
    (fs/delete-if-exists tmp)
    (fs/create-file tmp {:posix-file-permissions "rw-------"})
    (spit tmp (json/generate-string (or (vals cookies) [])))
    (fs/move tmp file {:replace-existing true :atomic-move true})))

(defn update!
  "Remembers the cookies a page has now, and forgets the ones it lost (a logout)."
  [{:keys [file state]} url cookies]
  (let [now (by-key cookies)
        {before :cookies waiting :waiting} @state
        lost (for [[k cookie] before
                   :when (and (not (now k)) (not (waiting k)) (applies-to? cookie url))]
               k)
        after (merge (apply dissoc before lost) (apply dissoc now (keys waiting)))]
    (when (or (not= before after) (not (fs/exists? file)))
      (save! file after)
      (swap! state assoc :cookies after))))
