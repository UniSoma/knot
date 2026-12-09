(ns knot.bench-test
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is]]
            [knot.bench :as bench]
            [knot.test-support :refer [with-tmp]]
            [knot.ticket :as ticket]))

(deftest ids-differ-in-their-first-six-characters-test
  (let [heads (map #(subs (bench/ticket-id "b" %) 2 8) (range 5000))]
    (is (= 5000 (count (distinct heads))))
    (is (every? ticket/id-shaped? (map #(bench/ticket-id "b" %) (range 5000))))))

(deftest generate-writes-live-and-archived-tickets-test
  (with-tmp tmp
    (let [dir   (str (fs/path tmp "p"))
          _     (bench/generate! dir {:n 200 :live 30})
          files (fs/glob dir ".tickets/**.md")
          ts    (map #(ticket/parse (slurp (str %))) files)
          ids   (set (map #(get-in % [:frontmatter :id]) ts))
          refs  (mapcat #(let [fm (:frontmatter %)]
                           (concat (:deps fm) (:links fm) (some-> (:parent fm) vector)))
                        ts)]
      (is (= 30 (count (fs/glob dir ".tickets/*.md"))))
      (is (= 170 (count (fs/glob dir ".tickets/archive/*.md"))))
      (is (= 200 (count ids)))
      (is (seq refs))
      (is (every? ids refs)))))
