(ns ladybird-mcp.cookie-jar-test
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [ladybird-mcp.browser :refer [parse-scheme]]
            [ladybird-mcp.cookie-jar :as jar]))

(def cookie {:name "login" :domain "example.com" :path "/" :value {:type "string" :value "me"}})

(deftest only-gives-a-cookie-to-pages-that-should-get-it
  (doseq [[change url] [[{} "https://example.com/"]
                        [{} "https://sub.example.com/a"]
                        [{:domain ".example.com"} "https://example.com"]
                        [{:path "/app"} "https://example.com/app/x"]
                        [{:path "/app"} "https://example.com/app?q"]
                        [{:secure true} "https://example.com/a|b{c}"]
                        [{} "http://user@example.com:8080/"]]]
    (is (jar/applies-to? (merge cookie change) url) (pr-str change url)))
  (doseq [[change url] [[{} "https://evil-example.com/"]
                        [{} "https://example.com.evil.org/"]
                        [{} "https://example.com@evil.org/"]
                        [{:path "/app"} "https://example.com/apple"]
                        [{:secure true} "http://example.com/"]
                        [{:expiry 1} "https://example.com/"]
                        [{} "about:blank"]
                        [{} nil]]]
    (is (not (jar/applies-to? (merge cookie change) url)) (pr-str change url))))

(deftest remembers-cookies-until-a-page-loses-them
  (fs/with-temp-dir [dir {}]
    (let [file (str (fs/path dir "new" "jar.json"))
          url "https://example.com/"
          first-run (jar/open file)]
      (jar/reset first-run)
      (jar/update! first-run url [cookie])
      (is (= "rw-------" (fs/posix->str (fs/posix-file-permissions file))))
      (let [second-run (jar/open file)]
        (jar/reset second-run)
        (testing "a page seen before the cookie is back does not count as a logout"
          (jar/update! second-run url [])
          (is (= [cookie] (jar/take-for second-run url))))
        (testing "each is put back once"
          (is (= [] (jar/take-for second-run url))))
        (testing "a page without it is a logout"
          (jar/update! second-run url [])
          (is (= {} (:cookies @(:state (jar/open file))))))))))

(deftest says-which-file-is-broken
  (fs/with-temp-dir [dir {}]
    (let [file (str (fs/path dir "jar.json"))]
      (spit file "[{")
      (is (thrown-with-msg? Exception #"jar.json" (jar/open file))))))

(deftest sees-through-disguised-file-urls
  (doseq [url ["file:///etc/hosts" "FILE:/etc/hosts" "  file:///etc/hosts" "fi\nle:///etc/hosts" "\u0000\tfile:/x"]]
    (is (= "file" (parse-scheme url)) (pr-str url)))
  (is (= "https" (parse-scheme "https://example.com/file:///etc")))
  (is (nil? (parse-scheme "nope"))))
