;;; knot.el --- Emacs UI for the knot CLI -*- lexical-binding: t; -*-

;; Copyright (c) 2026 UniSoma

;; Author: UniSoma
;; URL: https://github.com/unisoma/knot
;; Package-Requires: ((emacs "30.1") (markdown-mode "2.5"))
;; Version: 0.1.0
;; Keywords: tools, vc

;; This file is distributed under the MIT License.  See the LICENSE
;; file at the root of the repository for the full text.

;;; Commentary:
;;
;; knot.el fronts the knot CLI with a magit-style UI.  Tabulated-list
;; buffers render listings, markdown-view show buffers render single
;; tickets, transient menus expose every mutation, and capture buffers
;; collect long-form fields.  All CLI traffic flows through one
;; boundary function, `knot-cli-call', which speaks exclusively to the
;; CLI's --json envelope.
;;
;; This file currently lands slices 1-5 and slice 7 of the v0.1 plan:
;; the CLI boundary, the project oracle (`knot-info-current'), the
;; dispatch transient (`M-x knot'), a single project-scoped list
;; buffer that flips in place between list / ready / blocked / closed
;; views (`l' / `r' / `b' / `c'), with a filter transient on `f'
;; covering --mode / --type / --status / --tag / --assignee / --limit
;; / --acceptance-complete and `g' as the manual refresh, a
;; markdown-view-mode show buffer with buttonized ticket and
;; document ids, AC-line
;; RET flipping done/undone, +/a / -/k for AC add/remove, ]/[ for
;; next/previous in the originating list buffer, a multi-level
;; back-button on `q' that walks the entry chain across drill-ins,
;; an update transient on `,' that commits atomic frontmatter
;; mutations (status / priority / mode / type / tags / assignee /
;; parent) as one `knot update --flag value' subprocess each,
;; capture buffers on `e' / `d' / `b' (edit description / design /
;; body) and `n' (add note) that commit on `C-c C-c' or discard on
;; `C-c C-k', a capital-`E' escape hatch that shells out to
;; `knot edit <id>' with `EDITOR=emacsclient' for arbitrary
;; structural edits, a `D' deps transient and `L' links transient
;; (in show and list) with add (live tickets via completing-read) /
;; remove (current deps or links, archive titles merged in) /
;; tree-open suffixes, `k' extended to undep / unlink the
;; relationship at point in show after yes/no confirmation, and a
;; dedicated `*knot-deps: <project> · <id>*' buffer that renders
;; `knot dep tree --json' as an indented outline with ✓/○ status
;; glyphs, node buttons that drill into show, `f' to toggle
;; collapsed vs --full, and `q' to walk back to the buffer that
;; opened it.  Create / quick-create (slice 6) and cross-buffer
;; refresh + CLI-version compat warning (slice 8) arrive in
;; subsequent slices.
;;
;; The knot binary is located via `executable-find' on
;; `knot-executable' (default \"knot\") and run synchronously per
;; call.  Project detection mirrors `magit-toplevel': `knot info
;; --json' is run from `default-directory' on first use and cached
;; per directory, with each knot.el buffer capturing the resolved
;; project root as its buffer-local `default-directory'.

;;; Code:

(require 'cl-lib)
(require 'subr-x)
(require 'parse-time)
(require 'tabulated-list)
(require 'transient)
(require 'button)
;; markdown-mode is declared in Package-Requires; slice 3's show
;; buffer derives from `markdown-view-mode'.
(require 'markdown-mode)
;; evil is a soft dependency: `knot-evil-mode' is the opt-in
;; toggle that rewires the read-only mode maps for evil normal
;; state.  When evil is absent the package loads as usual and
;; toggling the mode raises `user-error'.
(require 'evil nil t)

(declare-function evil-define-key* "evil-core")
(declare-function evil-set-initial-state "evil-core")


;;;; Customization

(defgroup knot nil
  "Emacs UI for the knot CLI."
  :group 'tools
  :prefix "knot-"
  :link '(url-link :tag "Repository" "https://github.com/unisoma/knot"))

(defcustom knot-emacsclient-executable "emacsclient"
  "Executable used as `EDITOR' for the capital-E escape hatch.
The capital-`E' show-buffer command shells out to
`knot edit <id>' with this binary set as the child process's
`EDITOR' (and `VISUAL') so that the ticket file opens in the
running Emacs server."
  :type 'string
  :group 'knot)

(defcustom knot-executable "knot"
  "Name of, or path to, the knot binary.
Resolved via `executable-find' at call time."
  :type 'string
  :group 'knot)

(defcustom knot-minimum-cli-version "0.16.0"
  "Lowest knot CLI version knot.el is known to work with.
knot.el warns when the running CLI is older."
  :type 'string
  :group 'knot)

(defcustom knot-pixel-scroll t
  "When non-nil, enable `pixel-scroll-precision-mode' in knot buffers.
On entering `knot-list-mode' or `knot-deps-mode' the mode is turned
on so trackpad scrolling feels native.  Set to nil to leave the
standard line-by-line scrolling in place.

`pixel-scroll-precision-mode' is a global minor mode and is
CPU-intensive on some setups; this defcustom is the documented
opt-out.  When already enabled elsewhere in the session, setting
this to nil does not disable it — knot simply does not turn it on."
  :type 'boolean
  :group 'knot)


;;;; Faces (knot-format module)

(defface knot-status-open
  '((t :inherit default))
  "Face for any status that is neither the project's active status nor one
of its terminal statuses (the default `open' status, plus any custom
non-active/non-terminal statuses)."
  :group 'knot)

(defface knot-status-active
  '((t :inherit warning))
  "Face for the project's active status (per `knot info --json's
`allowed_values.active_status', e.g. `in_progress' by default)."
  :group 'knot)

(defface knot-status-terminal
  '((t :inherit shadow))
  "Face for any of the project's terminal statuses (per `knot info --json's
`allowed_values.terminal_statuses', e.g. `closed' by default)."
  :group 'knot)

(defface knot-status-deferred
  '((t :inherit shadow))
  "Face for the project's deferred status (per `knot info --json's
`allowed_values.deferred_status', e.g. `deferred')."
  :group 'knot)

(defface knot-priority-0
  '((t :inherit error :weight bold))
  "Face for priority 0 (highest)."
  :group 'knot)

(defface knot-priority-1
  '((t :inherit warning :weight bold))
  "Face for priority 1."
  :group 'knot)

(defface knot-priority-2
  '((t :inherit default))
  "Face for priority 2."
  :group 'knot)

(defface knot-priority-3
  '((t :inherit shadow))
  "Face for priority 3."
  :group 'knot)

(defface knot-priority-4
  '((t :inherit shadow))
  "Face for priority 4."
  :group 'knot)

(defface knot-mode-afk
  '((t :inherit success))
  "Face for mode `afk'."
  :group 'knot)

(defface knot-mode-hitl
  '((t :inherit default))
  "Face for mode `hitl'."
  :group 'knot)

(defface knot-type-bug
  '((t :inherit error))
  "Face for type `bug'."
  :group 'knot)

(defface knot-type-feature
  '((t :inherit font-lock-keyword-face))
  "Face for type `feature'."
  :group 'knot)

(defface knot-type-task
  '((t :inherit default))
  "Face for type `task'."
  :group 'knot)

(defface knot-type-epic
  '((t :inherit font-lock-type-face))
  "Face for type `epic'."
  :group 'knot)

(defface knot-type-chore
  '((t :inherit shadow))
  "Face for type `chore'."
  :group 'knot)

(defface knot-id
  '((t :inherit link))
  "Face for ticket and document ids."
  :group 'knot)

(defface knot-deps-seen-before
  '((t :inherit shadow))
  "Face for the ↑ marker on seen-before nodes in the deps tree."
  :group 'knot)

(defface knot-deps-missing
  '((t :inherit font-lock-warning-face))
  "Face for nodes in the deps tree that reference a missing ticket."
  :group 'knot)

(defface knot-show-terminal-ref
  '((t :strike-through t))
  "Face for terminal-status ids on the top-line of `knot-show-mode'.
Applied to ids on the `**deps:**' and `**links:**' rows whose
referent has a status in `terminal_statuses'."
  :group 'knot)

(defface knot-marked
  '((t :inherit region :extend t))
  "Face overlaid on rows that are part of the `knot-list-mode' mark set."
  :group 'knot)

(defun knot-format-propertize (string face)
  "Return STRING propertized with FACE when FACE is non-nil."
  (if (and string face)
      (propertize string 'face face)
    (or string "")))

(defun knot-format-status (status)
  "Propertize STATUS string with the face matching its role in the project.
Roles come from the current `knot info --json' envelope: STATUS matches
`allowed_values.active_status' gets `knot-status-active', anything in
`allowed_values.terminal_statuses' gets `knot-status-terminal',
`allowed_values.deferred_status' gets `knot-status-deferred', and
everything else (including the default `open') gets `knot-status-open'.
This lets custom status sets in `.knot.edn' be colored by role rather
than by literal name."
  (let* ((active   (knot-info-allowed-values 'active_status))
         (terminal (knot-info-allowed-values 'terminal_statuses))
         (deferred (knot-info-allowed-values 'deferred_status))
         (face (cond
                ((or (null status) (string-empty-p status)) nil)
                ((equal status active) 'knot-status-active)
                ((member status terminal) 'knot-status-terminal)
                ((equal status deferred) 'knot-status-deferred)
                (t 'knot-status-open))))
    (knot-format-propertize (or status "") face)))

(defun knot-format-priority (priority)
  "Propertize integer PRIORITY with the matching face."
  (let* ((string (if (numberp priority) (number-to-string priority) ""))
         (face (pcase priority
                 (0 'knot-priority-0)
                 (1 'knot-priority-1)
                 (2 'knot-priority-2)
                 (3 'knot-priority-3)
                 (4 'knot-priority-4)
                 (_ nil))))
    (knot-format-propertize string face)))

(defun knot-format-mode (mode)
  "Propertize MODE string with the matching face."
  (let ((face (pcase mode
                ("afk" 'knot-mode-afk)
                ("hitl" 'knot-mode-hitl)
                (_ nil))))
    (knot-format-propertize (or mode "") face)))

(defun knot-format-type (type)
  "Propertize TYPE string with the matching face."
  (let ((face (pcase type
                ("bug" 'knot-type-bug)
                ("feature" 'knot-type-feature)
                ("task" 'knot-type-task)
                ("epic" 'knot-type-epic)
                ("chore" 'knot-type-chore)
                (_ nil))))
    (knot-format-propertize (or type "") face)))


;;;; CLI boundary (knot-cli module)

(defun knot-cli--program ()
  "Return the resolved knot executable path."
  (or (executable-find knot-executable)
      knot-executable))

(defun knot-cli-call-envelope (args &optional stdin)
  "Run the knot binary with ARGS, return the parsed envelope alist verbatim.
ARGS is a list of strings passed as argv; --json is appended.

When STDIN is non-nil it is a string piped to the subprocess's
standard input via `call-process-region'.

Unlike `knot-cli-call', does not raise on ok:false — callers
inspect the `error' object themselves (e.g. to branch on
`has_incoming_refs').  Still raises `user-error' when the
subprocess emits no parseable output or when JSON parsing fails,
since those are infrastructure failures rather than envelope
outcomes.

Stderr is captured apart from stdout: knot prints warnings there
\(e.g. unknown `.knot.edn' keys) even on success, and they would
otherwise corrupt the JSON."
  (let* ((program (knot-cli--program))
         (final-args (append args (list "--json")))
         (stderr-file (make-temp-file "knot-stderr")))
    (unwind-protect
        (with-temp-buffer
          (let* ((destination (list t stderr-file))
                 (exit (if stdin
                           (apply #'call-process-region
                                  stdin nil program nil destination nil
                                  final-args)
                         (apply #'call-process
                                program nil destination nil final-args))))
            (knot-cli--parse-envelope
             exit (buffer-string)
             (with-temp-buffer
               (insert-file-contents stderr-file)
               (string-trim (buffer-string))))))
      (delete-file stderr-file))))

(defun knot-cli-call (args &optional stdin)
  "Run the knot binary with ARGS, return the envelope's `data' field.
Thin wrapper over `knot-cli-call-envelope' that raises `user-error'
on `ok:false' through `knot-cli--signal-failure'."
  (let* ((env (knot-cli-call-envelope args stdin)))
    (if (alist-get 'ok env)
        (alist-get 'data env)
      (knot-cli--signal-failure (alist-get 'error env)))))

(defun knot-cli--signal-failure (error-obj)
  "Signal `user-error' with ERROR-OBJ's message, from an ok:false envelope.
A `missing_required_docs' refusal also names the missing document
types, which its message only counts."
  (let ((msg (or (alist-get 'message error-obj)
                 "knot subprocess reported failure")))
    (if (equal (alist-get 'code error-obj) "missing_required_docs")
        (user-error "knot: %s: %s" msg
                    (string-join (alist-get 'missing_doc_types error-obj) ", "))
      (user-error "knot: %s" msg))))

(defun knot-cli--parse-envelope (exit output &optional stderr)
  "Parse the knot --json envelope in OUTPUT, given subprocess EXIT code.
Returns the envelope alist verbatim — caller inspects `ok'.
STDERR, when non-empty, is appended to the failure messages."
  (let ((stderr-note (if (and stderr (not (string-empty-p stderr)))
                         (format "; stderr: %s" stderr)
                       "")))
    (when (or (null output) (string-empty-p output))
      (user-error "knot: no output from subprocess (exit %s)%s"
                  exit stderr-note))
    (condition-case err
        (json-parse-string output
                           :object-type 'alist
                           :array-type 'list
                           :null-object nil
                           :false-object nil)
      (error
       (user-error "knot: failed to parse JSON (exit %s): %s%s"
                   exit (error-message-string err) stderr-note)))))


;;;; Completing-read annotations (shared ticket-picker affixation)

(defun knot--ticket-annotation-table (rows)
  "Build a hash table mapping each row's `id' to the row alist.
ROWS is the list returned by `knot-cli-call' for a `list' / `show'
invocation.  Callers build this once per picker invocation so the
affixation lookup is O(1) per candidate."
  (let ((m (make-hash-table :test 'equal)))
    (dolist (r rows)
      (let ((id (alist-get 'id r)))
        (when id (puthash id r m))))
    m))

(defun knot--annotate-ticket-candidate (candidate table)
  "Return a (CANDIDATE PREFIX SUFFIX) triple for CANDIDATE.
TABLE is a hash table from id strings to row alists, as built by
`knot--ticket-annotation-table'.  PREFIX is the status glyph from
`knot-deps--status-glyph' followed by a space; SUFFIX is a right-
margin `p<priority> <type>' chunk in `completions-annotations'
face.  Candidates whose id is not in TABLE get a blank
(width-matching) prefix and an empty suffix so column alignment
survives missing rows."
  (let* ((id (and (string-match "\\`\\(\\S-+\\)" candidate)
                  (match-string 1 candidate)))
         (row (and id (gethash id table))))
    (if row
        (let* ((status (alist-get 'status row))
               (priority (alist-get 'priority row))
               (type (alist-get 'type row))
               (glyph (knot-deps--status-glyph status))
               (suffix (propertize
                        (format "  p%s %s"
                                (if (numberp priority)
                                    (number-to-string priority)
                                  (or priority "-"))
                                (or type "-"))
                        'face 'completions-annotations)))
          (list candidate (concat glyph " ") suffix))
      (list candidate "  " ""))))

(defun knot--ticket-affixation-function (table)
  "Return an `:affixation-function' closing over TABLE.
The returned function maps each candidate through
`knot--annotate-ticket-candidate' against TABLE."
  (lambda (cands)
    (mapcar (lambda (c) (knot--annotate-ticket-candidate c table))
            cands)))


;;;; Project oracle (knot-info module)

(defvar knot-info--cache (make-hash-table :test 'equal)
  "Cache mapping directory paths to the `data' field of `knot info --json'.")

(defvar knot-info--version-warned (make-hash-table :test 'equal)
  "Set of project roots for which the CLI version warning has already fired.
Keyed by `file-truename'-ed project root; values are non-nil sentinels.")

(defun knot-info--check-cli-version (data key)
  "Warn once per project when DATA's CLI version is below the declared minimum.
KEY is the truename of the project root the warning should be
remembered against.  Compares `data.project.knot_version' to
`knot-minimum-cli-version' via `version<' and calls `lwarn'
without refusing to load when the running CLI is older.  Silent
when the version is missing or unparseable."
  (let* ((project (alist-get 'project data))
         (running (alist-get 'knot_version project))
         (minimum knot-minimum-cli-version))
    (when (and (stringp running)
               (not (string-empty-p running))
               (stringp minimum)
               (not (string-empty-p minimum))
               (not (gethash key knot-info--version-warned)))
      (condition-case nil
          (when (version< running minimum)
            (lwarn 'knot :warning
                   "knot CLI %s is older than knot.el's declared minimum %s — \
some commands may behave unexpectedly.  Upgrade the CLI to silence this warning."
                   running minimum))
        (error nil))
      (puthash key t knot-info--version-warned))))

(defun knot-info-current (&optional directory)
  "Return the cached info envelope for DIRECTORY (default `default-directory').
On a cache miss, runs `knot info --json' from DIRECTORY and caches
the parsed `data' field.  Fires `knot-info--check-cli-version' on
each fresh fetch so the version-compat warning surfaces in
`*Warnings*' the first time a project is touched."
  (let* ((key (file-truename (or directory default-directory)))
         (hit (gethash key knot-info--cache)))
    (or hit
        (let* ((default-directory key)
               (data (knot-cli-call '("info"))))
          (puthash key data knot-info--cache)
          (knot-info--check-cli-version data key)
          data))))

(defun knot-info-allowed-values (field)
  "Return FIELD's entry from `allowed_values' in the current info envelope.
FIELD is a symbol such as `statuses', `types', `modes', or
`priority_range'."
  (let* ((data (knot-info-current))
         (allowed (alist-get 'allowed_values data)))
    (alist-get field allowed)))

(defun knot-deferral-on-p ()
  "Return the project's deferred status, or nil when deferral is off.
Reads `allowed_values.deferred_status' from `knot info --json'; a
CLI that predates deferral omits the field, which reads as off."
  (knot-info-allowed-values 'deferred_status))

(defun knot--require-deferral ()
  "Return the project's deferred status, or signal that deferral is off."
  (or (knot-deferral-on-p)
      (user-error "knot: deferral is off in this project")))

(defun knot-info-defaults (field)
  "Return FIELD's entry from `defaults' in the current info envelope.
FIELD is a symbol such as `default_type', `default_priority', or
`default_mode'."
  (let* ((data (knot-info-current))
         (defaults (alist-get 'defaults data)))
    (alist-get field defaults)))

(defun knot-info-invalidate (&optional directory)
  "Clear the info cache for DIRECTORY, or all entries when DIRECTORY is nil.
Does not clear `knot-info--version-warned'; the version warning
is intentionally one-shot per Emacs session even after manual
`g' refreshes invalidate the data cache."
  (if directory
      (remhash (file-truename directory) knot-info--cache)
    (clrhash knot-info--cache)))

(defun knot-info--project-name (&optional info)
  "Return the project name from INFO, falling back to prefix or \"knot\"."
  (let* ((info (or info (knot-info-current)))
         (project (alist-get 'project info)))
    (or (alist-get 'name project)
        (alist-get 'prefix project)
        "knot")))

(defun knot-info--worktree-suffix (&optional info)
  "Return \" [<basename>]\" when INFO's worktree differs from the project name.
Worktree-keyed rather than branch-keyed: the on-disk checkout location
is stable, while a branch label can flip under it without moving the
buffer's `default-directory'.  Suffix appears only when the worktree
directory basename differs from the project name (case-insensitive),
so single-worktree users see no change."
  (let* ((info (or info (knot-info-current)))
         (project (knot-info--project-name info))
         (root (knot-info--project-root info))
         (basename (and root (file-name-nondirectory
                              (directory-file-name root)))))
    (when (and basename
               (not (string-empty-p basename))
               (not (string-equal-ignore-case basename project)))
      (format " [%s]" basename))))

(defun knot-info--project-root (&optional info)
  "Return the project root path from INFO."
  (let* ((info (or info (knot-info-current)))
         (paths (alist-get 'paths info)))
    (alist-get 'project_root paths)))


;;;; Id display + buttonize (knot-id module)

(defun knot-id-format (id &optional title)
  "Return a display string for ID, optionally followed by TITLE.
The id substring is propertized with `knot-id'."
  (let ((label (propertize (or id "") 'face 'knot-id)))
    (if (and title (not (string-empty-p title)))
        (format "%s  %s" label title)
      label)))

(defun knot-id--regexp ()
  "Return a regexp matching ticket and document ids for the current project.
A ticket id followed by `-d<suffix>' matches as the whole document
id; any other trailing `-<suffix>' is left out of the match.  The
pattern is derived from `knot info --json's `project.prefix';
falls back to a generic lowercase-prefix shape when info is
unavailable."
  (let ((prefix (or (alist-get 'prefix
                               (alist-get 'project (knot-info-current)))
                    "[a-z][a-z0-9]*")))
    (concat "\\<" (regexp-quote prefix)
            "-01[0-9a-z]+\\(?:-d[0-9a-z]+\\)?\\>")))

(defun knot-id--document-p (id)
  "Return non-nil when ID, a `knot-id--regexp' match, is document-shaped."
  (string-match-p "-01[0-9a-z]+-d[0-9a-z]+\\'" id))

(defun knot-id--button-action (button)
  "Open the show buffer for BUTTON's `knot-id' property.
When invoked from a `knot-show-mode' or `knot-document-mode'
buffer, the calling buffer is recorded as the destination's
back-buffer so `q' walks the drill-in chain."
  (let ((id (button-get button 'knot-id))
        (back (and (derived-mode-p 'knot-show-mode 'knot-document-mode)
                   (current-buffer))))
    (when (and id (not (string-empty-p id)))
      (knot-show--open id nil nil back))))

(define-button-type 'knot-id
  'help-echo "RET: open ticket"
  'follow-link t
  'face 'knot-id
  'action #'knot-id--button-action)

(defun knot-id-buttonize-region (beg end)
  "Buttonize every ticket and document id in [BEG, END].
A document id becomes a `knot-document' text-button carrying the
id in its `knot-document-id' property; a ticket id becomes a
`knot-id' text-button carrying the id in its `knot-id' property."
  (save-excursion
    (let ((re (knot-id--regexp)))
      (goto-char beg)
      (while (re-search-forward re end t)
        (let ((mb (match-beginning 0))
              (me (match-end 0))
              (id (match-string-no-properties 0)))
          (if (knot-id--document-p id)
              (make-text-button mb me
                                :type 'knot-document
                                'knot-document-id id)
            (make-text-button mb me
                              :type 'knot-id
                              'knot-id id)))))))

(defun knot--id-at-point ()
  "Return the ticket or document id at point, or nil.
Point may be on or adjacent to the id, mirroring the feel of
`find-file-at-point'."
  (when (thing-at-point-looking-at (knot-id--regexp))
    (match-string-no-properties 0)))

;;;###autoload
(defun knot-find-id-at-point ()
  "Open the buffer for the knot ticket or document id under point.
A ticket id opens its show buffer, a document id its document
buffer.  With no id at point, signal `user-error'.  The calling
buffer is recorded as the opened buffer's back-buffer so `q'
returns to it, including when that buffer already existed."
  (interactive)
  (let ((id (knot--id-at-point)))
    (unless id
      (user-error "No knot id at point"))
    (if (knot-id--document-p id)
        (knot-document--open id (current-buffer))
      (knot-show--open id nil nil (current-buffer)))))


;;;; Dispatch transient (knot-dispatch module)

;;;###autoload (autoload 'knot "knot" "Open the knot dispatch transient." t)
(transient-define-prefix knot ()
  "Dispatch transient for knot."
  ["Views"
   ("l" "list"      knot-list)
   ("r" "ready"     knot-ready)
   ("b" "blocked"   knot-blocked)]
  ["Create"
   ("c" "create"    knot-create)
   ("C" "quick"     knot-create-quick)]
  ["Other"
   ("o" "closed"    knot-closed)
   ("i" "info"      knot-info-show)
   ("g" "refresh"   knot-refresh)])

;;;###autoload
(defalias 'knot-status #'knot
  "Dispatch entry alias.  Bind `C-c k' (or similar) to `knot' or `knot-status'.")


;;;; View entry points (l/r/b/o suffixes on the dispatch transient)

;;;###autoload
(defun knot-ready ()
  "Open the project's list buffer at the `ready' view."
  (interactive)
  (knot-list--open 'ready))

;;;###autoload
(defun knot-blocked ()
  "Open the project's list buffer at the `blocked' view."
  (interactive)
  (knot-list--open 'blocked))

;;;###autoload
(defun knot-closed ()
  "Open the project's list buffer at the `closed' view."
  (interactive)
  (knot-list--open 'closed))

;;;; Info viewer

(defun knot-info-show ()
  "Pop a buffer summarizing the cached info envelope for this project."
  (interactive)
  (let* ((info (knot-info-current))
         (project (knot-info--project-name info))
         (project-root (knot-info--project-root info))
         (buf-name (format "*knot-info: %s%s*" project
                           (or (knot-info--worktree-suffix info) "")))
         (inhibit-read-only t))
    (with-current-buffer (get-buffer-create buf-name)
      (knot-info-mode)
      (setq-local default-directory
                  (file-name-as-directory (or project-root default-directory)))
      (erase-buffer)
      (knot-info--render info)
      (goto-char (point-min)))
    (pop-to-buffer buf-name)))

(defun knot-info--render (info)
  "Render INFO into the current buffer as a human-readable summary."
  (let* ((project (alist-get 'project info))
         (paths   (alist-get 'paths info))
         (defaults (alist-get 'defaults info))
         (allowed  (alist-get 'allowed_values info))
         (counts   (alist-get 'counts info)))
    (insert (format "Project:        %s\n"
                    (or (alist-get 'name project) "(unnamed)")))
    (insert (format "Prefix:         %s\n"
                    (or (alist-get 'prefix project) "(unset)")))
    (insert (format "CLI version:    %s\n"
                    (or (alist-get 'knot_version project) "(unknown)")))
    (insert (format "Project root:   %s\n"
                    (or (alist-get 'project_root paths) "(unknown)")))
    (insert (format "Config path:    %s\n"
                    (or (alist-get 'config_path paths) "(unknown)")))
    (insert (format "Tickets dir:    %s\n"
                    (or (alist-get 'tickets_path paths) "(unknown)")))
    (insert "\nDefaults:\n")
    (insert (format "  type:        %s\n" (alist-get 'default_type defaults)))
    (insert (format "  priority:    %s\n" (alist-get 'default_priority defaults)))
    (insert (format "  mode:        %s\n" (alist-get 'default_mode defaults)))
    (insert (format "  assignee:    %s\n"
                    (or (alist-get 'effective_create_assignee defaults)
                        (alist-get 'default_assignee defaults)
                        "(none)")))
    (insert "\nAllowed values:\n")
    (insert (format "  statuses:    %s\n"
                    (string-join (alist-get 'statuses allowed) ", ")))
    (insert (format "  types:       %s\n"
                    (string-join (alist-get 'types allowed) ", ")))
    (insert (format "  modes:       %s\n"
                    (string-join (alist-get 'modes allowed) ", ")))
    (let ((range (alist-get 'priority_range allowed)))
      (insert (format "  priority:    %s..%s\n"
                      (alist-get 'min range)
                      (alist-get 'max range))))
    (insert "\nCounts:\n")
    (insert (format "  live:        %s\n" (alist-get 'live_count counts)))
    (insert (format "  archive:     %s\n" (alist-get 'archive_count counts)))
    (insert (format "  total:       %s\n" (alist-get 'total_count counts)))))

(defvar knot-info-mode-map
  (let ((map (make-sparse-keymap)))
    (set-keymap-parent map special-mode-map)
    (keymap-set map "?" #'knot)
    (keymap-set map "g" #'knot-refresh)
    map)
  "Keymap for `knot-info-mode'.")

(define-derived-mode knot-info-mode special-mode "Knot-Info"
  "Major mode for the knot info buffer.")


;;;; List view (knot-list module — list/ready/blocked/closed with switching)

(defconst knot-list--views '(list ready blocked closed)
  "Symbols naming every view the list buffer can render.")

(defvar-local knot-list--view 'list
  "Symbol naming the active view in this `knot-list-mode' buffer.
One of `knot-list--views'.")

(defvar-local knot-list--filters nil
  "Active filter alist for this `knot-list-mode' buffer.
Each entry is (KEY . VALUE) where KEY is a symbol from
`knot-list--filter-keys' and VALUE is a string (or t / nil for
the boolean `acceptance-complete' filter).  Filters with nil or
empty-string values are treated as unset.")

(defvar-local knot-list--show-deferred nil
  "Non-nil when this `knot-list-mode' buffer shows deferred tickets.
Off in a new buffer, kept across view switches and refresh, and
cleared by `knot-list-clear-filters'.  The closed view ignores it.")

(defconst knot-list--filter-keys
  '(mode type status tag assignee priority parent closure component limit acceptance-complete)
  "Filter keys accepted by the list views, in display order.")

(defconst knot-list--filter-cli-flags
  '((mode                . "--mode")
    (type                . "--type")
    (status              . "--status")
    (tag                 . "--tag")
    (assignee            . "--assignee")
    (priority            . "--priority")
    (parent              . "--parent")
    (closure             . "--closure")
    (component           . "--component")
    (limit               . "--limit")
    (acceptance-complete . "--acceptance-complete"))
  "Map from filter key to the CLI flag string.")

(defun knot-list--view-accepts-p (view key)
  "Return non-nil when VIEW accepts filter KEY.
The closed view drops two keys; every other view accepts every
key.  `component' is exposed by the CLI only on list/ready/blocked
(the closed command has no --component; ADR 0014), so a `component'
filter carried into the closed view is pruned by
`knot-list--effective-filters' here and silently restored on return
to a live view.  KEY `deferred' stands for the show-deferred toggle,
which the closed view ignores the same way.  `parent' does not
exercise this divergence: --parent is accepted by all four list
views."
  (not (and (eq view 'closed) (memq key '(component deferred)))))

(defun knot-list--filter-string-value (value)
  "Return VALUE as a non-empty filter string, or nil when unset."
  (cond
   ((null value) nil)
   ((stringp value) (and (not (string-empty-p value)) value))
   ((numberp value) (number-to-string value))
   ((eq value t) "true")
   (t nil)))

(defun knot-list--effective-filters (view filters)
  "Return FILTERS pruned to entries accepted by VIEW with usable values."
  (cl-loop for (key . value) in filters
           for canonical = (knot-list--filter-string-value value)
           when (and canonical (knot-list--view-accepts-p view key))
           collect (cons key canonical)))

(defun knot-list--build-args (view filters &optional deferred)
  "Return CLI argv for VIEW with FILTERS applied.
Drops filters whose values are nil/empty or that VIEW does not
accept.  DEFERRED, the project's deferred status, adds the deferred
tickets a live view leaves out: it joins a status filter as one more
--status, and with no status filter every non-terminal status goes
as --status.  The closed view ignores it."
  (let* ((effective (knot-list--effective-filters view filters))
         (args (list (symbol-name view))))
    (dolist (entry effective)
      (let* ((key (car entry))
             (value (cdr entry))
             (flag (cdr (assq key knot-list--filter-cli-flags))))
        (setq args (append args (list flag value)))))
    (when (and deferred (knot-list--view-accepts-p view 'deferred))
      (let ((statuses
             (if (assq 'status effective)
                 (list deferred)
               (let ((terminal (knot-info-allowed-values 'terminal_statuses)))
                 (seq-remove (lambda (status) (member status terminal))
                             (knot-info-allowed-values 'statuses))))))
        (dolist (status statuses)
          (setq args (append args (list "--status" status))))))
    args))

;;;; Sort state (knot-list module)

(defconst knot-list--sort-keys
  '(id title priority status type mode created updated closed)
  "Keys accepted by the sort transient and persisted in `knot-list--sort'.
`closed' reads the close-time stamp the CLI emits on terminal rows —
distinct from the `closed' status value and the `closed' view.  Live
rows carry no such stamp, so the key is only offered in the closed
view (see `knot-list-sort').")

(defconst knot-list--view-default-sort
  '((list    priority . t)
    (ready   priority . t)
    (blocked priority . t)
    (closed  closed   . nil))
  "Initial sort applied per view when the buffer-local sort is unset.
Each entry is (VIEW KEY . ASCENDING-P).  Used by
`knot-list--effective-sort' to resolve a nil `knot-list--sort'.
The closed view defaults to close-time descending so the rendered
order reproduces the one `knot closed' already emits (the CLI sorts
by `:closed' descending); sorting those rows by `updated' instead
would let a post-close note float a ticket above tickets closed
after it.")

(defconst knot-list--column->sort-key
  '(("ID"     . id)
    ("Status" . status)
    ("Pri"    . priority)
    ("Mode"   . mode)
    ("Type"   . type)
    ("Age"    . updated)
    ("Title"  . title))
  "Map from `tabulated-list-format' column name to a `knot-list--sort' key.
Used to hydrate `knot-list--sort' after the built-in `S' binding mutates
`tabulated-list-sort-key'.  \"Assignee\" and \"AC\" are sortable as
columns but absent from the sort key set; `S' on those columns reorders
the buffer without updating `knot-list--sort'.  \"Age\" aliases to
`updated' so column-header sort uses the underlying ISO timestamp
rather than the rendered string (which would order `1m < 1w < 2w`).

The map is view-independent by design.  In the closed view the Age
cell renders from `closed' (`knot-list--age-cell') while `S' on that
column still sorts by `updated', so the rows land in an order the
cells do not explain — the header chip reads `sort=updated↓' to say
so.  The alternative, a per-view map, would give one column two sort
keys; the closed view's default sort already reaches close-time
order without touching a column header.")

(defvar-local knot-list--rows nil
  "Cached raw rows from the most recent CLI fetch.
Reused by `knot-list--rerender' so a sort change does not run a fresh
subprocess.")

(defvar-local knot-list--sort nil
  "Buffer-local sort state: (KEY-SYMBOL . ASCENDING-P) or nil.
When nil, the active view's entry in `knot-list--view-default-sort'
applies.  KEY-SYMBOL is one of `knot-list--sort-keys'.  ASCENDING-P
non-nil means ascending; nil means descending.")

(defvar-local knot-list--last-table-sort-key nil
  "Last value `knot-list--rerender' wrote to `tabulated-list-sort-key'.
Used by `knot-list--hydrate-sort-from-table' to detect mutation by the
built-in `S' binding since the previous render.")

(defvar-local knot-list--marks nil
  "Dired-style mark set for this `knot-list-mode' buffer.
List of ticket id strings.  Survives refresh / filter / sort
changes; cleared by `knot-list--open' on view switch and by
`knot-list-unmark-all'.  After every render, intersected with the
rendered row set (`knot-list--repaint-marks'), so ids that fall
out of view silently drop.")

(defvar-local knot-list--mark-overlays nil
  "Overlays painting the `knot-marked' face on rows in `knot-list--marks'.
Recreated from scratch by `knot-list--repaint-marks' on every
repaint; never managed incrementally.")

(defun knot-list--effective-sort ()
  "Return the active sort: pinned `knot-list--sort' or the view default."
  (or knot-list--sort
      (cdr (assq knot-list--view knot-list--view-default-sort))))

(defun knot-list--sort-natural-direction (key)
  "Return the natural ASCENDING-P when KEY is first picked from the transient.
Time-valued keys (`created', `updated', `closed') default to descending
so recent tickets surface first; everything else defaults to ascending."
  (if (memq key '(created updated closed)) nil t))

(defun knot-list--cmp-values (a b)
  "Return -1, 0, or 1 comparing A and B (strings, numbers, or nil).
nil sorts before non-nil; numbers before strings when types differ.

This is direction-symmetric: nil leads when ascending and trails when
descending, uniformly across every sort key.  Under `closed' that
diverges from the CLI, which sinks stamp-less tickets last regardless
of direction — but only after \\[knot-list-sort] `d' flips the closed
view off its descending default, where the two agree.  Kept uniform
deliberately rather than special-cased per key."
  (cond
   ((equal a b) 0)
   ((null a) -1)
   ((null b) 1)
   ((and (numberp a) (numberp b))
    (if (< a b) -1 1))
   ((and (stringp a) (stringp b))
    (if (string< a b) -1 1))
   ((numberp a) -1)
   ((numberp b) 1)
   (t 0)))

(defun knot-list--compare-rows (key asc-p)
  "Return a comparator that sorts row alists by KEY with id-asc tiebreak.
Ties on KEY are broken by ascending id, matching the server-side order
used by `knot ready' / `knot list'."
  (lambda (a b)
    (let* ((va (alist-get key a))
           (vb (alist-get key b))
           (c (knot-list--cmp-values va vb))
           (final (if (zerop c)
                      (knot-list--cmp-values (alist-get 'id a)
                                             (alist-get 'id b))
                    c)))
      (if asc-p (< final 0) (> final 0)))))

(defun knot-list--apply-sort (rows)
  "Return ROWS sorted by `knot-list--effective-sort'."
  (let* ((eff (knot-list--effective-sort))
         (key (car eff))
         (asc-p (cdr eff)))
    (sort (copy-sequence rows) (knot-list--compare-rows key asc-p))))

(defun knot-list--sort->table-key (sort)
  "Return the `tabulated-list-sort-key' equivalent for SORT, or nil.
Returns nil when SORT's key has no matching column (`created' /
`updated' / `closed'), so the column-header sort indicator stays blank
for those — including the closed view's `closed' default."
  (let* ((key (car sort))
         (asc-p (cdr sort))
         (col (car (rassq key knot-list--column->sort-key))))
    (when col (cons col (not asc-p)))))

(defun knot-list--hydrate-sort-from-table ()
  "Adopt an externally-set `tabulated-list-sort-key' into `knot-list--sort'.
External mutation = the built-in `S' binding from
`tabulated-list-mode-map'.  We compare `tabulated-list-sort-key' to
`knot-list--last-table-sort-key' (what rerender most recently wrote);
a mismatch on a recognized column means S was used since the last
render.  S on \"Assignee\" or \"AC\" hits this branch but produces no
sort-key symbol, so `knot-list--sort' is left untouched."
  (let ((actual tabulated-list-sort-key))
    (when (and actual
               (not (equal actual knot-list--last-table-sort-key)))
      (let* ((col (car actual))
             (flip (cdr actual))
             (sym (cdr (assoc col knot-list--column->sort-key))))
        (when sym
          (setq knot-list--sort (cons sym (not flip))))))))

(defun knot-list--header-line (view filters &optional sort count)
  "Render the header-line string for VIEW with active FILTERS.
When SORT is non-nil, render its key + direction between the view tag
and the filter chips (e.g. \"[ready] sort=priority↑ mode=afk\").
When COUNT is non-nil, render it as a bare integer immediately after
the view tag (e.g. \"[ready] 12 sort=priority↑ mode=afk\").
When `knot-list--show-deferred' is on, deferral is on in the
project and VIEW accepts it, appends `+deferred' after the filter
chips.
When `knot-list--marks' is non-empty, appends a right-aligned
`[N marked]' chunk via an inline `:align-to' display spec, so the
operational mark state sits visually apart from the filter context.
`mode-line-format-right-align' cannot be used here: its
underlying helper hardcodes a lookup in `mode-line-format' and so
miscomputes the right edge when invoked from `header-line-format'."
  (let* ((view-tag (propertize (format "[%s]" view)
                               'face 'mode-line-emphasis))
         (count-tag (when count
                      (propertize (format "%d" count) 'face 'shadow)))
         (sort-tag (when sort
                     (propertize
                      (format "sort=%s%s"
                              (car sort)
                              (if (cdr sort) "↑" "↓"))
                      'face 'shadow)))
         (effective (knot-list--effective-filters view filters))
         (flag-strs (mapcar (lambda (entry)
                              (format "%s=%s"
                                      (substring
                                       (cdr (assq (car entry)
                                                  knot-list--filter-cli-flags))
                                       2)
                                      (cdr entry)))
                            effective))
         (filter-part (if flag-strs
                          (string-join flag-strs " ")
                        (propertize "(no filters)" 'face 'shadow)))
         (deferred-tag (when (and knot-list--show-deferred
                                  (knot-deferral-on-p)
                                  (knot-list--view-accepts-p view 'deferred))
                         "+deferred"))
         (left (string-join (delq nil (list view-tag count-tag sort-tag
                                            filter-part deferred-tag))
                            " "))
         (marks-tag (when knot-list--marks
                      (propertize (format "[%d marked]"
                                          (length knot-list--marks))
                                  'face 'mode-line-emphasis))))
    (if marks-tag
        (concat left
                (propertize " " 'display
                            `(space :align-to
                                    (- right ,(string-width marks-tag))))
                marks-tag)
      left)))

(defvar knot-list-mode-map
  (let ((map (make-sparse-keymap)))
    (set-keymap-parent map tabulated-list-mode-map)
    (keymap-set map "?" #'knot)
    (keymap-set map "l" #'knot-list-view-list)
    (keymap-set map "r" #'knot-list-view-ready)
    (keymap-set map "b" #'knot-list-view-blocked)
    (keymap-set map "c" #'knot-list-view-closed)
    (keymap-set map "f" #'knot-list-filter)
    (keymap-set map "F" #'knot-list-clear-filters)
    (keymap-set map "o" #'knot-list-sort)
    (keymap-set map "g" #'knot-refresh)
    (keymap-set map "RET" #'knot-list-show-at-point)
    (keymap-set map "s" #'knot-start)
    (keymap-set map "x" #'knot-close)
    (keymap-set map "z" #'knot-defer-toggle)
    (keymap-set map "K" #'knot-delete)
    (keymap-set map "," #'knot-update-from-show)
    (keymap-set map "m" #'knot-list-mark)
    (keymap-set map "u" #'knot-list-unmark)
    (keymap-set map "U" #'knot-list-unmark-all)
    (keymap-set map "D" #'knot-deps-transient)
    (keymap-set map "L" #'knot-links-transient)
    (keymap-set map "T" #'knot-tags-transient)
    map)
  "Keymap for `knot-list-mode'.")

(defun knot-list-show-at-point ()
  "Open the show buffer for the ticket on the current list row.
Stashes the originating list buffer + row id (for `]'/`[')
and records the list buffer as the destination's back-buffer
(for `q')."
  (interactive)
  (unless (derived-mode-p 'knot-list-mode)
    (user-error "knot-list-show-at-point: not in a knot-list-mode buffer"))
  (let ((id (tabulated-list-get-id)))
    (unless id
      (user-error "knot-list: no ticket on this line"))
    (knot-show--open id (current-buffer) id (current-buffer))))

(defun knot-list--format (docs-width)
  "Return the list buffer's `tabulated-list-format'.
DOCS-WIDTH, when non-nil, adds an unsortable DOCS column of that
width after CHLD."
  (vconcat
   '(("CC"        4 t)
     ("ID"       17 t)
     ("Status"   13 t)
     ("Pri"       4 t :right-align t)
     ("Mode"      5 t)
     ("Type"      9 t)
     ("Assignee" 10 t)
     ("Age"       5 t)
     ("AC"        5 t)
     ("CHLD"      5 t))
   (when docs-width
     (list (list "DOCS" docs-width nil)))
   '(("LEV"       4 t :right-align t)
     ("CPL"       4 t :right-align t)
     ("Title"     0 t))))

(define-derived-mode knot-list-mode tabulated-list-mode "Knot-List"
  "Major mode for the knot list buffer.

A single project-scoped buffer renders any of the list / ready /
blocked / closed views (see `knot-list--view').  `l', `r', `b',
`c' switch view in place; `f' opens the filter transient; `F'
clears active filters; `o' opens the sort transient; `g' re-fetches.

\\{knot-list-mode-map}"
  (setq tabulated-list-format (knot-list--format nil))
  (setq tabulated-list-padding 1)
  ;; `tabulated-list-sort-key' is set per-render from
  ;; `knot-list--effective-sort'; leaving it nil here avoids a
  ;; spurious S-hydrate match on the very first render.
  (setq tabulated-list-sort-key nil)
  ;; Free the header-line for view / filter status; column headers
  ;; render as the first row of the buffer body instead.
  (setq-local tabulated-list-use-header-line nil)
  (tabulated-list-init-header)
  (add-hook 'tabulated-list-revert-hook #'knot-list--render nil t)
  (when knot-pixel-scroll
    (pixel-scroll-precision-mode 1)))

(defun knot-list--buffer-name (project &optional info)
  "Return the canonical list buffer name for PROJECT, scoped to INFO's worktree."
  (format "*knot-list: %s%s*" project
          (or (knot-info--worktree-suffix info) "")))

(defun knot-list--ensure-buffer (info)
  "Return (or create) the list buffer for INFO, initialized in `knot-list-mode'."
  (let* ((project (knot-info--project-name info))
         (project-root (knot-info--project-root info))
         (buffer (get-buffer-create (knot-list--buffer-name project info))))
    (with-current-buffer buffer
      (unless (derived-mode-p 'knot-list-mode)
        (knot-list-mode))
      (setq-local default-directory
                  (file-name-as-directory (or project-root default-directory))))
    buffer))

(defun knot-list--render ()
  "Refetch and redisplay the current buffer's view, preserving point.
Uses buffer-local `knot-list--view', `knot-list--filters' and
`knot-list--show-deferred'.  The raw CLI rows are cached in
`knot-list--rows' so subsequent sort changes (via the sort
transient) can re-render without another subprocess.
Hydrates `knot-list--sort' from `tabulated-list-sort-key' first so a
preceding `S' keypress is preserved across the refetch."
  (unless (derived-mode-p 'knot-list-mode)
    (user-error "knot-list--render: not in a knot-list-mode buffer"))
  (knot-list--hydrate-sort-from-table)
  (let ((args (knot-list--build-args
               knot-list--view knot-list--filters
               (and knot-list--show-deferred (knot-deferral-on-p)))))
    (setq knot-list--rows (knot-cli-call args)))
  (knot-list--rerender))

(defun knot-list--rerender ()
  "Redisplay from `knot-list--rows' with the active sort applied.
Point restoration is delegated to `tabulated-list-print' with
REMEMBER-POS=t, which anchors on the row id and preserves column.
Does not hydrate from `tabulated-list-sort-key'; sort transient
suffixes set `knot-list--sort' directly and want their pick to win,
and the refresh path (`knot-list--render') hydrates beforehand for
the `S' case."
  (unless (derived-mode-p 'knot-list-mode)
    (user-error "knot-list--rerender: not in a knot-list-mode buffer"))
  (let* ((sorted (knot-list--apply-sort knot-list--rows))
         (eff (knot-list--effective-sort))
         (docs (seq-some (lambda (row) (alist-get 'doc_types row))
                         knot-list--rows)))
    (setq tabulated-list-entries
          (mapcar (lambda (row) (knot-list--row row docs)) sorted))
    (setq tabulated-list-sort-key (knot-list--sort->table-key eff))
    (setq knot-list--last-table-sort-key tabulated-list-sort-key)
    ;; DOCS shows only while some row owns a document, as in the CLI.
    (setq tabulated-list-format
          (knot-list--format
           (and docs
                (apply #'max (length "DOCS")
                       (mapcar (lambda (row)
                                 (length (knot-list--docs-cell row)))
                               knot-list--rows)))))
    (tabulated-list-init-header)
    (tabulated-list-print t)
    (knot-list--repaint-marks)))

(defun knot-list--clear-mark-overlays ()
  "Delete every overlay in `knot-list--mark-overlays' and reset the list."
  (mapc #'delete-overlay knot-list--mark-overlays)
  (setq knot-list--mark-overlays nil))

(defun knot-list--repaint-marks ()
  "Re-paint mark glyph + face for every row whose id is in `knot-list--marks'.
Walks the printed buffer, sets each row's padding-column tag to
`*' or a single space, and overlays the `knot-marked' face on
marked rows.  Also intersects `knot-list--marks' with the
rendered row set so stranded ids silently drop, and refreshes
the header-line so the `[N marked]' chunk reflects the post-
intersect count."
  (knot-list--clear-mark-overlays)
  (let ((rendered nil))
    (save-excursion
      (let ((inhibit-read-only t))
        (goto-char (point-min))
        (while (not (eobp))
          (let ((id (tabulated-list-get-id)))
            (when id
              (push id rendered)
              (if (member id knot-list--marks)
                  (progn
                    (tabulated-list-put-tag "*")
                    (let ((ov (make-overlay (line-beginning-position)
                                            (min (point-max)
                                                 (1+ (line-end-position))))))
                      (overlay-put ov 'face 'knot-marked)
                      (overlay-put ov 'evaporate t)
                      (push ov knot-list--mark-overlays)))
                (tabulated-list-put-tag " "))))
          (forward-line 1))))
    (setq knot-list--marks
          (cl-intersection knot-list--marks rendered :test #'equal)))
  (setq header-line-format
        (knot-list--header-line knot-list--view knot-list--filters
                                (knot-list--effective-sort)
                                (length knot-list--rows))))

(defun knot-list--region-row-bounds ()
  "Return (BEG . END) covering every full line touched by the active region.
END is the position at the start of the line after the last row
the region overlaps."
  (let* ((beg (save-excursion
                (goto-char (region-beginning))
                (line-beginning-position)))
         (end (save-excursion
                (goto-char (region-end))
                (if (bolp) (point) (line-beginning-position 2)))))
    (cons beg end)))

(defun knot-list--apply-to-region (fn)
  "Call FN with each row id whose line is covered by the active region.
Deactivates the mark after iterating."
  (let* ((bounds (knot-list--region-row-bounds))
         (beg (car bounds))
         (end (cdr bounds)))
    (save-excursion
      (goto-char beg)
      (while (< (point) end)
        (let ((id (tabulated-list-get-id)))
          (when id (funcall fn id)))
        (forward-line 1))))
  (deactivate-mark))

(defun knot-list--mark-add (id)
  "Add ID to `knot-list--marks' (idempotent, equal-based)."
  (when id
    (cl-pushnew id knot-list--marks :test #'equal)))

(defun knot-list--mark-remove (id)
  "Remove ID from `knot-list--marks' (no-op when absent)."
  (when id
    (setq knot-list--marks (delete id knot-list--marks))))

(defun knot-list-mark ()
  "Mark the row at point, or every row touched by the active region.
Without a region, advances point one line after marking so a
sequence of `m' presses builds up a contiguous selection.
With a region, marks every overlapping row and deactivates the
region."
  (interactive)
  (unless (derived-mode-p 'knot-list-mode)
    (user-error "knot-list-mark: not in a knot-list-mode buffer"))
  (if (use-region-p)
      (knot-list--apply-to-region #'knot-list--mark-add)
    (knot-list--mark-add (tabulated-list-get-id))
    (forward-line 1))
  (knot-list--repaint-marks))

(defun knot-list-unmark ()
  "Unmark the row at point, or every row touched by the active region.
Without a region, advances point one line after unmarking."
  (interactive)
  (unless (derived-mode-p 'knot-list-mode)
    (user-error "knot-list-unmark: not in a knot-list-mode buffer"))
  (if (use-region-p)
      (knot-list--apply-to-region #'knot-list--mark-remove)
    (knot-list--mark-remove (tabulated-list-get-id))
    (forward-line 1))
  (knot-list--repaint-marks))

(defun knot-list-unmark-all ()
  "Clear the entire `knot-list--marks' set in the current buffer."
  (interactive)
  (unless (derived-mode-p 'knot-list-mode)
    (user-error "knot-list-unmark-all: not in a knot-list-mode buffer"))
  (setq knot-list--marks nil)
  (knot-list--repaint-marks))

(defun knot-list--open (view)
  "Display the project's list buffer at VIEW.
Creates the buffer when absent; otherwise reuses it and switches
view in place (preserving active filters where the destination
view accepts them).  Clears `knot-list--marks' since the row set
is conceptually different across views."
  (let* ((info (knot-info-current))
         (buffer (knot-list--ensure-buffer info)))
    (with-current-buffer buffer
      (setq knot-list--view view)
      (setq knot-list--marks nil)
      (knot-list--render))
    (pop-to-buffer-same-window buffer)))

;;;###autoload
(defun knot-list ()
  "Open the project's list buffer at the default `list' view."
  (interactive)
  (knot-list--open 'list))

(defun knot-list-view-list ()
  "Switch the current list buffer to the `list' view."
  (interactive)
  (knot-list--open 'list))

(defun knot-list-view-ready ()
  "Switch the current list buffer to the `ready' view."
  (interactive)
  (knot-list--open 'ready))

(defun knot-list-view-blocked ()
  "Switch the current list buffer to the `blocked' view."
  (interactive)
  (knot-list--open 'blocked))

(defun knot-list-view-closed ()
  "Switch the current list buffer to the `closed' view."
  (interactive)
  (knot-list--open 'closed))

(defun knot-list--row (row &optional docs)
  "Build a tabulated-list entry from a single ROW alist.
DOCS non-nil adds the DOCS cell after CHLD."
  (let* ((id        (or (alist-get 'id row) ""))
         (title     (or (alist-get 'title row) ""))
         (status    (alist-get 'status row))
         (priority  (alist-get 'priority row))
         (mode      (alist-get 'mode row))
         (type      (alist-get 'type row))
         (assignee  (or (alist-get 'assignee row) ""))
         (age-cell  (knot-list--age-cell row))
         (ac-cell   (knot-list--ac-cell row))
         (chld-cell (knot-list--chld-cell row)))
    (list id
          (vconcat
           (list (knot-list--metric-cell row 'cc)
                 (knot-format-propertize id 'knot-id)
                 (knot-format-status status)
                 (knot-format-priority priority)
                 (knot-format-mode mode)
                 (knot-format-type type)
                 assignee
                 age-cell
                 ac-cell
                 chld-cell)
           (when docs
             (list (knot-list--docs-cell row)))
           (list (knot-list--metric-cell row 'leverage)
                 (knot-list--metric-cell row 'coupling)
                 title)))))

(defun knot-list--docs-cell (row)
  "Return the DOCS column text for ROW.
ROW's `doc_types' joined by commas, or \"-\" when it owns none."
  (let ((types (alist-get 'doc_types row)))
    (if types (string-join types ",") "-")))

(defun knot-list--ac-cell (row)
  "Return the AC column text for ROW.
Empty acceptance lists render as \"-\"."
  (let ((ac (alist-get 'acceptance row)))
    (if (and (listp ac) ac)
        (let ((total (length ac))
              (done  (cl-count-if (lambda (a) (alist-get 'done a)) ac)))
          (format "%d/%d" done total))
      "-")))

(defun knot-list--metric-cell (row field)
  "Return ROW's integer FIELD (`leverage'/`coupling'/`cc') as text, else \"-\".
The CLI emits these scalars only on list/ready/blocked rows; closed
rows omit them, so an absent field renders \"-\".  A present value
(including 0) renders as its integer.  `cc' additionally carries an
explicit null for singleton components, which renders \"-\" the same
way an absent field does."
  (let ((v (alist-get field row)))
    (if (numberp v) (number-to-string v) "-")))

(defun knot-list--chld-cell (row)
  "Return the CHLD column text for ROW.
Reads the pre-computed `children_terminal'/`children_total' scalars
from the umbrella rollup (the CLI emits them only on umbrella rows);
non-umbrella rows render \"-\".  Unlike `knot-list--ac-cell', this
does not derive counts client-side."
  (let ((total (alist-get 'children_total row)))
    (if (numberp total)
        (format "%d/%d" (or (alist-get 'children_terminal row) 0) total)
      "-")))

(defun knot-list--cursor-umbrella-id ()
  "Return the ticket id at point when its row is an umbrella, else nil.
Reads the already-rendered CHLD cell from the tabulated-list entry
at point — a non-\"-\" cell marks the row as having children — and
returns that row's id via `tabulated-list-get-id'.  Requires no
extra CLI call.  Degrades to nil when the CHLD column is absent or
point is not on an umbrella row."
  (let* ((entry (tabulated-list-get-entry))
         (idx (cl-position "CHLD" tabulated-list-format
                           :key #'car :test #'string=))
         (cell (and entry idx (< idx (length entry)) (aref entry idx))))
    (when (and (stringp cell) (not (string= cell "-")))
      (tabulated-list-get-id))))

(defun knot-list--age-days (updated-iso &optional now)
  "Return integer days between UPDATED-ISO and NOW.
NOW defaults to `current-time'.  Returns nil for nil/blank/unparseable
UPDATED-ISO so the renderer's bucketing function falls back to \"-\".
Negative deltas (clock skew) clamp to 0."
  (when (and (stringp updated-iso) (not (string-empty-p updated-iso)))
    (let* ((parsed (ignore-errors (parse-iso8601-time-string updated-iso))))
      (when parsed
        (max 0 (floor (/ (float-time (time-subtract (or now (current-time))
                                                    parsed))
                         86400)))))))

(defun knot-list--format-age-days (days)
  "Render DAYS as a bucketed age string matching the CLI's `format-age-days'.
<14d → Nd, 14-42d → Nw (floor by 7), >42d → Nm (floor by 30).
Nil DAYS renders as \"-\" so columns stay aligned."
  (cond
   ((null days) "-")
   ((< days 14) (format "%dd" days))
   ((<= days 42) (format "%dw" (/ days 7)))
   (t (format "%dm" (/ days 30)))))

(defun knot-list--age-cell (row)
  "Return the Age column text for ROW, computed client-side.
Ages from ROW's `closed' stamp when it carries one, else from
`updated'.  The choice is row-driven, not view-driven, so a closed
ticket reads the same wherever it surfaces — the closed view and a
live view narrowed by `--status closed' agree.  For an archived
ticket, time-since-close is the meaningful age; its `updated' clock
keeps ticking on post-close notes and edits that say nothing about
when the work ended."
  (knot-list--format-age-days
   (knot-list--age-days (or (alist-get 'closed row)
                            (alist-get 'updated row)))))


;;;; Filter transient (knot-list module)

(defun knot-list--current-filter-value (key)
  "Return the current buffer-local value for filter KEY, or nil."
  (cdr (assq key knot-list--filters)))

(defun knot-list--set-filter (key value)
  "Set filter KEY to VALUE in the current buffer's filter alist.
A nil or empty-string VALUE removes the entry."
  (setq knot-list--filters
        (assq-delete-all key knot-list--filters))
  (when (knot-list--filter-string-value value)
    (push (cons key value) knot-list--filters)))

(defun knot-list--read-from-allowed (prompt field current)
  "Prompt for one of FIELD's allowed values, defaulting to CURRENT."
  (let ((choices (cons "" (knot-info-allowed-values field))))
    (completing-read prompt choices nil nil nil nil (or current ""))))

(defun knot-list--read-free-string (prompt current)
  "Prompt for a free-form filter value, defaulting to CURRENT."
  (read-string prompt nil nil (or current "")))

(defun knot-list--read-tag (prompt current)
  "Prompt for a single tag with completion over the project tag union.
Candidates come from `knot--all-project-tags' (live tickets); free
input is allowed, so a tag that does not exist yet still works.
CURRENT pre-fills the minibuffer so RET keeps the active filter;
deleting the text and RET clears it."
  (let ((choices (cons "" (knot--all-project-tags))))
    (completing-read prompt choices nil nil (or current ""))))

(defun knot-list--read-limit (current)
  "Prompt for an integer limit, defaulting to CURRENT.
Empty input clears the limit."
  (let* ((raw (read-string "limit (empty to clear): "
                           nil nil (and current (format "%s" current)))))
    (cond
     ((or (null raw) (string-empty-p raw)) nil)
     ((string-match-p "\\`[0-9]+\\'" raw) raw)
     (t (user-error "knot-list: --limit must be a non-negative integer")))))

(defun knot-list--read-acceptance-complete (current)
  "Prompt for an --acceptance-complete value (`true' / `false' / unset)."
  (let* ((choices '("" "true" "false"))
         (default (or current "")))
    (let ((pick (completing-read
                 "acceptance-complete (empty to clear): "
                 choices nil t default)))
      (if (string-empty-p pick) nil pick))))

(defun knot-list--read-priority (current)
  "Prompt for a `--priority' value, defaulting to CURRENT.
Choices come from `allowed_values.priority_range' on `knot info'
\(typically 0..4).  Empty input clears the filter."
  (let* ((range (knot-info-allowed-values 'priority_range))
         (min (alist-get 'min range))
         (max (alist-get 'max range))
         (nums (when (and (numberp min) (numberp max))
                 (mapcar #'number-to-string (number-sequence min max))))
         (choices (cons "" nums))
         (default (or (and current (format "%s" current)) "")))
    (let ((pick (completing-read
                 (format "priority (%s..%s, empty to clear): "
                         (or min "?") (or max "?"))
                 choices nil t default)))
      (if (string-empty-p pick) nil pick))))

(defun knot-list-filter-set-mode ()
  "Prompt for `--mode' and update the active filter."
  (interactive)
  (knot-list--set-filter
   'mode (knot-list--read-from-allowed
          "mode: " 'modes (knot-list--current-filter-value 'mode)))
  (knot-list--render))

(defun knot-list-filter-set-type ()
  "Prompt for `--type' and update the active filter."
  (interactive)
  (knot-list--set-filter
   'type (knot-list--read-from-allowed
          "type: " 'types (knot-list--current-filter-value 'type)))
  (knot-list--render))

(defun knot-list-filter-set-status ()
  "Prompt for `--status' and update the active filter."
  (interactive)
  (knot-list--set-filter
   'status (knot-list--read-from-allowed
            "status: " 'statuses (knot-list--current-filter-value 'status)))
  (knot-list--render))

(defun knot-list-filter-set-tag ()
  "Prompt for `--tag' and update the active filter.
Completes over the project tag union from `knot--all-project-tags';
free input is allowed."
  (interactive)
  (knot-list--set-filter
   'tag (knot-list--read-tag
         "tag: " (knot-list--current-filter-value 'tag)))
  (knot-list--render))

(defun knot-list-filter-set-assignee ()
  "Prompt for `--assignee' and update the active filter."
  (interactive)
  (knot-list--set-filter
   'assignee (knot-list--read-free-string
              "assignee: " (knot-list--current-filter-value 'assignee)))
  (knot-list--render))

(defun knot-list-filter-set-priority ()
  "Prompt for `--priority' and update the active filter."
  (interactive)
  (knot-list--set-filter
   'priority (knot-list--read-priority
              (knot-list--current-filter-value 'priority)))
  (knot-list--render))

(defun knot-list-filter-set-limit ()
  "Prompt for `--limit' and update the active filter."
  (interactive)
  (knot-list--set-filter
   'limit (knot-list--read-limit
           (knot-list--current-filter-value 'limit)))
  (knot-list--render))

(defun knot-list-filter-set-acceptance-complete ()
  "Prompt for `--acceptance-complete' and update the active filter."
  (interactive)
  (knot-list--set-filter
   'acceptance-complete
   (knot-list--read-acceptance-complete
    (knot-list--current-filter-value 'acceptance-complete)))
  (knot-list--render))

(defun knot-list-filter-set-parent (&optional include-closed)
  "Prompt for `--parent' and update the active filter.
Delegates to `knot-update--read-parent' for `id  title' completion
over umbrella tickets only (those with children); with a prefix
argument, \\[universal-argument], closed/archived umbrellas are
appended.  The minibuffer pre-fills with the umbrella id at point
when the cursor sits on an umbrella row, else the active parent
filter, else empty — so `,P RET' on an umbrella applies it
immediately.  Deleting the text and RET clears the filter."
  (interactive "P")
  (knot-list--set-filter
   'parent (knot-update--read-parent
            (or (knot-list--cursor-umbrella-id)
                (knot-list--current-filter-value 'parent))
            include-closed nil t))
  (knot-list--render))

(defun knot-list-filter-set-closure (&optional clear)
  "Scope the active view to the closure of the current marks-or-cursor seeds.
Seeds are read from buffer context, never typed: the marked
tickets in display order if any, otherwise the ticket under point
— the same rule every bulk operation uses (see
`knot-update--ticket-ids').  The view is filtered to the
undirected transitive closure of those seeds over
parent/deps/links; the CLI default of all three axes applies
\(`--via' is not surfaced).  Setting closure clears any active
component filter (the two are mutually exclusive in the CLI).
With a prefix argument, \\[universal-argument], clear only the
closure filter, leaving other active filters intact."
  (interactive "P")
  (unless clear
    (knot-list--set-filter 'component nil))
  (knot-list--set-filter
   'closure (and (not clear)
                 (string-join (knot-update--ticket-ids) ",")))
  (knot-list--render))

(defun knot-list-filter-set-component (&optional clear)
  "Scope the active view to the live-induced component of one seed.
The seed is read from buffer context, never typed: the ticket
under point, or the single marked ticket.  Unlike `--closure',
`--component' takes exactly one id, so more than one mark is
ambiguous and refuses with a message (unmark to a single seed
first).  The view is filtered to the seed's live-induced
connected component over parent/deps/links (closed
non-conductive; ADR 0014).  `--component' is unavailable in the
closed view (the CLI rejects it there) — pressing this there is a
no-op with a message.  Setting component clears any active
closure filter (the two are mutually exclusive in the CLI).  With
a prefix argument, \\[universal-argument], clear only the
component filter, leaving other active filters intact."
  (interactive "P")
  (cond
   (clear
    (knot-list--set-filter 'component nil)
    (knot-list--render))
   ((eq knot-list--view 'closed)
    (message "knot: --component is not available in the closed view"))
   ((> (length knot-list--marks) 1)
    (message "knot: --component takes a single seed; unmark to one row"))
   (t
    (knot-list--set-filter 'closure nil)
    (knot-list--set-filter 'component (car (knot-update--ticket-ids)))
    (knot-list--render))))

(defun knot-list-toggle-deferred ()
  "Show or hide deferred tickets in this list buffer, in every live view.
Signals a `user-error' when deferral is off in this project."
  (interactive)
  (knot--require-deferral)
  (setq knot-list--show-deferred (not knot-list--show-deferred))
  (knot-list--render))

(defun knot-list-clear-filters ()
  "Clear every active filter on the current list buffer and re-render.
Hides deferred tickets again too."
  (interactive)
  (setq knot-list--filters nil)
  (setq knot-list--show-deferred nil)
  (knot-list--render))

(transient-define-prefix knot-list-filter ()
  "Filter the active list view.

Each suffix prompts for the matching CLI filter value, updates
the buffer-local filter state, and re-renders.  `c' scopes the
view to the component of the single marks-or-cursor seed and `C'
to the closure of the marks-or-cursor seeds (both no-prompt;
`C-u c'/`C-u C' clear them; the two are mutually exclusive, so
setting one clears the other).  `d' shows or hides deferred
tickets, and is hidden when deferral is off.  `R' clears every
filter at once."
  ["Filter"
   ("m" "mode"                  knot-list-filter-set-mode)
   ("t" "type"                  knot-list-filter-set-type)
   ("s" "status"                knot-list-filter-set-status)
   ("T" "tag"                   knot-list-filter-set-tag)
   ("a" "assignee"              knot-list-filter-set-assignee)
   ("p" "priority"              knot-list-filter-set-priority)
   ("P" "parent"                knot-list-filter-set-parent)
   ("c" "component"             knot-list-filter-set-component)
   ("C" "closure"               knot-list-filter-set-closure)
   ("l" "limit"                 knot-list-filter-set-limit)
   ("A" "acceptance-complete"   knot-list-filter-set-acceptance-complete)
   ("d" "show deferred"         knot-list-toggle-deferred
    :if knot-deferral-on-p)]
  ["Other"
   ("R" "clear all"             knot-list-clear-filters)])


;;;; Sort transient (knot-list module)

(defun knot-list--set-sort-key (key)
  "Pin the active sort to KEY using its natural direction and rerender.
Sort is applied client-side over the cached `knot-list--rows', so this
does not run a fresh CLI subprocess."
  (setq knot-list--sort
        (cons key (knot-list--sort-natural-direction key)))
  (knot-list--rerender))

(defun knot-list-sort-by-id ()
  "Sort the active list view by id."
  (interactive)
  (knot-list--set-sort-key 'id))

(defun knot-list-sort-by-title ()
  "Sort the active list view by title."
  (interactive)
  (knot-list--set-sort-key 'title))

(defun knot-list-sort-by-priority ()
  "Sort the active list view by priority."
  (interactive)
  (knot-list--set-sort-key 'priority))

(defun knot-list-sort-by-status ()
  "Sort the active list view by status."
  (interactive)
  (knot-list--set-sort-key 'status))

(defun knot-list-sort-by-type ()
  "Sort the active list view by type."
  (interactive)
  (knot-list--set-sort-key 'type))

(defun knot-list-sort-by-mode ()
  "Sort the active list view by mode."
  (interactive)
  (knot-list--set-sort-key 'mode))

(defun knot-list-sort-by-created ()
  "Sort the active list view by created timestamp (descending by default)."
  (interactive)
  (knot-list--set-sort-key 'created))

(defun knot-list-sort-by-updated ()
  "Sort the active list view by updated timestamp (descending by default)."
  (interactive)
  (knot-list--set-sort-key 'updated))

(defun knot-list-sort-by-closed ()
  "Sort the active list view by close timestamp (descending by default)."
  (interactive)
  (knot-list--set-sort-key 'closed))

(defun knot-list--closed-view-p ()
  "Return non-nil when the current buffer renders the `closed' view."
  (and (derived-mode-p 'knot-list-mode)
       (eq knot-list--view 'closed)))

(defun knot-list-sort-toggle-direction ()
  "Flip the current sort direction without re-picking the key."
  (interactive)
  (let ((eff (knot-list--effective-sort)))
    (setq knot-list--sort (cons (car eff) (not (cdr eff))))
    (knot-list--rerender)))

(defun knot-list-sort-reset ()
  "Reset the buffer's sort to the active view's default."
  (interactive)
  (setq knot-list--sort nil)
  (knot-list--rerender))

(transient-define-prefix knot-list-sort ()
  "Sort the active list view.

Each \"Sort by\" suffix pins the buffer's sort key (using a natural
direction: descending for time-valued keys, ascending for the rest)
and re-renders the cached rows without a fresh CLI call.  `d' flips
direction without re-picking the key; `R' clears the buffer-local
sort so the active view's default applies.

`x' (closed) appears only in the closed view: the CLI stamps
`closed' on terminal rows only, so the key would collapse every
live row to nil and degenerate into the id tiebreak elsewhere."
  ["Sort by"
   ("i" "id"        knot-list-sort-by-id)
   ("t" "title"     knot-list-sort-by-title)
   ("p" "priority"  knot-list-sort-by-priority)
   ("s" "status"    knot-list-sort-by-status)
   ("T" "type"      knot-list-sort-by-type)
   ("m" "mode"      knot-list-sort-by-mode)
   ("c" "created"   knot-list-sort-by-created)
   ("u" "updated"   knot-list-sort-by-updated)
   ("x" "closed"    knot-list-sort-by-closed :if knot-list--closed-view-p)]
  ["Order"
   ("d" "toggle direction"      knot-list-sort-toggle-direction)
   ("R" "reset to view default" knot-list-sort-reset)])


;;;; Show buffer (knot-show module)

(defvar-local knot-show--id nil
  "Ticket id rendered in this `knot-show-mode' buffer.")

(defvar-local knot-show--data nil
  "Parsed `knot show --json' data alist for the current buffer.")

(defvar-local knot-show--origin-list-buffer nil
  "Originating `knot-list-mode' buffer, when opened from a list row.
Nil when reached via a buttonized id (dep / link / parent / body
reference) or via `M-x knot-show'.  Used by `]'/`[' to step
through siblings.")

(defvar-local knot-show--origin-list-id nil
  "Originating list row id captured when this show buffer was opened.")

(defvar-local knot-show--back-buffer nil
  "Buffer `knot-show-quit' should switch to when this show buffer is dismissed.
Forms the back-button chain: each entry stores the buffer that
opened this one (a list buffer when entered via RET on a row, a
show buffer when reached via a buttonized id).  `]'/`[' step
laterally without growing the chain.  Nil falls through to
`quit-window'.")

(defun knot-show--buffer-name (project id &optional info)
  "Return the canonical show buffer name for PROJECT and ID.
INFO scopes the buffer to its worktree."
  (format "*knot-show: %s%s · %s*" project
          (or (knot-info--worktree-suffix info) "") id))

(defvar knot-show-mode-map
  (let ((map (make-sparse-keymap)))
    (set-keymap-parent map special-mode-map)
    (keymap-set map "?" #'knot)
    (keymap-set map "g" #'knot-refresh)
    (keymap-set map "q" #'knot-show-quit)
    (keymap-set map "RET" #'knot-show-RET)
    (keymap-set map "+" #'knot-show-add-at-point)
    (keymap-set map "-" #'knot-show-remove-at-point)
    (keymap-set map "r" #'knot-show-retitle-ac)
    (keymap-set map "]" #'knot-show-next-ticket)
    (keymap-set map "[" #'knot-show-prev-ticket)
    (keymap-set map "," #'knot-update-from-show)
    (keymap-set map "s" #'knot-start)
    (keymap-set map "x" #'knot-close)
    (keymap-set map "z" #'knot-defer-toggle)
    (keymap-set map "K" #'knot-delete)
    (keymap-set map "e" #'knot-show-edit-description)
    (keymap-set map "d" #'knot-show-edit-design)
    (keymap-set map "b" #'knot-show-edit-body)
    (keymap-set map "n" #'knot-show-add-note)
    (keymap-set map "E" #'knot-show-edit-via-emacsclient)
    (keymap-set map "D" #'knot-deps-transient)
    (keymap-set map "L" #'knot-links-transient)
    (keymap-set map "T" #'knot-tags-transient)
    (keymap-set map "p" #'backward-button)
    (keymap-set map "TAB" #'forward-button)
    (keymap-set map "<backtab>" #'backward-button)
    map)
  "Keymap for `knot-show-mode'.")

(declare-function markdown-gfm-checkbox-after-change-function "markdown-mode")

(define-derived-mode knot-show-mode markdown-view-mode "Knot-Show"
  "Major mode for the knot show buffer.

Renders one ticket with markdown fontification, buttonized
ticket and document ids, and a per-line keymap on acceptance
criterion rows.

\\{knot-show-mode-map}"
  (setq-local truncate-lines nil)
  (visual-wrap-prefix-mode 1)
  ;; `markdown-mode' installs an after-change hook that buttonises
  ;; every GFM `- [ ]' / `- [x]' as its own task-list button.  Those
  ;; would shadow `knot-show-RET' on AC rows.  AC interaction is
  ;; owned by `knot-show-flip-ac' via the `knot-ac-title' text
  ;; property, so remove the hook for this buffer's lifetime.
  (remove-hook 'after-change-functions
               #'markdown-gfm-checkbox-after-change-function t)
  (setq buffer-read-only t))

(defun knot-show--ac-at-point ()
  "Return the `knot-ac-title' text property at point, or nil."
  (get-text-property (point) 'knot-ac-title))

(defun knot-show--ac-ordinal-at-point ()
  "Return the `knot-ac-ordinal' text property at point, or nil."
  (get-text-property (point) 'knot-ac-ordinal))

(defun knot-show-quit ()
  "Kill the show buffer and return to its back-buffer.

See `knot--quit-to-back-buffer'.  Killing is safe because
`knot-show--open' re-runs `knot show' and re-renders on every
visit, so there is no buffer-resident state to preserve.

The back-buffer chain is built on entry: opening a show buffer
from a list row records the list buffer; drilling in via a
buttonized id records the originating show buffer; `]'/`['
propagate the existing back-buffer without growing the chain."
  (interactive)
  (knot--quit-to-back-buffer knot-show--back-buffer))

(defun knot--quit-to-back-buffer (back)
  "Kill the current buffer, switching to BACK when it is live.
With no live BACK, fall back to `quit-window' with KILL non-nil."
  (let ((this (current-buffer)))
    (if (and back (buffer-live-p back))
        (progn (pop-to-buffer-same-window back)
               (kill-buffer this))
      (quit-window t))))

(defconst knot-show--field->command
  '((status   . knot-update-set-status)
    (type     . knot-update-set-type)
    (priority . knot-update-set-priority)
    (mode     . knot-update-set-mode)
    (assignee . knot-update-set-assignee)
    (tags     . knot-update-set-tags)
    (parent   . knot-update-set-parent))
  "Mapping from `knot-field' value-span symbols to update commands.
`knot-show-RET' looks up the `knot-field' text property at point
and dispatches to the matching `knot-update-set-*' command — the
RET-on-frontmatter-field path that complements the `,' transient.
Symbols match the keys passed to `knot-show--insert-field'.")

(defun knot-show-RET ()
  "Dispatch RET in a show buffer.

Precedence:
1. A `knot-id' or `knot-document' button at point wins (drills
   into that ticket or document).
2. An acceptance-criterion line at point flips its done state.
3. A document line at point opens that document.
4. Any other button at point is pushed.
5. A `knot-field' value span (status, type, priority, mode,
   assignee, tags, parent) dispatches to the matching
   `knot-update-set-*' command via `knot-show--field->command'.
6. Otherwise, errors with `nothing actionable at point'.

Step 5 only fires when no button overlaps the value span, so the
parent line's RET still drills into the buttonized id; use `,P'
to edit parent."
  (interactive)
  (let ((btn   (button-at (point)))
        (field (get-text-property (point) 'knot-field)))
    (cond
     ((and btn (or (button-get btn 'knot-id)
                   (button-get btn 'knot-document-id)))
      (push-button (point)))
     ((knot-show--ac-at-point)
      (knot-show-flip-ac))
     ((get-text-property (point) 'knot-document-id)
      (knot-document--open (get-text-property (point) 'knot-document-id)
                           (current-buffer)))
     (btn
      (push-button (point)))
     (field
      (let ((cmd (alist-get field knot-show--field->command)))
        (if cmd
            (call-interactively cmd)
          (user-error "knot-show: no update command for field %s" field))))
     (t
      (user-error "knot-show: nothing actionable at point")))))

(defun knot-show-flip-ac ()
  "Flip the acceptance criterion at point via `knot update --ac'."
  (interactive)
  (let ((title (knot-show--ac-at-point)))
    (unless title
      (user-error "knot-show: not on an acceptance criterion line"))
    (let* ((entry (cl-find-if (lambda (a) (equal title (alist-get 'title a)))
                              (alist-get 'acceptance knot-show--data)))
           (done (and entry (alist-get 'done entry))))
      (knot-cli-call (list "update" knot-show--id
                           "--ac" title
                           (if done "--undone" "--done")))
      (knot--after-mutation))))

(defun knot-show-add-ac ()
  "Prompt for a new acceptance criterion and add it via `--add-ac'."
  (interactive)
  (unless knot-show--id
    (user-error "knot-show: no ticket in this buffer"))
  (let ((title (read-string "New acceptance criterion: ")))
    (when (or (null title) (string-empty-p (string-trim title)))
      (user-error "knot-show: empty criterion title"))
    (knot-cli-call (list "update" knot-show--id "--add-ac" title))
    (knot--after-mutation)))

(defun knot-show-retitle-ac ()
  "Prompt for a new title for the acceptance criterion at point.
The prompt starts with the current title.  Sends
`knot update --ac <n> --retitle' with the criterion's position, so
a title that is all digits or repeated still names this criterion.
Blank input is refused and unchanged input writes nothing."
  (interactive)
  (let ((title (knot-show--ac-at-point))
        (ordinal (knot-show--ac-ordinal-at-point)))
    (unless title
      (user-error "knot-show: not on an acceptance criterion line"))
    (let ((new (read-string "Criterion title: " title)))
      (when (string-empty-p (string-trim new))
        (user-error "knot-show: empty criterion title"))
      (unless (equal new title)
        (knot-cli-call (list "update" knot-show--id
                             "--ac" (number-to-string ordinal)
                             "--retitle" new))
        (knot--after-mutation)))))

(defun knot-show--dep-id-at-point ()
  "Return the `knot-dep-id' text property at point, or nil."
  (get-text-property (point) 'knot-dep-id))

(defun knot-show--rdep-id-at-point ()
  "Return the `knot-rdep-id' text property at point, or nil.

`knot-rdep-id' rows live in the `## Blocking' section: each row's
id names a ticket that depends on this one, so removing the
relationship runs `knot undep' with the arguments swapped relative
to a `## Blockers' row."
  (get-text-property (point) 'knot-rdep-id))

(defun knot-show--link-id-at-point ()
  "Return the `knot-link-id' text property at point, or nil."
  (get-text-property (point) 'knot-link-id))

(defun knot-show--document-id-at-point ()
  "Return the `knot-document-id' text property at point, or nil.
Only a row in `## Documents' counts: a document id linked from
elsewhere in the buffer returns nil."
  (and (eq (knot-show--section-at-point) 'documents)
       (get-text-property (point) 'knot-document-id)))

(defun knot-show-remove-at-point ()
  "Remove the relationship, AC, tag, or document at point after confirmation.

Dispatches on the text properties added during render: a dep row
in `## Blockers' (`knot-dep-id') triggers `knot undep <this>
<row>'; a reverse-dep row in `## Blocking' (`knot-rdep-id')
triggers `knot undep <row> <this>'; a link row in `## Linked'
\(`knot-link-id') triggers `knot unlink'; an acceptance-criterion
line (`knot-ac-title') triggers `--remove-ac'; a document line in
`## Documents' (`knot-document-id') triggers `knot document
delete' after a y/n naming its type and title.  On the `tags:'
frontmatter line (`knot-field' == `tags') dispatches to
`knot-update-remove-tags' for delta removal.  Errors when none of
those properties is at point."
  (interactive)
  (let ((dep-id   (knot-show--dep-id-at-point))
        (rdep-id  (knot-show--rdep-id-at-point))
        (link-id  (knot-show--link-id-at-point))
        (ac       (knot-show--ac-at-point))
        (doc-id   (knot-show--document-id-at-point))
        (field    (get-text-property (point) 'knot-field))
        (id       (knot-update--ticket-id)))
    (cond
     ((eq field 'tags)
      (call-interactively #'knot-update-remove-tags))
     (dep-id
      (when (y-or-n-p (format "Remove dep %s from %s? " dep-id id))
        (knot-cli-call (list "undep" id dep-id))
        (knot--after-mutation)))
     (rdep-id
      (when (y-or-n-p
             (format "Remove dep %s from %s? " id rdep-id))
        (knot-cli-call (list "undep" rdep-id id))
        (knot--after-mutation)))
     (link-id
      (when (y-or-n-p (format "Remove link %s ↔ %s? " id link-id))
        (knot-cli-call (list "unlink" id link-id))
        (knot--after-mutation)))
     (ac
      (when (y-or-n-p (format "Remove acceptance criterion %S? " ac))
        (knot-cli-call (list "update" id "--remove-ac" ac))
        (knot--after-mutation)))
     (doc-id
      (let ((doc (cl-find-if (lambda (d) (equal doc-id (alist-get 'id d)))
                             (alist-get 'documents knot-show--data))))
        (when (y-or-n-p (knot-document--delete-prompt doc))
          (knot-cli-call (list "document" "delete" doc-id))
          (knot--after-mutation))))
     (t
      (user-error
       "knot-show: not on a dep, link, document, or acceptance criterion line")))))

(defun knot-show--section-at-point ()
  "Return the `knot-section' text property at point, or nil."
  (get-text-property (point) 'knot-section))

(defun knot-show-add-at-point ()
  "Add a thing based on the field or section at point.

When the `knot-field' text property at point is `tags' (the
`tags:' frontmatter value span), dispatches to
`knot-update-add-tags' for delta addition.

Otherwise reads the `knot-section' text property at point and
dispatches:

  `acceptance' → `knot-show-add-ac' (prompts for new AC title)
  `blockers'   → `knot-deps-add' (`knot dep <this> <to>')
  `linked'     → `knot-links-add' (`knot link <this> <to>')
  `blocking'   → `knot-show-add-rdep' (`knot dep <to> <this>')
  `documents'  → `knot-show-add-document' (capture for a new document)

When point is not in any of those fields or sections, pops
`knot-show-add-transient' so the action can still be chosen."
  (interactive)
  (if (eq (get-text-property (point) 'knot-field) 'tags)
      (call-interactively #'knot-update-add-tags)
    (pcase (knot-show--section-at-point)
      ('acceptance (call-interactively #'knot-show-add-ac))
      ('blockers   (call-interactively #'knot-deps-add))
      ('linked     (call-interactively #'knot-links-add))
      ('blocking   (call-interactively #'knot-show-add-rdep))
      ('documents  (call-interactively #'knot-show-add-document))
      (_           (call-interactively #'knot-show-add-transient)))))

(defun knot-show--step (direction)
  "Move to the row DIRECTION away in the originating list buffer.
Propagates the existing `knot-show--back-buffer' to the next
buffer so lateral stepping does not grow the back chain."
  (unless (and knot-show--origin-list-buffer
               (buffer-live-p knot-show--origin-list-buffer))
    (user-error "knot-show: no originating list buffer for ]/["))
  (let ((origin-buf knot-show--origin-list-buffer)
        (origin-id  knot-show--origin-list-id)
        (back       knot-show--back-buffer)
        (next-id nil))
    (with-current-buffer origin-buf
      ;; Linear scan: we anchor on origin-id and then step forward-line
      ;; DIRECTION to reach the neighbour row.  Not a pure goto-id; we
      ;; need the anchor's position to step from.
      (save-excursion
        (goto-char (point-min))
        (let ((found nil))
          (while (and (not found) (not (eobp)))
            (if (equal (tabulated-list-get-id) origin-id)
                (setq found t)
              (forward-line 1)))
          (when found
            (forward-line direction)
            (unless (or (eobp)
                        (and (< direction 0)
                             (equal (tabulated-list-get-id) origin-id)))
              (setq next-id (tabulated-list-get-id)))))))
    (unless next-id
      (user-error "knot-show: no %s ticket in originating list"
                  (if (> direction 0) "next" "previous")))
    (knot-show--open next-id origin-buf next-id back)))

(defun knot-show-next-ticket ()
  "Open the next ticket from the originating list buffer."
  (interactive)
  (knot-show--step 1))

(defun knot-show-prev-ticket ()
  "Open the previous ticket from the originating list buffer."
  (interactive)
  (knot-show--step -1))

(defun knot-show--render-relationship (label entries &optional relation-prop section-sym empty-placeholder)
  "Render a markdown section LABEL listing relationship ENTRIES.

When RELATION-PROP is non-nil, every row is propertized with that
symbol carrying the row's id, so commands at point (e.g. `-' for
undep / unlink) can identify which relationship they target.

When SECTION-SYM is non-nil, the section is always rendered — even
when ENTRIES is empty, in which case EMPTY-PLACEHOLDER is shown —
and the full rendered span (heading through trailing blank) is
propertized with `knot-section' set to SECTION-SYM, so
`knot-show-add-at-point' can dispatch by section.  When SECTION-SYM
is nil the section is skipped on empty ENTRIES (legacy behaviour,
used for `## Children')."
  (let ((non-empty (and entries (listp entries) entries)))
    (when (or non-empty section-sym)
      (let ((section-start (point)))
        (insert (format "## %s\n\n" label))
        (if non-empty
            (dolist (entry entries)
              (let* ((id     (alist-get 'id entry))
                     (title  (alist-get 'title entry))
                     (status (alist-get 'status entry))
                     (row-start (point)))
                (insert (format "- %s [%s] %s\n"
                                (or id "")
                                (or status "?")
                                (or title "")))
                (when (and relation-prop id)
                  (add-text-properties row-start (point)
                                       (list relation-prop id)))))
          (insert (format "%s\n" (or empty-placeholder "_(none)_"))))
        (insert "\n")
        (when section-sym
          (add-text-properties section-start (point)
                               (list 'knot-section section-sym)))))))

(defun knot-show--render-scalar-list (label items)
  "Insert a `**LABEL:** csv' line for ITEMS when ITEMS is a non-empty list.
Non-editable: no `knot-field' property is added.  Tags are
rendered separately via `knot-show--insert-field' so RET can edit
the list as a whole."
  (when (and items (listp items) (not (null items)))
    (insert (format "**%s:** %s\n" label (string-join items ", ")))))

(defun knot-show--render-relationship-ids (label ids inverse-entries)
  "Insert a `**LABEL:** csv' line for IDS, marking each id by referent role.
INVERSE-ENTRIES is the expanded array (`blockers' for `deps',
`linked' for `links') carrying `{id, title, status}' or
`{id, missing: true}' entries.  Each id whose matching entry has
a terminal status (per `(knot-info-allowed-values \\='terminal_statuses)')
gets `knot-show-terminal-ref'; missing referents get `knot-deps-missing';
everything else is rendered plain.  The face is applied via an
overlay rather than a text property so it survives font-lock
unfontification in the parent `markdown-view-mode' and composes on
top of the `knot-id' face that buttonization provides via the
`knot-id-button' category."
  (when (and ids (listp ids) (not (null ids)))
    (let ((terminal (knot-info-allowed-values 'terminal_statuses))
          (first t))
      (insert (format "**%s:** " label))
      (dolist (id ids)
        (if first
            (setq first nil)
          (insert ", "))
        (let* ((entry (seq-find (lambda (e) (equal (alist-get 'id e) id))
                                inverse-entries))
               (status (alist-get 'status entry))
               (missing (alist-get 'missing entry))
               (face (cond
                      (missing 'knot-deps-missing)
                      ((and status (member status terminal))
                       'knot-show-terminal-ref)
                      (t nil)))
               (start (point)))
          (insert id)
          (when face
            (let ((ov (make-overlay start (point))))
              (overlay-put ov 'face face)
              (overlay-put ov 'evaporate t)
              (overlay-put ov 'knot-show--relationship-face t)))))
      (insert "\n"))))

(defun knot-show--insert-field (field value)
  "Insert VALUE at point and annotate its character span with `knot-field' FIELD.
VALUE is coerced to a string (numbers stringified, nil rendered
as \"-\").  The value's span carries the `knot-field' text
property only; surrounding `**label:**' markup is left
unannotated so RET there falls through to the no-op user-error."
  (let ((p (point)))
    (insert (cond ((stringp value) value)
                  ((numberp value) (number-to-string value))
                  ((null value) "-")
                  (t (format "%s" value))))
    (add-text-properties p (point) (list 'knot-field field))))

(defconst knot-show--note-header-re
  "^\\*\\*\\([0-9]\\{4\\}-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9][^*[:space:]]*\\)\\*\\*$"
  "Regexp matching a `knot add-note' header line in a ticket body.
Deliberately strict — a whole line, bold-delimited, nothing else —
so instants quoted in prose or inside code fences are left alone.")

(defun knot-show--format-instant (iso)
  "Return ISO (a UTC instant string) rendered in the local timezone.
Formatted as `2026-06-23 22:53 -0300': minute precision, offset
always shown.  Returns ISO unchanged when it is not a string or
does not parse, so unexpected values are displayed verbatim
rather than blanked or guessed at.

Display only.  Tickets store UTC and the CLI emits UTC; nothing
parses the rendered form back."
  (or (and (stringp iso)
           ;; `parse-iso8601-time-string' clobbers the match data, which
           ;; `knot-show--localize-body-notes' relies on to advance.
           (save-match-data
             (let ((time (ignore-errors (parse-iso8601-time-string iso))))
               (and time (format-time-string "%Y-%m-%d %H:%M %z" time)))))
      iso))

(defun knot-show--localize-body-notes (body)
  "Return BODY with every note header line rendered in the local timezone.
Matches `knot-show--note-header-re'; all other text is untouched."
  (if (stringp body)
      (replace-regexp-in-string
       knot-show--note-header-re
       (lambda (m)
         (format "**%s**"
                 (knot-show--format-instant
                  (substring m 2 (- (length m) 2)))))
       body t t)
    body))

(defun knot-show--render (data)
  "Render DATA (the parsed `show' envelope) into the current buffer."
  (let ((inhibit-read-only t))
    (erase-buffer)
    (let* ((id        (alist-get 'id data))
           (title     (alist-get 'title data))
           (status    (alist-get 'status data))
           (type      (alist-get 'type data))
           (priority  (alist-get 'priority data))
           (mode      (alist-get 'mode data))
           (parent    (alist-get 'parent data))
           (assignee  (alist-get 'assignee data))
           (tags      (alist-get 'tags data))
           (deps      (alist-get 'deps data))
           (links     (alist-get 'links data))
           (external  (alist-get 'external_refs data))
           (created   (alist-get 'created data))
           (updated   (alist-get 'updated data))
           (closed    (alist-get 'closed data))
           (acceptance (alist-get 'acceptance data))
           (body      (alist-get 'body data))
           (blockers  (alist-get 'blockers data))
           (blocking  (alist-get 'blocking data))
           (children  (alist-get 'children data))
           (children-total    (alist-get 'children_total data))
           (children-terminal (alist-get 'children_terminal data))
           (linked    (alist-get 'linked data))
           (documents (alist-get 'documents data)))
      (insert (format "# %s\n\n" (or title "")))
      (insert (format "**id:** %s\n" (or id "")))
      (insert "**status:** ")
      (knot-show--insert-field 'status (or status "-"))
      (insert " · **type:** ")
      (knot-show--insert-field 'type (or type "-"))
      (insert " · **priority:** ")
      (knot-show--insert-field 'priority
                               (if (numberp priority) priority "-"))
      (insert " · **mode:** ")
      (knot-show--insert-field 'mode (or mode "-"))
      (insert "\n")
      (when (and assignee (not (string-empty-p assignee)))
        (insert "**assignee:** ")
        (knot-show--insert-field 'assignee assignee)
        (insert "\n"))
      (when (and parent (stringp parent) (not (string-empty-p parent)))
        (insert "**parent:** ")
        (knot-show--insert-field 'parent parent)
        (insert "\n"))
      (when (and tags (listp tags) tags)
        (insert "**tags:** ")
        (knot-show--insert-field 'tags (string-join tags ", "))
        (insert "\n"))
      (knot-show--render-relationship-ids "deps" deps blockers)
      (knot-show--render-relationship-ids "links" links linked)
      (knot-show--render-scalar-list "external" external)
      (when created
        (insert (format "**created:** %s\n" (knot-show--format-instant created))))
      (when updated
        (insert (format "**updated:** %s\n" (knot-show--format-instant updated))))
      ;; Only terminal tickets carry a close time, and it is the archive's
      ;; ordering key (`knot-list--view-default-sort'), so the closed view
      ;; sorts by a field that would otherwise appear nowhere in the UI.
      (when closed
        (insert (format "**closed:** %s\n" (knot-show--format-instant closed))))
      (insert "\n")
      (let ((ac-section-start (point)))
        (insert "## Acceptance Criteria\n\n")
        (if (and acceptance (listp acceptance) acceptance)
            (cl-loop
             for ac in acceptance
             for ordinal from 1
             do
             (let* ((ac-title (alist-get 'title ac))
                    (done     (alist-get 'done ac))
                    (start    (point)))
               (insert (format "- [%s] %s\n"
                               (if done "x" " ")
                               (or ac-title "")))
               (add-text-properties start (point)
                                    (list 'knot-ac-title ac-title
                                          'knot-ac-ordinal ordinal
                                          'knot-ac-done done))))
          (insert "_(no acceptance criteria)_\n"))
        (insert "\n")
        (add-text-properties ac-section-start (point)
                             (list 'knot-section 'acceptance)))
      (when (and body (stringp body) (not (string-empty-p body)))
        (let ((body (knot-show--localize-body-notes body)))
          (insert body)
          (unless (string-suffix-p "\n" body)
            (insert "\n")))
        (insert "\n"))
      (knot-show--render-relationship
       "Blockers" blockers 'knot-dep-id 'blockers "_(no blockers)_")
      (knot-show--render-relationship
       "Blocking" blocking 'knot-rdep-id 'blocking "_(not blocking any tickets)_")
      (knot-show--render-relationship
       (if (numberp children-total)
           (format "Children (%d/%d)" (or children-terminal 0) children-total)
         "Children")
       children)
      (knot-show--render-relationship
       "Linked" linked 'knot-link-id 'linked "_(no linked tickets)_")
      ;; The Documents section renders its own document buttons, so it
      ;; is left out of the region buttonization.
      (let ((documents-start (point)))
        (knot-id-buttonize-region (point-min) documents-start)
        (knot-show--render-documents documents)
        (add-text-properties documents-start (point)
                             (list 'knot-section 'documents))))))

(define-button-type 'knot-document
  'help-echo "RET: open document"
  'follow-link t
  'face 'knot-id
  'action #'knot-document--button-action)

(defun knot-document--button-action (button)
  "Open the document buffer for BUTTON's `knot-document-id' property.
The calling buffer is recorded as the document's back-buffer."
  (knot-document--open (button-get button 'knot-document-id)
                       (current-buffer)))

(defun knot-show--render-documents (documents)
  "Insert the `## Documents' section listing DOCUMENTS.
Each `- <type> · <title> · <id>' line carries the document id in
its `knot-document-id' property, and the id itself is a
`knot-document' button."
  (insert "## Documents\n\n")
  (if documents
      (dolist (doc documents)
        (let ((id (alist-get 'id doc))
              (line-start (point)))
          (insert (format "- %s · %s · "
                          (or (alist-get 'type doc) "")
                          (or (alist-get 'title doc) "")))
          (insert-text-button id :type 'knot-document 'knot-document-id id)
          (insert "\n")
          (add-text-properties line-start (point)
                               (list 'knot-document-id id))))
    (insert "_(no documents)_\n"))
  (insert "\n"))

(defun knot-show--open (id &optional origin-list-buffer origin-id back-buffer)
  "Open the show buffer for ID, reusing it when one already exists.

When ORIGIN-LIST-BUFFER is non-nil, the originating list buffer
and ORIGIN-ID (defaulting to ID) are stashed as buffer-locals so
`]'/`[' can step through siblings.  Drilling in via a buttonized
id from another show buffer passes neither, preserving the
existing stash.

When BACK-BUFFER is non-nil and not the destination buffer
itself, it is recorded as `knot-show--back-buffer' so
`knot-show-quit' (bound to `q') walks the entry chain.  Passing
the destination buffer (e.g. re-opening the same id) is treated
as nil to avoid self-loops."
  (let* ((info (knot-info-current))
         (project (knot-info--project-name info))
         (project-root (knot-info--project-root info))
         (data (knot-cli-call (list "show" id)))
         (real-id (or (alist-get 'id data) id))
         (buf-name (knot-show--buffer-name project real-id info))
         (buffer (get-buffer-create buf-name)))
    (with-current-buffer buffer
      (unless (derived-mode-p 'knot-show-mode)
        (knot-show-mode))
      (setq-local default-directory
                  (file-name-as-directory (or project-root default-directory)))
      (setq knot-show--id real-id)
      (setq knot-show--data data)
      (when origin-list-buffer
        (setq knot-show--origin-list-buffer origin-list-buffer
              knot-show--origin-list-id (or origin-id real-id)))
      (when (and back-buffer
                 (buffer-live-p back-buffer)
                 (not (eq back-buffer buffer)))
        (setq knot-show--back-buffer back-buffer))
      (knot-show--render data)
      (goto-char (point-min)))
    (pop-to-buffer-same-window buffer)
    buffer))

(defun knot-show--refresh ()
  "Re-fetch and re-render the current show buffer's ticket.
Preserves origin-list locals and point (clamped to buffer end)."
  (unless (derived-mode-p 'knot-show-mode)
    (user-error "knot-show--refresh: not in a knot-show-mode buffer"))
  (let* ((id knot-show--id)
         (data (knot-cli-call (list "show" id)))
         (pt (point)))
    (setq knot-show--data data)
    (knot-show--render data)
    (goto-char (min pt (point-max)))))

;;;###autoload
(defun knot-show (id)
  "Open the show buffer for ticket ID.
ID may be a partial id, resolved by the CLI."
  (interactive (list (read-string "id: ")))
  (knot-show--open id))


;;;; Document buffer (knot-document module)

(defvar-local knot-document--id nil
  "Document id rendered in this `knot-document-mode' buffer.")

(defvar-local knot-document--data nil
  "Parsed `document show' data rendered in this buffer.
Nil while the buffer shows the deleted notice.")

(defvar-local knot-document--back-buffer nil
  "Buffer `knot-document-quit' switches to when this buffer is dismissed.
Set to the buffer the document was opened from.  Nil falls
through to `quit-window'.")

(defun knot-document--buffer-name (project id &optional info)
  "Return the canonical document buffer name for PROJECT and ID.
INFO scopes the buffer to its worktree."
  (format "*knot-document: %s%s · %s*" project
          (or (knot-info--worktree-suffix info) "") id))

(defvar knot-document-mode-map
  (let ((map (make-sparse-keymap)))
    (set-keymap-parent map special-mode-map)
    (keymap-set map "?" #'knot)
    (keymap-set map "g" #'knot-refresh)
    (keymap-set map "q" #'knot-document-quit)
    (keymap-set map "," #'knot-document-transient)
    (keymap-set map "e" #'knot-document-edit-body)
    (keymap-set map "K" #'knot-document-delete)
    (keymap-set map "RET" #'push-button)
    (keymap-set map "TAB" #'forward-button)
    (keymap-set map "<backtab>" #'backward-button)
    map)
  "Keymap for `knot-document-mode'.")

(define-derived-mode knot-document-mode markdown-view-mode "Knot-Document"
  "Major mode for a read-only knot document buffer.

Renders one document from `knot document show --json': a header
with its title, type, owner, and timestamps, then its
markdown body.

\\{knot-document-mode-map}"
  (setq-local truncate-lines nil)
  (visual-wrap-prefix-mode 1)
  (setq buffer-read-only t))

(defun knot-document--render (data)
  "Render DATA (the parsed `document show' data) into the current buffer."
  (let ((inhibit-read-only t)
        (created (alist-get 'created data))
        (updated (alist-get 'updated data))
        (body    (alist-get 'body data)))
    (setq knot-document--data data)
    (erase-buffer)
    (insert (format "# %s\n\n" (or (alist-get 'title data) "")))
    (insert (format "**type:** %s\n" (or (alist-get 'type data) "-")))
    (insert (format "**ticket:** %s\n" (or (alist-get 'ticket data) "-")))
    (when created
      (insert (format "**created:** %s\n" (knot-show--format-instant created))))
    (when updated
      (insert (format "**updated:** %s\n" (knot-show--format-instant updated))))
    (insert "\n")
    (when (and (stringp body) (not (string-empty-p body)))
      (insert body)
      (unless (string-suffix-p "\n" body)
        (insert "\n")))
    (knot-id-buttonize-region (point-min) (point-max))))

(defun knot-document--render-deleted (id)
  "Replace the current buffer's contents with a notice that ID was deleted."
  (let ((inhibit-read-only t))
    (setq knot-document--data nil)
    (erase-buffer)
    (insert (format "# Document deleted\n\nDocument %s no longer exists.\n" id))))

(defun knot-document--open (id &optional back-buffer)
  "Open the document buffer for ID, reusing it when one already exists.
When BACK-BUFFER is live and not the document buffer itself, it is
recorded as `knot-document--back-buffer' so `q' returns to it.
Signals `user-error' without creating a buffer when the CLI
refuses, including when the document does not exist."
  (let* ((info (knot-info-current))
         (project-root (knot-info--project-root info))
         (data (knot-cli-call (list "document" "show" id)))
         (real-id (or (alist-get 'id data) id))
         (buffer (get-buffer-create
                  (knot-document--buffer-name
                   (knot-info--project-name info) real-id info))))
    (with-current-buffer buffer
      (unless (derived-mode-p 'knot-document-mode)
        (knot-document-mode))
      (setq-local default-directory
                  (file-name-as-directory (or project-root default-directory)))
      (setq knot-document--id real-id)
      (when (and back-buffer
                 (buffer-live-p back-buffer)
                 (not (eq back-buffer buffer)))
        (setq knot-document--back-buffer back-buffer))
      (knot-document--render data)
      (goto-char (point-min)))
    (pop-to-buffer-same-window buffer)
    buffer))

(defun knot-document--refresh ()
  "Re-fetch and re-render the current document buffer, keeping point.
When the document no longer exists, render a deleted notice in
place; any other CLI failure signals `user-error'."
  (unless (derived-mode-p 'knot-document-mode)
    (user-error "knot-document--refresh: not in a knot-document-mode buffer"))
  (let* ((env (knot-cli-call-envelope
               (list "document" "show" knot-document--id)))
         (error-obj (alist-get 'error env))
         (pt (point)))
    (cond
     ((alist-get 'ok env)
      (knot-document--render (alist-get 'data env)))
     ((equal (alist-get 'code error-obj) "doc_not_found")
      (knot-document--render-deleted knot-document--id))
     (t
      (knot-cli--signal-failure error-obj)))
    (goto-char (min pt (point-max)))))

(defun knot-document-quit ()
  "Kill the document buffer and return to its back-buffer.
Switches to `knot-document--back-buffer' when live, else falls back
to `quit-window'."
  (interactive)
  (knot--quit-to-back-buffer knot-document--back-buffer))

(defun knot-document--current-data ()
  "Return the document data rendered in this buffer.
On a buffer showing the deleted notice, fetch the document again,
so the CLI's refusal surfaces as `user-error'."
  (unless (derived-mode-p 'knot-document-mode)
    (user-error "knot-document: not in a knot-document-mode buffer"))
  (or knot-document--data
      (knot-cli-call (list "document" "show" knot-document--id))))

(defun knot-document--write (subcommand id doc body)
  "Run `knot document SUBCOMMAND ID' with DOC's title and type.
BODY goes on stdin."
  (knot-cli-call (list "document" subcommand id
                       "--title" (alist-get 'title doc)
                       "--type" (alist-get 'type doc))
                 body))

(defun knot-document--delete-prompt (doc)
  "Return the y/n prompt for deleting DOC, naming its type and title."
  (format "Delete %s document %S? "
          (alist-get 'type doc) (alist-get 'title doc)))

(defun knot-document-edit-body ()
  "Pop a capture buffer to edit this document's body.
`C-c C-c' commits via `knot document replace' with the title and
type this buffer showed when the capture opened, so a retitle or
retype committed in the meantime is reverted: last write wins."
  (interactive)
  (let ((data (knot-document--current-data)))
    (knot-capture--open knot-document--id 'document-replace
                        (or (alist-get 'body data) "")
                        (knot-capture--make-refresh-callback (current-buffer))
                        data)))

(defun knot-document--replace-field (field value)
  "Replace this document's FIELD (`title' or `type') with VALUE.
Re-fetches the document first and sends its current body and other
field unchanged, so edits made since this buffer rendered survive."
  (let* ((id knot-document--id)
         (fresh (knot-cli-call (list "document" "show" id)))
         (doc (cons (cons field value) fresh)))
    (knot-document--write "replace" id doc (or (alist-get 'body fresh) ""))
    (knot--after-mutation)))

(defun knot-document-retitle ()
  "Prompt for a new title and replace this document's title."
  (interactive)
  (let* ((current (alist-get 'title (knot-document--current-data)))
         (title (read-string "Document title: " current)))
    (when (string-empty-p (string-trim title))
      (user-error "knot-document: empty title"))
    (knot-document--replace-field 'title title)))

(defun knot-document-retype ()
  "Prompt for a new type and replace this document's type."
  (interactive)
  (let ((current (alist-get 'type (knot-document--current-data))))
    (knot-document--replace-field
     'type (knot-update--read-allowed (format-prompt "Document type" current)
                                     'doc_types current))))

(defun knot-document-delete ()
  "Delete this document after a y/n naming its type and title.
On success the owning ticket's show buffer replaces this buffer,
which is killed."
  (interactive)
  (let ((data (knot-document--current-data))
        (doc (current-buffer)))
    (when (y-or-n-p (knot-document--delete-prompt data))
      (knot-cli-call (list "document" "delete" knot-document--id))
      (let ((show (knot-show--open (alist-get 'ticket data))))
        (kill-buffer doc)
        (with-current-buffer show
          (knot--after-mutation))))))

(transient-define-prefix knot-document-transient ()
  "Retitle, retype, or edit the body of the document in this buffer."
  ["Document"
   ("t" "title" knot-document-retitle)
   ("y" "type"  knot-document-retype)
   ("e" "body"  knot-document-edit-body)])


;;;; Capture buffers (knot-capture module)

(defvar-local knot-capture--id nil
  "Id this capture buffer commits to.
The owning ticket's id for `document-add', the document's id for
`document-replace', and the ticket's id otherwise.")

(defvar-local knot-capture--field nil
  "Symbol naming the field this capture buffer commits to.
One of `description', `design', `body', `note', `document-add', or
`document-replace'.")

(defvar-local knot-capture--document nil
  "Alist holding the `title' and `type' a document capture commits.")

(defvar-local knot-capture--callback nil
  "Thunk called after a successful commit; nil to skip.
Used to refresh the originating show or document buffer.")

(defconst knot-capture--field->flag
  '((description . "--description")
    (design      . "--design")
    (body        . "--body"))
  "Mapping from capture-buffer field symbols to `knot update' flags.
Note: `note' commits via `knot add-note', not `knot update'.")

(defconst knot-capture--field->label
  '((description . "edit-description")
    (design      . "edit-design")
    (body        . "edit-body")
    (note        . "add-note")
    (document-add     . "add-document")
    (document-replace . "edit-document"))
  "Mapping from capture-buffer field symbols to buffer-name labels.")

(defvar knot-capture-mode-map
  (let ((map (make-sparse-keymap)))
    (keymap-set map "C-c C-c" #'knot-capture-commit)
    (keymap-set map "C-c C-k" #'knot-capture-discard)
    map)
  "Keymap for `knot-capture-mode'.")

(define-minor-mode knot-capture-mode
  "Minor mode for knot long-form capture buffers.

Carries the target id, field, and post-commit callback as
buffer-locals.  `C-c C-c' commits the buffer contents: a ticket
section or body goes as one argv element of `knot update
--<field>'; a note goes on stdin to `knot add-note', and a
document body on stdin to `knot document add' or `knot document
replace'.  No shell is involved.  `C-c C-k' discards without
writing."
  :lighter " Knot-Capture"
  :keymap knot-capture-mode-map)

(defun knot-capture--buffer-name (project id field &optional info)
  "Return the canonical capture buffer name for PROJECT, ID, and FIELD.
Scoped to INFO's worktree so drafts in one checkout aren't erased by
opening the same id's capture from another worktree."
  (let ((label (or (alist-get field knot-capture--field->label)
                   (symbol-name field))))
    (format "*knot-%s: %s%s · %s*" label project
            (or (knot-info--worktree-suffix info) "") id)))

(defun knot--fence-opener (line)
  "Return (CHAR . LENGTH) for the code fence LINE opens, or nil.
CommonMark's rule: three or more backticks or tildes, indented at
most three spaces; a backtick fence's info string holds no backtick."
  (when (string-match "\\` \\{0,3\\}\\(`\\{3,\\}\\|~\\{3,\\}\\)\\(.*\\)\\'" line)
    (let ((run (match-string 1 line))
          (info (match-string 2 line)))
      (unless (and (eq (aref run 0) ?`) (string-search "`" info))
        (cons (aref run 0) (length run))))))

(defun knot--fence-closes-p (fence line)
  "Return non-nil when LINE closes FENCE, a (CHAR . LENGTH) opener.
LINE closes it with a run of CHAR at least LENGTH long, indented at
most three spaces, with only whitespace after."
  (and (string-match "\\` \\{0,3\\}\\(`\\{3,\\}\\|~\\{3,\\}\\)[ \t]*\\'" line)
       (eq (aref (match-string 1 line) 0) (car fence))
       (>= (length (match-string 1 line)) (cdr fence))))

(defun knot--search-forward-unfenced (regexp)
  "Move to the next line, from point on, that REGEXP matches outside a fence.
REGEXP is matched with `looking-at' at each line start; a line inside
a fenced code block never matches, and fence delimiter lines count as
fenced.  Point must start at a line start outside any fence.  On a
match, leave point at the line's start with the match data set and
return point; otherwise leave point at the end of the buffer and
return nil."
  (let (fence found)
    (while (and (not found) (not (eobp)))
      (let ((line (buffer-substring-no-properties (point) (line-end-position))))
        (cond
         (fence (when (knot--fence-closes-p fence line) (setq fence nil)))
         ((setq fence (knot--fence-opener line)))
         ((looking-at regexp) (setq found (point)))))
      (unless found (forward-line 1)))
    found))

(defun knot-capture--extract-section (body section)
  "Extract the SECTION section's content from a markdown BODY string.
SECTION is a heading name (e.g. \"Description\").  Returns the
content between `## SECTION' and the next `## ' line, with trailing
whitespace trimmed; a heading line inside a fenced code block is
content, not a heading.  Returns the empty string when SECTION is
not present."
  (if (and body (stringp body))
      (with-temp-buffer
        (insert body)
        (goto-char (point-min))
        (let ((case-fold-search nil))
          (if (knot--search-forward-unfenced
               (concat "## " (regexp-quote section) "[ \t]*\n+"))
              (let ((start (match-end 0)))
                (goto-char start)
                (knot--search-forward-unfenced "## ")
                (string-trim-right
                 (buffer-substring-no-properties start (point))))
            "")))
    ""))

(defun knot-capture--make-refresh-callback (origin)
  "Return a thunk that refreshes ORIGIN's project after a capture commit.

ORIGIN is the show or document buffer the capture was launched from.  The
thunk re-enters ORIGIN (when still live) so the cross-buffer
walker sees the right `default-directory' / project scope, then
propagates to every visible knot.el buffer in the same project."
  (lambda ()
    (when (and origin (buffer-live-p origin))
      (with-current-buffer origin
        (when (derived-mode-p 'knot-show-mode 'knot-document-mode)
          (knot--after-mutation))))))

(defun knot-capture--open (id field prefill callback &optional document)
  "Pop a capture buffer for ID/FIELD prefilled with PREFILL.
CALLBACK is a thunk called after a successful commit.  DOCUMENT, an
alist, gives the `title' and `type' a document capture commits; the
header line names them."
  (let* ((info         (knot-info-current))
         (project      (knot-info--project-name info))
         (project-root (knot-info--project-root info))
         (buf-name     (knot-capture--buffer-name project id field info))
         (buffer       (get-buffer-create buf-name))
         (label        (or (alist-get field knot-capture--field->label)
                           (symbol-name field))))
    (with-current-buffer buffer
      (let ((inhibit-read-only t))
        (erase-buffer)
        (when (and prefill (stringp prefill) (not (string-empty-p prefill)))
          (insert prefill)))
      (setq-local default-directory
                  (file-name-as-directory
                   (or project-root default-directory)))
      (unless (derived-mode-p 'markdown-mode)
        (markdown-mode))
      (visual-wrap-prefix-mode 1)
      (knot-capture-mode 1)
      (setq knot-capture--id id
            knot-capture--field field
            knot-capture--callback callback
            knot-capture--document document)
      (set-buffer-modified-p nil)
      (goto-char (point-min))
      (setq header-line-format
            (format "knot · %s · %s · C-c C-c commit · C-c C-k cancel"
                    label
                    (if document
                        (format "%s · %s · %s" id (alist-get 'type document)
                                (alist-get 'title document))
                      id))))
    (pop-to-buffer buffer)
    buffer))

(defun knot-capture-commit ()
  "Commit the current capture buffer to its target ticket or document."
  (interactive)
  (unless knot-capture-mode
    (user-error "knot-capture: not in a knot-capture buffer"))
  (let* ((id       knot-capture--id)
         (field    knot-capture--field)
         (callback knot-capture--callback)
         (content  (buffer-substring-no-properties (point-min) (point-max))))
    (unless (and id (stringp id) (not (string-empty-p id)))
      (user-error "knot-capture: no target id in this buffer"))
    (pcase field
      ('note
       (when (string-empty-p (string-trim content))
         (user-error "knot-capture: empty note (use C-c C-k to discard)"))
       (knot-cli-call (list "add-note" id) content))
      ((or 'description 'design 'body)
       (let ((flag (alist-get field knot-capture--field->flag)))
         (knot-cli-call (list "update" id flag content))))
      ((or 'document-add 'document-replace)
       (knot-document--write (if (eq field 'document-add) "add" "replace")
                             id knot-capture--document content))
      (_ (user-error "knot-capture: unknown field %S" field)))
    (set-buffer-modified-p nil)
    (let ((buffer (current-buffer)))
      (quit-window t)
      (when (buffer-live-p buffer)
        (kill-buffer buffer)))
    (when (functionp callback)
      (funcall callback))))

(defun knot-capture-discard ()
  "Discard the current capture buffer without writing."
  (interactive)
  (unless knot-capture-mode
    (user-error "knot-capture: not in a knot-capture buffer"))
  (set-buffer-modified-p nil)
  (let ((buffer (current-buffer)))
    (quit-window t)
    (when (buffer-live-p buffer)
      (kill-buffer buffer))))


;;;; Show-buffer capture entry points

(defun knot-show--field-prefill (field)
  "Return the prefill content for FIELD from the show buffer's data.
For `body', the entire body field is returned verbatim; for
`description' and `design', the corresponding `## Section'
subtree is extracted.

Prefill comes from the stored data, so note headers appear as the
UTC instants they are — unlike the show buffer, which renders
them in the local timezone.  Capture buffers commit their text
back verbatim and must show what will be written."
  (let ((body (alist-get 'body knot-show--data)))
    (pcase field
      ('body        (or body ""))
      ('description (knot-capture--extract-section body "Description"))
      ('design      (knot-capture--extract-section body "Design"))
      (_ ""))))

(defun knot-show--open-capture (field)
  "Open a capture buffer for FIELD on the current show buffer's ticket."
  (let* ((id (knot-update--ticket-id))
         (prefill (knot-show--field-prefill field))
         (origin (current-buffer)))
    (knot-capture--open id field prefill
                        (knot-capture--make-refresh-callback origin))))

(defun knot-show-edit-description ()
  "Pop a capture buffer to edit this ticket's Description section.
Prefilled with the current `## Description' subtree; `C-c C-c'
commits via `knot update --description ...'."
  (interactive)
  (knot-show--open-capture 'description))

(defun knot-show-edit-design ()
  "Pop a capture buffer to edit this ticket's Design section.
Prefilled with the current `## Design' subtree; `C-c C-c'
commits via `knot update --design ...'."
  (interactive)
  (knot-show--open-capture 'design))

(defun knot-show-edit-body ()
  "Pop a capture buffer to edit this ticket's full body.
Prefilled with the current body; `C-c C-c' commits via
`knot update --body ...'.  Destructive (no `--force'); use git
to recover."
  (interactive)
  (knot-show--open-capture 'body))

(defun knot-show-add-note ()
  "Pop a capture buffer to append a note to the current ticket.
`C-c C-c' pipes the buffer contents via stdin to
`knot add-note <id>'."
  (interactive)
  (let* ((id (knot-update--ticket-id))
         (origin (current-buffer)))
    (knot-capture--open id 'note ""
                        (knot-capture--make-refresh-callback origin))))

(defun knot-show-add-document ()
  "Prompt for a title and type, then pop a capture buffer for a new document.
The type prompt preselects the project's default document type.
`C-c C-c' pipes the buffer contents via stdin to `knot document
add <id> --title ... --type ...'; an empty buffer commits an empty
document.  A blank title signals `user-error' before the capture
opens."
  (interactive)
  (let* ((id (knot-update--ticket-id))
         (origin (current-buffer))
         (title (read-string "Document title: ")))
    (when (string-empty-p (string-trim title))
      (user-error "knot-show: empty document title"))
    (let* ((default (knot-info-defaults 'default_doc_type))
           (type (knot-update--read-allowed
                  (format-prompt "Document type" default) 'doc_types default)))
      (knot-capture--open id 'document-add ""
                          (knot-capture--make-refresh-callback origin)
                          `((title . ,title) (type . ,type))))))

(defun knot-show-edit-via-emacsclient ()
  "Escape hatch: shell out to `knot edit <id>' with `EDITOR=emacsclient'.

Runs `knot edit' asynchronously with the child process's
`EDITOR' and `VISUAL' set to `knot-emacsclient-executable'.  The
ticket file opens in the running Emacs server; on `C-x #'
(`server-edit') the child process exits and this show buffer is
refreshed.  Requires the Emacs server to be running
(`server-start')."
  (interactive)
  (let* ((id     (knot-update--ticket-id))
         (origin (current-buffer)))
    (unless (and (fboundp 'server-running-p) (server-running-p))
      (user-error
       "knot-show: start the Emacs server first (M-x server-start) for `E'"))
    (let* ((program     (knot-cli--program))
           (emacsclient (or (executable-find knot-emacsclient-executable)
                            knot-emacsclient-executable))
           (process-environment
            (cons (concat "EDITOR=" emacsclient)
                  (cons (concat "VISUAL=" emacsclient)
                        process-environment))))
      (make-process
       :name (format "knot-edit-%s" id)
       :command (list program "edit" id)
       :buffer (generate-new-buffer
                (format " *knot-edit-%s*" id))
       :noquery t
       :sentinel
       (lambda (proc _event)
         (when (memq (process-status proc) '(exit signal))
           (let ((pbuf (process-buffer proc)))
             (when (buffer-live-p pbuf) (kill-buffer pbuf)))
           (when (and origin (buffer-live-p origin))
             (with-current-buffer origin
               (when (derived-mode-p 'knot-show-mode)
                 (knot--after-mutation))))))))))


;;;; Update transient (knot-update module)

(defun knot-update--ticket-id ()
  "Return the ticket id for the current update context, or signal `user-error'.
In `knot-show-mode' the buffer-local `knot-show--id' wins.  In
`knot-list-mode' the id is read from the row at point via
`tabulated-list-get-id', so the transient can mutate the
originating row without first drilling into a show buffer.
Errors when called from any other mode."
  (cond
   ((derived-mode-p 'knot-show-mode)
    (unless (and knot-show--id (not (string-empty-p knot-show--id)))
      (user-error "knot-update: no ticket id in this buffer"))
    knot-show--id)
   ((derived-mode-p 'knot-list-mode)
    (let ((id (tabulated-list-get-id)))
      (unless id
        (user-error "knot-update: no ticket on this line"))
      id))
   (t
    (user-error "knot-update: not in a knot-show-mode or knot-list-mode buffer"))))

(defun knot-list--marks-in-display-order ()
  "Return `knot-list--marks' filtered and ordered to match display order.
Walks the rendered buffer top-down and collects every id that
appears in `knot-list--marks', dropping stranded ids not present
in the rendered set."
  ;; Full-buffer walk: this collects *every* matching id in display
  ;; order, not a single target.  Not a goto-id pattern.
  (let (ordered)
    (save-excursion
      (goto-char (point-min))
      (while (not (eobp))
        (let ((id (tabulated-list-get-id)))
          (when (and id (member id knot-list--marks))
            (push id ordered)))
        (forward-line 1)))
    (nreverse ordered)))

(defun knot-update--ticket-ids ()
  "Return the list of ticket ids for the current update context.
In `knot-show-mode' returns a singleton list with the buffer-local
`knot-show--id'.  In `knot-list-mode' returns the marked ids in
display order when `knot-list--marks' is non-empty, otherwise a
singleton list with the row-at-point id.  Errors when called from
any other mode."
  (cond
   ((derived-mode-p 'knot-show-mode)
    (unless (and knot-show--id (not (string-empty-p knot-show--id)))
      (user-error "knot-update: no ticket id in this buffer"))
    (list knot-show--id))
   ((derived-mode-p 'knot-list-mode)
    (cond
     (knot-list--marks
      (or (knot-list--marks-in-display-order)
          (let ((id (tabulated-list-get-id)))
            (unless id
              (user-error "knot-update: no ticket on this line"))
            (list id))))
     (t
      (let ((id (tabulated-list-get-id)))
        (unless id
          (user-error "knot-update: no ticket on this line"))
        (list id)))))
   (t
    (user-error "knot-update: not in a knot-show-mode or knot-list-mode buffer"))))

(defun knot-update--current-field (field)
  "Return the current value for FIELD for the update context.
In `knot-show-mode' the buffer's parsed `knot-show--data' alist
wins.  In `knot-list-mode' a one-shot `knot show <id> --json' is
fetched to populate defaults, since list rows do not carry every
frontmatter field (tags / parent / assignee may be absent)."
  (cond
   ((derived-mode-p 'knot-show-mode)
    (alist-get field knot-show--data))
   ((derived-mode-p 'knot-list-mode)
    (let* ((id (tabulated-list-get-id))
           (data (and id (knot-cli-call (list "show" id)))))
      (alist-get field data)))))

(defun knot-update--commit-args (ids args)
  "Run `knot update <id> ARGS...' for each id in IDS, then refresh.
ARGS is a flat list of argv tokens appended after the id (e.g.
`(\"--status\" \"closed\")' or `(\"--add-tag\" \"a\" \"--add-tag\"
\"b\")').  IDS may be a single id string (single-id path: CLI
errors propagate as `user-error', short-circuiting the refresh) or
a list of id strings (bulk path: one subprocess per id with the
full ARGS, `user-error' from the CLI envelope is caught, recorded
as `(id . reason)' in a failure accumulator, and the loop
continues; `knot--after-mutation' runs exactly once after the
loop, and a summary `message' of the form `M: K ok' or `M: K ok,
F failed: <id> (reason), ...' fires).  Refresh propagates to every
visible knot.el buffer for this project via `knot--after-mutation'."
  (let* ((id-list (if (listp ids) ids (list ids)))
         (total (length id-list)))
    (cond
     ((= total 0)
      (user-error "knot-update: no ticket ids to update"))
     ((= total 1)
      (knot-cli-call (append (list "update" (car id-list)) args))
      (knot--after-mutation))
     (t
      (let ((ok-count 0)
            (failures nil))
        (dolist (id id-list)
          (condition-case err
              (progn
                (knot-cli-call (append (list "update" id) args))
                (setq ok-count (1+ ok-count)))
            (user-error
             (push (cons id (error-message-string err)) failures))))
        (knot--after-mutation)
        (let* ((failures (nreverse failures))
               (failure-str
                (when failures
                  (mapconcat (lambda (entry)
                               (format "%s (%s)" (car entry) (cdr entry)))
                             failures ", "))))
          (message
           (if failures
               (format "%d: %d ok, %d failed: %s"
                       total ok-count (length failures) failure-str)
             (format "%d: %d ok" total ok-count)))))))))

(defun knot-update--commit (ids flag value)
  "Thin shim over `knot-update--commit-args' for scalar FLAG/VALUE pairs.
Delegates to `knot-update--commit-args' with the argv vector
`(list FLAG VALUE)'.  See that function for fan-out and error
semantics."
  (knot-update--commit-args ids (list flag value)))

(defun knot-update--read-allowed (prompt field current)
  "Prompt for FIELD's allowed value, defaulting to CURRENT.
FIELD names an entry in `allowed_values' (e.g. `statuses',
`types', `modes')."
  (let ((choices (knot-info-allowed-values field))
        (default (and current (not (string-empty-p (format "%s" current)))
                      (format "%s" current))))
    (completing-read prompt choices nil t nil nil default)))

(defun knot-update--read-priority (current &optional count)
  "Prompt for a priority within `allowed_values.priority_range', default CURRENT.
When COUNT is a number > 1, the prompt gains a `(N marked)' chunk
and the default is suppressed so plain RET does not silently pick
a value."
  (let* ((range (knot-info-allowed-values 'priority_range))
         (min (alist-get 'min range))
         (max (alist-get 'max range))
         (choices (when (and (numberp min) (numberp max))
                    (mapcar #'number-to-string (number-sequence min max))))
         (bulk (and (numberp count) (> count 1)))
         (default (and (not bulk) (numberp current) (number-to-string current)))
         (prompt (if bulk
                     (format "priority (%d marked, %s..%s): "
                             count (or min "?") (or max "?"))
                   (format "priority (%s..%s): "
                           (or min "?") (or max "?"))))
         (raw (completing-read prompt choices nil t nil nil default)))
    (unless (string-match-p "\\`[0-9]+\\'" raw)
      (user-error "knot-update: priority must be a non-negative integer"))
    raw))

(defun knot-update--read-tags (current &optional count)
  "Prompt for a comma-list of tags with completion over the project union.
CURRENT is a list of strings; in single-id mode it pre-fills the
minibuffer so RET keeps the existing tags and delete-then-RET
clears them.  Empty input clears the tag list.  When COUNT is a
number > 1, the prompt gains a `(N marked)' chunk and the pre-fill
is suppressed so plain RET does not silently pick a value.
Free input is allowed, so brand-new tag names still work."
  (let* ((bulk (and (numberp count) (> count 1)))
         (initial (and (not bulk) (listp current) current
                       (string-join current ",")))
         (prompt (if bulk
                     (format "tags (%d marked, TAB completes, empty to clear): "
                             count)
                   "tags (TAB completes, empty to clear): "))
         (picks (completing-read-multiple
                 prompt (knot--all-project-tags) nil nil initial)))
    (string-join picks ",")))

(defun knot-update--read-free-string (prompt current)
  "Prompt for a free-form value with CURRENT as the default text."
  (read-string prompt (and current (not (string-empty-p (format "%s" current)))
                           (format "%s" current))))

(defun knot-update--read-parent (current &optional include-closed count umbrellas-only)
  "Prompt for a parent id with completion over tickets.
Candidates are formatted `id  title' and selection extracts the
id.  The minibuffer pre-fills with CURRENT so plain RET keeps the
existing parent; deleting the text and RET clears it.  By
default only live tickets are offered; with INCLUDE-CLOSED
non-nil, closed tickets are appended after the live set.  When
COUNT is a number > 1, the prompt gains a `(N marked)' chunk and
the pre-fill is suppressed.  With UMBRELLAS-ONLY non-nil,
candidate rows are restricted to umbrella tickets (those with
`children_total' > 0) before choices/annotations are built."
  (let* ((live (knot-cli-call '("list")))
         (closed (and include-closed
                      (knot-cli-call '("list" "--status" "closed"))))
         (rows (append live closed))
         (rows (if umbrellas-only
                   (seq-filter (lambda (r)
                                 (let ((total (alist-get 'children_total r)))
                                   (and (numberp total) (> total 0))))
                               rows)
                 rows))
         (choices (mapcar (lambda (r)
                            (format "%s  %s"
                                    (or (alist-get 'id r) "")
                                    (or (alist-get 'title r) "")))
                          rows))
         (bulk (and (numberp count) (> count 1)))
         (initial (and (not bulk) current
                       (not (string-empty-p (format "%s" current)))
                       (format "%s" current)))
         (prompt (cond
                  (bulk
                   (format (if include-closed
                               "parent (%d marked, live + closed, empty to clear): "
                             "parent (%d marked, live, C-u to include closed, empty to clear): ")
                           count))
                  (include-closed
                   "parent (live + closed, empty to clear): ")
                  (t
                   "parent (live, C-u to include closed, empty to clear): ")))
         (completion-extra-properties
          (list :affixation-function
                (knot--ticket-affixation-function
                 (knot--ticket-annotation-table rows))))
         (pick (completing-read prompt choices nil nil initial)))
    (cond
     ((or (null pick) (string-empty-p pick)) "")
     ((string-match "\\`\\(\\S-+\\)" pick) (match-string 1 pick))
     (t pick))))

(defun knot-update-set-status ()
  "Replace status via `knot update --status'.
In `knot-list-mode' with marks, fans out across the marked set;
the prompt prefixes a `(N marked)' chunk and no default is
offered.  See `knot-update--commit' for fan-out semantics."
  (interactive)
  (let* ((ids (knot-update--ticket-ids))
         (count (length ids))
         (bulk (> count 1))
         (current (unless bulk (knot-update--current-field 'status)))
         (prompt (if bulk
                     (format "status (%d marked): " count)
                   "status: "))
         (value (knot-update--read-allowed prompt 'statuses current)))
    (knot-update--commit ids "--status" value)))

(defun knot-update-set-priority ()
  "Replace priority via `knot update --priority'.
In `knot-list-mode' with marks, fans out across the marked set;
the prompt prefixes a `(N marked)' chunk and no default is
offered.  See `knot-update--commit' for fan-out semantics."
  (interactive)
  (let* ((ids (knot-update--ticket-ids))
         (count (length ids))
         (bulk (> count 1))
         (current (unless bulk (knot-update--current-field 'priority)))
         (value (knot-update--read-priority current (and bulk count))))
    (knot-update--commit ids "--priority" value)))

(defun knot-update-set-mode ()
  "Replace mode via `knot update --mode'.
In `knot-list-mode' with marks, fans out across the marked set;
the prompt prefixes a `(N marked)' chunk and no default is
offered.  See `knot-update--commit' for fan-out semantics."
  (interactive)
  (let* ((ids (knot-update--ticket-ids))
         (count (length ids))
         (bulk (> count 1))
         (current (unless bulk (knot-update--current-field 'mode)))
         (prompt (if bulk
                     (format "mode (%d marked): " count)
                   "mode: "))
         (value (knot-update--read-allowed prompt 'modes current)))
    (knot-update--commit ids "--mode" value)))

(defun knot-update-set-type ()
  "Replace type via `knot update --type'.
In `knot-list-mode' with marks, fans out across the marked set;
the prompt prefixes a `(N marked)' chunk and no default is
offered.  See `knot-update--commit' for fan-out semantics."
  (interactive)
  (let* ((ids (knot-update--ticket-ids))
         (count (length ids))
         (bulk (> count 1))
         (current (unless bulk (knot-update--current-field 'type)))
         (prompt (if bulk
                     (format "type (%d marked): " count)
                   "type: "))
         (value (knot-update--read-allowed prompt 'types current)))
    (knot-update--commit ids "--type" value)))

(defun knot-update-set-tags ()
  "Replace the tag list via `knot update --tags'.
Empty input clears the tag list.  In `knot-list-mode' with marks,
fans out across the marked set; the prompt prefixes a `(N marked)'
chunk and no default is offered.  See `knot-update--commit' for
fan-out semantics."
  (interactive)
  (let* ((ids (knot-update--ticket-ids))
         (count (length ids))
         (bulk (> count 1))
         (current (unless bulk (knot-update--current-field 'tags)))
         (value (knot-update--read-tags current (and bulk count))))
    (knot-update--commit ids "--tags" value)))

(defun knot--all-project-tags ()
  "Return the sorted unique list of tags across all live tickets.
One `knot list --json' call; each row's `tags' list is folded
into a hash-backed set."
  (let ((seen (make-hash-table :test 'equal))
        (out nil))
    (dolist (row (knot-cli-call '("list")))
      (dolist (tag (alist-get 'tags row))
        (unless (gethash tag seen)
          (puthash tag t seen)
          (push tag out))))
    (sort out #'string<)))

(defun knot-update--tags-union-for-ids (ids)
  "Return the sorted unique tag union across IDS from one `knot list --json'.
Rows whose id is not in IDS are skipped; rows whose id is in IDS
but not in the live list (e.g. closed tickets) contribute no
candidates — free input still works at the prompt."
  (let ((id-set (let ((h (make-hash-table :test 'equal)))
                  (dolist (id ids) (puthash id t h))
                  h))
        (seen (make-hash-table :test 'equal))
        (out nil))
    (dolist (row (knot-cli-call '("list")))
      (when (gethash (alist-get 'id row) id-set)
        (dolist (tag (alist-get 'tags row))
          (unless (gethash tag seen)
            (puthash tag t seen)
            (push tag out)))))
    (sort out #'string<)))

(defun knot-update--expand-tag-args (flag tags)
  "Return a flat argv expanding TAGS into repeated FLAG occurrences.
TAGS is a list of strings; FLAG is the CLI flag (e.g.
`--add-tag').  Empty / whitespace-only tags are dropped."
  (let (out)
    (dolist (tag tags)
      (let ((trimmed (and (stringp tag) (string-trim tag))))
        (when (and trimmed (not (string-empty-p trimmed)))
          (push flag out)
          (push trimmed out))))
    (nreverse out)))

(defun knot-update-add-tags ()
  "Add one or more tags via `knot update --add-tag' (repeatable, idempotent).
Prompts with `completing-read-multiple' over the project-wide tag
union from one `knot list --json' (live); free input is allowed,
so new tag names work too.  Empty input is a silent no-op.  In
`knot-list-mode' with marks, fans out across the marked set: one
subprocess per id with the full `--add-tag X --add-tag Y' argv.
See `knot-update--commit-args' for fan-out semantics."
  (interactive)
  (let* ((ids (knot-update--ticket-ids))
         (count (length ids))
         (bulk (> count 1))
         (choices (knot--all-project-tags))
         (prompt (if bulk
                     (format "add tags (%d marked, TAB completes, comma-separated): "
                             count)
                   "add tags (TAB completes, comma-separated): "))
         (picks (completing-read-multiple prompt choices nil nil))
         (args (knot-update--expand-tag-args "--add-tag" picks)))
    (when args
      (knot-update--commit-args ids args))))

(defun knot-update-remove-tags ()
  "Remove one or more tags via `knot update --remove-tag' (repeatable, idempotent).
Prompts with `completing-read-multiple' over the current ticket's
tags (single id) or the union across `knot-list--marks' (bulk),
both sourced from one `knot list --json'; free input is allowed
and the CLI is idempotent on missing matches.  Empty input is a
silent no-op.  In `knot-list-mode' with marks, fans out across
the marked set: one subprocess per id with the full `--remove-tag
X --remove-tag Y' argv.  See `knot-update--commit-args' for
fan-out semantics."
  (interactive)
  (let* ((ids (knot-update--ticket-ids))
         (count (length ids))
         (bulk (> count 1))
         (choices (knot-update--tags-union-for-ids ids))
         (prompt (if bulk
                     (format "remove tags (%d marked, TAB completes, comma-separated): "
                             count)
                   "remove tags (TAB completes, comma-separated): "))
         (picks (completing-read-multiple prompt choices nil nil))
         (args (knot-update--expand-tag-args "--remove-tag" picks)))
    (when args
      (knot-update--commit-args ids args))))

(defun knot-update-set-assignee ()
  "Set or clear assignee via `knot update --assignee'.
Empty input clears the assignee.  In `knot-list-mode' with marks,
fans out across the marked set; the prompt prefixes a `(N marked)'
chunk and no default is offered.  See `knot-update--commit' for
fan-out semantics."
  (interactive)
  (let* ((ids (knot-update--ticket-ids))
         (count (length ids))
         (bulk (> count 1))
         (current (unless bulk (knot-update--current-field 'assignee)))
         (prompt (if bulk
                     (format "assignee (%d marked, empty to clear): " count)
                   "assignee (empty to clear): "))
         (value (knot-update--read-free-string prompt current)))
    (knot-update--commit ids "--assignee" value)))

(defun knot-update-set-parent (&optional include-closed)
  "Set or clear parent via `knot update --parent'.
Completion offers live tickets by default; with a prefix argument
\(\\[universal-argument]\\), closed tickets are appended to the
candidate list.  Empty input clears the parent id.  In
`knot-list-mode' with marks, fans out across the marked set; the
prompt prefixes a `(N marked)' chunk and no pre-fill is offered.
See `knot-update--commit' for fan-out semantics."
  (interactive "P")
  (let* ((ids (knot-update--ticket-ids))
         (count (length ids))
         (bulk (> count 1))
         (current (unless bulk (knot-update--current-field 'parent)))
         (value (knot-update--read-parent current include-closed
                                          (and bulk count))))
    (knot-update--commit ids "--parent" value)))

(transient-define-prefix knot-update-from-show ()
  "Update a ticket atomically from a show buffer or list row.

Each frontmatter suffix prompts for one value and commits a
single `knot update --flag value' subprocess; visible knot.el
buffers for the project auto-refresh on success via
`knot--after-mutation', and the list buffer preserves point on
the originating row id.  CLI errors raise `user-error' in the
minibuffer and leave buffer state unchanged.

In `knot-list-mode' with `knot-list--marks' non-empty, each
frontmatter suffix fans out across the marked set: the prompt
prefixes a `(N marked)' chunk and offers no default, then one
`knot update' subprocess per id runs in sequence, continuing past
per-id `user-error' failures.  A single `knot--after-mutation'
refresh fires at the end, followed by a summary `message' of the
form `M: K ok' or `M: K ok, F failed: <id> (reason), ...'.  Marks
persist across the run; rows that fall out of the current view
auto-prune via `knot-list--repaint-marks'.

The long-form group (capture buffers for description / design /
body / note) is shown only in `knot-show-mode'.  From a list row
only frontmatter mutations are offered; drill in via RET first
to edit long-form sections.  Bulk long-form mutation across a
marked set is intentionally excluded."
  ["Frontmatter"
   ("s" "status"   knot-update-set-status)
   ("p" "priority" knot-update-set-priority)
   ("m" "mode"     knot-update-set-mode)
   ("t" "type"     knot-update-set-type)
   ("a" "assignee" knot-update-set-assignee)
   ("P" "parent"   knot-update-set-parent)]
  ["Long-form"
   :if-derived knot-show-mode
   ("e" "description" knot-show-edit-description)
   ("d" "design"      knot-show-edit-design)
   ("b" "body"        knot-show-edit-body)
   ("n" "note"        knot-show-add-note)])


;;;; Create transient (knot-create module)
;;
;; Single transient prefix `knot-create' with infix args for every
;; create-time flag except title.  Title is prompted in the minibuffer
;; at commit time so the transient stays focused on options.  Repeatable
;; flags (--dep, --link, --acceptance, --external-ref) are surfaced as
;; comma-list infixes and expanded into multiple argv pairs at commit.
;;
;; Reader defaults are sourced from `knot info --json' (allowed_values
;; and defaults), keeping the transient in sync with the project's
;; configured values.

(defun knot-create--read-allowed (field default-key)
  "Build a `:reader' over FIELD's allowed values, defaulting via DEFAULT-KEY.
The returned closure has the `(prompt initial-input history)' signature
that transient `:reader' expects."
  (lambda (prompt initial-input history)
    (let* ((choices (knot-info-allowed-values field))
           (default (knot-info-defaults default-key))
           (default-str (and default (format "%s" default))))
      (completing-read prompt choices nil t initial-input history
                       default-str))))

(defun knot-create--read-priority (prompt initial-input history)
  "`:reader' for the priority infix, defaulting to `default_priority'.
Accepts only a non-negative integer inside `priority_range'."
  (let* ((range (knot-info-allowed-values 'priority_range))
         (min (alist-get 'min range))
         (max (alist-get 'max range))
         (choices (when (and (numberp min) (numberp max))
                    (mapcar #'number-to-string (number-sequence min max))))
         (default (knot-info-defaults 'default_priority))
         (default-str (and (numberp default) (number-to-string default)))
         (raw (completing-read
               (or prompt (format "priority (%s..%s): " (or min "?") (or max "?")))
               choices nil t initial-input history default-str)))
    (unless (string-match-p "\\`[0-9]+\\'" raw)
      (user-error "knot-create: priority must be a non-negative integer"))
    raw))

(defun knot-create--read-tags (prompt _initial-input _history)
  "`:reader' for the tags infix: a comma-list of tag names, empty allowed.
Completes over the project tag union from `knot--all-project-tags';
free input is allowed so brand-new tag names still work."
  (let ((picks (completing-read-multiple
                (or prompt "tags (TAB completes, empty to skip): ")
                (knot--all-project-tags) nil nil)))
    (string-join picks ",")))

(defun knot-create--read-assignee (prompt _initial-input _history)
  "`:reader' for the assignee infix."
  (read-string (or prompt "assignee: ")))

(defun knot-create--read-parent (_prompt _initial-input _history)
  "`:reader' for the parent infix.
Delegates to `knot-update--read-parent' for completing-read across
live + closed tickets.  Empty selection is allowed;
`knot-create--expand-args' drops empty values so no `--parent' flag
reaches the CLI."
  (knot-update--read-parent nil t))

(defun knot-create--read-id-list (label)
  "Return a `:reader' closure picking multiple live ticket ids via CRM.

Candidates are `id  title' rows from `knot list' (live only).  The
user picks any number, comma-separated, with completion at each
token; the closure returns a comma-list of the picked ids (the
`  title' suffix is stripped).  Empty input is allowed and the
empty value gets dropped by `knot-create--expand-args' so no flag
reaches the CLI.

Initial-input is ignored — re-press the infix to redo the picks
(transient stores only the comma-list of ids, which is not a valid
prefill for a `id  title'-candidate completion)."
  (lambda (prompt _initial-input _history)
    (let* ((rows (knot-deps--live-rows))
           (choices (knot-deps--rows->choices rows)))
      (when (null choices)
        (user-error "knot-create: no live tickets to choose from"))
      (let* ((completion-extra-properties
              (list :affixation-function
                    (knot--ticket-affixation-function
                     (knot--ticket-annotation-table rows))))
             (picks (completing-read-multiple
                     (or prompt
                         (format "%s (TAB completes, comma-separated): " label))
                     choices nil t)))
        (mapconcat #'knot-deps--extract-id picks ",")))))

(defun knot-create--read-acceptance (prompt _initial-input _history)
  "`:reader' for the acceptance infix: a comma-list of AC titles."
  (read-string (or prompt "acceptance titles (comma-list): ")))

(defun knot-create--read-external-ref (prompt _initial-input _history)
  "`:reader' for the external-ref infix: a comma-list of refs."
  (read-string (or prompt "external refs (comma-list): ")))

(transient-define-infix knot-create:--type ()
  :description "type"
  :class 'transient-option
  :argument "--type="
  :reader (knot-create--read-allowed 'types 'default_type))

(transient-define-infix knot-create:--priority ()
  :description "priority"
  :class 'transient-option
  :argument "--priority="
  :reader #'knot-create--read-priority)

(transient-define-infix knot-create:--mode ()
  :description "mode"
  :class 'transient-option
  :argument "--mode="
  :reader (knot-create--read-allowed 'modes 'default_mode))

(transient-define-infix knot-create:--tags ()
  :description "tags (comma)"
  :class 'transient-option
  :argument "--tags="
  :reader #'knot-create--read-tags)

(transient-define-infix knot-create:--assignee ()
  :description "assignee"
  :class 'transient-option
  :argument "--assignee="
  :reader #'knot-create--read-assignee)

(transient-define-infix knot-create:--parent ()
  :description "parent"
  :class 'transient-option
  :argument "--parent="
  :reader #'knot-create--read-parent)

(transient-define-infix knot-create:--dep ()
  :description "deps (TAB completes)"
  :class 'transient-option
  :argument "--dep="
  :reader (knot-create--read-id-list "deps"))

(transient-define-infix knot-create:--link ()
  :description "links (TAB completes)"
  :class 'transient-option
  :argument "--link="
  :reader (knot-create--read-id-list "links"))

(transient-define-infix knot-create:--acceptance ()
  :description "acceptance (comma)"
  :class 'transient-option
  :argument "--acceptance="
  :reader #'knot-create--read-acceptance)

(transient-define-infix knot-create:--external-ref ()
  :description "external refs (comma)"
  :class 'transient-option
  :argument "--external-ref="
  :reader #'knot-create--read-external-ref)

(defconst knot-create--repeatable-flags
  '("--dep" "--link" "--acceptance" "--external-ref")
  "Flags that the create transient surfaces as comma-list infixes.
At commit time, each non-empty comma-separated value yields its own
`--flag value' pair in argv.")

(defun knot-create--expand-args (transient-args)
  "Expand TRANSIENT-ARGS into a flat list of CLI argv strings.
TRANSIENT-ARGS is the return of `(transient-args \\='knot-create)' —
a list of `--flag=value' strings.  Repeatable flags (see
`knot-create--repeatable-flags') split their value on commas and
emit one `--flag value' pair per non-empty entry.  Other flags emit
a single pair when the value is non-empty; empty values are skipped
so a backed-out infix doesn't reach the CLI."
  (let (out)
    (dolist (arg transient-args)
      (when (string-match "\\`\\(--[a-z-]+\\)=\\(.*\\)\\'" arg)
        (let ((flag (match-string 1 arg))
              (value (match-string 2 arg)))
          (cond
           ((member flag knot-create--repeatable-flags)
            (dolist (v (split-string value "," t "[ \t]+"))
              (unless (string-empty-p v)
                (push flag out)
                (push v out))))
           ((not (string-empty-p value))
            (push flag out)
            (push value out))))))
    (nreverse out)))

(defun knot-create--read-title ()
  "Prompt for a ticket title; signal `user-error' on empty input."
  (let ((title (read-string "title: ")))
    (when (string-empty-p title)
      (user-error "knot-create: title is required"))
    title))

(defun knot-show--goto-description ()
  "Move point to the `## Description' heading if present, else point-min.
Used by `knot-create' post-commit so the new show buffer parks point
where the user would start writing the body."
  (goto-char (point-min))
  (unless (knot--search-forward-unfenced "## Description\\b")
    (goto-char (point-min))))

(defun knot-create--run (argv)
  "Run `knot create' with ARGV and drop into the new ticket's show buffer.
ARGV is the list of strings after the `create' verb (title first, then
any flag/value pairs).  Buffer point and window-point are parked on
the `## Description' heading (or point-min when no body is rendered).
Other visible knot.el buffers for this project are refreshed via
`knot--after-mutation' so a visible list buffer picks up the new
row alongside the popped show buffer."
  (let* ((data (knot-cli-call (cons "create" argv)))
         (id (alist-get 'id data)))
    (unless (and id (not (string-empty-p id)))
      (user-error "knot-create: CLI succeeded without returning an id"))
    (let* ((buf (knot-show--open id))
           (pt (with-current-buffer buf
                 (knot-show--goto-description)
                 (point)))
           (win (get-buffer-window buf)))
      (when win (set-window-point win pt))
      (knot--after-mutation)
      buf)))

(defun knot-create--commit (&optional args)
  "Prompt for a title and invoke `knot create' with transient ARGS."
  (interactive (list (transient-args 'knot-create)))
  (let* ((title (knot-create--read-title))
         (argv (cons title (knot-create--expand-args args))))
    (knot-create--run argv)))

;;;###autoload
(transient-define-prefix knot-create ()
  "Create a new knot ticket.

Infix args set the create-time flags; the title is prompted in the
minibuffer when you commit (`c').  Press `?' to see all bindings.
Reader completions and defaults come from the cached `knot info'
envelope, so allowed values track the project's configuration.

Repeatable flags (`-d', `-L', `-A', `-r') accept a comma-list; each
non-empty entry produces its own `--flag value' pair in argv."
  ["Options"
   ("-t" "type"               knot-create:--type)
   ("-p" "priority"           knot-create:--priority)
   ("-m" "mode"               knot-create:--mode)
   ("-T" "tags (comma)"       knot-create:--tags)
   ("-a" "assignee"           knot-create:--assignee)
   ("-P" "parent"             knot-create:--parent)
   ("-d" "deps (TAB)"         knot-create:--dep)
   ("-L" "links (TAB)"        knot-create:--link)
   ("-A" "acceptance (comma)" knot-create:--acceptance)
   ("-r" "external (comma)"   knot-create:--external-ref)]
  ["Commit"
   ("c" "create"              knot-create--commit)])

;;;###autoload
(defun knot-create-quick ()
  "Prompt for a title and create a ticket with all defaults.
Drops into the new ticket's show buffer with point on `## Description'."
  (interactive)
  (knot-create--run (list (knot-create--read-title))))


;;;; Lifecycle transitions (start / close)
;;
;; `s' (start) and `x' (close) in list or show buffers.  Context id is
;; resolved via `knot-deps--context-id' (same rule: show buffer uses its
;; ticket id; list buffer uses the row at point).  `knot close' prompts
;; for a summary.  CLI gate envelopes (`acceptance_incomplete' on close,
;; `open_children' and `missing_required_docs' on start or close)
;; surface via `knot-cli-call' as a `user-error' carrying the
;; envelope's message, to which `missing_required_docs' appends the
;; missing document types; bypassing a gate requires `--force' from
;; the shell.

;;;###autoload
(defun knot-start ()
  "Transition the contextual ticket via `knot start <id>'.
Context id comes from the show buffer's `knot-show--id' or the
tabulated-list row at point.  When the open-children gate fires
\(the umbrella has a non-terminal child) or the required-documents
gate fires, the CLI's refusal surfaces as a `user-error' in the
minibuffer (see `knot-cli--signal-failure'); buffer state is
unchanged.  Refresh propagates to every visible knot.el buffer for
this project via `knot--after-mutation'."
  (interactive)
  (let ((id (knot-deps--context-id)))
    (knot-cli-call (list "start" id))
    (knot--after-mutation)))

;;;###autoload
(defun knot-close ()
  "Prompt for a closing summary and close the contextual ticket.
Calls `knot close <id> --summary \"...\"' and refreshes.  When the
acceptance, open-children or required-documents gate fires, the
CLI's refusal surfaces as a `user-error' in the minibuffer (see
`knot-cli--signal-failure'); buffer state is unchanged.  Refresh
propagates to every visible knot.el buffer for this project via
`knot--after-mutation'."
  (interactive)
  (let* ((id (knot-deps--context-id))
         (summary (read-string "closing summary: ")))
    (knot-cli-call (list "close" id "--summary" summary))
    (knot--after-mutation)))



;;;; Deferral (defer / undefer)
;;
;; `knot defer' and `knot undefer' write cascaded descendants but
;; return only the named tickets, so the buffers refresh rather than
;; patch rows.

(defun knot-defer--status (id)
  "Return ID's status as the current buffer shows it."
  (if (derived-mode-p 'knot-show-mode)
      (alist-get 'status knot-show--data)
    (alist-get 'status (seq-find (lambda (row) (equal id (alist-get 'id row)))
                                 knot-list--rows))))

;;;###autoload
(defun knot-defer-toggle ()
  "Defer the contextual tickets, or undefer them when already deferred.
Tickets are the show buffer's, the marked rows, or the row at point
(see `knot-update--ticket-ids'), sent in one `knot defer' or
`knot undefer' call.  Refuses a marked set that mixes deferred and
other tickets.  Defer prompts for a summary, passed as `--summary'
when non-empty.  Signals a `user-error' when the CLI refuses, and
before any CLI call when deferral is off in the project."
  (interactive)
  (let* ((deferred (knot--require-deferral))
         (ids (knot-update--ticket-ids))
         (directions (seq-uniq
                      (mapcar (lambda (id)
                                (equal deferred (knot-defer--status id)))
                              ids))))
    (when (cdr directions)
      (user-error "knot: the marked tickets mix deferred and not deferred"))
    (if (car directions)
        (knot-cli-call (cons "undefer" ids))
      (let ((summary (read-string "defer summary (empty for none): ")))
        (knot-cli-call (append (cons "defer" ids)
                               (unless (string-empty-p summary)
                                 (list "--summary" summary))))))
    (knot--after-mutation)))

;;;; Delete (knot-delete — bare + cascade)
;;
;; `K' in list / show invokes `knot-delete' against the contextual id
;; (row at point in list, `knot-show--id' in show).  Two-step flow
;; mirrors the CLI's bare-default + `--cascade' opt-in (ADR-0008): a
;; y/n confirm runs bare `knot delete'; on `has_incoming_refs'
;; refusal, a popup surfaces the referrers and owned documents with
;; buttonized ids and a second y/n offers `--cascade'.

(defconst knot-delete--prompt-title-width 60
  "Max characters of the title shown in the bare delete confirmation prompt.")

(defun knot-delete--list-row-title (id)
  "Look up the title for ID in `knot-list--rows', or nil when absent."
  (when knot-list--rows
    (alist-get 'title
               (cl-find id knot-list--rows
                        :key (lambda (r) (alist-get 'id r))
                        :test #'equal))))

(defun knot-delete--context ()
  "Return (ID . TITLE) for the contextual ticket; signal `user-error' on miss.
TITLE may be nil when the originating buffer does not carry it
locally (the prompt then degrades to id-only)."
  (cond
   ((derived-mode-p 'knot-show-mode)
    (unless (and knot-show--id (not (string-empty-p knot-show--id)))
      (user-error "knot-delete: no ticket in this show buffer"))
    (cons knot-show--id
          (and knot-show--data (alist-get 'title knot-show--data))))
   ((derived-mode-p 'knot-list-mode)
    (let ((id (tabulated-list-get-id)))
      (unless id
        (user-error "knot-delete: no ticket on this list row"))
      (cons id (knot-delete--list-row-title id))))
   (t
    (user-error "knot-delete: not in a knot.el show or list buffer"))))

(defun knot-delete--bare-prompt (id title)
  "Return the y/n confirmation string for the bare delete of ID."
  (if (and title (not (string-empty-p title)))
      (format "Delete %s — %s? "
              id
              (truncate-string-to-width
               title knot-delete--prompt-title-width nil nil "…"))
    (format "Delete %s? " id)))

(defun knot-delete--count-phrase (n noun)
  "Return N followed by NOUN, pluralized, or nil when N is zero."
  (when (> n 0)
    (format "%d %s%s" n noun (if (= n 1) "" "s"))))

(defun knot-delete--cascade-prompt (id error-obj)
  "Return the y/n cascade-confirmation string for ID.
ERROR-OBJ is the `has_incoming_refs' refusal.  The prompt counts
its referrers and documents, leaving out a zero count."
  (format "%s has %s.  Cascade delete? "
          id (string-join
              (delq nil
                    (list (knot-delete--count-phrase
                           (length (alist-get 'referrers error-obj)) "referrer")
                          (knot-delete--count-phrase
                           (length (alist-get 'documents error-obj)) "document")))
              " and ")))

(defun knot-delete--kill-show-buffers (id)
  "Kill every `knot-show-mode' buffer rendering ID, restoring back-buffers.
Each window currently displaying such a buffer is switched to
that buffer's `knot-show--back-buffer' (when live) before the kill,
so the user lands back on the originating list / show buffer."
  (dolist (buf (buffer-list))
    (when (and (buffer-live-p buf)
               (with-current-buffer buf
                 (and (derived-mode-p 'knot-show-mode)
                      (equal knot-show--id id))))
      (let ((back (buffer-local-value 'knot-show--back-buffer buf)))
        (dolist (window (get-buffer-window-list buf nil t))
          (when (and back (buffer-live-p back))
            (set-window-buffer window back)))
        (kill-buffer buf)))))

(defun knot-delete--refusal-buffer-name (id)
  "Return the canonical refusal popup buffer name for ID."
  (format "*knot-delete: %s*" id))

(defvar knot-delete-refusal-mode-map
  (let ((map (make-sparse-keymap)))
    (set-keymap-parent map special-mode-map)
    (keymap-set map "q" #'quit-window)
    (keymap-set map "RET" #'push-button)
    (keymap-set map "TAB" #'forward-button)
    (keymap-set map "<backtab>" #'backward-button)
    map)
  "Keymap for `knot-delete-refusal-mode'.")

(define-derived-mode knot-delete-refusal-mode special-mode "Knot-Delete-Refusal"
  "Read-only popup enumerating what blocked a `knot-delete'.

Under the CLI's refusal message, a Referrers group lists each
referrer id (buttonized) followed by the `(:field)' that points at
the target, and a Documents group lists each owned document id
\(buttonized).  `RET' on an id opens its buffer; `q' dismisses the
popup.

\\{knot-delete-refusal-mode-map}"
  (setq buffer-read-only t)
  (setq-local truncate-lines nil))

(defun knot-delete--render-refusal (buffer error-obj)
  "Render the `has_incoming_refs' ERROR-OBJ into BUFFER.
Each of the Referrers and Documents groups appears only when non-empty."
  (with-current-buffer buffer
    (let ((inhibit-read-only t)
          (referrers (alist-get 'referrers error-obj))
          (documents (alist-get 'documents error-obj)))
      (erase-buffer)
      (insert (or (alist-get 'message error-obj) "knot delete refused") "\n")
      (when referrers
        (insert "\nReferrers:\n")
        (dolist (r referrers)
          (insert (format "%s  (:%s)\n"
                          (or (alist-get 'id r) "")
                          (or (alist-get 'field r) "")))))
      (when documents
        (insert "\nDocuments:\n")
        (dolist (doc-id documents)
          (insert doc-id "\n")))
      (knot-id-buttonize-region (point-min) (point-max))
      (goto-char (point-min)))))

(defun knot-delete--open-refusal-popup (id error-obj)
  "Open (or refresh) the refusal popup for ID from ERROR-OBJ.
Return its buffer."
  (let* ((buf-name (knot-delete--refusal-buffer-name id))
         (buf (get-buffer-create buf-name)))
    (with-current-buffer buf
      (unless (derived-mode-p 'knot-delete-refusal-mode)
        (knot-delete-refusal-mode))
      (knot-delete--render-refusal buf error-obj))
    (pop-to-buffer buf)
    buf))

(defun knot-delete--finalize (id data cascaded)
  "Post-success teardown after a bare or cascade `knot delete'.
DATA is the envelope's `:data' (success).  CASCADED non-nil means
the cascade path ran; the count of cleaned referrers is taken
from DATA's `:cleaned'.  A leaf cascade (empty `:cleaned')
degrades to the bare echo."
  (knot-delete--kill-show-buffers id)
  (knot--after-mutation)
  (let* ((cleaned (and (listp data) (alist-get 'cleaned data)))
         (n (length cleaned)))
    (if (and cascaded (> n 0))
        (message "Deleted %s; cascaded across %d referrer%s."
                 id n (if (= n 1) "" "s"))
      (message "Deleted %s." id))))

(defun knot-delete--cascade (id)
  "Run `knot delete <id> --cascade' and finalize on success.
A non-`has_incoming_refs' refusal here is treated as the
standard `user-error' surface (e.g. a partial-failure mid-batch)."
  (let* ((env (knot-cli-call-envelope (list "delete" id "--cascade"))))
    (if (alist-get 'ok env)
        (knot-delete--finalize id (alist-get 'data env) t)
      (user-error
       "knot: %s"
       (or (alist-get 'message (alist-get 'error env))
           "cascade delete failed")))))

(defun knot-delete--handle-refusal (id error-obj)
  "Open the refusal popup for ID and offer `--cascade'.
ERROR-OBJ is the envelope's `:error' object.  Non-`has_incoming_refs'
codes fall through to the standard `user-error' surface."
  (let ((code (alist-get 'code error-obj))
        (msg  (alist-get 'message error-obj)))
    (unless (equal code "has_incoming_refs")
      (user-error "knot: %s" (or msg "delete failed")))
    (let ((buf (knot-delete--open-refusal-popup id error-obj)))
      (when (y-or-n-p (knot-delete--cascade-prompt id error-obj))
        (kill-buffer buf)
        (knot-delete--cascade id)))))

;;;###autoload
(defun knot-delete ()
  "Delete the contextual ticket via `knot delete <id>'.

Two-step destructive flow.  A y/n confirm runs bare `knot delete';
on `has_incoming_refs' refusal a popup buffer (in
`knot-delete-refusal-mode') surfaces the referrers and owned
documents with buttonized ids and a second y/n offers `--cascade'.
Cascade `n' leaves the popup open so the user can inspect / edit a
referrer or document and re-invoke `K'.

Context id comes from the show buffer's `knot-show--id' or the
tabulated-list row at point.  Marks in `knot-list-mode' are
ignored — operates on the row at point only, mirroring `s' / `x'.

Refresh propagates to every visible knot.el buffer for this
project via `knot--after-mutation'."
  (interactive)
  (let* ((ctx (knot-delete--context))
         (id (car ctx))
         (title (cdr ctx)))
    (when (y-or-n-p (knot-delete--bare-prompt id title))
      (let* ((env (knot-cli-call-envelope (list "delete" id))))
        (if (alist-get 'ok env)
            (knot-delete--finalize id (alist-get 'data env) nil)
          (knot-delete--handle-refusal id (alist-get 'error env)))))))


;;;; Deps + links transients (knot-deps / knot-links modules)

(defun knot-deps--context-id ()
  "Return the contextual ticket id for the deps / links transients.

In `knot-show-mode' the buffer's `knot-show--id' is used; in
`knot-list-mode' the id of the tabulated row at point is used."
  (cond
   ((derived-mode-p 'knot-show-mode)
    (unless (and knot-show--id (not (string-empty-p knot-show--id)))
      (user-error "knot-deps: no ticket id in this show buffer"))
    knot-show--id)
   ((derived-mode-p 'knot-list-mode)
    (or (tabulated-list-get-id)
        (user-error "knot-deps: no ticket on this list row")))
   (t
    (user-error "knot-deps: not in a knot.el show or list buffer"))))

(defun knot-deps--refresh-origin ()
  "Refresh every visible knot.el buffer in this project after a deps mutation.
Thin wrapper around `knot--after-mutation' kept for call-site
clarity at the deps / links transient suffixes."
  (knot--after-mutation))

(defun knot-deps--format-row (id title)
  "Format an `id  title' completion candidate for ID and TITLE."
  (format "%s  %s" (or id "") (or title "")))

(defun knot-deps--extract-id (pick)
  "Return the id substring from a `id  title' candidate PICK."
  (cond
   ((or (null pick) (string-empty-p pick))
    (user-error "knot-deps: no selection"))
   ((string-match "\\`\\(\\S-+\\)" pick) (match-string 1 pick))
   (t pick)))

(defun knot-deps--live-rows (&optional exclude-id)
  "Return the live-ticket rows from `knot list --json'.
EXCLUDE-ID, when non-nil, is filtered out so a ticket cannot
self-reference.  Rows carry status / priority / type so callers
that wrap `completing-read' with `:affixation-function' can build
the annotation hash table directly from the same fetch."
  (let ((rows (knot-cli-call '("list"))))
    (if exclude-id
        (cl-remove-if (lambda (r) (equal exclude-id (alist-get 'id r)))
                      rows)
      rows)))

(defun knot-deps--rows->choices (rows)
  "Format ROWS as `id  title' `completing-read' candidates."
  (mapcar (lambda (r)
            (knot-deps--format-row
             (alist-get 'id r)
             (alist-get 'title r)))
          rows))

(defun knot-deps--read-live (prompt exclude-id)
  "Prompt for a live ticket via `completing-read', defaulting to nil.

Candidates are formatted `id  title' from `knot list --json' (live
tickets only).  EXCLUDE-ID, when non-nil, is filtered out so a
ticket cannot depend on / link itself.  The minibuffer annotates
each candidate with the status glyph (prefix) and priority/type
(right-margin suffix) via `:affixation-function'."
  (let* ((rows (knot-deps--live-rows exclude-id))
         (choices (knot-deps--rows->choices rows)))
    (unless choices
      (user-error "knot-deps: no live tickets to choose from"))
    (let ((completion-extra-properties
           (list :affixation-function
                 (knot--ticket-affixation-function
                  (knot--ticket-annotation-table rows)))))
      (knot-deps--extract-id
       (completing-read prompt choices nil t)))))

(defun knot-deps--id->row-map ()
  "Return a hash mapping every live and closed ticket id to its row alist.

Used so undep / unlink candidate lists can show titles — and
annotate with status / priority / type — even for relationships
that point to archived tickets."
  (let ((m (make-hash-table :test 'equal)))
    (dolist (r (knot-cli-call '("list")))
      (puthash (alist-get 'id r) r m))
    (dolist (r (knot-cli-call '("list" "--status" "closed")))
      (puthash (alist-get 'id r) r m))
    m))

(defun knot-deps--read-current (prompt ids)
  "Prompt for one of IDS via `completing-read'.

IDS is a list of ticket id strings — typically the contextual
ticket's `deps' or `links'.  Each candidate is rendered as `id
title' with the title looked up across live + closed tickets so
archived relationships display correctly.  `:affixation-function'
adds the status glyph (prefix) and priority/type (suffix) using
the same row map."
  (unless (and ids (listp ids) (not (null ids)))
    (user-error "knot-deps: no relationships to remove"))
  (let* ((rows-by-id (knot-deps--id->row-map))
         (choices (mapcar (lambda (id)
                            (knot-deps--format-row
                             id (alist-get 'title (gethash id rows-by-id))))
                          ids))
         (completion-extra-properties
          (list :affixation-function
                (knot--ticket-affixation-function rows-by-id))))
    (knot-deps--extract-id
     (completing-read prompt choices nil t))))

(defun knot-deps--current-field (id field)
  "Fetch ID's FIELD list from a fresh `knot show' call."
  (alist-get field (knot-cli-call (list "show" id))))

(defun knot-deps-add ()
  "Add a dep to the contextual ticket via `knot dep <id> <to>'."
  (interactive)
  (let* ((id (knot-deps--context-id))
         (to (knot-deps--read-live
              (format "Add dep to %s: " id) id)))
    (knot-cli-call (list "dep" id to))
    (knot-deps--refresh-origin)))

(defun knot-deps-remove ()
  "Remove one of the contextual ticket's deps via `knot undep <id> <to>'."
  (interactive)
  (let* ((id (knot-deps--context-id))
         (deps (knot-deps--current-field id 'deps))
         (to (knot-deps--read-current
              (format "Remove dep from %s: " id) deps)))
    (knot-cli-call (list "undep" id to))
    (knot-deps--refresh-origin)))

(defun knot-deps-tree ()
  "Open the deps tree buffer for the contextual ticket."
  (interactive)
  (knot-deps--open (knot-deps--context-id) (current-buffer)))

;;;###autoload
(transient-define-prefix knot-deps-transient ()
  "Manage deps for the contextual ticket."
  ["Deps"
   ("a" "add"          knot-deps-add)
   ("r" "remove"       knot-deps-remove)
   ("t" "tree (open)"  knot-deps-tree)])

(defun knot-links-add ()
  "Add a symmetric link to the contextual ticket via `knot link <id> <to>'."
  (interactive)
  (let* ((id (knot-deps--context-id))
         (to (knot-deps--read-live
              (format "Add link to %s: " id) id)))
    (knot-cli-call (list "link" id to))
    (knot-deps--refresh-origin)))

(defun knot-links-remove ()
  "Remove one of the contextual ticket's links via `knot unlink <id> <to>'."
  (interactive)
  (let* ((id (knot-deps--context-id))
         (links (knot-deps--current-field id 'links))
         (to (knot-deps--read-current
              (format "Remove link from %s: " id) links)))
    (knot-cli-call (list "unlink" id to))
    (knot-deps--refresh-origin)))

;;;###autoload
(transient-define-prefix knot-links-transient ()
  "Manage symmetric links for the contextual ticket."
  ["Links"
   ("a" "add"    knot-links-add)
   ("r" "remove" knot-links-remove)])

;;;###autoload
(transient-define-prefix knot-tags-transient ()
  "Manage tags for the contextual ticket(s).
`a' and `r' are delta operations (`--add-tag' / `--remove-tag',
both idempotent and repeatable); `T' replaces the full tag list
via `--tags'.  All three honor `knot-list--marks' for fan-out."
  ["Tags"
   ("a" "add"     knot-update-add-tags)
   ("r" "remove"  knot-update-remove-tags)
   ("T" "replace" knot-update-set-tags)])

(defun knot-show-add-rdep ()
  "Add a reverse dep — pick a ticket that should depend on the current one.

Runs `knot dep <to> <this>', so the picked ticket ends up in this
ticket's `## Blocking' section.  Mirrors `knot-deps-add' from the
other side; used by `+' inside `## Blocking' and reachable directly
from anywhere a contextual id is available."
  (interactive)
  (let* ((id (knot-deps--context-id))
         (to (knot-deps--read-live
              (format "Add to Blocking (ticket that depends on %s): " id)
              id)))
    (knot-cli-call (list "dep" to id))
    (knot-deps--refresh-origin)))

;;;###autoload
(transient-define-prefix knot-show-add-transient ()
  "Off-section fallback for `+' in `knot-show-mode'.

Invoked by `knot-show-add-at-point' when point is not in one of
the recognized `knot-section' spans or on the `tags:' field.
Reverse-dep is intentionally absent here — it is reachable only
via `+' inside `## Blocking'."
  ["Add"
   ("a" "acceptance criterion" knot-show-add-ac)
   ("d" "dep"                  knot-deps-add)
   ("l" "link"                 knot-links-add)
   ("t" "tag"                  knot-update-add-tags)
   ("D" "document"             knot-show-add-document)])


;;;; Deps tree buffer (knot-deps module — JSON tree view)

(defvar-local knot-deps--id nil
  "Ticket id rendered in this `knot-deps-mode' buffer.")

(defvar-local knot-deps--full nil
  "Non-nil when this `knot-deps-mode' buffer is rendering with `--full'.")

(defvar-local knot-deps--back-buffer nil
  "Buffer `knot-deps-quit' should switch to when this buffer is dismissed.

Mirrors `knot-show--back-buffer': set on entry to the buffer that
invoked the deps transient's tree-open suffix.  Nil falls through
to `quit-window'.")

(defvar knot-deps-mode-map
  (let ((map (make-sparse-keymap)))
    (set-keymap-parent map special-mode-map)
    (keymap-set map "?" #'knot)
    (keymap-set map "g" #'knot-refresh)
    (keymap-set map "f" #'knot-deps-toggle-full)
    (keymap-set map "q" #'knot-deps-quit)
    (keymap-set map "n" #'forward-button)
    (keymap-set map "p" #'backward-button)
    (keymap-set map "TAB" #'forward-button)
    (keymap-set map "<backtab>" #'backward-button)
    map)
  "Keymap for `knot-deps-mode'.")

(define-derived-mode knot-deps-mode special-mode "Knot-Deps"
  "Major mode for the knot deps tree buffer.

Renders `knot dep tree --json' as an indented outline with a
status glyph per node (✓ for closed, ○ for live).  Each node is a
`knot-id' button; RET opens that ticket's show.  `f' toggles
between the collapsed view and `--full' (which expands duplicate
subtrees).

\\{knot-deps-mode-map}"
  (setq truncate-lines nil)
  (visual-wrap-prefix-mode 1)
  (setq buffer-read-only t)
  (when knot-pixel-scroll
    (pixel-scroll-precision-mode 1)))

(defun knot-deps--buffer-name (project id &optional info)
  "Return the canonical deps buffer name for PROJECT and ID.
INFO scopes the buffer to its worktree."
  (format "*knot-deps: %s%s · %s*" project
          (or (knot-info--worktree-suffix info) "") id))

(defun knot-deps--status-glyph (status)
  "Return the status glyph for STATUS — ✓ when closed, ○ otherwise."
  (if (and status (stringp status) (string= status "closed"))
      "✓"
    "○"))

(defun knot-deps--insert-node (node depth)
  "Render NODE (a parsed `dep tree' entry) at indent DEPTH.

Inserts `  ' × DEPTH, the status glyph, the id (as a `knot-id'
button), and the title.  Recurses on each entry under `deps'.

Two CLI-side markers are surfaced:

- `missing:true' (dangling dep reference): the row uses a `?'
  glyph, the title is replaced by `(missing)' in
  `knot-deps-missing', and recursion stops.

- `seen_before:true' (collapsed view, duplicate subtree): the
  row renders normally with a trailing ` ↑' in
  `knot-deps-seen-before' to signal the subtree was already
  expanded earlier; recursion stops."
  (let* ((id          (alist-get 'id node))
         (title       (alist-get 'title node))
         (status      (alist-get 'status node))
         (missing     (alist-get 'missing node))
         (seen-before (alist-get 'seen_before node))
         (deps        (alist-get 'deps node))
         (indent      (make-string (* depth 2) ?\s))
         (glyph       (if missing "?" (knot-deps--status-glyph status)))
         (id-str      (or id "")))
    (insert indent glyph " ")
    (let ((beg (point)))
      (insert id-str)
      (when (not (string-empty-p id-str))
        (make-text-button beg (point)
                          :type 'knot-id
                          'knot-id id-str)))
    (cond
     (missing
      (insert "  " (propertize "(missing)" 'face 'knot-deps-missing)))
     ((and title (not (string-empty-p title)))
      (insert "  " title)))
    (when seen-before
      (insert " " (propertize "↑" 'face 'knot-deps-seen-before)))
    (insert "\n")
    (when (and (not missing) (not seen-before) deps (listp deps))
      (dolist (child deps)
        (knot-deps--insert-node child (1+ depth))))))

(defun knot-deps--render (data full)
  "Render DATA (the parsed `dep tree' envelope) into the current buffer.

FULL is the value of `knot-deps--full' captured for the header
line."
  (let ((inhibit-read-only t))
    (erase-buffer)
    (setq header-line-format
          (format "knot · deps · %s · f %s · RET open · g refresh · q back"
                  (or (alist-get 'id data) "?")
                  (if full "(full)" "(collapsed)")))
    (knot-deps--insert-node data 0)))

(defun knot-deps--fetch (id full)
  "Fetch the deps tree for ID, passing `--full' when FULL is non-nil."
  (let ((args (list "dep" "tree" id)))
    (when full
      (setq args (append args (list "--full"))))
    (knot-cli-call args)))

(defun knot-deps--open (id &optional back-buffer)
  "Open the deps tree buffer for ID, reusing it when one already exists.

When BACK-BUFFER is non-nil and live and not the destination
buffer itself, it is recorded as `knot-deps--back-buffer' so `q'
switches back to it."
  (let* ((info         (knot-info-current))
         (project      (knot-info--project-name info))
         (project-root (knot-info--project-root info))
         (buf-name     (knot-deps--buffer-name project id info))
         (buffer       (get-buffer-create buf-name))
         (full         (and (buffer-live-p buffer)
                            (buffer-local-value 'knot-deps--full buffer)))
         (data         (knot-deps--fetch id full)))
    (with-current-buffer buffer
      (unless (derived-mode-p 'knot-deps-mode)
        (knot-deps-mode))
      (setq-local default-directory
                  (file-name-as-directory
                   (or project-root default-directory)))
      (setq knot-deps--id id)
      (setq knot-deps--full full)
      (when (and back-buffer
                 (buffer-live-p back-buffer)
                 (not (eq back-buffer buffer)))
        (setq knot-deps--back-buffer back-buffer))
      (knot-deps--render data full)
      (goto-char (point-min)))
    (pop-to-buffer-same-window buffer)
    buffer))

(defun knot-deps--refresh ()
  "Re-fetch and re-render the current deps tree buffer."
  (unless (derived-mode-p 'knot-deps-mode)
    (user-error "knot-deps--refresh: not in a knot-deps-mode buffer"))
  (let* ((id   knot-deps--id)
         (full knot-deps--full)
         (data (knot-deps--fetch id full))
         (pt   (point)))
    (knot-deps--render data full)
    (goto-char (min pt (point-max)))))

(defun knot-deps-toggle-full ()
  "Toggle between the collapsed and `--full' rendering of this deps tree."
  (interactive)
  (unless (derived-mode-p 'knot-deps-mode)
    (user-error "knot-deps-toggle-full: not in a knot-deps-mode buffer"))
  (setq knot-deps--full (not knot-deps--full))
  (knot-deps--refresh))

(defun knot-deps-quit ()
  "Back-button for the deps tree buffer.

Switches to `knot-deps--back-buffer' when set and live, falling
back to `quit-window' otherwise."
  (interactive)
  (let ((back knot-deps--back-buffer))
    (if (and back (buffer-live-p back))
        (pop-to-buffer-same-window back)
      (quit-window))))


;;;; Refresh (single-buffer `g' + cross-buffer mutation walker)

(defconst knot--buffer-modes
  '(knot-list-mode knot-info-mode knot-show-mode knot-deps-mode
    knot-document-mode)
  "Major modes that count as knot.el buffers for refresh propagation.")

(defun knot--buffer-project-root (buffer)
  "Return BUFFER's project root truename when it is a knot.el buffer.
Returns nil otherwise.  Used by the cross-buffer refresh walker
to gate propagation by project."
  (when (buffer-live-p buffer)
    (with-current-buffer buffer
      (when (and (apply #'derived-mode-p knot--buffer-modes)
                 default-directory)
        (file-truename default-directory)))))

(defun knot--refresh-current-buffer ()
  "Re-render the current knot.el buffer in place.
Dispatch helper shared by `knot-refresh' (manual `g') and the
cross-buffer mutation walker.  Assumes the cached info envelope
is already invalid for this project; callers handle invalidation."
  (cond
   ((derived-mode-p 'knot-list-mode)
    (knot-list--render))
   ((derived-mode-p 'knot-info-mode)
    (let ((inhibit-read-only t))
      (erase-buffer)
      (knot-info--render (knot-info-current))
      (goto-char (point-min))))
   ((derived-mode-p 'knot-show-mode)
    (knot-show--refresh))
   ((derived-mode-p 'knot-deps-mode)
    (knot-deps--refresh))
   ((derived-mode-p 'knot-document-mode)
    (knot-document--refresh))))

(defun knot--after-mutation (&optional project-root)
  "Invalidate the info cache and refresh visible knot.el buffers in PROJECT-ROOT.

PROJECT-ROOT defaults to the originating buffer's
`default-directory'.  A buffer is considered visible when it
appears in at least one window on any visible frame (see
`get-buffer-window-list').  Buried (live but undisplayed) buffers
are intentionally not refreshed; `g' (`knot-refresh') remains the
manual escape hatch in any knot.el buffer.

Every mutating command (`knot-update--commit', `knot-start',
`knot-close', `knot-defer-toggle', the AC and dep / link
interactions, the capture commit, the emacsclient escape hatch, and
`knot-create--run') calls this in place of a self-only
`knot-show--refresh' so a status change in show propagates to a
visible list buffer alongside it."
  (let ((root (file-truename (or project-root default-directory))))
    (knot-info-invalidate root)
    (dolist (buf (buffer-list))
      (when (and (equal (knot--buffer-project-root buf) root)
                 (get-buffer-window-list buf nil 0))
        (with-current-buffer buf
          (knot--refresh-current-buffer))))))

(defun knot-refresh ()
  "Refresh the current knot.el buffer in place.

In `knot-list-mode' the active view and filter state are
preserved and point is restored to the previous row id when
possible.  In `knot-info-mode' the cached info envelope is
invalidated and the buffer is re-rendered.  In `knot-show-mode'
the ticket is re-fetched and re-rendered.  In `knot-deps-mode'
the deps tree is re-fetched and re-rendered.  In
`knot-document-mode' the document is re-fetched and re-rendered.

Does not propagate to other knot.el buffers for the same project;
cross-buffer refresh is reserved for mutating commands (see
`knot--after-mutation').  External edits (from another agent or
terminal session) surface only on the next manual `g' in each
buffer."
  (interactive)
  (unless (apply #'derived-mode-p knot--buffer-modes)
    (user-error "knot-refresh: not in a knot.el buffer"))
  (knot-info-invalidate default-directory)
  (knot--refresh-current-buffer))


;;;; Evil integration (knot-evil module)
;;
;; `knot-evil-mode' is an opt-in global minor mode that rewires the
;; read-only knot.el mode maps for Doom / vanilla evil users.  evil
;; is a soft dependency: vanilla-Emacs users see no evil code paths
;; until they toggle the mode on.
;;
;; The setup function is destructive in the evil-collection sense —
;; it (a) strips the colliding stock-Emacs bindings from each
;; `knot-*-mode-map' so evil normal-state defaults survive, and
;; (b) installs the new bindings via `evil-define-key*' into the
;; per-mode evil normal-state auxiliary map.  Idempotent: re-running
;; converges on the same state.  Toggle-off is a no-op (no symmetric
;; restore); reload `knot.el' to revert.

(defvar knot-evil--stock-keys
  '((knot-list-mode-map . ("l" "r" "b" "c" "F" "," "g" "z"))
    (knot-show-mode-map . ("," "e" "d" "b" "n" "p" "g" "z"))
    (knot-info-mode-map . ("g"))
    (knot-deps-mode-map . ("g" "n" "p"))
    (knot-document-mode-map . ("," "e" "g")))
  "Per-mode stock bindings dropped by `knot-evil-mode' setup.
Each entry pairs a mode-map symbol with the keys (as
`kbd'-readable strings) whose mode-map bindings collide with
evil motions/operators or have been folded into another
binding under the evil scheme.")

(defvar knot-evil--bindings
  '((knot-list-mode-map
     ("?"       . knot)
     ("gr"      . knot-refresh)
     ("q"       . quit-window)
     ("RET"     . knot-list-show-at-point)
     ("f"       . knot-list-filter)
     ("o"       . knot-list-sort)
     ("s"       . knot-start)
     ("x"       . knot-close)
     ("z"       . knot-defer-toggle)
     ("K"       . knot-delete)
     ("M"       . knot-update-from-show)
     ("m"       . knot-list-mark)
     ("u"       . knot-list-unmark)
     ("U"       . knot-list-unmark-all)
     ("D"       . knot-deps-transient)
     ("L"       . knot-links-transient)
     ("T"       . knot-tags-transient))
    (knot-show-mode-map
     ("?"       . knot)
     ("gr"      . knot-refresh)
     ("q"       . knot-show-quit)
     ("RET"     . knot-show-RET)
     ("+"       . knot-show-add-at-point)
     ("-"       . knot-show-remove-at-point)
     ("r"       . knot-show-retitle-ac)
     ("s"       . knot-start)
     ("x"       . knot-close)
     ("z"       . knot-defer-toggle)
     ("K"       . knot-delete)
     ("M"       . knot-update-from-show)
     ("["       . knot-show-prev-ticket)
     ("]"       . knot-show-next-ticket)
     ("D"       . knot-deps-transient)
     ("L"       . knot-links-transient)
     ("T"       . knot-tags-transient)
     ("E"       . knot-show-edit-via-emacsclient))
    (knot-info-mode-map
     ("?"       . knot)
     ("gr"      . knot-refresh)
     ("q"       . quit-window))
    (knot-deps-mode-map
     ("?"       . knot)
     ("gr"      . knot-refresh)
     ("q"       . knot-deps-quit)
     ("f"       . knot-deps-toggle-full)
     ("TAB"     . forward-button)
     ("<backtab>" . backward-button))
    (knot-document-mode-map
     ("?"       . knot)
     ("gr"      . knot-refresh)
     ("q"       . knot-document-quit)
     ("M"       . knot-document-transient)
     ("K"       . knot-document-delete)
     ("RET"     . push-button)
     ("TAB"     . forward-button)
     ("<backtab>" . backward-button)))
  "Per-mode bindings installed into evil normal state by `knot-evil-mode'.
Each entry pairs a mode-map symbol with an alist of KEY → command
pairs to be passed through `evil-define-key*' for evil normal
state.")

(defvar knot-evil--initial-states
  '((knot-list-mode    . normal)
    (knot-show-mode    . normal)
    (knot-info-mode    . normal)
    (knot-deps-mode    . normal)
    (knot-document-mode . normal)
    (knot-capture-mode . insert))
  "Modes whose evil initial state is set by `knot-evil-mode'.")

(defun knot-evil--strip-stock-bindings ()
  "Drop colliding stock-Emacs bindings from each knot mode-map."
  (dolist (entry knot-evil--stock-keys)
    (let ((map (symbol-value (car entry))))
      (dolist (key (cdr entry))
        (keymap-unset map key)))))

(defun knot-evil--install-bindings ()
  "Install evil-normal-state bindings via per-mode auxiliary maps."
  (dolist (entry knot-evil--bindings)
    (let ((map (symbol-value (car entry))))
      (dolist (kv (cdr entry))
        (evil-define-key* 'normal map (kbd (car kv)) (cdr kv))))))

(defun knot-evil--install-initial-states ()
  "Wire `evil-set-initial-state' for each knot major mode."
  (dolist (entry knot-evil--initial-states)
    (evil-set-initial-state (car entry) (cdr entry))))

(defun knot-evil--setup ()
  "Idempotently rewire knot.el's mode-maps for evil normal state."
  (unless (featurep 'evil)
    (user-error "knot-evil-mode: `evil' is not installed"))
  (knot-evil--strip-stock-bindings)
  (knot-evil--install-bindings)
  (knot-evil--install-initial-states))

;;;###autoload
(define-minor-mode knot-evil-mode
  "Opt-in evil bindings for knot.el's read-only buffers.

When enabled, knot.el's `knot-list-mode', `knot-show-mode',
`knot-info-mode', `knot-deps-mode', and `knot-document-mode' open
in evil normal state with a Doom/evil-collection-style binding
scheme that preserves evil motions and operators.  See the `Evil /
Doom users' section of `emacs/README.md' for the binding table and
a paste-ready Doom snippet.

Activation is destructive in the evil-collection sense — the
setup function mutates each `knot-*-mode-map' to drop colliding
bindings and adds new bindings via `evil-define-key*' into the
per-mode auxiliary map for normal state.  Toggle-off is a no-op;
reload `knot.el' to revert."
  :global t
  :group 'knot
  (when knot-evil-mode
    (knot-evil--setup)))


(provide 'knot)
;;; knot.el ends here
