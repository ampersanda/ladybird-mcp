(ns ladybird-mcp.browser
  "What the MCP tools do, in terms of tabs, element refs and page state. Not for concurrent use: the
  MCP server runs one tool at a time."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [ladybird-mcp.cookie-jar :as jar]
            [ladybird-mcp.session :as session]))

(def ^:private history-size 500)
(def ^:private max-refs 2000)
(def ^:private max-snapshot 60000)

;; https://www.w3.org/TR/webdriver2/#keyboard-actions
(def ^:private special-keys
  (into {"Backspace" "\uE003" "Tab" "\uE004" "Enter" "\uE007" "Shift" "\uE008" "Control" "\uE009" "Alt" "\uE00A"
         "Escape" "\uE00C" "Space" " " "PageUp" "\uE00E" "PageDown" "\uE00F" "End" "\uE010" "Home" "\uE011"
         "ArrowLeft" "\uE012" "ArrowUp" "\uE013" "ArrowRight" "\uE014" "ArrowDown" "\uE015" "Insert" "\uE016"
         "Delete" "\uE017" "Meta" "\uE03D"}
        (for [i (range 12)] [(str "F" (inc i)) (str (char (+ 0xe031 i)))])))

(defn- fail [& message] (throw (ex-info (apply str message) {})))
(def ^:private quoted json/generate-string)

(defn create
  "Options: :timeout :viewport :allow-files, and those of session/launch. Ladybird starts when first needed."
  [{:keys [profile-path viewport] :as options}]
  {:options options
   ;; Saved logins, when there is a profile directory to keep them in.
   :jar (when profile-path (jar/open (str (fs/path profile-path "ladybird-mcp-cookies.json"))))
   :state (atom {:viewport viewport
                 :session nil
                 :tab nil
                 :refs {} ; ref -> {:context :sharedId} from the latest snapshot
                 :tab-of {} ; tab or frame -> its tab
                 :pages {}})}) ; tab -> {:console :network :loading}

(defn- capped [items item]
  (cond-> (conj items item) (>= (count items) history-size) pop))

(defn- on-event [state method {:keys [context parent request] :as params}]
  (let [tab (get (:tab-of state) (or context (get-in params [:source :context])))
        loading (fn [value] (cond-> state (and tab (= tab context)) (assoc-in [:pages tab :loading] value)))
        log (fn [kind entry] (cond-> state tab (update-in [:pages tab kind] capped entry)))]
    (case method
      "browsingContext.contextCreated"
      (if parent
        (if-let [top (get (:tab-of state) parent)] (assoc-in state [:tab-of context] top) state)
        (-> state
            (assoc-in [:tab-of context] context)
            (assoc-in [:pages context] {:console clojure.lang.PersistentQueue/EMPTY
                                        :network clojure.lang.PersistentQueue/EMPTY
                                        :loading false})))
      "browsingContext.contextDestroyed" (-> state (update :tab-of dissoc context) (update :pages dissoc context))
      "browsingContext.navigationStarted" (loading true)
      ("browsingContext.load" "browsingContext.navigationFailed" "browsingContext.navigationAborted"
       "browsingContext.downloadWillBegin") (loading false)
      "log.entryAdded" (log :console {:level (:level params) :text (or (:text params) "")})
      "network.responseCompleted" (log :network (assoc (select-keys request [:method :url])
                                                       :status (get-in params [:response :status])))
      "network.fetchError" (log :network (assoc (select-keys request [:method :url]) :error (:errorText params)))
      :closed (assoc state :session nil :tab nil :refs {} :tab-of {} :pages {})
      state)))

(defn- use-tab! [{:keys [state]} context]
  (let [{:keys [session viewport]} (swap! state assoc :tab context :refs {})]
    (session/command session "browsingContext.activate" {:context context})
    (session/command session "browsingContext.setViewport" {:context context :viewport viewport})))

(defn- launch! [{:keys [state options] :as browser}]
  (let [session (session/launch options)]
    (some-> (:jar browser) jar/reset)
    (session/listen! session ::state (fn [method params] (swap! state on-event method params)))
    (swap! state assoc :session session)
    (try
      ;; Subscribing reports the tabs that already exist.
      (session/command session "session.subscribe" {:events ["browsingContext" "log" "network"]})
      (use-tab! browser (:context (first (session/contexts session))))
      (catch Exception e
        (session/close! session)
        (throw e)))
    session))

(defn- ready! [browser]
  (or (:session @(:state browser)) (launch! browser)))

(defn- tab-now [browser] (:tab @(:state browser)))

(defn- dialog-opened
  "Not a failure: the action worked and the page answered with a dialog."
  [message]
  (ex-info (str "The page opened a dialog: " (quoted message) ". Answer it with browser_handle_dialog.")
           {:dialog-opened true}))

(defn dialog-opened? [e] (:dialog-opened (ex-data e)))

(defn- run!!
  "Waits for a command, or for a dialog that keeps it from finishing. With a dialog open the command
  stays pending and finishes on its own once the dialog is handled."
  [browser method params]
  (let [session (ready! browser)
        timeout (:timeout (:options browser))
        answer (promise)
        key (Object.)]
    (when-let [{:keys [message]} @(:dialog session)]
      (fail "A dialog is open: " (quoted message) ". Use browser_handle_dialog first."))
    (session/listen! session key
                     (fn [method {:keys [message]}]
                       (when (= method "browsingContext.userPromptOpened")
                         (deliver answer [(dialog-opened message) nil]))))
    (try
      (session/send! session method params #(deliver answer [%1 %2]))
      (let [[err result] (deref answer timeout [(ex-info (str method " timed out after " timeout " ms") {}) nil])]
        (when err (throw err))
        result)
      (finally (session/unlisten! session key)))))

(defn- call
  "Calls a JavaScript function in the page. Elements are passed as {:sharedId}, everything else as JSON."
  ([browser context function] (call browser context function []))
  ([browser context function args] (call browser context function args {}))
  ([browser context function args options]
   (let [{:keys [type result exceptionDetails]}
         (run!! browser "script.callFunction"
                (merge {:functionDeclaration function
                        :arguments (for [arg args]
                                     (cond (map? arg) (select-keys arg [:sharedId])
                                           (nil? arg) {:type "undefined"}
                                           (string? arg) {:type "string" :value arg}
                                           (boolean? arg) {:type "boolean" :value arg}
                                           :else {:type "number" :value arg}))
                        :target {:context context}
                        :awaitPromise true}
                       options))]
     (when (= type "exception") (fail (:text exceptionDetails)))
     result)))

(defn- element [browser ref]
  (or (get (:refs @(:state browser)) ref)
      (fail "No element " ref " in the latest snapshot. Take a new one with browser_snapshot.")))

(defn- deadline [browser] (+ (System/currentTimeMillis) (:timeout (:options browser))))

(defn- settle!
  "Waits out a navigation the last action may have started."
  [{:keys [state] :as browser}]
  (Thread/sleep 100)
  (let [end (deadline browser)]
    (while (let [{:keys [pages tab session]} @state]
             (and (get-in pages [tab :loading])
                  (nil? (some-> session :dialog deref))
                  (< (System/currentTimeMillis) end)))
      (Thread/sleep 50))))

(defn- perform! [browser context actions]
  (run!! browser "input.performActions" {:context context :actions actions}))

(def ^:private point-at-js
  "el => {
    if (!el.isConnected) return 'is no longer on the page';
    el.scrollIntoView({ block: 'center', inline: 'center', behavior: 'instant' });
    const box = [...el.getClientRects()].find(({ width, height }) => width && height);
    if (!box) return 'is not visible';
    const x = Math.floor(box.x + box.width / 2);
    const y = Math.floor(box.y + box.height / 2);
    let hit = document.elementFromPoint(x, y);
    while (hit?.shadowRoot?.elementFromPoint(x, y) && hit.shadowRoot.elementFromPoint(x, y) !== hit) {
      hit = hit.shadowRoot.elementFromPoint(x, y);
    }
    for (let node = hit; node; node = node.parentNode ?? node.host) if (node === el) return `${x},${y}`;
    if (el.contains(hit) || [...(el.labels ?? [])].some(label => label.contains(hit))) return `${x},${y}`;
    return `is covered by <${hit?.tagName.toLowerCase() ?? 'nothing'}${hit?.id ? ` id=\"${hit.id}\"` : ''}>`;
  }")

(defn- point-at
  "Scrolls an element into view and returns its center, making sure a click there would hit it."
  [browser ref]
  (let [{:keys [context] :as el} (element browser ref)
        {:keys [value]} (call browser context point-at-js [el])
        [_ x y] (re-matches #"(-?\d+),(-?\d+)" value)]
    (when-not x (fail "Element " ref " " value ". Take a new snapshot if the page changed."))
    {:context context :x (parse-long x) :y (parse-long y)}))

;;; Saved cookies

(defn- open-url
  "The open page's URL, if it is one that can have cookies."
  [browser]
  (let [{:keys [session tab]} @(:state browser)
        url (:url (first (filter #(= tab (:context %)) (session/contexts session))))]
    (when (jar/parse-url url) url)))

(defn- restore-cookies!
  "Puts saved cookies back for the open page. True if there were any."
  [{:keys [jar state] :as browser}]
  (when-let [url (and jar (open-url browser))]
    (reduce (fn [restored cookie]
              ;; One the site no longer accepts must not stop the rest.
              (try (session/command (:session @state) "storage.setCookie" {:cookie cookie})
                   true
                   (catch Exception _ restored)))
            false
            (jar/take-for jar url))))

(defn- save-cookies! [{:keys [jar state] :as browser}]
  (let [{:keys [session tab]} @state]
    (when-let [url (and jar (nil? @(:dialog session)) (open-url browser))]
      (when-let [cookies (try (session/classic session :get "/cookie" nil tab) (catch Exception _ nil))]
        (jar/update! jar url (map session/to-bidi-cookie cookies))))))

;;; Pages

(defn parse-scheme
  "The scheme a browser would see in this URL: it drops tabs and line breaks anywhere, and spaces in front."
  [url]
  (some-> (re-find #"^[\x00-\x20]*([a-zA-Z][a-zA-Z0-9+.-]*):." (str/replace url #"[\t\r\n]" ""))
          second
          str/lower-case))

(defn navigate! [browser url]
  (when (and (= "file" (parse-scheme url)) (not (:allow-files (:options browser))))
    (fail "file: URLs are off. Start ladybird-mcp with --allow-files to open local files."))
  (ready! browser)
  (let [load! #(run!! browser "browsingContext.navigate" {:context (tab-now browser) :url url :wait "complete"})]
    (load!)
    ;; Ladybird takes cookies only for the open page, so load it, put them back and load it again.
    ;; A login can redirect over several sites; each gets its turn.
    (while (restore-cookies! browser) (load!))))

(defn history! [browser action]
  (ready! browser)
  (let [context (tab-now browser)]
    (if (= action "reload")
      (run!! browser "browsingContext.reload" {:context context :wait "complete"})
      (run!! browser "browsingContext.traverseHistory" {:context context :delta (if (= action "back") -1 1)})))
  (settle! browser))

(def ^:private snapshot-js (delay (slurp (io/resource "ladybird_mcp/snapshot.js"))))

(defn- outline!
  "The outlines of a page or frame and the frames in it. Remembers their refs. `number` hands out frame numbers."
  [browser number {:keys [context url children]}]
  (let [n (dec (swap! number inc))
        prefix (if (zero? n) "e" (str "f" n "e"))
        [outline elements] (:value (call browser context @snapshot-js [max-refs] {:serializationOptions {:maxDomDepth 0}}))
        text (str/replace (:value outline) #"\[ref=(\d+)\]" (str "[ref=" prefix "$1]"))]
    (swap! (:state browser) update :refs into
           (map-indexed (fn [i {:keys [sharedId]}] [(str prefix i) {:context context :sharedId sharedId}]))
           (:value elements))
    (into [(if (zero? n) text (str "Frame " url "\n" text))]
          (mapcat (fn [child]
                    (try (outline! browser number child)
                         (catch Exception e
                           (when (dialog-opened? e) (throw e))
                           [(str "Frame " (:url child) "\n(not readable: " (ex-message e) ")")]))))
          children)))

(defn snapshot [{:keys [state] :as browser}]
  (let [session (ready! browser)]
    (if-let [{:keys [message]} @(:dialog session)]
      (str "Dialog open: " (quoted message) " (use browser_handle_dialog)")
      (let [tabs (session/contexts session)
            {:keys [context url] :as tab} (or (first (filter #(= (tab-now browser) (:context %)) tabs))
                                              (first tabs)
                                              (fail "No tab is open. Use browser_tabs to open one."))]
        (when (not= context (tab-now browser)) (use-tab! browser context))
        (save-cookies! browser)
        (swap! state assoc :refs {})
        (let [title (:value (call browser context "() => document.title"))
              header (str "Page: " title "\nURL: " url
                          (when (next tabs) (str "\nTabs: " (count tabs) " open (browser_tabs lists them)")))
              text (str/join "\n\n" (cons header (outline! browser (atom 0) tab)))]
          (if (> (count text) max-snapshot)
            (str (subs text 0 max-snapshot)
                 "\n… cut at " max-snapshot " characters; use browser_evaluate to read the rest")
            text))))))

;;; Mouse and keyboard

(defn- mouse! [browser context actions]
  (perform! browser context [{:type "pointer" :id "mouse" :actions actions}]))

(defn click! [browser ref {:keys [button double]}]
  (let [{:keys [context x y]} (point-at browser ref)
        code ({"middle" 1 "right" 2} button 0)
        press [{:type "pointerDown" :button code} {:type "pointerUp" :button code}]]
    (mouse! browser context (concat [{:type "pointerMove" :x x :y y}] press (when double press)))
    (settle! browser)))

(defn hover! [browser ref]
  (let [{:keys [context x y]} (point-at browser ref)]
    (mouse! browser context [{:type "pointerMove" :x x :y y}])))

(defn- keyboard! [browser context actions]
  (when (seq actions)
    (perform! browser context [{:type "key" :id "keyboard"
                                :actions (for [[type value] actions] {:type type :value value})}])))

(def ^:private focus-js
  "(el, keep) => {
    if (!el.isConnected) throw new Error('The element is no longer on the page');
    if (el.disabled || el.readOnly) throw new Error('The element is not editable');
    el.scrollIntoView({ block: 'center', behavior: 'instant' });
    el.focus();
    if (el.isContentEditable) {
      const selection = getSelection();
      selection.selectAllChildren(el);
      if (keep) selection.collapseToEnd();
    } else if (!keep) {
      el.select?.();
    } else {
      try {
        el.setSelectionRange(el.value.length, el.value.length);
      } catch {} // number, email and similar inputs have no selection
    }
  }")

(defn- characters
  "Whole characters: an emoji is one, not two halves."
  [text]
  (re-seq #"(?s)." text))

(defn type! [browser ref text {:keys [append submit]}]
  (let [{:keys [context] :as el} (element browser ref)
        enter (special-keys "Enter")]
    (call browser context focus-js [el (boolean append)])
    (keyboard! browser context
               (for [value (concat (characters (str/replace text #"\r?\n" enter))
                                   (when (and (not append) (= text "")) [(special-keys "Backspace")])
                                   (when submit [enter]))
                     type ["keyDown" "keyUp"]]
                 [type value]))
    (settle! browser)))

(defn press! [browser combination]
  (ready! browser)
  (let [names (if (= combination "+") ["+"] (str/split combination #"\+(?!$)"))
        values (for [name names
                     :let [value (get special-keys name name)]]
                 (if (= 1 (count (characters value)))
                   value
                   (fail "Unknown key " (quoted name) ". Use a character or one of: "
                         (str/join ", " (sort (keys special-keys))))))]
    (keyboard! browser (tab-now browser)
               (concat (for [value values] ["keyDown" value])
                       (for [value (reverse values)] ["keyUp" value])))
    (settle! browser)))

;;; Forms and dialogs

(def ^:private select-js
  "(el, json) => {
    if (el.tagName !== 'SELECT') throw new Error('Not a <select> element; click it and its options instead');
    const wanted = JSON.parse(json);
    const options = [...el.options];
    const chosen = wanted.map(want => {
      const option = options.find(({ value, text }) => value === want || text.trim() === want);
      if (!option) throw new Error(`No option ${JSON.stringify(want)}. Options: ${options.map(({ text }) => text.trim()).join(', ')}`);
      return option;
    });
    if (chosen.length > 1 && !el.multiple) throw new Error('This <select> takes one value');
    for (const option of options) option.selected = chosen.includes(option);
    el.dispatchEvent(new Event('input', { bubbles: true }));
    el.dispatchEvent(new Event('change', { bubbles: true }));
  }")

(defn select! [browser ref values]
  (let [{:keys [context] :as el} (element browser ref)]
    (call browser context select-js [el (json/generate-string values)])
    (settle! browser)))

(defn upload! [browser ref files]
  (let [{:keys [context] :as el} (element browser ref)]
    (run!! browser "input.setFiles" {:context context :element (select-keys el [:sharedId]) :files files})
    (settle! browser)))

(defn handle-dialog! [browser accept text]
  (session/command (ready! browser) "browsingContext.handleUserPrompt"
                   {:context (tab-now browser) :accept accept :userText text})
  (settle! browser))

;;; Reading the page

(defn evaluate [browser source ref]
  (ready! browser)
  (let [el (when ref (element browser ref))
        result (call browser (or (:context el) (tab-now browser))
                     (str "async element => {
                       const code = (" source "\n);
                       const value = await (typeof code === 'function' ? code(element) : code);
                       return JSON.stringify(value, null, 2);
                     }")
                     [el])]
    (or (:value result) "undefined")))

(defn wait-for! [browser {:keys [text gone seconds]}]
  (ready! browser)
  (when seconds (Thread/sleep (long (* seconds 1000))))
  (let [end (deadline browser)
        shows? (fn [needle]
                 (try (:value (call browser (tab-now browser) "t => Boolean(document.body?.innerText.includes(t))" [needle]))
                      (catch Exception e
                        (when (dialog-opened? e) (throw e))
                        nil)))] ; the page is being replaced
    (doseq [[needle expected] [[text true] [gone false]]
            :when (seq needle)]
      (while (not= expected (shows? needle))
        (when (> (System/currentTimeMillis) end)
          (fail "Text " (quoted needle) " did not " (if expected "appear" "disappear")
                " in " (:timeout (:options browser)) " ms"))
        (Thread/sleep 100)))))

(defn screenshot
  "PNG, base64 encoded."
  [browser {:keys [ref fullPage]}]
  (ready! browser)
  (let [{:keys [context] :as el} (when ref (element browser ref))
        box (when el
              (call browser context "el => el.scrollIntoView({ block: 'center', behavior: 'instant' })" [el])
              (call browser context "el => {
                const { x, y, width, height } = el.getBoundingClientRect();
                return JSON.stringify({ type: 'box', x, y, width, height });
              }" [el]))]
    (:data (run!! browser "browsingContext.captureScreenshot"
                  (cond-> {:context (or context (tab-now browser)) :origin (if fullPage "document" "viewport")}
                    box (assoc :clip (json/parse-string (:value box) true)))))))

(defn resize! [browser width height]
  (ready! browser)
  (let [{:keys [tab viewport]} (swap! (:state browser) assoc :viewport {:width width :height height})]
    (run!! browser "browsingContext.setViewport" {:context tab :viewport viewport})))

(defn- log-of [browser kind]
  (ready! browser)
  (let [{:keys [pages tab]} @(:state browser)]
    (vec (get-in pages [tab kind]))))

(defn console-messages [browser] (log-of browser :console))
(defn network-requests [browser] (log-of browser :network))

(defn cookies! [browser action {:keys [name value domain] :as cookie}]
  (let [session (ready! browser)]
    (case action
      "set" (session/command session "storage.setCookie"
                             {:cookie (assoc cookie
                                             :value {:type "string" :value value}
                                             :domain (or domain (:value (call browser (tab-now browser) "() => location.hostname"))))})
      "clear" (session/command session "storage.deleteCookies" (if name {:filter {:name name}} {}))
      nil)
    (save-cookies! browser)
    (for [cookie (:cookies (session/command session "storage.getCookies"))]
      (-> cookie (dissoc :size) (update :value :value)))))

;;; Tabs

(defn close! [{:keys [state] :as browser}]
  (when-let [session (:session @state)]
    ;; A browser that hangs must not keep this from ending it.
    (deref (future (try (save-cookies! browser) (catch Exception _ nil))) 3000 nil)
    (session/close! session)))

(defn tabs [browser]
  (let [session (ready! browser)]
    (map-indexed (fn [index {:keys [context url]}] {:index index :url url :current (= context (tab-now browser))})
                 (session/contexts session))))

(defn new-tab! [browser]
  (use-tab! browser (:context (run!! browser "browsingContext.create" {:type "tab"}))))

(defn- tab-at [browser index]
  (or (:context (nth (session/contexts (ready! browser)) index nil)) (fail "No tab " index)))

(defn select-tab! [browser index] (use-tab! browser (tab-at browser index)))

(defn close-tab! [browser index]
  (let [session (ready! browser)
        context (if index (tab-at browser index) (tab-now browser))]
    (if (= 1 (count (session/contexts session)))
      (close! browser)
      (do (run!! browser "browsingContext.close" {:context context})
          (when (= context (tab-now browser))
            (use-tab! browser (:context (first (session/contexts session)))))))))
