;;; test-live-eglot.el --- live eglot test of re-use-mode against a real server -*- lexical-binding: t; -*-

;; Drives the real `re-use lsp' launcher through eglot in `emacs --batch' and
;; checks real answers: syntax diagnostics, outline, hover, live invariant
;; diagnostics on save, and a clean shutdown with no child left behind.
;;
;; Run from the repository root with a built distribution:
;;   RE_USE_HOME=dist/re-use-<version> \
;;     emacs --batch -l clients/emacs/re-use-mode.el -l clients/emacs/test-live-eglot.el
;;
;; Prints "ok NAME" / "FAIL NAME - DETAIL" per check and exits non-zero when any
;; check failed.  When eglot is not available (Emacs < 29 without the package)
;; it prints a clear message and exits 0 (skip).  The whole run is guarded by a
;; 90 s watchdog that kills the child and exits non-zero rather than hang.

;;; Code:

(require 'cl-lib)

;; ---- skip cleanly when eglot is missing ---------------------------------
(unless (require 'eglot nil t)
  (princ "SKIP live-eglot - eglot is not available (needs Emacs 29+ or the eglot package)\n")
  (kill-emacs 0))
(require 'jsonrpc)
(require 'flymake)
(require 'project)

;; ---- locate the distribution --------------------------------------------
;; The launcher is found through RE_USE_HOME (see `re-use-program' in
;; re-use-mode.el).  The acceptance command sets RE_USE_HOME explicitly; when
;; it is not set we fall back to the distribution built under the repository's
;; `dist/' by scripts/make-dist.sh, located relative to this file.  An
;; externally supplied RE_USE_HOME always wins.
(let ((home (getenv "RE_USE_HOME")))
  (when (or (null home) (string-empty-p home))
    (let* ((this (or load-file-name buffer-file-name))
           (repo (and this
                      (expand-file-name
                       "../.." (file-name-directory this))))
           (dist (and repo (expand-file-name "dist" repo))))
      (when (file-directory-p dist)
        (let ((cand (car (sort
                          (cl-remove-if-not
                           #'file-directory-p
                           (directory-files dist t "\\`re-use-"))
                          #'string>))))
          (when (and cand (file-directory-p cand))
            (setenv "RE_USE_HOME" cand)
            (princ (format "note: RE_USE_HOME defaulted to %s\n" cand))))))))

;; ---- diagnostics capture -------------------------------------------------
;; In batch, flymake does not reliably surface eglot's diagnostics, so we
;; capture the raw LSP `publishDiagnostics' notifications directly, keyed by
;; the absolute file path, with an :after method on eglot's own handler.
(defvar re-use-test--diag-store (make-hash-table :test 'equal)
  "Map absolute path -> vector of raw LSP Diagnostic plists.")

(cl-defmethod eglot-handle-notification :after
  (_server (_method (eql textDocument/publishDiagnostics))
           &key uri diagnostics &allow-other-keys)
  (ignore-errors
    (puthash (expand-file-name (eglot--uri-to-path uri))
             (or diagnostics [])
             re-use-test--diag-store)))

;; ---- check bookkeeping ---------------------------------------------------
(defvar re-use-test--failures 0)
(defvar re-use-test--checks 0)

(defun re-use-test--check (name ok &optional detail)
  "Record a check NAME with boolean OK and optional DETAIL string."
  (setq re-use-test--checks (1+ re-use-test--checks))
  (if ok
      (princ (format "ok   %s\n" name))
    (setq re-use-test--failures (1+ re-use-test--failures))
    (princ (format "FAIL %s%s\n" name (if detail (format " - %s" detail) "")))))

;; ---- overall 90 s watchdog ----------------------------------------------
;; A lisp timer kills the child connection and exits non-zero if the run
;; overruns 90 s, so a wedged server can never make the test hang.
(defvar re-use-test--conn nil "The most recent live eglot connection.")
(defvar re-use-test--conns '() "All eglot connections started, for cleanup.")

(defun re-use-test--force-shutdown ()
  "Best-effort kill of every eglot connection and its child process."
  (dolist (c (cons re-use-test--conn re-use-test--conns))
    (ignore-errors
      (when (and c (jsonrpc-running-p c))
        (let ((proc (jsonrpc--process c)))
          (when (process-live-p proc) (delete-process proc)))))))

(defvar re-use-test--watchdog
  (run-at-time
   90 nil
   (lambda ()
     (princ "FAIL live-eglot - overall 90s guard fired; killing child\n")
     (re-use-test--force-shutdown)
     (kill-emacs 1))))

;; ---- fixture workspace ---------------------------------------------------
(defvar re-use-test--dir
  (let ((d (make-temp-file "re-use-live-" t)))
    d))

(defun re-use-test--write (name lines)
  "Write LINES (a list of strings) to file NAME in the fixture dir."
  (let ((path (expand-file-name name re-use-test--dir)))
    (with-temp-file path
      (insert (mapconcat #'identity lines "\n") "\n"))
    path))

;; Fixtures copied from clients/neovim/test/headless_test.lua.
(re-use-test--write ".re-use" '(""))
(re-use-test--write
 "bank.use"
 '("model Bank" "" "class Account" "  attributes" "    balance : Integer init = 0"
   "    limit : Integer init = 100" "end" "" "constraints"
   "  context Account inv notOverLimit: self.balance <= self.limit"))
(re-use-test--write "broken.soil" '("!new Account('a'" "!a.balance := "))
(re-use-test--write
 "live.soil"
 '("-- use-model: bank.use" "!new Account('a')" "!a.balance := 150" "!a.balance := 50"))

;; ---- make eglot launch our launcher through RE_USE_HOME ------------------
;; `re-use-server-command' (from re-use-mode.el) already resolves the launcher
;; via RE_USE_HOME; the eglot-server-programs entry uses it.  We do not
;; hard-code any other path.  Force the fixture dir to be the project root so
;; eglot passes the right rootUri.

(setq eglot-sync-connect t)            ;; block until initialized in batch
(setq eglot-connect-timeout 60)
(setq eglot-autoshutdown nil)

(defun re-use-test--project (dir)
  "A trivial project whose root is DIR."
  (cons 'transient (expand-file-name dir)))

(cl-defmethod project-root ((project (head transient)))
  (cdr project))

(defun re-use-test--find-project (_dir)
  (re-use-test--project re-use-test--dir))

;; Make project.el resolve any file in the fixture to our transient project.
(add-hook 'project-find-functions #'re-use-test--find-project)

(defun re-use-test--open (name mode)
  "Open fixture NAME in MODE and return its buffer (visiting the file)."
  (let ((buf (find-file-noselect (expand-file-name name re-use-test--dir))))
    (with-current-buffer buf
      (funcall mode))
    buf))

;; Use the public `eglot' entry point with an explicit contact, which is
;; stable across versions, rather than the private `eglot--connect'.
(defun re-use-test--eglot (buffer)
  "Connect eglot in BUFFER using an explicit server contact; return connection."
  (with-current-buffer buffer
    (let* ((entry (cdr (assoc '(use-mode soil-mode) eglot-server-programs)))
           (contact (funcall entry))
           (project (re-use-test--project re-use-test--dir))
           ;; eglot's 5th arg is a single LANGUAGE-ID *string*, not an alist.
           (lang-id (if (eq major-mode 'use-mode) "use" "soil")))
      ;; eglot args: MANAGED-MAJOR-MODE PROJECT CLASS CONTACT LANGUAGE-ID
      (let ((conn (eglot major-mode project 'eglot-lsp-server contact lang-id)))
        (setq re-use-test--conn conn)
        (push conn re-use-test--conns)
        conn))))

(defun re-use-test--shutdown (conn)
  "Shut CONN down and wait briefly, so only one server runs at a time."
  (ignore-errors
    (when (and conn (jsonrpc-running-p conn))
      (eglot-shutdown conn 'wait 5))))

;; ---- deadline-based polling ---------------------------------------------
(defun re-use-test--wait (seconds predicate)
  "Poll PREDICATE every 0.1 s until true or SECONDS elapse.
Pumps process output so the eglot child can make progress.  Returns the
predicate value (non-nil on success)."
  (let ((deadline (+ (float-time) seconds))
        (result nil))
    (while (and (not (setq result (funcall predicate)))
                (< (float-time) deadline))
      (accept-process-output nil 0.1)
      (when (and re-use-test--conn (jsonrpc-running-p re-use-test--conn))
        (accept-process-output (jsonrpc--process re-use-test--conn) 0.05)))
    result))

(defun re-use-test--request (conn method params)
  "Synchronous jsonrpc request METHOD (a string) with PARAMS on CONN.
jsonrpc requires the method as a symbol, so we intern it here.  Returns
the result or nil on error/timeout."
  (condition-case err
      (jsonrpc-request conn (intern method) params :timeout 20)
    (error (princ (format "   (request %s failed: %s)\n" method
                          (error-message-string err)))
           nil)))

(defun re-use-test--diags (buffer)
  "Return the captured raw LSP diagnostics (a list of plists) for BUFFER."
  (let* ((path (expand-file-name (buffer-file-name buffer)))
         (vec (gethash path re-use-test--diag-store)))
    (append (or vec []) nil)))

(defun re-use-test--diag-severity (d)
  "LSP severity of diagnostic plist D (1=Error .. 4=Hint); nil if unset."
  (plist-get d :severity))

(defun re-use-test--diag-message (d)
  "Message string of diagnostic plist D."
  (or (plist-get d :message) ""))

(defun re-use-test--diag-line (d)
  "0-based start line of diagnostic plist D."
  (plist-get (plist-get (plist-get d :range) :start) :line))

;; Build params helpers using eglot's own uri/position machinery.
(defun re-use-test--text-document (buffer)
  (with-current-buffer buffer
    (list :uri (eglot--path-to-uri (buffer-file-name)))))

;; ---- the test body -------------------------------------------------------
(defun re-use-test--run ()
  (let ((launcher (ignore-errors (re-use-program))))
    (re-use-test--check
     "launcher resolves and exists"
     (and launcher (file-exists-p launcher))
     (format "program=%S" launcher)))

  ;; 3. broken.soil -> error diagnostic on the right line (0-based line 0 or 1).
  (let* ((buf (re-use-test--open "broken.soil" 'soil-mode))
         (conn (re-use-test--eglot buf)))
    (let ((got (re-use-test--wait
                30
                (lambda () (> (length (re-use-test--diags buf)) 0)))))
      (re-use-test--check "syntax error diagnostics arrive" got)
      (let* ((ds (re-use-test--diags buf))
             (err (cl-find-if
                   (lambda (d) (let ((s (re-use-test--diag-severity d)))
                                 (or (null s) (<= s 1))))
                   ds)))
        (re-use-test--check "a syntax diagnostic is error level" (and ds err))
        (let ((d (or err (car ds))))
          (re-use-test--check
           "the syntax diagnostic is on the right line"
           (and d (memq (re-use-test--diag-line d) '(0 1)))
           (and d (format "line0=%S" (re-use-test--diag-line d)))))))
    (re-use-test--shutdown conn))

  ;; 4. bank.use -> documentSymbol and hover.
  (let* ((buf (re-use-test--open "bank.use" 'use-mode))
         (conn (re-use-test--eglot buf)))
    (re-use-test--wait 15 (lambda () (jsonrpc-running-p conn)))
    ;; outline
    (let* ((td (re-use-test--text-document buf))
           (syms (re-use-test--request
                  conn "textDocument/documentSymbol"
                  (list :textDocument td)))
           (bank (and (vectorp syms) (> (length syms) 0) (aref syms 0)))
           (bank-name (and bank (plist-get bank :name)))
           (children (and bank (plist-get bank :children)))
           (child-names (and (vectorp children)
                             (mapcar (lambda (c) (plist-get c :name))
                                     (append children nil))))
           (has-account (and child-names (member "Account" child-names)))
           (outline-ok (and (equal bank-name "Bank") has-account))
           (outline-detail (format "bank=%S children=%S" bank-name child-names)))
      (re-use-test--check "outline has model Bank with child Account"
                          outline-ok outline-detail))
    ;; hover on the `balance' attribute: 0-based line 4, character 6.
    (let* ((td (re-use-test--text-document buf))
           (hover (re-use-test--request
                   conn "textDocument/hover"
                   (list :textDocument td
                         :position (list :line 4 :character 6))))
           (contents (and hover (plist-get hover :contents)))
           (text (cond
                  ((stringp contents) contents)
                  ((and (listp contents) (plist-get contents :value))
                   (plist-get contents :value))
                  ((vectorp contents)
                   (mapconcat (lambda (c)
                                (if (stringp c) c
                                  (or (plist-get c :value) "")))
                              (append contents nil) "\n"))
                  (t (format "%S" contents))))
           (hover-ok (and text (string-match-p "balance : Integer" text)))
           (hover-detail (and text (substring text 0 (min 80 (length text))))))
      (re-use-test--check "hover on the attribute shows balance : Integer"
                          hover-ok hover-detail))
    (re-use-test--shutdown conn))

  ;; 5. live.soil -> live invariant diagnostic containing "violates", on the
  ;; statement that caused it (0-based line 2: "!a.balance := 150").
  (let* ((buf (re-use-test--open "live.soil" 'soil-mode))
         (conn (re-use-test--eglot buf)))
    (with-current-buffer buf (save-buffer))
    ;; eglot only advertises a bare numeric `textDocumentSync', so it does not
    ;; emit `didSave' on its own; send it explicitly as a conformant client
    ;; would, which is what triggers the server's live-on-save analysis.
    (with-current-buffer buf
      (jsonrpc-notify conn 'textDocument/didSave
                      (list :textDocument (re-use-test--text-document buf)
                            :text (buffer-substring-no-properties
                                   (point-min) (point-max)))))
    (let ((got (re-use-test--wait
                30
                (lambda ()
                  (cl-some (lambda (d)
                             (string-match-p "violates"
                                             (re-use-test--diag-message d)))
                           (re-use-test--diags buf))))))
      (re-use-test--check "saving a script gives live violates diagnostics" got)
      (let ((viol (cl-find-if
                   (lambda (d)
                     (string-match-p "violates" (re-use-test--diag-message d)))
                   (re-use-test--diags buf))))
        (re-use-test--check
         "the violation sits on the statement that caused it"
         (and viol (eql (re-use-test--diag-line viol) 2))
         (and viol (format "line0=%S msg=%s"
                           (re-use-test--diag-line viol)
                           (re-use-test--diag-message viol))))))
    (re-use-test--shutdown conn))

  ;; 6. shutdown and no leftover child.
  (dolist (b (buffer-list))
    (with-current-buffer b
      (when (and (bound-and-true-p eglot--managed-mode)
                 (eglot-current-server))
        (re-use-test--shutdown (eglot-current-server)))))
  (dolist (c re-use-test--conns) (re-use-test--shutdown c))
  ;; give processes a moment to die
  (re-use-test--wait 5 (lambda () nil))
  (let ((leftover
         (cl-remove-if-not
          (lambda (p)
            (let ((name (process-name p))
                  (cmd (ignore-errors (process-command p))))
              (and (process-live-p p)
                   (or (string-match-p "re-use\\|java" (or name ""))
                       (cl-some (lambda (a)
                                  (and (stringp a)
                                       (string-match-p "re-use\\|java\\|use-lsp" a)))
                                (or cmd '()))))))
          (process-list))))
    (re-use-test--check
     "no re-use or java child left after shutdown"
     (null leftover)
     (and leftover (mapconcat #'process-name leftover ", ")))))

;; ---- drive it, report, exit ---------------------------------------------
(unwind-protect
    (condition-case err
        (re-use-test--run)
      (error
       (setq re-use-test--failures (1+ re-use-test--failures))
       (princ (format "FAIL live-eglot - unexpected error: %s\n"
                      (error-message-string err)))))
  (re-use-test--force-shutdown)
  (when (timerp re-use-test--watchdog) (cancel-timer re-use-test--watchdog)))

(princ (format "%d checks, %d failed\n" re-use-test--checks re-use-test--failures))
(kill-emacs (if (zerop re-use-test--failures) 0 1))

;;; test-live-eglot.el ends here
