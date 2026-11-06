;;; knot-test.el --- ERT tests for knot.el -*- lexical-binding: t; -*-

;; Copyright (c) 2026 UniSoma
;; SPDX-License-Identifier: MIT

;;; Commentary:

;; Run with `bb test:elisp'.  Not part of the distributable package.

;;; Code:

(require 'ert)
(require 'knot)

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

(defun knot-test--info (root)
  "Return the `info' envelope for a project rooted at ROOT."
  (knot-test--ok `((project . ((name . "demo") (prefix . "ty")
                               (knot_version . "0.15.0")))
                   (paths . ((project_root . ,root)))
                   (allowed_values . ((terminal_statuses . ["closed"]))))))

(defun knot-test--show (documents &optional body acceptance)
  "Return the `show' envelope for ticket ty-01aaaaaaaa owning DOCUMENTS.
BODY and ACCEPTANCE, when given, are the ticket body and criteria."
  (knot-test--ok `((id . "ty-01aaaaaaaa") (title . "Owner") (status . "open")
                   (type . "task") (priority . 2) (mode . "afk")
                   (tags . []) (deps . []) (links . []) (external_refs . [])
                   (acceptance . ,(vconcat acceptance)) (body . ,(or body ""))
                   (blockers . []) (blocking . []) (children . []) (linked . [])
                   (documents . ,(vconcat documents)))))

(defun knot-test--document (title)
  "Return the `document show' envelope for the test document titled TITLE."
  (knot-test--ok `((id . ,knot-test--doc-id) (ticket . "ty-01aaaaaaaa")
                   (title . ,title) (type . "plan")
                   (created . "2026-11-06T22:43:20Z")
                   (updated . "2026-11-06T22:43:20Z")
                   (body . "Step one, see ty-01bbbbbbbb.\n"))))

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

(defun knot-test--document-argvs ()
  "Return the argv of every `document show' call so far."
  (seq-filter (lambda (argv) (equal (car argv) "document"))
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
                     (knot-test--document-argvs))))))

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
      (should (= 2 (length (knot-test--document-argvs))))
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
      (should (= 2 (length (knot-test--document-argvs)))))))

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
                   (knot-test--document-argvs)))))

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

(ert-deftest knot-test-minimum-cli-version ()
  (should (equal "0.15.0" (default-value 'knot-minimum-cli-version))))

(provide 'knot-test)
;;; knot-test.el ends here
