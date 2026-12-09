(ns knot.main-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [knot.main]))

(defn- run-editor
  "Call the editor-fn `make-fn` returns with `ctx-line`, `edit` standing in
   for the editor: a fn from the temp file's text to the text the user saves."
  [make-fn ctx-line edit]
  (with-redefs [knot.main/spawn-editor! (fn [_ path] (spit (str path) (edit (slurp (str path)))))]
    ((make-fn) ctx-line)))

(def ^:private doc-editor #'knot.main/editor-fn-for-document)
(def ^:private note-editor #'knot.main/editor-fn-for-note)

(deftest document-editor-keeps-the-body-whole-test
  (testing "a # heading and a ## section the user writes reach the body"
    (is (= "# Design\n\nSome prose.\n\n## Details\n\nMore.\n"
           (run-editor doc-editor "Adding a document to kno-01abc."
                       #(str % "# Design\n\nSome prose.\n\n## Details\n\nMore.\n")))))

  (testing "the header lines left as written, and the blank line after them, do not reach the body"
    (is (= "" (run-editor doc-editor "Adding a document to kno-01abc." identity)))
    (is (= "body\n" (run-editor doc-editor "Replacing document kno-01abc-d1234."
                                #(str % "body\n")))))

  (testing "a header with no newline after it, or with the body right below it, is removed"
    (is (= "" (run-editor doc-editor "Adding a document to kno-01abc." str/trimr)))
    (is (= "body\n" (run-editor doc-editor "Adding a document to kno-01abc."
                                #(str (str/trimr %) "\nbody\n")))))

  (testing "a header saved with CRLF line endings is still recognised"
    (is (= "body\r\n"
           (run-editor doc-editor "Adding a document to kno-01abc."
                       #(str (str/replace % "\n" "\r\n") "body\r\n")))))

  (testing "a header line the user edited stays in the body"
    (let [out (run-editor doc-editor "Adding a document to kno-01abc."
                          #(str (str/replace % "Adding" "Adding my") "body\n"))]
      (is (str/includes? out "# Adding my a document to kno-01abc."))
      (is (str/ends-with? out "body\n")))))

(deftest note-editor-strips-unfenced-comment-lines-test
  (testing "the add-note editor drops its header and unfenced # lines, keeping fenced ones"
    (is (= "\nnote\n```sh\n# kept\n```"
           (run-editor note-editor "Adding a note to kno-01abc."
                       #(str % "# dropped\nnote\n```sh\n# kept\n```\n"))))))
