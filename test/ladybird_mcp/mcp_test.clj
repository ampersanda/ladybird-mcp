(ns ladybird-mcp.mcp-test
  "The MCP server, driven over stdio the way a client does."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [ladybird-mcp.fixture :as fixture :refer [*url*]])
  (:import [java.nio ByteBuffer]
           [java.util Base64]))

(def ^:dynamic *server* nil)

(use-fixtures :once
  fixture/with-site
  (fn [run]
    (let [server (fixture/start-server "--timeout" "5000")]
      (try (binding [*server* server] (run))
           (finally (fixture/stop-server server))))))

(defn- answer [promised] (deref promised 20000 {:error "no answer"}))
(defn- raw [name & [args]] (:result (answer (fixture/tool! *server* name (or args {})))))

(defn- call [name & [args]]
  (let [{[{:keys [text]}] :content :keys [isError]} (raw name args)]
    (when isError (throw (ex-info (str name " failed: " text) {})))
    text))

(defn- failure [name args]
  (let [{[{:keys [text]}] :content :keys [isError]} (raw name args)]
    (is isError (str name " should have failed, but answered " text))
    text))

(defn- home [] (call "navigate" {:url *url*}))

(defn- ref-of [snapshot label]
  (let [line (first (filter #(str/includes? % label) (str/split-lines snapshot)))]
    (or (second (re-find #"\[ref=(\w+)\]" (or line "")))
        (throw (ex-info (str label " has no ref in:\n" snapshot) {})))))

(defn- json-of [text] (json/parse-string text true))

(deftest speaks-the-protocol
  (let [ask #(answer (fixture/request! *server* %1 %2))]
    (is (= "2025-06-18" (get-in (ask "initialize" {:protocolVersion "2025-06-18"}) [:result :protocolVersion])))
    (is (= "2025-11-25" (get-in (ask "initialize" {:protocolVersion "1999-01-01"}) [:result :protocolVersion])))
    (is (= 19 (count (get-in (ask "tools/list" {}) [:result :tools]))))
    (is (= -32601 (get-in (ask "nope" {}) [:error :code])))
    (is (= -32602 (get-in (ask "tools/call" {:name "nope"}) [:error :code])))
    (testing "and goes on after lines that are not messages"
      (run! #(fixture/send-line! *server* %) ["garbage" "[]" "42" "" "{}" "{\"method\":\"notifications/initialized\"}"])
      (is (= {} (:result (ask "ping" {})))))))

(deftest refuses-wrong-arguments
  (is (re-find #"width: expected at least 1, height: expected integer" (failure "resize" {:width 0 :height "x"})))
  (is (re-find #"ref: expected string, received nothing" (failure "click" {})))
  (is (re-find #"button: expected one of left, middle, right" (failure "click" {:ref "e1" :button "side"})))
  (is (re-find #"Invalid URL" (failure "navigate" {:url "nope"})))
  (is (re-find #"values: expected at least 1 items" (failure "select_option" {:ref "e1" :values []})))
  (is (re-find #"select needs an index" (failure "tabs" {:action "select"}))))

(deftest snapshot-outlines-the-page-its-shadow-roots-and-its-frames
  (let [page (home)]
    (doseq [expected [#"Page: Home" #"heading \"Fixture\" \[level=1\]" #"textbox \"Name\"" #"combobox \"Size\".*: Small"
                      #"button \"In shadow\"" #"button \"In frame\" \[ref=f1e0\]" #"text: but not this"]]
      (is (re-find expected page)))
    (is (not (re-find #"clickable|hidden text|hunter2" page)))))

(deftest types-clicks-and-reports-console-messages
  (call "type" {:ref (ref-of (home) "\"Name\"") :text "first"})
  (call "type" {:ref (ref-of (call "snapshot") "\"Name\"") :text "héllo 😀"})
  (is (re-find #"Page: héllo 😀" (call "click" {:ref (ref-of (call "snapshot") "\"Go\"")})))
  (is (re-find #"clicked héllo" (call "console_messages"))))

(deftest runs-one-tool-at-a-time
  (let [field (ref-of (home) "\"Name\"")]
    (run! answer (doall (for [letter "abcdef"]
                          (fixture/tool! *server* "type" {:ref field :text (str letter) :append true}))))
    ;; Every answer has a new snapshot, but the first element of the same page keeps its ref.
    (is (= "\"abcdef\"" (call "evaluate" {:code "document.querySelector('#name').value"})))))

(deftest clicks-inside-shadow-roots-and-frames
  (is (re-find #"Page: shadow" (call "click" {:ref (ref-of (home) "In shadow")})))
  (is (re-find #"button \"Pressed\"" (call "click" {:ref (ref-of (home) "In frame")}))))

(deftest refuses-to-click-a-covered-element-or-an-unknown-ref
  (is (re-find #"covered by <div id=\"cover\">" (failure "click" {:ref (ref-of (home) "Covered")})))
  (is (re-find #"No element e999" (failure "click" {:ref "e999"}))))

(deftest selects-options-and-uploads-files
  (is (re-find #"combobox \"Size\".*: Large" (call "select_option" {:ref (ref-of (home) "\"Size\"") :values ["Large"]})))
  (is (re-find #"No option \"Huge\"" (failure "select_option" {:ref (ref-of (call "snapshot") "\"Size\"") :values ["Huge"]})))
  (call "file_upload" {:ref (ref-of (call "snapshot") "Attachment") :paths ["bb.edn"]})
  (is (= "\"bb.edn\"" (call "evaluate" {:code "document.querySelector('#file').files[0].name"})))
  (let [attachment (ref-of (call "snapshot") "Attachment")]
    (is (re-find #"--allow-files" (failure "file_upload" {:ref attachment :paths ["/etc/hosts"]})))
    (is (re-find #"--allow-files" (failure "file_upload" {:ref attachment :paths ["../../../../../../../../etc/hosts"]})))
    (fs/with-temp-dir [dir {:dir "."}]
      (let [link (fs/create-sym-link (fs/path dir "link") "/etc/hosts")]
        (is (re-find #"--allow-files" (failure "file_upload" {:ref attachment :paths [(str link)]})))))
    (is (re-find #"No such file" (failure "file_upload" {:ref attachment :paths ["missing"]})))))

(deftest survives-a-dialog-and-answers-it
  (is (re-find #"Your name\?" (call "click" {:ref (ref-of (home) "\"Ask\"")})))
  (is (re-find #"dialog is open" (failure "evaluate" {:code "1"})))
  (is (re-find #"Page: Ada" (call "handle_dialog" {:accept true :text "Ada"}))))

(deftest waits-for-text
  (call "click" {:ref (ref-of (home) "\"Later\"")})
  (is (re-find #"finally here" (call "wait_for" {:text "finally here"})))
  (is (re-find #"did not appear in 5000 ms" (failure "wait_for" {:text "never here"}))))

(deftest follows-links-history-and-new-tabs
  (is (re-find #"Page: Two" (call "click" {:ref (ref-of (home) "Second page")})))
  (is (re-find #"Page: Home" (call "history" {:action "back"})))
  (is (re-find #"Tabs: 2 open" (call "click" {:ref (ref-of (home) "New tab")})))
  (call "tabs" {:action "select" :index 1})
  (is (re-find #"Page: Two" (call "snapshot")))
  (is (= 1 (count (json-of (call "tabs" {:action "close"}))))))

(deftest evaluates-code-with-elements-and-errors
  (is (= "\"name\"" (call "evaluate" {:code "el => el.id" :ref (ref-of (home) "\"Name\"")})))
  (is (= {:a [1]} (json-of (call "evaluate" {:code "async () => ({ a: [1] })"}))))
  (is (= "undefined" (call "evaluate" {:code "undefined"})))
  (is (re-find #"boom" (failure "evaluate" {:code "() => { throw new Error(\"boom\") }"})))
  (testing "and results that arrive in many pieces"
    (is (= 3000002 (count (call "evaluate" {:code "'x'.repeat(3e6)"}))))))

(deftest presses-key-combinations
  (call "type" {:ref (ref-of (home) "\"Name\"") :text "ab"})
  (call "press_key" {:key "Shift+ArrowLeft"})
  (call "press_key" {:key "+"})
  (is (= "\"a+\"" (call "evaluate" {:code "document.querySelector('#name').value"})))
  (is (re-find #"Unknown key" (failure "press_key" {:key "Nope"}))))

(deftest takes-screenshots-of-the-page-and-of-an-element
  (let [page (home)
        size (fn [{[{:keys [data]}] :content}]
               (let [png (ByteBuffer/wrap (.decode (Base64/getDecoder) ^String data))]
                 [(.getInt png 16) (.getInt png 20)]))]
    (is (= [1280 720] (size (raw "take_screenshot"))))
    (is (< (first (size (raw "take_screenshot" {:ref (ref-of page "\"Go\"")}))) 200))
    (call "resize" {:width 400 :height 300})
    (is (= [400 300] (size (raw "take_screenshot"))))
    (call "resize" {:width 1280 :height 720})))

(deftest lists-requests-and-manages-cookies
  (home)
  (is (re-find #"GET .*/frame => 200" (call "network_requests" {:filter "/frame"})))
  (is (= #{"from" "mine"} (set (map :name (json-of (call "cookies" {:action "set" :name "mine" :value "1"}))))))
  (is (= [] (json-of (call "cookies" {:action "clear"})))))

(deftest refuses-file-urls-and-reports-failed-navigations
  ;; When the very first page of a browser fails to load, Ladybird sometimes fails the next one too.
  (home)
  (is (re-find #"--allow-files" (failure "navigate" {:url "file:///etc/hosts"})))
  (is (re-find #"--allow-files" (failure "navigate" {:url " fi\tle:///etc/hosts"})))
  (is (seq (failure "navigate" {:url "http://127.0.0.1:1/"}))))

(deftest starts-again-after-being-closed
  (call "close")
  (is (re-find #"Page: Home" (home))))

(deftest keeps-cookies-in-the-profile-directory-and-forgets-cleared-ones
  (fs/with-temp-dir [dir {}]
    (let [visit (fn [& [cookies]] ; in a server of its own, on the same profile
                  (binding [*server* (fixture/start-server "--profile-path" (str dir))]
                    (try (call "navigate" {:url (str *url* "two")})
                         (when cookies (call "cookies" cookies))
                         (finally (fixture/stop-server *server*)))))]
      (visit {:action "set" :name "login" :value "me" :httpOnly true})
      (is (= "rw-------" (fs/posix->str (fs/posix-file-permissions (fs/path dir "ladybird-mcp-cookies.json")))))
      (visit)
      (is (re-find #"login=me" (str @fixture/cookie-seen)))
      (visit {:action "clear"})
      (visit)
      (is (not (re-find #"login=" (str @fixture/cookie-seen)))))))

(deftest takes-the-browser-along-on-the-way-out
  (doseq [[how leave] {"the client closes stdin" fixture/stop-server
                       "SIGTERM" (fn [{:keys [process]}] (p/destroy process) (deref process 10000 :still-running))}]
    (testing how
      (binding [*server* (fixture/start-server)]
        (call "snapshot")
        (let [driver (fixture/driver-of (:process *server*))]
          (is (.isAlive driver))
          (is (not= :still-running (leave *server*)))
          (is (not (.isAlive driver))))))))

(deftest explains-wrong-flags
  (doseq [[args message] {["--nope"] #"--nope"
                          ["--viewport" "big"] #"1280x720"
                          ["--timeout" "0"] #"milliseconds"}]
    (let [{:keys [exit out err]} (apply p/shell {:out :string :err :string :continue true} "./ladybird-mcp" args)]
      (is (= [1 ""] [exit out]))
      (is (re-find message err)))))
