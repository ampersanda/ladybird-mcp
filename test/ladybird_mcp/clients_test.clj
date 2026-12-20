(ns ladybird-mcp.clients-test
  "The launcher: who may connect, and unmodified Playwright and Puppeteer (test/clients.test.js)."
  (:require [babashka.http-client.websocket :as ws]
            [babashka.process :as p]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is use-fixtures]]
            [ladybird-mcp.fixture :as fixture]))

(use-fixtures :once fixture/with-site)

(deftest playwright-and-puppeteer
  (is (zero? (:exit (p/shell {:continue true :extra-env {"FIXTURE_URL" fixture/*url*}}
                             "node" "--test" "test/clients.test.js")))))

(defn- connects? [options]
  (try (ws/close! (ws/websocket options)) true
       (catch Exception _ false)))

(deftest only-lets-in-who-knows-the-path-and-is-not-a-web-page
  (let [launcher (p/process ["./ladybird-bidi" "--remote-debugging-port=0" "-headless"])
        address (second (re-find #"listening on (ws://127\.0\.0\.1:\d+/\S+)" (.readLine (io/reader (:err launcher)))))
        driver (fixture/driver-of launcher)]
    (try
      (is (not (connects? {:uri (str address "/session") :headers {"Origin" "https://example.com"}})))
      (is (not (connects? {:uri address})))
      (is (not (connects? {:uri (str (re-find #"ws://[^/]+" address) "/session")})))
      (is (p/alive? launcher))
      (is (connects? {:uri (str address "/session")}))
      (is (= 0 (:exit (deref launcher 10000 nil))) "goes away with its client")
      (is (not (.isAlive driver)))
      (finally (p/destroy launcher)))))
