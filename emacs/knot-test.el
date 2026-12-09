;;; knot-test.el --- ERT tests for knot.el -*- lexical-binding: t; -*-

;; Copyright (c) 2026 UniSoma
;; SPDX-License-Identifier: MIT

;;; Commentary:

;; Run with `bb test:elisp'.  Not part of the distributable package.

;;; Code:

(require 'ert)
(require 'knot)

;; The fake `info' envelope reports an old CLI version, which would print
;; the version warning once per test project.
(advice-add 'knot-info--check-cli-version :override #'ignore)

(defvar knot-test--log nil
  "File the fake knot appends each call's argv and stdin to.")

(defmacro knot-test--with-fake-knot (script &rest body)
  "Run BODY with `knot-executable' bound to a shell SCRIPT.
Every call first appends its argv and stdin to `knot-test--log';
read them back with `knot-test--calls'."
  (declare (indent 1))
  `(let ((file (make-temp-file "fake-knot" nil ".sh"))
         (knot-test--log (make-temp-file "fake-knot-log")))
     (unwind-protect
         (progn
           (with-temp-file file
             (insert "#!/bin/sh\n"
                     (format "{ printf '%%s\\037' \"$@\"; printf '\\036'; cat; printf '\\035'; } >> '%s'\n"
                             knot-test--log)
                     ,script))
           (set-file-modes file #o755)
           (let ((knot-executable file))
             ,@body))
       (delete-file file)
       (delete-file knot-test--log))))

(defun knot-test--calls ()
  "Return the fake knot's calls so far, oldest first.
Each call is a cons of its argv (a list of strings) and its stdin."
  (with-temp-buffer
    (insert-file-contents knot-test--log)
    (mapcar (lambda (record)
              (let ((parts (split-string record "\036")))
                (cons (split-string (car parts) "\037" t)
                      (cadr parts))))
            (split-string (buffer-string) "\035" t))))

(defun knot-test--routes (routes)
  "Return a fake knot script answering each of ROUTES.
ROUTES pairs a shell `case' pattern, matched against the
space-joined argv, with the JSON envelope printed for it."
  (concat "case \"$*\" in\n"
          (mapconcat (lambda (route)
                       (format "%s) cat <<'KNOT_EOF'\n%s\nKNOT_EOF\n;;\n"
                               (car route) (cdr route)))
                     routes "")
          "esac\n"))

(defun knot-test--ok (data)
  "Return an ok envelope carrying DATA as JSON."
  (json-encode `((schema_version . 1) (ok . t) (data . ,data))))

(defun knot-test--error (code)
  "Return a failure envelope with error CODE."
  (json-encode `((schema_version . 1) (ok . :json-false)
                 (error . ((code . ,code) (message . ,(concat code " message")))))))

(defconst knot-test--doc-id "ty-01aaaaaaaa-dxahg")

(defvar knot-test--deferral nil
  "Non-nil makes `knot-test--info' report deferral on, as `deferred'.")

(defun knot-test--info (root)
  "Return the `info' envelope for a project rooted at ROOT.
Deferral is off unless `knot-test--deferral' is non-nil."
  (knot-test--ok `((project . ((name . "demo") (prefix . "ty")
                               (knot_version . "0.15.0")))
                   (paths . ((project_root . ,root)))
                   (allowed_values . ((statuses . ["open" "in_progress"
                                                   "deferred" "closed"])
                                      (active_status . "in_progress")
                                      (terminal_statuses . ["closed"])
                                      (deferred_status
                                       . ,(and knot-test--deferral "deferred"))
                                      (doc_types . ["spec" "plan" "other"])))
                   (defaults . ((default_doc_type . "other"))))))

(defun knot-test--show (documents &optional body acceptance)
  "Return the `show' envelope for ticket ty-01aaaaaaaa owning DOCUMENTS.
BODY and ACCEPTANCE, when given, are the ticket body and criteria."
  (knot-test--ok `((id . "ty-01aaaaaaaa") (title . "Owner") (status . "open")
                   (type . "task") (priority . 2) (mode . "afk")
                   (tags . []) (deps . []) (links . []) (external_refs . [])
                   (acceptance . ,(vconcat acceptance)) (body . ,(or body ""))
                   (blockers . []) (blocking . []) (children . []) (linked . [])
                   (documents . ,(vconcat documents)))))

(defun knot-test--document (title &optional type body)
  "Return the `document show' envelope for the test document titled TITLE.
TYPE defaults to plan and BODY to one that names ty-01bbbbbbbb."
  (knot-test--ok `((id . ,knot-test--doc-id) (ticket . "ty-01aaaaaaaa")
                   (title . ,title) (type . ,(or type "plan"))
                   (created . "2026-11-06T22:43:20Z")
                   (updated . "2026-11-06T22:43:20Z")
                   (body . ,(or body "Step one, see ty-01bbbbbbbb.\n")))))

(defmacro knot-test--in-project (routes &rest body)
  "Run BODY in a temp project answered by the fake knot ROUTES.
`info' is answered for the project; ROUTES add the rest.  BODY
sees the project directory as `root'.  Knot buffers BODY leaves
behind are killed."
  (declare (indent 1))
  `(let* ((root (file-name-as-directory (make-temp-file "knot-proj" t)))
          (default-directory root))
     (knot-info-invalidate)
     (unwind-protect
         (knot-test--with-fake-knot
             (knot-test--routes
              (cons (cons "info*" (knot-test--info root)) ,routes))
           ,@body)
       (dolist (buf (buffer-list))
         (when (string-prefix-p "*knot-" (buffer-name buf))
           (kill-buffer buf)))
       (knot-info-invalidate)
       (delete-directory root t))))

(defun knot-test--argvs (command)
  "Return the argv of every COMMAND call so far."
  (seq-filter (lambda (argv) (equal (car argv) command))
              (mapcar #'car (knot-test--calls))))

(ert-deftest knot-test-stderr-warning-does-not-corrupt-envelope ()
  (knot-test--with-fake-knot
      "echo 'knot: ignoring unknown .knot.edn keys: bogus' >&2
echo '{\"schema_version\":1,\"ok\":true,\"data\":[1,2]}'\n"
    (should (equal '(1 2) (knot-cli-call '("ready"))))
    (should (equal '(1 2) (knot-cli-call '("ready") "stdin")))))

(ert-deftest knot-test-parse-failure-reports-stderr ()
  (knot-test--with-fake-knot
      "echo 'boom' >&2
echo 'not json'\n"
    (let ((err (should-error (knot-cli-call '("ready"))
                             :type 'user-error)))
      (should (string-match-p "stderr: boom" (cadr err))))))

(ert-deftest knot-test-fake-knot-records-argv-and-stdin ()
  (knot-test--with-fake-knot "echo '{\"ok\":true,\"data\":1}'\n"
    (knot-cli-call '("add-note" "ty-01a" "two words"))
    (knot-cli-call '("add-note" "ty-01a") "from stdin")
    (should (equal '((("add-note" "ty-01a" "two words" "--json") . "")
                     (("add-note" "ty-01a" "--json") . "from stdin"))
                   (knot-test--calls)))))

(defconst knot-test--owning-routes
  `(("show*" . ,(knot-test--show
                 `(((id . ,knot-test--doc-id) (title . "Rollout")
                    (type . "plan")))))
    ("start*" . ,(knot-test--show nil))
    ("\"document show\"*" . ,(knot-test--document "Rollout")))
  "Routes for a ticket owning one document that `document show' finds.")

(defun knot-test--goto-document-line (target)
  "Move point to TARGET on the first line of the show buffer's Documents."
  (goto-char (point-min))
  (search-forward "## Documents")
  (search-forward target))

(defun knot-test--open-document ()
  "Open the owner's show buffer, then the document from its line.
Returns the show buffer; the document buffer is current."
  (knot-show "ty-01aaaaaaaa")
  (let ((show (current-buffer)))
    (knot-test--goto-document-line "Rollout")
    (knot-show-RET)
    show))

(ert-deftest knot-test-show-renders-documents-section ()
  (knot-test--in-project knot-test--owning-routes
    (knot-show "ty-01aaaaaaaa")
    (goto-char (point-min))
    (should (re-search-forward "^## Linked$" nil t))
    (should (re-search-forward
             (concat "^## Documents\n\n- plan · Rollout · "
                     (regexp-quote knot-test--doc-id) "$")
             nil t))
    (should (eq 'documents (get-text-property (match-beginning 0)
                                              'knot-section)))
    (knot-test--goto-document-line "Rollout")
    (should (equal knot-test--doc-id
                   (get-text-property (point) 'knot-document-id)))
    (search-forward "· ty-")
    (let ((btn (button-at (point))))
      (should btn)
      (should-not (button-get btn 'knot-id)))))

(ert-deftest knot-test-show-renders-no-documents-placeholder ()
  (knot-test--in-project
      `(("show*" . ,(knot-test--show nil)))
    (knot-show "ty-01aaaaaaaa")
    (goto-char (point-min))
    (should (re-search-forward "^## Documents\n\n_(no documents)_$" nil t))))

(ert-deftest knot-test-show-RET-on-document-line-opens-document ()
  (knot-test--in-project knot-test--owning-routes
    (knot-show "ty-01aaaaaaaa")
    (let ((show (current-buffer)))
      (dolist (target '("Rollout" "· ty-"))
        (switch-to-buffer show)
        (knot-test--goto-document-line target)
        (knot-show-RET)
        (should (derived-mode-p 'knot-document-mode))
        (goto-char (point-min))
        (should (looking-at "# Rollout\n")))
      (should (equal (list (list "document" "show" knot-test--doc-id "--json")
                           (list "document" "show" knot-test--doc-id "--json"))
                     (knot-test--argvs "document"))))))

(ert-deftest knot-test-document-buffer-renders-header-and-body ()
  (knot-test--in-project knot-test--owning-routes
    (knot-test--open-document)
    (should (string-match-p
             (concat "\\`\\*knot-document: demo.* · "
                     (regexp-quote knot-test--doc-id) "\\*\\'")
             (buffer-name)))
    (should buffer-read-only)
    (should (equal root default-directory))
    (goto-char (point-min))
    (should (looking-at "# Rollout\n\n\\*\\*type:\\*\\* plan\n"))
    (should (search-forward "**ticket:** ty-01aaaaaaaa\n" nil t))
    (should (search-forward "**created:** " nil t))
    (should (search-forward "**updated:** " nil t))
    (should (search-forward "\n\nStep one, see ty-01bbbbbbbb.\n" nil t))
    (goto-char (point-min))
    (search-forward "**ticket:** ")
    (should (equal "ty-01aaaaaaaa" (button-get (button-at (point)) 'knot-id)))))

(ert-deftest knot-test-document-buffer-keys ()
  (knot-test--in-project knot-test--owning-routes
    (let* ((show (knot-test--open-document))
           (doc (current-buffer)))
      (should (eq #'knot (keymap-lookup nil "?")))
      ;; g refreshes in place and keeps the buffer.
      (call-interactively (keymap-lookup nil "g"))
      (should (= 2 (length (knot-test--argvs "document"))))
      (should (eq doc (current-buffer)))
      ;; q returns to the show buffer the document was opened from and
      ;; kills the document.
      (call-interactively (keymap-lookup nil "q"))
      (should (eq show (current-buffer)))
      (should-not (buffer-live-p doc))
      ;; RET on the owner button opens the owner; q there returns to
      ;; the document.
      (knot-test--goto-document-line "Rollout")
      (knot-show-RET)
      (setq doc (current-buffer))
      (goto-char (point-min))
      (search-forward "**ticket:** ")
      (call-interactively (keymap-lookup nil "RET"))
      (should (eq show (current-buffer)))
      (should (equal (list "show" "ty-01aaaaaaaa" "--json")
                     (car (car (last (knot-test--calls))))))
      (call-interactively (keymap-lookup nil "q"))
      (should (eq doc (current-buffer))))))

(ert-deftest knot-test-document-refresh-renders-deleted-notice ()
  (knot-test--in-project knot-test--owning-routes
    (knot-test--open-document)
    (let ((doc (current-buffer)))
      (knot-test--with-fake-knot
          (knot-test--routes
           `(("\"document show\"*" . ,(knot-test--error "doc_not_found"))))
        (call-interactively #'knot-refresh))
      (should (eq doc (current-buffer)))
      (goto-char (point-min))
      (should (search-forward "deleted" nil t))
      (should (search-forward knot-test--doc-id nil t))
      (should-not (search-forward "Step one" nil t)))))

(ert-deftest knot-test-document-refresh-other-error-signals ()
  (knot-test--in-project knot-test--owning-routes
    (knot-test--open-document)
    (knot-test--with-fake-knot
        (knot-test--routes
         `(("\"document show\"*" . ,(knot-test--error "io_error"))))
      (should-error (call-interactively #'knot-refresh) :type 'user-error))))

(ert-deftest knot-test-document-open-missing-signals-without-buffer ()
  (knot-test--in-project
      `(("show*" . ,(knot-test--show
                     `(((id . ,knot-test--doc-id) (title . "Rollout")
                        (type . "plan")))))
        ("\"document show\"*" . ,(knot-test--error "doc_not_found")))
    (knot-show "ty-01aaaaaaaa")
    (knot-test--goto-document-line "Rollout")
    (should-error (knot-show-RET) :type 'user-error)
    (should-not (seq-find (lambda (buf)
                            (string-prefix-p "*knot-document:" (buffer-name buf)))
                          (buffer-list)))))

(ert-deftest knot-test-mutation-refreshes-visible-document ()
  (knot-test--in-project knot-test--owning-routes
    (let* ((show (knot-test--open-document))
           (doc (current-buffer)))
      (delete-other-windows)
      (set-window-buffer (selected-window) show)
      (set-window-buffer (split-window) doc)
      (with-current-buffer show
        (knot-start))
      (should (= 2 (length (knot-test--argvs "document")))))))

(ert-deftest knot-test-id-regexp-matches-document-and-ticket-ids ()
  (knot-test--in-project nil
    (let ((re (knot-id--regexp)))
      (dolist (case `((,(concat "see " knot-test--doc-id ".") . ,knot-test--doc-id)
                      ("see ty-01aaaaaaaa." . "ty-01aaaaaaaa")
                      ("see ty-01aaaaaaaa-x." . "ty-01aaaaaaaa")))
        (should (string-match re (car case)))
        (should (equal (cdr case) (match-string 0 (car case))))))))

(ert-deftest knot-test-id-at-point-yields-whole-id ()
  (knot-test--in-project nil
    (with-temp-buffer
      (insert "see " knot-test--doc-id " and ty-01bbbbbbbb here")
      ;; On the suffix, and adjacent to the end of the document id.
      (dolist (target '("xahg" " and"))
        (goto-char (point-min))
        (search-forward target)
        (goto-char (match-beginning 0))
        (should (equal knot-test--doc-id (knot--id-at-point))))
      ;; On, and adjacent to the end of, a ticket id.
      (dolist (target '("bbbb" " here" "ty-01bbbbbbbb"))
        (goto-char (point-min))
        (search-forward target)
        (goto-char (match-beginning 0))
        (should (equal "ty-01bbbbbbbb" (knot--id-at-point)))))))

(ert-deftest knot-test-find-id-at-point-opens-document ()
  (knot-test--in-project knot-test--owning-routes
    (with-temp-buffer
      (insert "see " knot-test--doc-id "\n")
      (goto-char (point-min))
      (search-forward "xahg")
      (let ((origin (current-buffer)))
        (knot-find-id-at-point)
        (should (derived-mode-p 'knot-document-mode))
        (should (eq origin knot-document--back-buffer))))
    (should (equal (list (list "document" "show" knot-test--doc-id "--json"))
                   (knot-test--argvs "document")))))

(ert-deftest knot-test-show-body-document-id-is-document-button ()
  (knot-test--in-project
      `(("show*" . ,(knot-test--show
                     nil (concat "See " knot-test--doc-id " and ty-01bbbbbbbb.")))
        ("\"document show\"*" . ,(knot-test--document "Rollout")))
    (knot-show "ty-01aaaaaaaa")
    (goto-char (point-min))
    (search-forward "See ")
    (let ((btn (button-at (point))))
      (should (eq 'knot-document (button-type btn)))
      (should (equal knot-test--doc-id (button-get btn 'knot-document-id)))
      (should (= (button-end btn) (+ (point) (length knot-test--doc-id)))))
    (search-forward " and ")
    (should (equal "ty-01bbbbbbbb" (button-get (button-at (point)) 'knot-id)))
    (goto-char (point-min))
    (search-forward "See ")
    (push-button)
    (should (derived-mode-p 'knot-document-mode))))

(ert-deftest knot-test-show-RET-on-document-id-in-criterion-opens-document ()
  (knot-test--in-project
      `(("show*" . ,(knot-test--show
                     nil nil `(((title . ,(concat "Follow " knot-test--doc-id))
                                (done . :json-false)))))
        ("\"document show\"*" . ,(knot-test--document "Rollout")))
    (knot-show "ty-01aaaaaaaa")
    (goto-char (point-min))
    (search-forward (concat "Follow " knot-test--doc-id))
    (backward-char 2)
    (knot-show-RET)
    (should (derived-mode-p 'knot-document-mode))
    (should-not (seq-find (lambda (call) (member "update" (car call)))
                          (knot-test--calls)))))

(defconst knot-test--writing-routes
  (append knot-test--owning-routes
          `(("\"document add\"*" . ,(knot-test--ok '((id . "ty-01aaaaaaaa-dnew1"))))
            ("\"document replace\"*" . ,(knot-test--ok `((id . ,knot-test--doc-id))))
            ("\"document delete\"*" . ,(knot-test--ok `((id . ,knot-test--doc-id))))))
  "Routes for a ticket owning one document, answering every document write.")

(defun knot-test--write-calls ()
  "Return the fake knot's document add, replace and delete calls."
  (seq-filter (lambda (call)
                (and (equal (car (car call)) "document")
                     (member (cadr (car call)) '("add" "replace" "delete"))))
              (knot-test--calls)))

(defmacro knot-test--with-prompts (answers &rest body)
  "Run BODY answering minibuffer prompts from ANSWERS.
ANSWERS is a plist of `:title', `:type' and `:confirm'.  BODY sees
`prompts', newest first: (title PROMPT INITIAL), (type PROMPT DEFAULT
COLLECTION) and (confirm PROMPT).  A type prompt answers its default
when `:type' is nil."
  (declare (indent 1))
  `(let ((prompts nil)
         (answers (list ,@answers)))
     (cl-letf (((symbol-function 'read-string)
                (lambda (prompt &optional initial &rest _)
                  (push (list 'title prompt initial) prompts)
                  (plist-get answers :title)))
               ((symbol-function 'completing-read)
                (lambda (prompt collection &optional _pred _req _init _hist def &rest _)
                  (push (list 'type prompt def collection) prompts)
                  (or (plist-get answers :type) def)))
               ((symbol-function 'y-or-n-p)
                (lambda (prompt)
                  (push (list 'confirm prompt) prompts)
                  (plist-get answers :confirm))))
       ,@body)))

(ert-deftest knot-test-plus-on-documents-adds-document-with-body-on-stdin ()
  (knot-test--in-project knot-test--writing-routes
    (knot-show "ty-01aaaaaaaa")
    (goto-char (point-min))
    (search-forward "## Documents")
    (knot-test--with-prompts (:title "Rollout v2")
      (knot-show-add-at-point)
      ;; Title first, then type with the default document type preselected.
      (should (equal '(title type) (reverse (mapcar #'car prompts))))
      (let ((type-prompt (car prompts)))
        (should (equal "other" (nth 2 type-prompt)))
        (should (equal '("spec" "plan" "other") (nth 3 type-prompt)))))
    (should knot-capture-mode)
    (should (string-match-p "Rollout v2" (format "%s" header-line-format)))
    (insert "Body with `code` and $vars\n")
    (knot-capture-commit)
    (should (equal `((("document" "add" "ty-01aaaaaaaa" "--title" "Rollout v2"
                       "--type" "other" "--json")
                      . "Body with `code` and $vars\n"))
                   (knot-test--write-calls)))))

(ert-deftest knot-test-add-document-empty-body-commits-empty-stdin ()
  (knot-test--in-project knot-test--writing-routes
    (knot-show "ty-01aaaaaaaa")
    (knot-test--with-prompts (:title "Empty" :type "spec")
      (call-interactively #'knot-show-add-document))
    (knot-capture-commit)
    (should (equal `((("document" "add" "ty-01aaaaaaaa" "--title" "Empty"
                       "--type" "spec" "--json")
                      . ""))
                   (knot-test--write-calls)))))

(ert-deftest knot-test-add-document-discard-writes-nothing ()
  (knot-test--in-project knot-test--writing-routes
    (knot-show "ty-01aaaaaaaa")
    (knot-test--with-prompts (:title "Draft")
      (call-interactively #'knot-show-add-document))
    (insert "never sent")
    (knot-capture-discard)
    (should-not (knot-test--write-calls))))

(ert-deftest knot-test-add-document-blank-title-refused-before-capture ()
  (knot-test--in-project knot-test--writing-routes
    (knot-show "ty-01aaaaaaaa")
    (knot-test--with-prompts (:title "   ")
      (should-error (call-interactively #'knot-show-add-document)
                    :type 'user-error)
      (should-not (assq 'type prompts)))
    (should-not (seq-find (lambda (buf)
                            (string-prefix-p "*knot-add-document" (buffer-name buf)))
                          (buffer-list)))))

(defun knot-test--suffix-command (prefix key)
  "Return the command bound to KEY in transient PREFIX."
  (plist-get (nth 2 (transient-get-suffix prefix key)) :command))

(ert-deftest knot-test-add-transient-offers-document ()
  (should (eq 'knot-show-add-document
              (knot-test--suffix-command 'knot-show-add-transient "D"))))

(defun knot-test--fresh-document-routes (root title type body)
  "Return routes for ROOT whose `document show' answers TITLE, TYPE and BODY."
  (knot-test--routes
   `(("info*" . ,(knot-test--info root))
     ("show*" . ,(cdr (assoc "show*" knot-test--writing-routes)))
     ("\"document show\"*" . ,(knot-test--document title type body))
     ("\"document replace\"*" . ,(knot-test--ok '((id . "x")))))))

(ert-deftest knot-test-document-e-replaces-with-snapshot-title-and-type ()
  (knot-test--in-project knot-test--writing-routes
    (knot-test--open-document)
    (call-interactively (keymap-lookup nil "e"))
    (should knot-capture-mode)
    (should (equal "Step one, see ty-01bbbbbbbb.\n" (buffer-string)))
    (erase-buffer)
    (insert "New body\n")
    ;; A retitle and retype landing after the capture opened are
    ;; overwritten: the snapshot is sent, not a re-fetch.
    (knot-test--with-fake-knot
        (knot-test--fresh-document-routes root "Renamed" "spec" nil)
      (knot-capture-commit)
      (should (equal `((("document" "replace" ,knot-test--doc-id "--title" "Rollout"
                         "--type" "plan" "--json")
                        . "New body\n"))
                     (knot-test--write-calls))))))

(ert-deftest knot-test-document-retitle-sends-refetched-body-and-type ()
  (knot-test--in-project knot-test--writing-routes
    (knot-test--open-document)
    (knot-test--with-fake-knot
        (knot-test--fresh-document-routes root "Rollout" "spec" "Fresh body.\n")
      (knot-test--with-prompts (:title "Rollout v2")
        (call-interactively #'knot-document-retitle)
        (should (equal "Rollout" (nth 2 (car prompts)))))
      (should (equal `((("document" "replace" ,knot-test--doc-id "--title" "Rollout v2"
                         "--type" "spec" "--json")
                        . "Fresh body.\n"))
                     (knot-test--write-calls))))))

(ert-deftest knot-test-document-retitle-refuses-blank ()
  (knot-test--in-project knot-test--writing-routes
    (knot-test--open-document)
    (knot-test--with-prompts (:title "  ")
      (should-error (call-interactively #'knot-document-retitle)
                    :type 'user-error))
    (should-not (knot-test--write-calls))))

(ert-deftest knot-test-document-retype-sends-refetched-body-and-title ()
  (knot-test--in-project knot-test--writing-routes
    (knot-test--open-document)
    (knot-test--with-fake-knot
        (knot-test--fresh-document-routes root "Renamed" "plan" "Fresh body.\n")
      (knot-test--with-prompts (:type "spec")
        (call-interactively #'knot-document-retype)
        (should (equal "plan" (nth 2 (car prompts)))))
      (should (equal `((("document" "replace" ,knot-test--doc-id "--title" "Renamed"
                         "--type" "spec" "--json")
                        . "Fresh body.\n"))
                     (knot-test--write-calls))))))

(ert-deftest knot-test-document-comma-opens-document-transient ()
  (knot-test--in-project knot-test--writing-routes
    (knot-test--open-document)
    (should (eq #'knot-document-transient (keymap-lookup nil ",")))
    (dolist (case '(("t" . knot-document-retitle)
                    ("y" . knot-document-retype)
                    ("e" . knot-document-edit-body)))
      (should (eq (cdr case)
                  (knot-test--suffix-command 'knot-document-transient
                                             (car case)))))))

(ert-deftest knot-test-minus-on-document-line-deletes-after-confirm ()
  (knot-test--in-project knot-test--writing-routes
    (knot-show "ty-01aaaaaaaa")
    (knot-test--goto-document-line "Rollout")
    (knot-test--with-prompts (:confirm nil)
      (knot-show-remove-at-point))
    (should-not (knot-test--write-calls))
    (knot-test--goto-document-line "Rollout")
    (knot-test--with-prompts (:confirm t)
      (knot-show-remove-at-point)
      (let ((prompt (nth 1 (car prompts))))
        (should (string-match-p "plan" prompt))
        (should (string-match-p "Rollout" prompt))))
    (should (equal `((("document" "delete" ,knot-test--doc-id "--json") . ""))
                   (knot-test--write-calls)))))

(ert-deftest knot-test-minus-on-document-id-outside-documents-deletes-nothing ()
  (knot-test--in-project
      (cons `("show*" . ,(knot-test--show
                          nil (concat "See " knot-test--doc-id ".")))
            knot-test--writing-routes)
    (knot-show "ty-01aaaaaaaa")
    (goto-char (point-min))
    (search-forward (concat "See " knot-test--doc-id))
    (backward-char 2)
    (knot-test--with-prompts (:confirm t)
      (should-error (knot-show-remove-at-point) :type 'user-error))
    (should-not (knot-test--write-calls))))

(ert-deftest knot-test-document-K-deletes-and-returns-to-owner ()
  (knot-test--in-project knot-test--writing-routes
    (let* ((show (knot-test--open-document))
           (doc (current-buffer)))
      (knot-test--with-prompts (:confirm t)
        (call-interactively (keymap-lookup nil "K"))
        (let ((prompt (nth 1 (car prompts))))
          (should (string-match-p "plan" prompt))
          (should (string-match-p "Rollout" prompt))))
      (should (equal `((("document" "delete" ,knot-test--doc-id "--json") . ""))
                     (knot-test--write-calls)))
      (should-not (buffer-live-p doc))
      (should (eq show (current-buffer)))
      (should (equal "ty-01aaaaaaaa" knot-show--id)))))

(ert-deftest knot-test-document-writes-refused-on-deleted-notice ()
  (knot-test--in-project knot-test--writing-routes
    (knot-test--open-document)
    (knot-test--with-fake-knot
        (knot-test--routes
         `(("\"document show\"*" . ,(knot-test--error "doc_not_found"))))
      (call-interactively #'knot-refresh)
      (knot-test--with-prompts (:title "x" :confirm t)
        (dolist (cmd '(knot-document-edit-body knot-document-retitle
                       knot-document-retype knot-document-delete))
          (should-error (call-interactively cmd) :type 'user-error)))
      (should-not (knot-test--write-calls)))))

(ert-deftest knot-test-evil-document-bindings ()
  (let ((evil-loaded (featurep 'evil))
        (knot-list-mode-map (copy-keymap knot-list-mode-map))
        (knot-show-mode-map (copy-keymap knot-show-mode-map))
        (knot-info-mode-map (copy-keymap knot-info-mode-map))
        (knot-deps-mode-map (copy-keymap knot-deps-mode-map))
        (knot-document-mode-map (copy-keymap knot-document-mode-map))
        (installed nil))
    (provide 'evil)
    (unwind-protect
        (cl-letf (((symbol-function 'evil-define-key*)
                   (lambda (_state map key def)
                     (when (eq map knot-document-mode-map)
                       (push (cons (key-description key) def) installed))))
                  ((symbol-function 'evil-set-initial-state) #'ignore))
          (knot-evil--setup))
      (unless evil-loaded
        (setq features (delq 'evil features))))
    (should-not (keymap-lookup knot-document-mode-map ","))
    (should-not (keymap-lookup knot-document-mode-map "e"))
    (should (eq 'knot-document-transient (alist-get "M" installed nil nil #'equal)))
    (should (eq 'knot-document-delete (alist-get "K" installed nil nil #'equal)))))

(defun knot-test--list-row (id &optional doc-types)
  "Return a `list' row for ID, carrying DOC-TYPES when given."
  `((id . ,id) (title . "T") (status . "open") (priority . 2)
    (mode . "afk") (type . "task") (acceptance . [])
    ,@(when doc-types `((doc_types . ,(vconcat doc-types))))))

(defun knot-test--column-names ()
  "Return the current list buffer's column names."
  (mapcar #'car tabulated-list-format))

(ert-deftest knot-test-list-hides-docs-column-when-no-row-owns-documents ()
  (knot-test--in-project
      `(("list*" . ,(knot-test--ok (vector (knot-test--list-row "ty-01aaaaaaaa")))))
    (knot-list)
    (should-not (member "DOCS" (knot-test--column-names)))
    (should (equal '("ty-01aaaaaaaa") (mapcar #'car tabulated-list-entries)))))

(ert-deftest knot-test-list-shows-docs-column-when-a-row-owns-documents ()
  (knot-test--in-project
      `(("list*" . ,(knot-test--ok
                     (vector (knot-test--list-row "ty-01aaaaaaaa" '("plan" "spec"))
                             (knot-test--list-row "ty-01bbbbbbbb")))))
    (knot-list)
    (let* ((names (knot-test--column-names))
           (idx (cl-position "DOCS" names :test #'string=))
           (col (aref tabulated-list-format idx)))
      (should (equal '("CHLD" "DOCS" "LEV")
                     (seq-subseq names (1- idx) (+ idx 2))))
      (should-not (nth 2 col))
      (should (<= (length "plan,spec") (nth 1 col)))
      (let ((cells (mapcar (lambda (entry) (aref (cadr entry) idx))
                           tabulated-list-entries)))
        (should (equal '("plan,spec" "-") cells))))
    ;; A later render whose rows own nothing drops the column again.
    (knot-test--with-fake-knot
        (knot-test--routes
         `(("list*" . ,(knot-test--ok (vector (knot-test--list-row "ty-01aaaaaaaa"))))))
      (knot-list--render)
      (should-not (member "DOCS" (knot-test--column-names))))))

(defun knot-test--refusal-envelope (message referrers documents)
  "Return a `has_incoming_refs' failure envelope with MESSAGE.
REFERRERS and DOCUMENTS fill the error's arrays."
  (json-encode `((schema_version . 1) (ok . :json-false)
                 (error . ((code . "has_incoming_refs") (message . ,message)
                           (referrers . ,(vconcat referrers))
                           (documents . ,(vconcat documents)))))))

(defmacro knot-test--deleting (envelope &rest body)
  "Run `knot-delete' on ty-01aaaaaaaa refused with ENVELOPE, declining cascade.
BODY runs after, seeing `prompts', the y/n prompts newest first."
  (declare (indent 1))
  `(knot-test--in-project
       (list (cons "show*" (knot-test--show nil))
             (cons "delete*" ,envelope))
     (knot-show "ty-01aaaaaaaa")
     (let ((prompts nil)
           (answers (list t nil)))
       (cl-letf (((symbol-function 'y-or-n-p)
                  (lambda (prompt) (push prompt prompts) (pop answers))))
         (knot-delete))
       ,@body)))

(ert-deftest knot-test-delete-refused-by-documents-only ()
  (knot-test--deleting
      (knot-test--refusal-envelope
       "1 attached document prevents deletion of ty-01aaaaaaaa"
       nil (list knot-test--doc-id))
    (should (equal "ty-01aaaaaaaa has 1 document.  Cascade delete? "
                   (car prompts)))
    (with-current-buffer "*knot-delete: ty-01aaaaaaaa*"
      (let ((text (buffer-string)))
        (should (string-prefix-p
                 "1 attached document prevents deletion of ty-01aaaaaaaa\n"
                 text))
        (should-not (string-match-p "referrer" text))
        (should-not (string-match-p "Referrers" text))
        (should (string-match-p "^Documents:\n" text)))
      (goto-char (point-min))
      (search-forward knot-test--doc-id)
      (should (eq 'knot-document
                  (button-type (button-at (match-beginning 0))))))))

(ert-deftest knot-test-delete-refusal-groups-referrers-and-documents ()
  (knot-test--deleting
      (knot-test--refusal-envelope
       "ty-01aaaaaaaa is referenced"
       '(((id . "ty-01bbbbbbbb") (field . "deps"))
         ((id . "ty-01cccccccc") (field . "links")))
       (list knot-test--doc-id))
    (should (equal "ty-01aaaaaaaa has 2 referrers and 1 document.  Cascade delete? "
                   (car prompts)))
    (with-current-buffer "*knot-delete: ty-01aaaaaaaa*"
      (should (string-match-p
               (concat "\\`ty-01aaaaaaaa is referenced\n\n"
                       "Referrers:\nty-01bbbbbbbb  (:deps)\nty-01cccccccc  (:links)\n\n"
                       "Documents:\n" knot-test--doc-id "\n")
               (buffer-string))))))

(ert-deftest knot-test-missing-required-docs-names-missing-types ()
  (knot-test--in-project
      `(("show*" . ,(knot-test--show nil))
        ("start*" . ,(json-encode
                      '((schema_version . 1) (ok . :json-false)
                        (error . ((code . "missing_required_docs")
                                  (message . "2 required document types missing")
                                  (missing_doc_types . ["spec" "plan"])
                                  (target . "in_progress")))))))
    (knot-show "ty-01aaaaaaaa")
    (should (equal "knot: 2 required document types missing: spec, plan"
                   (cadr (should-error (knot-start) :type 'user-error))))))

(ert-deftest knot-test-other-errors-keep-the-cli-message ()
  (knot-test--with-fake-knot
      (knot-test--routes `(("start*" . ,(knot-test--error "open_children"))))
    (should (equal "knot: open_children message"
                   (cadr (should-error (knot-cli-call '("start" "x"))
                                       :type 'user-error))))))

(defconst knot-test--criteria
  '(((title . "First") (done . t))
    ((title . "Second") (done . :json-false))
    ((title . "Second") (done . :json-false)))
  "Criteria for the retitle tests; the third repeats the second's title.")

(defmacro knot-test--retitling (update-envelope answer &rest body)
  "Run BODY in a show buffer for `knot-test--criteria'.
`update' calls answer UPDATE-ENVELOPE; the title prompt answers
ANSWER.  BODY sees `prompts' as `knot-test--with-prompts' does and
`mutations', the number of `knot--after-mutation' calls."
  (declare (indent 2))
  `(knot-test--in-project
       (list (cons "show*" (knot-test--show nil nil knot-test--criteria))
             (cons "update*" ,update-envelope))
     (knot-show "ty-01aaaaaaaa")
     (let ((mutations 0))
       (cl-letf (((symbol-function 'knot--after-mutation)
                  (lambda (&rest _) (setq mutations (1+ mutations)))))
         (knot-test--with-prompts (:title ,answer)
           ,@body)))))

(defun knot-test--goto-criterion (n)
  "Move point to the Nth acceptance-criterion line, counting from 1."
  (goto-char (point-min))
  (search-forward "## Acceptance Criteria")
  (forward-line (1+ n)))

(ert-deftest knot-test-retitle-ac-sends-position-and-refreshes ()
  (knot-test--retitling (knot-test--ok '((id . "ty-01aaaaaaaa"))) "Second, reworded"
    (knot-test--goto-criterion 3)
    (call-interactively #'knot-show-retitle-ac)
    (should (equal "Second" (nth 2 (car prompts))))
    (should (equal '(("update" "ty-01aaaaaaaa" "--ac" "3"
                      "--retitle" "Second, reworded" "--json"))
                   (knot-test--argvs "update")))
    (should (= 1 mutations))))

(ert-deftest knot-test-retitle-ac-off-criterion-line-is-user-error ()
  (knot-test--retitling (knot-test--ok '((id . "ty-01aaaaaaaa"))) "New"
    (goto-char (point-min))
    (should-error (call-interactively #'knot-show-retitle-ac) :type 'user-error)
    (should-not prompts)
    (should-not (knot-test--argvs "update"))))

(ert-deftest knot-test-retitle-ac-blank-input-writes-nothing ()
  (knot-test--retitling (knot-test--ok '((id . "ty-01aaaaaaaa"))) "  "
    (knot-test--goto-criterion 1)
    (should-error (call-interactively #'knot-show-retitle-ac) :type 'user-error)
    (should-not (knot-test--argvs "update"))
    (should (= 0 mutations))))

(ert-deftest knot-test-retitle-ac-unchanged-input-writes-nothing ()
  (knot-test--retitling (knot-test--ok '((id . "ty-01aaaaaaaa"))) "First"
    (knot-test--goto-criterion 1)
    (call-interactively #'knot-show-retitle-ac)
    (should-not (knot-test--argvs "update"))
    (should (= 0 mutations))))

(ert-deftest knot-test-retitle-ac-refusal-shows-message-and-keeps-buffer ()
  (knot-test--retitling (knot-test--error "duplicate_acceptance_title") "First"
    (knot-test--goto-criterion 2)
    (let ((before (buffer-string))
          (err (should-error (call-interactively #'knot-show-retitle-ac)
                             :type 'user-error)))
      (should (string-match-p "duplicate_acceptance_title message"
                              (cadr err)))
      (should (equal before (buffer-string)))
      (should (= 0 mutations)))))

(ert-deftest knot-test-retitle-ac-bindings ()
  (should (eq #'knot-show-retitle-ac (keymap-lookup knot-show-mode-map "r")))
  (should (eq 'knot-show-retitle-ac
              (alist-get "r" (alist-get 'knot-show-mode-map knot-evil--bindings)
                         nil nil #'equal))))

(ert-deftest knot-test-minimum-cli-version ()
  (should (equal "0.16.0" (default-value 'knot-minimum-cli-version))))

;;;; Deferral

(defun knot-test--status-row (id status)
  "Return a `list' row for ID in STATUS."
  (cons (cons 'status status)
        (assq-delete-all 'status (knot-test--list-row id))))

(defmacro knot-test--deferring (rows summary &rest body)
  "Run BODY in a list buffer of ROWS with deferral on.
`show' reports the ticket deferred, `defer' and `undefer' answer
ok, and a summary prompt answers SUMMARY.
BODY sees `prompts' as `knot-test--with-prompts' does and
`mutations', the number of `knot--after-mutation' calls."
  (declare (indent 2))
  `(let ((knot-test--deferral t))
     (knot-test--in-project
         (list (cons "list*" (knot-test--ok (vconcat ,rows)))
               (cons "ready*" (knot-test--ok (vconcat ,rows)))
               (cons "blocked*" (knot-test--ok (vconcat ,rows)))
               (cons "closed*" (knot-test--ok []))
               (cons "show*" (string-replace
                              "\"status\":\"open\"" "\"status\":\"deferred\""
                              (knot-test--show nil)))
               (cons "defer*" (knot-test--ok []))
               (cons "undefer*" (knot-test--ok [])))
       (knot-list)
       (goto-char (point-min))
       (search-forward "ty-01" nil t)
       (let ((mutations 0))
         (cl-letf (((symbol-function 'knot--after-mutation)
                    (lambda (&rest _) (setq mutations (1+ mutations)))))
           (knot-test--with-prompts (:title ,summary)
             ,@body))))))

(ert-deftest knot-test-defer-at-point-sends-summary-and-refreshes ()
  (knot-test--deferring (list (knot-test--status-row "ty-01aaaaaaaa" "open")) "not now"
    (knot-defer-toggle)
    (should (equal "defer summary (empty for none): " (nth 1 (car prompts))))
    (should (equal '(("defer" "ty-01aaaaaaaa" "--summary" "not now" "--json"))
                   (knot-test--argvs "defer")))
    (should (= 1 mutations))))

(ert-deftest knot-test-defer-empty-summary-sends-no-summary ()
  (knot-test--deferring (list (knot-test--status-row "ty-01aaaaaaaa" "open")) ""
    (knot-defer-toggle)
    (should (equal '(("defer" "ty-01aaaaaaaa" "--json"))
                   (knot-test--argvs "defer")))))

(ert-deftest knot-test-undefer-from-show-buffer-prompts-nothing ()
  (knot-test--deferring nil "unused"
    (knot-show "ty-01aaaaaaaa")
    (knot-defer-toggle)
    (should-not prompts)
    (should (equal '(("undefer" "ty-01aaaaaaaa" "--json"))
                   (knot-test--argvs "undefer")))
    (should-not (knot-test--argvs "defer"))
    (should (= 1 mutations))))

(ert-deftest knot-test-undefer-marked-runs-one-call ()
  (knot-test--deferring (list (knot-test--status-row "ty-01aaaaaaaa" "deferred")
                              (knot-test--status-row "ty-01bbbbbbbb" "deferred"))
      "unused"
    (setq knot-list--marks '("ty-01aaaaaaaa" "ty-01bbbbbbbb"))
    (knot-defer-toggle)
    (should (equal '(("undefer" "ty-01aaaaaaaa" "ty-01bbbbbbbb" "--json"))
                   (knot-test--argvs "undefer")))))

(ert-deftest knot-test-defer-mixed-marks-refused ()
  (knot-test--deferring (list (knot-test--status-row "ty-01aaaaaaaa" "deferred")
                              (knot-test--status-row "ty-01bbbbbbbb" "open"))
      "unused"
    (setq knot-list--marks '("ty-01aaaaaaaa" "ty-01bbbbbbbb"))
    (should-error (knot-defer-toggle) :type 'user-error)
    (should-not prompts)
    (should-not (knot-test--argvs "defer"))
    (should-not (knot-test--argvs "undefer"))
    (should (= 0 mutations))))

(ert-deftest knot-test-deferral-off-refuses-without-calling-the-cli ()
  (knot-test--in-project
      `(("list*" . ,(knot-test--ok (vector (knot-test--list-row "ty-01aaaaaaaa")))))
    (knot-list)
    (dolist (command '(knot-defer-toggle knot-list-toggle-deferred))
      (should (equal "knot: deferral is off in this project"
                     (cadr (should-error (funcall command) :type 'user-error)))))
    (should-not (knot-deferral-on-p))
    (should-not (knot-test--argvs "defer"))
    (should-not (knot-test--argvs "undefer"))
    (should (= 1 (length (knot-test--argvs "list"))))))

(ert-deftest knot-test-list-hides-deferred-until-toggled ()
  (knot-test--deferring (list (knot-test--list-row "ty-01aaaaaaaa")) "unused"
    (should (knot-deferral-on-p))
    (should (equal '("list" "--json") (car (last (knot-test--argvs "list")))))
    (should-not (string-match-p "+deferred" header-line-format))
    (knot-list-toggle-deferred)
    (should (equal '("list" "--status" "open" "--status" "in_progress"
                     "--status" "deferred" "--json")
                   (car (last (knot-test--argvs "list")))))
    (should (string-match-p "+deferred" header-line-format))
    ;; A status filter gets the deferred status appended.
    (knot-list--set-filter 'status "open")
    (knot-list--render)
    (should (equal '("list" "--status" "open" "--status" "deferred" "--json")
                   (car (last (knot-test--argvs "list")))))
    ;; Kept across a view switch; the closed view ignores it.
    (knot-list-view-ready)
    (should (equal '("ready" "--status" "open" "--status" "deferred" "--json")
                   (car (last (knot-test--argvs "ready")))))
    (knot-list-view-blocked)
    (should (equal '("blocked" "--status" "open" "--status" "deferred" "--json")
                   (car (last (knot-test--argvs "blocked")))))
    (knot-list-view-closed)
    (should (equal '("closed" "--status" "open" "--json")
                   (car (last (knot-test--argvs "closed")))))
    (should-not (string-match-p "+deferred" header-line-format))
    ;; It comes back on return to a live view, and survives `g'.
    (knot-list-view-list)
    (knot-refresh)
    (should (equal '("list" "--status" "open" "--status" "deferred" "--json")
                   (car (last (knot-test--argvs "list")))))
    (should (string-match-p "+deferred" header-line-format))
    ;; F clears it with the other filters.
    (knot-list-clear-filters)
    (should (equal '("list" "--json") (car (last (knot-test--argvs "list")))))
    (knot-list-toggle-deferred)
    (knot-list-toggle-deferred)
    (should (equal '("list" "--json") (car (last (knot-test--argvs "list")))))))

(ert-deftest knot-test-defer-refusal-is-user-error-without-refresh ()
  (let ((knot-test--deferral t))
    (knot-test--in-project
        `(("list*" . ,(knot-test--ok (vector (knot-test--list-row "ty-01aaaaaaaa"))))
          ("defer*" . ,(knot-test--error "invalid_argument")))
      (knot-list)
      (goto-char (point-min))
      (search-forward "ty-01")
      (let ((mutations 0))
        (cl-letf (((symbol-function 'knot--after-mutation)
                   (lambda (&rest _) (setq mutations (1+ mutations)))))
          (knot-test--with-prompts (:title "")
            (should (string-match-p
                     "invalid_argument message"
                     (cadr (should-error (knot-defer-toggle)
                                         :type 'user-error))))))
        (should (= 0 mutations))))))

(ert-deftest knot-test-deferred-status-face ()
  (let ((knot-test--deferral t))
    (knot-test--in-project nil
      (should (eq 'knot-status-deferred
                  (get-text-property 0 'face (knot-format-status "deferred"))))
      (should (eq 'knot-status-open
                  (get-text-property 0 'face (knot-format-status "open")))))))

(ert-deftest knot-test-defer-bindings ()
  (dolist (map (list knot-list-mode-map knot-show-mode-map))
    (should (eq #'knot-defer-toggle (keymap-lookup map "z"))))
  (dolist (map '(knot-list-mode-map knot-show-mode-map))
    (should (member "z" (alist-get map knot-evil--stock-keys)))
    (should (eq 'knot-defer-toggle
                (alist-get "z" (alist-get map knot-evil--bindings)
                           nil nil #'equal)))))

(ert-deftest knot-test-extract-section-ignores-fenced-heading-lines ()
  (should (equal "intro\n```\n## not a heading\n```\nafter"
                 (knot-capture--extract-section
                  "## Description\n\nintro\n```\n## not a heading\n```\nafter\n\n## Notes\n\nn\n"
                  "Description")))
  (should (equal "~~~~ lang\n## not a heading\n~~~~\nafter"
                 (knot-capture--extract-section
                  "## Description\n\n~~~~ lang\n## not a heading\n~~~~\nafter\n## Notes\n"
                  "Description"))))

(ert-deftest knot-test-extract-section-skips-fenced-section-heading ()
  (let ((body "## Design\n\n```\n## Description\nfake\n```\n\n## Description\n\nreal\n"))
    (should (equal "real" (knot-capture--extract-section body "Description")))
    (should (equal "```\n## Description\nfake\n```"
                   (knot-capture--extract-section body "Design")))))

(ert-deftest knot-test-extract-section-fence-opening-and-closing-rules ()
  ;; A shorter run, or a run of the other character, leaves the fence open.
  (should (equal "````\n```\n## inside\n~~~~\n````\nend"
                 (knot-capture--extract-section
                  "## Description\n\n````\n```\n## inside\n~~~~\n````\nend\n## Notes\n"
                  "Description")))
  ;; A longer run of the same character closes it.
  (should (equal "```\n## inside\n`````"
                 (knot-capture--extract-section
                  "## Description\n\n```\n## inside\n`````\n## Notes\n"
                  "Description")))
  ;; A fence never closed runs to the end of the body.
  (should (equal "```\n~~~\n## still inside"
                 (knot-capture--extract-section
                  "## Description\n\n```\n~~~\n## still inside\n"
                  "Description")))
  ;; Four spaces of indent, or a backtick in a backtick fence's info
  ;; string, opens no fence.
  (should (equal "    ```"
                 (knot-capture--extract-section
                  "## Description\n\n    ```\n## Notes\n" "Description")))
  (should (equal "``` a`b"
                 (knot-capture--extract-section
                  "## Description\n\n``` a`b\n## Notes\n" "Description"))))

(ert-deftest knot-test-goto-description-skips-fenced-heading ()
  (with-temp-buffer
    (insert "header\n```\n## Description\n```\n\n## Description\n\nbody\n")
    (knot-show--goto-description)
    (should (= 6 (line-number-at-pos)))
    (should (looking-at "## Description\n\nbody"))))

(ert-deftest knot-test-goto-description-only-fenced-heading-goes-to-point-min ()
  (with-temp-buffer
    (insert "header\n```\n## Description\n```\n")
    (goto-char (point-max))
    (knot-show--goto-description)
    (should (= (point-min) (point)))))

(provide 'knot-test)
;;; knot-test.el ends here
