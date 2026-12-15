<!--* freshness: { reviewed: '2026-12-15' } *-->
# lsp

## Overview
LSP integration between the IntelliJ Platform LSP client and the Dart Analysis Server (DAS).
Supports two transport modes controlled by `DartFullLspMode`:

- **Full LSP mode**: launches `dart language-server --protocol=lsp` directly over StdIO via
  `DartLspServerDescriptor` (`LspCommunicationChannel.StdIO`) and bypasses legacy DAS and
  `DartBridgeLspServer`.
- **Bridge mode**: connects over a loopback socket to the in-process `DartBridgeLspServer`,
  which translates requests into legacy DAS `lsp.handle` requests on the existing
  [analyzer](../analyzer/ABOUT.md) connection.

## Interface
- `DartFullLspMode`: unconditionally enables Full LSP mode for all Dart SDK versions
  (defaulting to `false` in unit test mode unless `enabledInTests` is set so untouched legacy
  tests remain unaffected until legacy code is deleted).
- `DartBridgeLspServer`: the bridge `DartLanguageServer` (Bridge mode). Its KDoc describes the request flow.
- `DartBridgeLspServerManager`: project service that opens the loopback `ServerSocket` and runs the bridge.
- `DartLspServerDescriptor`: `LspServerDescriptor` supporting both `"Dart Analysis Server"`
  (Full LSP over StdIO, scoped to Dart-enabled module content roots) and `"Dart (Bridge)"`
  (loopback socket, `startProcess = false`). Populates `processId` and `rootUri` in
  `createInitializeParams()`, advertises Dart code action kinds, `closingLabels`,
  `experimental.supportsWindowShowMessageRequest`, and `initializationOptions.allowOpenUri`, and defines
  `DartLspCodeActionsSupport` (excludes `source` / `source.*` code actions from `Alt+Enter` intentions),
  `DartLspCompletionSupport`, `DartLspSemanticTokensSupport`, and `DartLsp4jClient` (handles
  `publishDiagnostics`, `dart/textDocument/publishClosingLabels`, modal-safe `window/showMessageRequest`,
  `dart/openUri`, and `$/progress` `"ANALYZING"` busy notifications).
- `DartLspServerSupportProvider`: provider registered in plugin.xml; starts the native server on
  `fileOpened` and exposes the Language Services status bar widget in Full LSP mode, and remains
  manual/hidden in Bridge mode.
- `DartLspEditorListener`: `FileEditorManagerListener` that keeps `DartProblemsView` current file
  in sync and triggers `DartSdkUpdateChecker` in Full LSP mode.
- `DartLanguageServer`: custom protocol extensions (`dart/textDocument/super`, `dart/diagnosticServer`,
  `dart/connectToDtd`, `dart/reanalyze`), `DartLanguageClient` (`dart/textDocument/publishClosingLabels`,
  `dart/openUri`), `DartOpenUriParams`, `DiagnosticServerResult`, `ConnectToDtdParams`, and the
  `DartLspService` lifecycle/request helper object.
- `DartLspDiagnosticConverter`: converts LSP diagnostics into legacy `AnalysisError`s for the
  Dart Analysis tool window and Project View.
- `DartLspClosingLabelsService` (with `DartPublishClosingLabelsParams`, `DartLspClosingLabel`):
  project service that holds closing labels published over LSP.
- `DartLspConfigurationSync` (with internal `DartLspConfigurationPushState`): tracks the last
  `dart` section sent to the server and requests another pull when the settings change.
- `DartLspWorkspaceConfiguration`: builds the `dart` section with `inlayHints`, the IDE's Dart
  `lineLength` (omitting negative margins so Dart uses its default; `formatter.page_width` in
  `analysis_options.yaml` still takes precedence), and `analysisExcludedFolders` in Full LSP mode.
- `DartLspInlayHintsConfiguration`: maps Dart inlay-hint checkboxes to the `inlayHints` object.
- `DartLspCodeStyleListener.kt`: defines the application and project listeners that check each open
  project's effective Dart margin when code style changes. A project-bus event may not reach the
  application listener even when other projects share the edited scheme.
- `DartLspInlayHintSupport`: `LspInlayHintSupport` that filters server hints by kind.
- `LspMethod`: enum of supported LSP methods and their experimental flags.

## Invariants
- In Full LSP mode, `DartAnalysisServerService.serverReadyForRequest()` returns `false` so legacy
  DAS is never launched, and all migrated `isLsp*Enabled` / `isExperimentalLspFeaturesEnabled`
  gates evaluate to `true` regardless of the legacy experimental checkbox or LSP-over-legacy SDK thresholds.
- In Bridge mode, standard document sync notifications (`didOpen`, `didChange`, `didClose`) are
  ignored (file content stays synced through DAS `analysis.updateContent`), `fileOpened` is a
  no-op, and the LSP status-bar widget is hidden.
- `DartFullLspMode.isEnabled` defaults to `false` in unit test mode unless `enabledInTests` is set,
  preserving existing legacy/bridge unit tests.

## Side Effects
- In Full LSP mode, spawns `dart language-server --protocol=lsp` per project over StdIO and
  reconciles server lifecycle/configuration on SDK or workspace root changes via `DartLspService`.
- In Bridge mode, opens a loopback `ServerSocket` on a dynamic port and serves JSON-RPC in-process.
- Sends `workspace/didChangeConfiguration` when the Dart line length, inlay hints, or (in Full LSP
  mode) `analysisExcludedFolders` differ from the last reply. Code style listeners check on Apply;
  hint settings are checked before each hint request because those settings publish no change event.
  The bridge sends this notification only on Dart SDK `3.14.0-258.0.dev` and later.
- The descriptor records the section it builds for a pull on either transport. There is no startup
  retry if an Apply is missed while the initial pull or bridge connection is in progress. Only a
  change to `inlayHints` refreshes the hint cache.
