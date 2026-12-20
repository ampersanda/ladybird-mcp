(ns ladybird-mcp.session
  "One Ladybird browser, driven through the `ladybird-driver` binary that ships with it.

  WebDriver BiDi does most of the work. `send!` and `command` fill in the BiDi commands Ladybird does
  not implement yet (cookies, dialogs, file inputs) with WebDriver Classic on the same session, so
  callers can speak plain BiDi."
  (:require [babashka.fs :as fs]
            [babashka.http-client.websocket :as ws]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [ladybird-mcp.cookie-jar :as jar]
            [org.httpkit.client :as http])
  (:import [java.net URLEncoder]))

(def ^:private start-timeout 30000)
(def ^:private dialog-poll 100)

(def ^:private blocked-by-dialog
  "Commands that do not return while the page has a dialog open."
  #{"input.performActions" "script.evaluate" "script.callFunction" "browsingContext.navigate"
    "browsingContext.reload" "browsingContext.traverseHistory" "browsingContext.close"
    "browsingContext.captureScreenshot"})

(defn error [code message]
  (ex-info (str code ": " message) {:code code :detail message}))

(defn compact
  "Without the keys that have no value: JSON null is not the same as leaving a key out."
  [m]
  (into {} (remove (comp nil? val)) m))

(defn find-driver [explicit]
  (or explicit
      (System/getenv "LADYBIRD_DRIVER")
      (let [app "Ladybird.app/Contents/MacOS/ladybird-driver"]
        (some #(when (and (fs/regular-file? %) (fs/executable? %)) (str %))
              [(fs/path "/Applications" app) (fs/path (fs/home) "Applications" app)]))
      (some-> (fs/which "ladybird-driver") str)
      (throw (ex-info "ladybird-driver not found. Install Ladybird, or set LADYBIRD_DRIVER (or --driver) to its path." {}))))

(defonce ^:private drivers (atom #{}))

(defn kill-drivers!
  "For the way out: ends every browser, even one that is still starting."
  []
  (run! p/destroy @drivers))

;;; Events

(defn listen!
  "Calls (f method params) for every BiDi event in order, and (f :closed nil) once. Must not block."
  [session key f]
  (swap! (:listeners session) assoc key f))

(defn unlisten! [session key]
  (swap! (:listeners session) dissoc key))

(defn emit! [session method params]
  (doseq [f (vals @(:listeners session))]
    (try (f method params)
         (catch Exception e
           (binding [*out* *err*] (println "ladybird-mcp: failed to handle" method (ex-message e)))))))

(defn- settle!
  "Hands the answer to whoever sent the command, unless it was already settled."
  [session id err result]
  (let [[before] (swap-vals! (:pending session) dissoc id)]
    (when-let [callback (get before id)] (callback err result))))

(defn- receive! [session {:keys [type id method params result] :as message}]
  (case type
    "event" (emit! session method params)
    "error" (settle! session id (error (:error message) (:message message)) nil)
    (settle! session id nil result)))

;;; Commands

(declare polyfills watch-for-dialog)

(defn send!
  "Sends a BiDi command, then calls (callback error result). Commands go out in calling order, and
  callbacks run in line with the events, so they must not block."
  [session method params callback]
  (if-let [polyfill (get polyfills method)]
    (future
      (let [[err result] (try [nil (polyfill session params)] (catch Exception e [e nil]))]
        (callback err result)))
    (let [id (swap! (:next-id session) inc)]
      (swap! (:pending session) assoc id callback)
      (if @(:closing session)
        (settle! session id (error "session closed" "Ladybird is not running") nil)
        (try
          (locking (:send-lock session)
            @(ws/send! (:ws @(:conn session)) (json/generate-string {:id id :method method :params params})))
          (when (blocked-by-dialog method)
            (watch-for-dialog session id (or (:context params) (get-in params [:target :context]))))
          (catch Exception e (settle! session id e nil))))
      nil)))

(defn command
  "Sends a BiDi command and waits for its result."
  ([session method] (command session method {}))
  ([session method params]
   (let [answer (promise)]
     (send! session method params #(deliver answer [%1 %2]))
     (let [[err result] @answer]
       (when err (throw err))
       result))))

(defn contexts [session]
  (:contexts (command session "browsingContext.getTree")))

(defn top-level
  "The tab that holds a frame."
  [session context]
  (when context
    (:context (first (filter (fn holds? [node] (or (= context (:context node)) (some holds? (:children node))))
                             (contexts session))))))

(defn- request [session method path body & [options]]
  (let [{:keys [status body] failure :error}
        @(http/request (merge {:method method
                               :url (str (:base @(:conn session)) path)
                               ;; The driver drops connections after answering without saying so. Reusing one hangs.
                               :keepalive -1}
                              (when body {:headers {"content-type" "application/json"} :body (json/generate-string body)})
                              options))
        _ (when failure (throw failure))
        {:keys [value]} (json/parse-string body true)]
    (when-not (<= 200 status 299)
      (throw (error (:error value "unknown error") (:message value ""))))
    value))

(defn classic
  "Runs a WebDriver Classic command, in the given tab if there is one."
  [session method path body tab]
  ;; Classic has one "current window" per session, so switching to it and using it must not interleave.
  (locking (:classic-lock session)
    (when tab (request session :post "/window" {:handle tab}))
    (request session method path body)))

(defmacro ^:private attempt [& body] `(try ~@body (catch Exception _# nil)))

;; Ladybird accepts a subscription to browsingContext.userPromptOpened but never sends the event.
;; A command that stays pending is the sign of a dialog, so look for one until it returns.
(defn- watch-for-dialog [{:keys [pending dialog] :as session} id context]
  (let [waiting? #(and (contains? @pending id) (nil? @dialog))]
    (future
      (loop []
        (Thread/sleep dialog-poll)
        (when (waiting?)
          (let [tab (attempt (top-level session context))
                message (attempt (classic session :get "/alert/text" nil tab))]
            (if (or (nil? message) (not (waiting?)))
              (recur)
              ;; ponytail: Classic does not say which kind of dialog it is, so all are reported as "alert".
              (let [found {:context (or tab context) :message message}]
                (when (compare-and-set! dialog nil found)
                  (emit! session "browsingContext.userPromptOpened" (assoc found :type "alert" :handler "ignore")))))))))))

;;; Life cycle

(defn- stop! [{:keys [conn pending] :as session}]
  (let [{:keys [driver id ws]} @conn
        [waiting] (reset-vals! pending {})]
    (doseq [callback (vals waiting)] (callback (error "session closed" "Ladybird closed") nil))
    (when id (attempt (request session :delete "" nil {:timeout 3000})))
    (when ws (attempt (ws/close! ws)))
    (when driver
      (p/destroy driver)
      (deref driver 2000 nil)
      (swap! drivers disj driver))
    (emit! session :closed nil)))

(defn close!
  "Stops the browser. Returns once it is gone, whoever asked first."
  [session]
  (let [stopping (delay (stop! session))]
    @(swap! (:closing session) #(or % stopping))
    nil))

(defn- driver-port
  "Reads the driver's output to the end, so it never blocks on a full pipe. Promises its port or a failure."
  [driver]
  (let [port (promise)]
    (future
      (with-open [out (io/reader (:out driver))]
        (loop [log ""]
          (if-let [line (attempt (.readLine out))]
            (if (realized? port)
              (recur log)
              (do (when-let [[_ found] (re-find #"Listening on \S+:(\d+)" line)] (deliver port {:port found}))
                  (recur (str log line "\n"))))
            (deliver port {:failure (str "ladybird-driver stopped while starting\n" log)})))))
    port))

(defn- start! [{:keys [conn] :as session} {:keys [driver headless profile profile-path]}]
  (let [proc (p/process (cond-> [(find-driver driver) "--port" "0"]
                          headless (conj "--headless")
                          profile (conj "--profile" profile)
                          profile-path (conj "--profile-path" profile-path))
                        {:in "" :err :out})]
    (swap! drivers conj proc)
    (swap! conn assoc :driver proc)
    (let [{:keys [port failure]} (deref (driver-port proc) start-timeout {:failure "ladybird-driver did not start"})]
      (when failure (throw (ex-info failure {})))
      (future (deref proc) (close! session))
      (swap! conn assoc :base (str "http://127.0.0.1:" port "/session")))
    (let [{:keys [sessionId capabilities]}
          (request session :post ""
                   {:capabilities {:alwaysMatch {:webSocketUrl true
                                                 "ladybird:headless" (boolean headless)
                                                 :unhandledPromptBehavior "ignore"}}})
          parts (StringBuilder.)]
      (swap! conn #(assoc % :base (str (:base %) "/" sessionId) :id sessionId :capabilities capabilities))
      (swap! conn assoc :ws
             (ws/websocket {:uri (:webSocketUrl capabilities)
                            :on-message (fn [_ data last?]
                                          (.append parts (str data))
                                          (when last?
                                            (let [message (str parts)]
                                              (.setLength parts 0)
                                              (receive! session (json/parse-string message true)))))
                            :on-error (fn [_ _] (future (close! session)))
                            :on-close (fn [_ _ _] (future (close! session)))})))))

(defn launch
  "Starts a browser. Options: :driver :headless :profile :profile-path"
  [options]
  (let [session {:conn (atom {}) ; :driver :base :id :capabilities :ws
                 :next-id (atom 0)
                 :pending (atom {}) ; command id -> callback
                 :listeners (atom {})
                 :dialog (atom nil) ; the open dialog, if one has been seen: {:context :message}
                 :closing (atom nil)
                 :send-lock (Object.)
                 :classic-lock (Object.)}]
    (try
      (start! session options)
      session
      (catch Exception e
        (close! session)
        (throw e)))))

;;; What BiDi in Ladybird lacks

(defn to-bidi-cookie [{:keys [name value sameSite] :as cookie}]
  (compact (assoc (select-keys cookie [:name :domain :path :httpOnly :secure :expiry])
                  :value {:type "string" :value value}
                  :sameSite (str/lower-case (or sameSite "none"))
                  :size (+ (count name) (count value)))))

(defn- cookies-by-tab
  "Cookies of every open tab. Classic only exposes those the tab's current document can use."
  [session]
  (vec (for [{:keys [context]} (contexts session)]
         [context (mapv to-bidi-cookie (attempt (classic session :get "/cookie" nil context)))])))

(defn- matches? [cookie filter]
  (every? (fn [[k v]] (if (= k :value) (= (:value (:value cookie)) (:value v)) (= (get cookie k) v))) filter))

(def ^:private polyfills
  {"browsingContext.handleUserPrompt"
   (fn [session {:keys [context accept userText] :or {accept true}}]
     (let [tab (top-level session context)]
       (when (and accept userText) (classic session :post "/alert/text" {:text userText} tab))
       (classic session :post (if accept "/alert/accept" "/alert/dismiss") {} tab)
       (reset! (:dialog session) nil)
       (emit! session "browsingContext.userPromptClosed"
              (compact {:context tab :accepted accept :type "alert" :userText userText}))
       {}))

   "input.setFiles"
   (fn [session {:keys [context element files]}]
     (let [tab (top-level session context)]
       (when (not= tab context)
         (throw (error "unsupported operation" "File inputs inside iframes are not supported")))
       (classic session :post (str "/element/" (:sharedId element) "/value") {:text (str/join "\n" files)} tab)
       {}))

   "storage.getCookies"
   (fn [session {:keys [filter]}]
     {:cookies (->> (mapcat second (cookies-by-tab session))
                    (reduce (fn [unique cookie] (assoc unique ((juxt :name :domain :path) cookie) cookie)) {})
                    vals
                    (filterv #(matches? % filter)))
      :partitionKey {}})

   "storage.setCookie"
   (fn [session {{:keys [name value domain sameSite] :as cookie} :cookie}]
     (let [site (str/replace domain #"^\." "")
           tab (some (fn [{:keys [url context]}]
                       (when (some-> (jar/parse-url url) :host (jar/on-domain? site)) context))
                     (contexts session))]
       (when-not tab
         (throw (error "unable to set cookie"
                       (str "Open a page on " site " first; Ladybird only sets cookies for an open page"))))
       (classic session :post "/cookie"
                {:cookie (compact
                          (assoc (select-keys cookie [:name :path :httpOnly :secure :expiry])
                                 :value (:value value)
                                 ;; A __Host- cookie is refused if it names a domain.
                                 :domain (when-not (str/starts-with? name "__Host-") domain)
                                 :sameSite (when-not (contains? #{nil "default"} sameSite) (str/capitalize sameSite))))}
                tab)
       {:partitionKey {}}))

   "storage.deleteCookies"
   (fn [session {:keys [filter]}]
     (doseq [[tab cookies] (cookies-by-tab session)
             {:keys [name]} (clojure.core/filter #(matches? % filter) cookies)]
       (classic session :delete (str "/cookie/" (str/replace (URLEncoder/encode name "UTF-8") "+" "%20")) nil tab))
     {:partitionKey {}})

   "browser.getUserContexts"
   (fn [_ _] {:userContexts [{:userContext "default"}]})})
