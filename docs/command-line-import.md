# Importing Pre-Approved Command Names from a Command Line

**English** | [한국어](command-line-import.ko.md) · [README](../README.md)

Under command management in administrator settings, click **Paste command line** and enter a single-line command. After clicking **Extract command names**, select the names you need and click **Add selected names to draft**. Changes take effect only after saving through the existing risk review and OK confirmation flow. Extracted names start unselected.

The registration unit is the command name. Once registered, other options and arguments for that command name are also governed by the existing pre-approval policy; this feature does not approve only the pasted single line. It does not change `sudo` permissions, model usage, or user-configured score thresholds. Names in the deny list and names already in the draft are excluded from import.

The server's existing command-name parser is also used in the browser. Pipes, redirections, supported quoting, and literal nested commands are interpreted under the same rules. Name extraction is neither command execution nor an argument-safety evaluation. Code passed to interpreters such as Python is not parsed into new pre-approval rules. For dynamic or unsupported syntax or incomplete input, the entire extraction is rejected rather than registering partial names. Command-name import does not support multi-line input. This is separate from multi-line command and heredoc support in the execution tool; multi-line commands are never approved from the name list alone and go through full raw-text evaluation or individual approval.

Inputs are limited to 32KiB (32,768 bytes) in UTF-8, 80 characters per command name, and 128 names total including the existing draft. If the selected batch exceeds the list limit, none of the batch is added. Changing the raw text clears previous candidates and selections.

Regular commands in approval history have a **Register command names from history** button. It populates the raw text into the latest settings only when the current target ID, connection revision, and profile all match the history entry. It does not auto-select or save. Older history entries lacking connection metadata do not enable the button, and pending or running requests, file transfers, and submitted-source execution entries do not provide the registration button.

Pasted raw text is parsed only in page memory and is never sent to any API or model during extraction or selection. The history button queries the settings API to read the latest connection metadata without re-transmitting the raw command text. Save requests contain only the policy's command-name list. Switching targets or pages, reloading settings, completing a save, or signing out clears the import input, and late-arriving history lookups do not repopulate it. This feature does not delete raw text stored in existing execution history.

Verification was performed against synthetic data and a loopback server. Playwright tests across Chromium, Firefox, and WebKit at viewport widths of 320, 390, 768, 1024, and 1440 in Korean and English checked the save flow, keyboard navigation, candidate scrolling, and command grid scrolling. WebKit checks do not substitute for real Safari or physical mobile device testing. Actual deployment status and live execution results must be verified from separate deployment records.
