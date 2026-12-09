(ns knot.bench
  "Writes the synthetic project that performance checks measure against:
  by default 5000 tickets, 714 of them live and the rest closed in the
  archive, with deps, parents, links, tags and acceptance criteria.
  The output is the same on every run.

  Ticket i is stamped in the i-th 2^20 ms (about 17 minute) slot after the
  start, so the first 6 characters after the prefix differ between any two
  ids and a partial id of that length or longer never comes back ambiguous."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [flatland.ordered.map :as om]
            [knot.ticket :as ticket]))

(def ^:private alphabet "0123456789abcdefghjkmnpqrstvwxyz")

(defn- base32 [n width]
  (loop [n n, acc ()]
    (if (= width (count acc))
      (apply str acc)
      (recur (quot n 32) (cons (nth alphabet (mod n 32)) acc)))))

(def ^:private slot-bits 20)

(def ^:private start-slot
  (bit-shift-right (.toEpochMilli (java.time.Instant/parse "2026-01-01T00:00:00Z"))
                   slot-bits))

(defn- stamp-ms
  "A time inside slot i, its offset in the slot spread by a fixed hash of i."
  [i]
  (+ (bit-shift-left (+ start-slot i) slot-bits)
     (mod (* i 7919 104729) (bit-shift-left 1 slot-bits))))

(defn- iso [ms] (str (java.time.Instant/ofEpochMilli ms)))

(defn ticket-id
  "Id of ticket `i`: the stamp of ticket i in 10 characters, then i in 2."
  [prefix i]
  (str prefix "-" (base32 (stamp-ms i) 10) (base32 (mod i 1024) 2)))

(def ^:private words
  ["cache" "index" "parser" "listing" "archive" "config" "export" "import"
   "render" "query" "schema" "sync" "notes" "links" "graph" "filter"])

(def ^:private tag-pool ["perf" "cli" "docs" "json" "emacs" "store" "ux"])

(defn- pick [^java.util.Random rng xs] (nth xs (.nextInt rng (count xs))))

(defn- ticket-of
  "Frontmatter and body of ticket `i`. Tickets below `closed-n` are
  closed; deps and parents point only at lower indexes, so the graph has
  no cycles."
  [^java.util.Random rng prefix closed-n i]
  (let [id      (partial ticket-id prefix)
        live?   (<= closed-n i)
        epic?   (zero? (mod i 50))
        roll    (.nextInt rng 10)
        status  (cond (not live?) "closed"
                      (< roll 1)  "in_progress"
                      (< roll 2)  "deferred"
                      :else       "open")
        created (stamp-ms i)
        updated (+ created (* 60000 (inc (.nextInt rng 600))))
        title   (str (str/capitalize (pick rng words)) " " (pick rng words)
                     " " (if epic? "epic" "task") " " i)
        earlier (fn [k] (when (pos? i)
                          (vec (distinct (repeatedly k #(id (.nextInt rng i)))))))
        parent  (when (and (not epic?) (< 50 i) (< (.nextInt rng 10) 4))
                  (id (* 50 (quot (dec i) 50))))
        deps    (earlier (.nextInt rng 3))
        links   (when (zero? (.nextInt rng 5)) (earlier 1))
        tags    (vec (distinct (repeatedly (.nextInt rng 3) #(pick rng tag-pool))))
        ac      (vec (for [k (range (.nextInt rng 4))]
                       (om/ordered-map :title (str "Criterion " (inc k))
                                       :done (or (not live?) (.nextBoolean rng)))))
        fm      (cond-> (om/ordered-map
                         :id (id i) :title title :status status
                         :type (if epic? "epic" (pick rng ["bug" "feature" "task" "chore"]))
                         :priority (.nextInt rng 5)
                         :mode (pick rng ["afk" "hitl"])
                         :created (iso created) :updated (iso updated))
                  (not live?) (assoc :closed (iso updated))
                  parent      (assoc :parent parent)
                  (seq tags)  (assoc :tags tags)
                  (seq ac)    (assoc :acceptance ac)
                  (seq deps)  (assoc :deps deps)
                  (seq links) (assoc :links links))]
    {:frontmatter fm
     :body (str "## Description\n\nSynthetic ticket " i " for performance checks.\n")}))

(defn generate!
  "Write a project of `n` tickets, the last `live` of them live, into
  `dir`, which must not exist or be empty. Returns `dir`."
  [dir {:keys [n live prefix] :or {n 5000 live 714 prefix "bench"}}]
  (when (and (fs/exists? dir) (seq (fs/list-dir dir)))
    (throw (ex-info (str dir " is not empty") {})))
  (let [rng      (java.util.Random. 42)
        closed-n (- n live)
        archive  (fs/path dir ".tickets" "archive")]
    (fs/create-dirs archive)
    (spit (str (fs/path dir ".knot.edn")) (pr-str {:prefix prefix}))
    (doseq [i (range n)]
      (let [{:keys [frontmatter] :as t} (ticket-of rng prefix closed-n i)
            fname (str (:id frontmatter) "--" (ticket/derive-slug (:title frontmatter)) ".md")]
        (spit (str (fs/path (if (< i closed-n) archive (fs/parent archive)) fname))
              (ticket/render t))))
    dir))

(defn -main
  "Write the benchmark project into the directory named by the first arg,
  or into a new temp directory, and print its path."
  [& args]
  (let [dir (or (first args) (str (fs/create-temp-dir {:prefix "knot-bench-"})))]
    (generate! dir {})
    (println dir)))
