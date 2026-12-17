;;; re-use-mode.el --- USE client for Emacs (use-mode, soil-mode) -*- lexical-binding: t; -*-

;; A thin Emacs client for the USE language server.  It provides two major
;; modes -- `use-mode' for `.use' models and `soil-mode' for `.soil' scripts --
;; with comment syntax and a little font-lock, and registers the language server
;; `re-use lsp' with BOTH eglot and lsp-mode.  No language logic lives here;
;; diagnostics and code lenses come from the server.
;;
;; The file loads cleanly even when neither eglot nor lsp-mode is installed:
;; registration is deferred with `with-eval-after-load'.
;;
;; Workspace root markers: `.re-use' or `.git'.  A script's model is named by
;; its `-- use-model:' header (see docs/clients.md).

;;; Code:

(defgroup re-use nil
  "USE language client (re-use)."
  :group 'languages
  :prefix "re-use-")

(defcustom re-use-command "re-use"
  "The launcher command for the USE language server.
If the environment variable RE_USE_HOME is set and this is the default
value, `re-use-server-command' prefers $RE_USE_HOME/bin/re-use."
  :type 'string
  :group 're-use)

(defcustom re-use-args '("lsp")
  "Arguments passed to `re-use-command' to start the language server."
  :type '(repeat string)
  :group 're-use)

(defun re-use-program ()
  "Return the launcher program path.
`re-use-command' if customised; else $RE_USE_HOME/bin/re-use when
RE_USE_HOME is set; else the bare \"re-use\"."
  (let ((home (getenv "RE_USE_HOME")))
    (cond
     ((and re-use-command (not (string= re-use-command "re-use")))
      re-use-command)
     ((and home (> (length home) 0))
      (expand-file-name "bin/re-use" home))
     (t "re-use"))))

(defun re-use-server-command ()
  "Return the server launch command as a list, e.g. (\"re-use\" \"lsp\").
This is exactly what the eglot and lsp-mode registrations use."
  (cons (re-use-program) (copy-sequence re-use-args)))

;;;; Syntax tables ----------------------------------------------------------

(defvar re-use-mode-syntax-table
  (let ((table (make-syntax-table)))
    ;; `--' starts a line comment that ends at the newline.
    (modify-syntax-entry ?- ". 12" table)
    (modify-syntax-entry ?\n ">" table)
    ;; single quotes delimit strings
    (modify-syntax-entry ?' "\"" table)
    table)
  "Syntax table shared by `use-mode' and `soil-mode'.")

;;;; Font lock ---------------------------------------------------------------

(defconst re-use-model-keywords
  '("model" "class" "abstract" "association" "associationclass"
    "composition" "aggregation" "between" "attributes" "operations"
    "constraints" "inv" "pre" "post" "init" "derive" "enum" "end"
    "context" "def" "role")
  "Keywords highlighted in `use-mode'.")

(defconst re-use-ocl-keywords
  '("and" "or" "not" "implies" "xor" "if" "then" "else" "endif"
    "let" "in" "self")
  "OCL operator words highlighted in `use-mode'.")

(defconst re-use-soil-keywords
  '("new" "create" "destroy" "delete" "insert" "into" "from" "set"
    "for" "in" "do" "if" "then" "else" "end" "declare" "openter" "opexit")
  "Keywords highlighted in `soil-mode'.")

(defun re-use--font-lock (words)
  "Build a font-lock keyword list matching WORDS as whole words."
  (list (cons (concat "\\<" (regexp-opt words t) "\\>")
              'font-lock-keyword-face)))

;;;; Major modes -------------------------------------------------------------

(define-derived-mode use-mode prog-mode "USE"
  "Major mode for editing USE `.use' model files."
  :syntax-table re-use-mode-syntax-table
  (setq-local comment-start "-- ")
  (setq-local comment-end "")
  (setq-local font-lock-defaults
              (list (re-use--font-lock
                     (append re-use-model-keywords re-use-ocl-keywords)))))

(define-derived-mode soil-mode prog-mode "SOIL"
  "Major mode for editing USE `.soil' script files."
  :syntax-table re-use-mode-syntax-table
  (setq-local comment-start "-- ")
  (setq-local comment-end "")
  (setq-local font-lock-defaults
              (list (re-use--font-lock re-use-soil-keywords))))

;;;###autoload
(add-to-list 'auto-mode-alist '("\\.use\\'" . use-mode))
;;;###autoload
(add-to-list 'auto-mode-alist '("\\.soil\\'" . soil-mode))

;;;; LSP client registration -------------------------------------------------

;; eglot: register the server program for both modes.  Deferred so the file
;; loads even without eglot installed.
(with-eval-after-load 'eglot
  (add-to-list 'eglot-server-programs
               (cons '(use-mode soil-mode)
                     (lambda (&optional _interactive &rest _)
                       (re-use-server-command)))))

;; lsp-mode: register a client that launches the same command.  Deferred so the
;; file loads even without lsp-mode installed.
(with-eval-after-load 'lsp-mode
  (when (fboundp 'lsp-register-client)
    (add-to-list 'lsp-language-id-configuration '(use-mode . "use"))
    (add-to-list 'lsp-language-id-configuration '(soil-mode . "soil"))
    (lsp-register-client
     (make-lsp-client
      :new-connection (lsp-stdio-connection #'re-use-server-command)
      :activation-fn (lsp-activate-on "use" "soil")
      :server-id 're-use))))

(provide 're-use-mode)

;;; re-use-mode.el ends here
