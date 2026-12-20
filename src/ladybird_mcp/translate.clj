(ns ladybird-mcp.translate
  "Bridges what Playwright and Puppeteer expect from a BiDi browser and what Ladybird offers:

  - Sandboxes. Ladybird has none, so sandboxed scripts run in the page's own realm, under a made-up
    realm id (\"1.2~sandbox name\") that keeps the client's bookkeeping intact.
  - User contexts. Ladybird has only \"default\". The first one a client creates is that context under
    another name; a second one is refused, because it would not be isolated.
  - History navigation. Ladybird reports it as committed without ever reporting it as started."
  (:require [clojure.string :as str]
            [ladybird-mcp.session :as session]))

(def ^:private ignored
  "Commands that only tune presentation. Ladybird lacks them, and failing would stop every page from opening."
  #{"browser.setDownloadBehavior" "emulation.setMediaFeaturesOverride" "emulation.setScreenOrientationOverride"
    "emulation.setScreenSettingsOverride" "emulation.setTouchOverride"})

(defn- user-context-of [{:keys [alias alias-tabs]} context]
  (if (and alias (alias-tabs context)) alias "default"))

(defn- sandbox-realm [realm sandbox] (str realm "~" sandbox))

(defn translate
  "Passes the session's events to (send-to-client message). Returns (fn [method params callback]) to run
  a client's command, which calls (callback error result)."
  [session send-to-client]
  (let [state (atom {:frames {} ; frame -> {:realm params of its realmCreated, :sandboxes names}
                     :warned #{}
                     :alias nil ; the client's name for the default user context
                     :alias-tabs #{}
                     :started #{}}) ; navigation ids
        ;; Events and commands arrive on different threads; what one tells the client must not interleave.
        lock (Object.)
        event (fn [method params] (send-to-client {:type "event" :method method :params params}))

        enter-sandbox
        (fn [context sandbox]
          (locking lock
            (when-let [{:keys [realm sandboxes]} (get-in @state [:frames context])]
              (when-not (sandboxes sandbox)
                (swap! state update-in [:frames context :sandboxes] conj sandbox)
                (event "script.realmCreated"
                       (assoc realm :realm (sandbox-realm (:realm realm) sandbox) :sandbox sandbox))))))

        on-event
        (fn [method {:keys [context parent navigation realm type] :as params}]
          (locking lock
            (when (and (= method "browsingContext.contextCreated") (:alias @state)
                       (or (nil? parent) ((:alias-tabs @state) parent)))
              (swap! state update :alias-tabs conj context))
            (let [params (cond-> params
                           (:userContext params) (assoc :userContext (user-context-of @state context)))]
              (case method
                "browsingContext.navigationStarted" (swap! state update :started conj navigation)
                "browsingContext.navigationCommitted"
                (if ((:started @state) navigation)
                  (swap! state update :started disj navigation)
                  (event "browsingContext.navigationStarted" params))
                nil)
              (event method params)
              (when (and (= method "script.realmCreated") (= type "window"))
                (swap! state assoc-in [:frames context] {:realm params :sandboxes #{}}))
              (when (= method "script.realmDestroyed")
                (doseq [[frame {:keys [sandboxes] :as known}] (:frames @state)
                        :when (= realm (:realm (:realm known)))]
                  (doseq [sandbox sandboxes] (event method {:realm (sandbox-realm realm sandbox)}))
                  (swap! state update :frames dissoc frame))))))

        rename
        (fn rename [node]
          (cond-> (assoc node :userContext (user-context-of @state (:context node)))
            (:children node) (update :children #(mapv rename %))))

        pass-on
        (fn [method params callback]
          (let [{target-realm :realm :as target} (:target params)
                [realm realm-sandbox] (some-> target-realm (str/split #"~" 2))
                sandbox (cond realm realm-sandbox
                              target (:sandbox target)
                              :else (:sandbox params))
                params (cond-> (dissoc params :sandbox)
                         (:userContext params) (assoc :userContext "default")
                         (:userContexts params) (assoc :userContexts ["default"])
                         target (update :target dissoc :sandbox)
                         realm (assoc-in [:target :realm] realm))]
            (when (and sandbox (:context target)) (enter-sandbox (:context target) sandbox))
            (session/send! session method params
                           (fn [err result]
                             (callback err
                                       (cond
                                         err nil
                                         (and sandbox (:realm result)) (update result :realm sandbox-realm sandbox)
                                         (= method "browsingContext.create")
                                         (assoc result :userContext (user-context-of @state (:context result)))
                                         :else result))))))]

    (session/listen! session ::client (fn [method params] (when (string? method) (on-event method params))))

    (fn [method params callback]
      (case method
        "session.new" (let [{:keys [id capabilities]} @(:conn session)]
                        (callback nil {:sessionId id :capabilities capabilities}))

        ("session.end" "browser.close") (callback nil {})

        "browser.createUserContext"
        (if (:alias @state)
          (callback (session/error "unsupported operation"
                                   "Ladybird has one browser context per browser. Launch another browser to get an isolated one.")
                    nil)
          (do (swap! state assoc :alias "ladybird-context")
              (callback nil {:userContext "ladybird-context"})))

        "browser.getUserContexts"
        (callback nil {:userContexts (for [context ["default" (:alias @state)] :when context] {:userContext context})})

        "browser.removeUserContext"
        (future
          (try
            (doseq [{:keys [context]} (session/contexts session)
                    :when ((:alias-tabs @state) context)]
              (session/command session "browsingContext.close" {:context context}))
            (callback nil {})
            (catch Exception e (callback e nil))))

        "browsingContext.getTree"
        (session/send! session method params
                       (fn [err result] (callback err (when result (update result :contexts #(mapv rename %))))))

        (if (ignored method)
          (let [[{:keys [warned]}] (swap-vals! state update :warned conj method)]
            (when-not (warned method)
              (binding [*out* *err*]
                (println (str "ladybird-bidi: ignoring " method ", which Ladybird does not support"))))
            (callback nil {}))
          (pass-on method params callback))))))
