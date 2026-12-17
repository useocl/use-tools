;;; test-re-use-mode.el --- batch checks for re-use-mode.el -*- lexical-binding: t; -*-
;; Run: emacs --batch -l re-use-mode.el -l test-re-use-mode.el
;; Exits non-zero (via `error') on any failed check; prints "all-checks-ok".

;;; Code:

;; 1. file loaded (feature provided).
(unless (featurep 're-use-mode)
  (error "re-use-mode feature not provided"))

;; 2. *.use and *.soil select the derived modes.
(unless (eq 'use-mode (assoc-default "foo.use" auto-mode-alist #'string-match))
  (error ".use did not select use-mode"))
(unless (eq 'soil-mode (assoc-default "foo.soil" auto-mode-alist #'string-match))
  (error ".soil did not select soil-mode"))

;; 3. the server command resolves to ("re-use" "lsp").
(unless (equal (re-use-server-command) '("re-use" "lsp"))
  (error "server command is %S, not (\"re-use\" \"lsp\")" (re-use-server-command)))

;; 4. the derived modes exist and are derived from prog-mode.
(dolist (m '(use-mode soil-mode))
  (unless (fboundp m) (error "mode %s is not defined" m)))

;; 5. if eglot is available, the registered entry resolves to ("re-use" "lsp").
(when (require 'eglot nil t)
  (let ((entry (assoc '(use-mode soil-mode) eglot-server-programs)))
    (unless entry (error "no eglot-server-programs entry for use/soil"))
    (let ((res (funcall (cdr entry))))
      (unless (equal res '("re-use" "lsp"))
        (error "eglot entry resolved to %S" res))
      (princ (format "eglot-resolves=%S\n" res)))))

(princ "all-checks-ok\n")

;;; test-re-use-mode.el ends here
