(ns ladybird-mcp.bidi-launcher
  "Looks like a Firefox executable to Playwright and Puppeteer: takes the same flags, prints the same
  \"WebDriver BiDi listening on\" line, and serves BiDi from a Ladybird it starts itself."
  (:require [babashka.cli :as cli]
            [cheshire.core :as json]
            [ladybird-mcp.session :as session]
            [ladybird-mcp.translate :refer [translate]]
            [org.httpkit.server :as server]))

(defn- parse-flags [args]
  (:opts (cli/parse-args (map #(if (re-find #"^-[a-z]{2}" %) (str "-" %) %) args) ; Firefox flags may have one dash
                         {:coerce {:headless :boolean :profile :string :remote-debugging-port :long}})))

(defn- exit! []
  ;; Its own thread: this blocks for good when the JVM is already on its way out.
  (future (System/exit 0)))

(defn- serve-client [browser request]
  (let [client (promise)]
    (server/as-channel
     request
     {:on-open (fn [channel]
                 (deliver client
                          (let [send-to-client #(server/send! channel (json/generate-string %))]
                            {:send send-to-client :handle (translate browser send-to-client)})))
      :on-receive (fn [_ data]
                    (let [{:keys [id method params]} (json/parse-string data true)
                          {:keys [send handle]} @client]
                      (handle method (or params {})
                              (fn [err result]
                                (send (if err
                                        {:type "error" :id id
                                         :error (:code (ex-data err) "unknown error")
                                         :message (or (:detail (ex-data err)) (ex-message err) "")}
                                        {:type "success" :id id :result result}))
                                (when (#{"browser.close" "session.end"} method) (exit!))))))
      :on-close (fn [_ _] (exit!))})))

(defn main [args]
  (.addShutdownHook (Runtime/getRuntime) (Thread. session/kill-drivers!))
  (let [{:keys [headless profile remote-debugging-port]} (parse-flags args)
        browser (session/launch {:headless (boolean headless) :profile-path profile})
        ;; Whoever can open this socket controls the browser. The random path keeps out other local users,
        ;; and refusing an Origin header keeps out web pages.
        path (str "/" (random-uuid))
        running (server/run-server
                 (fn [{:keys [headers uri websocket?] :as request}]
                   (if (and websocket? (not (get headers "origin")) (= uri (str path "/session")))
                     (serve-client browser request)
                     {:status 403}))
                 {:ip "127.0.0.1"
                  :port (or remote-debugging-port 0)
                  :max-ws (* 256 1024 1024)
                  :legacy-return-value? false})]
    (session/listen! browser ::exit (fn [method _] (when (= method :closed) (exit!))))
    (.addShutdownHook (Runtime/getRuntime) (Thread. #(session/close! browser)))
    (binding [*out* *err*]
      (println (str "WebDriver BiDi listening on ws://127.0.0.1:" (server/server-port running) path)))
    @(promise)))
