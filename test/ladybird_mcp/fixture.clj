(ns ladybird-mcp.fixture
  "A local website to drive, and the plumbing to start and talk to the programs under test."
  (:require [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [org.httpkit.server :as server]))

(def ^:private pages
  {"/" "<title>Home</title>
    <h1>Fixture</h1>
    <label for=name>Name</label><input id=name>
    <input type=password aria-label=Secret value=hunter2>
    <button onclick=\"document.title = document.querySelector('#name').value; console.log('clicked', document.title)\">Go</button>
    <select id=size aria-label=Size><option>Small<option>Large</select>
    <input type=file id=file aria-label=Attachment>
    <button onclick=\"document.title = prompt('Your name?')\">Ask</button>
    <button onclick=\"setTimeout(() => document.querySelector('#late').textContent = 'finally here', 300)\">Later</button>
    <p id=late></p>
    <p style=\"display:none\">hidden text</p>
    <div style=\"visibility:hidden;cursor:pointer\" onclick=\"\">hidden text too <b style=\"visibility:visible\">but not this</b></div>
    <a href=\"/two\">Second page</a> <a href=\"/two\" target=_blank>New tab</a>
    <div id=host></div>
    <iframe src=\"/frame\"></iframe>
    <div style=\"position:relative\"><button>Covered</button><div id=cover style=\"position:absolute;inset:0;background:red\"></div></div>
    <script>
      document.querySelector('#host').attachShadow({ mode: 'open' }).innerHTML = '<button onclick=\"document.title=\\'shadow\\'\">In shadow</button>';
    </script>"
   "/two" "<title>Two</title><h1>Second</h1>"
   "/frame" "<button onclick=\"this.textContent = 'Pressed'\">In frame</button>"})

(def cookie-seen "The Cookie header of the last request for /two." (atom nil))
(def ^:dynamic *url* nil)

(defn with-site [run]
  (let [site (server/run-server
              (fn [{:keys [uri headers]}]
                (when (= uri "/two") (reset! cookie-seen (get headers "cookie")))
                {:status (if (pages uri) 200 404)
                 :headers {"content-type" "text/html" "set-cookie" "from=server"}
                 :body (pages uri "")})
              {:ip "127.0.0.1" :port 0 :legacy-return-value? false})]
    (try (binding [*url* (str "http://127.0.0.1:" (server/server-port site) "/")] (run))
         (finally (server/server-stop! site)))))

(defn start-server
  "An MCP server with a client that matches answers to requests."
  [& args]
  (let [process (p/process (into ["./ladybird-mcp"] args) {:err :inherit})
        waiting (atom {})]
    (future
      (with-open [out (io/reader (:out process))]
        (doseq [{:keys [id] :as message} (map #(json/parse-string % true) (line-seq out))]
          (some-> (get @waiting id) (deliver message)))))
    {:process process :waiting waiting :in (io/writer (:in process)) :ids (atom 0)}))

(defn send-line! [{:keys [in]} line]
  (locking in (.write in (str line "\n")) (.flush in)))

(defn request!
  "Sends a request. Returns a promise of the whole answer."
  [{:keys [waiting ids] :as server} method params]
  (let [id (swap! ids inc)
        answer (promise)]
    (swap! waiting assoc id answer)
    (send-line! server (json/generate-string {:jsonrpc "2.0" :id id :method method :params params}))
    answer))

(defn tool!
  "Calls a tool. Returns a promise of the whole answer."
  [server name args]
  (request! server "tools/call" {:name (str "browser_" name) :arguments args}))

(defn stop-server [{:keys [process in]}]
  (.close in)
  (deref process 10000 :still-running))

(defn driver-of
  "The handle of the ladybird-driver process that a server or launcher started."
  [process]
  (first (iterator-seq (.iterator (.children (.toHandle (:proc process)))))))
