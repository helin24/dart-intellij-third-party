# Full LSP Mode for the Dart IntelliJ Plugin

This document summarizes the complete Full LSP switchover implemented on the `full-lsp-complete` branch (built on top of PR #926 / #753 and PR #765 / #407). Unlike `full-lsp-switchover`, this branch switches unconditionally to Full LSP without rollout flags or randomized bucketing, while leaving legacy DAS and bridge code on disk to keep the diff minimal for review and defer deletion to a follow-up cleanup PR.

## 1. Overview: Complete Switchover Without Deleting Legacy Code Yet

Historically, the Dart plugin ran the Dart Analysis Server (DAS) in legacy protocol mode (`analysis_server.dart.snapshot`) and routed migrated IDE features through an in-process loopback bridge (`DartBridgeLspServer`) that translated LSP requests into legacy DAS `lsp.handle` calls.

In **Full LSP mode**, the plugin runs the Dart Analysis Server natively in LSP mode:

```text
Legacy/Bridge: IntelliJ LSP Client <--loopback TCP--> DartBridgeLspServer <--StdIO (DAS)--> dart analysis_server (legacy)
Full LSP mode: IntelliJ LSP Client <------------StdIO (LSP)-------------> dart language-server --protocol=lsp
```

- **Unconditional switchover (`DartFullLspMode`)**: [`DartFullLspMode.kt`](third_party/src/main/java/com/jetbrains/lang/dart/lsp/DartFullLspMode.kt) has no registry keys, no rollout percentage, no randomized bucketing, and no SDK version gate — Full LSP mode is unconditionally enabled for all projects.
- **No legacy DAS process is launched**: `DartAnalysisServerService.serverReadyForRequest()` returns `false` immediately.
- **No loopback bridge socket is opened**: `DartLspServerDescriptor.lspCommunicationChannel` returns `LspCommunicationChannel.StdIO`.
- **All migrated LSP features are unconditionally active**: all `DartAnalysisServerService.isLsp*Enabled(project)`, `isLspHighlightingActive(project)`, and `DartConfigurable.isExperimentalLspFeaturesEnabled(project)` checks evaluate to `true`, and the legacy "Turn on experimental LSP features" checkbox is hidden in **Settings | Languages & Frameworks | Dart**.
- **Minimal diff (legacy code retained for follow-up cleanup)**: legacy/bridge classes remain intact on disk (bypassed at runtime) and `DartFullLspMode.isEnabled` defaults to `false` in unit test mode unless `enabledInTests` is set so existing legacy/bridge unit tests remain green until the deletion follow-up PR.
- **Telemetry**: `SettingsData` (`DartStartupActivity.kt` / `DartSettingsAnalyticsService.kt`) reports `"fullLspModeEnabled"`.

---

## 2. Native Transport, Lifecycle, and Protocol Details

### Process Launch & `initialize` Handshake
Implemented in [`DartLspServerDescriptor.kt`](third_party/src/main/java/com/jetbrains/lang/dart/lsp/DartLspServerDescriptor.kt):
- **Command line**: `[<dart>, <dart.server.vm.options...>, "language-server", "--protocol=lsp", "--client-id=<IDE>", "--client-version=<API>", optional "--suppress-analytics", <dart.server.additional.arguments...>]`, with `Analytics.updateEnvironment(commandLine)` applied.
- **Workspace roots**: collected from Dart-enabled module content entries (`DartLspServerDescriptor.computeRoots(project)`), falling back to `project.getBaseDirectories()`.
- **Strict `InitializeParams` requirements**: `dart language-server --protocol=lsp` rejects `initialize` with `-32602` if either `processId` or `rootUri` is omitted in JSON (LSP4J omits `null` fields, and `LspServerDescriptor` omits `rootUri` whenever `roots.size != 1`). `createInitializeParams()` always populates `processId = ProcessHandle.current().pid().toInt()` and `rootUri` (first root URI, or `""` when empty) alongside `workspaceFolders`.
- **Client capabilities**: advertises `relatedInformation`, `codeDescriptionSupport`, expanded `codeActionKind.valueSet` (`RefactorExtract`, `RefactorInline`, `RefactorRewrite`, `SourceOrganizeImports`, `SourceFixAll`, `"source.sortMembers"`), `window.workDoneProgress = true`, and `closingLabels` (`experimental` + `initializationOptions`).

### Lifecycle & Workspace Synchronization
- **Startup & file open**: [`DartStartupActivity.kt`](third_party/src/main/java/com/jetbrains/lang/dart/DartStartupActivity.kt), [`DartPubActionBase.kt`](third_party/src/main/java/com/jetbrains/lang/dart/ide/actions/DartPubActionBase.kt), [`DartEditorNotificationsProvider.java`](third_party/src/main/java/com/jetbrains/lang/dart/ide/actions/DartEditorNotificationsProvider.java), and [`DartLspServerSupportProvider.kt`](third_party/src/main/java/com/jetbrains/lang/dart/lsp/DartLspServerSupportProvider.kt) call `DartLspService.ensureServerStarted(project)` (or `serverStarter.ensureServerStarted`).
- **Workspace/SDK changes**: [`DartWorkspaceModelChangeListener.java`](third_party/src/main/java/com/jetbrains/lang/dart/DartWorkspaceModelChangeListener.java) and [`DartConfigurable.java`](third_party/src/main/java/com/jetbrains/lang/dart/sdk/DartConfigurable.java) call `DartLspService.onWorkspaceOrSdkChanged(project)`, which stops the server if Dart support is disabled, restarts it if SDK or roots changed (or it crashed), and otherwise triggers `DartLspConfigurationSync.pushConfigurationIfChanged()`.
- **Excluded folders**: [`DartLspWorkspaceConfiguration.kt`](third_party/src/main/java/com/jetbrains/lang/dart/lsp/DartLspWorkspaceConfiguration.kt) adds `"analysisExcludedFolders"` (`.idea` + Dart module excluded folders except `/packages`) to the `"dart"` workspace configuration section in Full LSP mode.
- **Status bar widget**: [`DartLspServerSupportProvider.kt`](third_party/src/main/java/com/jetbrains/lang/dart/lsp/DartLspServerSupportProvider.kt) exposes **Dart Analysis Server** with `DartIcons.Dart_16` and a link to `DartConfigurable` when `descriptor.isFullLsp` is `true` (without touching `DartSdk` on the EDT).
- **Actions**: [`RestartDartAnalysisServerAction.java`](third_party/src/main/java/com/jetbrains/lang/dart/ide/errorTreeView/RestartDartAnalysisServerAction.java) calls `DartLspService.restartServer(project)`; [`ReanalyzeDartSourcesAction.java`](third_party/src/main/java/com/jetbrains/lang/dart/ide/errorTreeView/ReanalyzeDartSourcesAction.java) sends `dart/reanalyze` when running or restarts when stopped; `AnalysisServerDiagnosticsAction` and `DartToolingDaemonService` already communicate via `DartLspService` (`dart/diagnosticServer`, `dart/connectToDtd`).
- **Editor & Project View**: [`DartAnnotator.java`](third_party/src/main/java/com/jetbrains/lang/dart/ide/annotator/DartAnnotator.java) skips legacy DAS highlighting/errors while keeping PSI-only annotations (ternary `:`, string escapes, symbol literals); [`DartNodeDecorator.java`](third_party/src/main/java/com/jetbrains/lang/dart/projectView/DartNodeDecorator.java) queries `DartProblemsView` directly.

---

## 3. Full-LSP Parity Fixes Included

1. **Modal `window/showMessageRequest` dialogs (#657)**:
   - Patched `Lsp4jClient.showMessageRequest` to be `open` (step #21 in [`.agents/skills/patch-copied-lsp-sources/scripts/patch.py`](.agents/skills/patch-copied-lsp-sources/scripts/patch.py)).
   - `DartLsp4jClient.showMessageRequest` delegates action-bearing prompts to `showServerMessageRequest` ([`DartAnalysisServerImpl.kt`](third_party/src/main/java/com/jetbrains/lang/dart/analyzer/DartAnalysisServerImpl.kt)) so questions arriving during modal progress (e.g., LSP Rename conflict prompts) display as clickable modal dialogs rather than inaccessible notification balloons, and complete the LSP `CompletableFuture` once on click or expiry.
2. **`DartProblemsView` tracking & SDK update check**:
   - [`DartLspEditorListener.kt`](third_party/src/main/java/com/jetbrains/lang/dart/lsp/DartLspEditorListener.kt) keeps `DartProblemsView.setCurrentFile(...)` synced and triggers `DartSdkUpdateChecker.mayBeCheckForSdkUpdate(project)` off the EDT (`AppExecutorUtil`) to avoid `SlowOperations` violations during cold project startup.
3. **`$/progress` `"ANALYZING"` busy indicator**:
   - Patched `Lsp4jClient.notifyProgress` to be `open` via `patch.py` and forwarded `"ANALYZING"` `WorkDoneProgressBegin` / `WorkDoneProgressEnd` notifications in `DartLsp4jClient` to `DartAnalysisServerMessages.sendAnalysisStarted(project, true/false)`.

---

## 4. Known Upstream & Unmigrated Issues

### Upstream JetBrains Platform LSP Issues
- **`LspHighlightingCache` unhandled `ResponseErrorException` on `-32801` (`ContentModified`)**:
  - When a user edits a file while `textDocument/semanticTokens/full` (or `inlayHint`, etc.) is in flight, `dart language-server` returns standard LSP 3.17 `-32801` (`"Document was modified before operation completed"`).
  - `LspRequestExecutorBase.sendRequest` (`suspend`) lets `ResponseErrorException` propagate out of `.await()` (despite `LspServer.sendRequest`'s KDoc stating it returns `null` on server error), and `LspHighlightingCache.scheduleHighlightingsUpdate` launches an unguarded coroutine in `LspCoroutineScopeService`.
  - Reported upstream to JetBrains (`platform-lsp`) rather than locally patched.
- **Upstream `open` methods on `Lsp4jClient`**: `showMessageRequest` and `notifyProgress` are currently patched open in step #21 of `patch.py` and should be requested upstream.

### Unmigrated Legacy-Only Features (Gracefully No-Op in Full LSP Mode)
- Implementations / Overrides gutter markers (#404)
- **Dart Sort Members** action (#716) — server supports `source.sortMembers` / `dart.edit.sortMembers`, but `DartSortMembersAction` is not yet wired to LSP
- Postfix templates (#405)
- Complete Current Statement (`Cmd+Shift+Enter`, #406)
- Right-click Quick Fixes inside the **Dart Analysis** tool window (`DartProblemsViewPanel.addQuickFixActions`)
- Method Hierarchy (`Cmd+Shift+H`) and `CreateEqualsAndHashcodeFix` superclass check
- Flutter plugin extension hooks on `DartAnalysisServerService` (listeners/requests marked `// for Flutter plugin`)

### Plugin Verifier Baselines
- `DartLspServerDescriptor.createInitializeParams()` uses LSP4J's deprecated `InitializeParams.getRootUri/setRootUri/setRootPath` because `dart language-server` rejects `initialize` without `rootUri`. Before merging to `main`, run `./third_party/tool/update_baselines.sh` to record those 3 intentional entries.

---

## 5. Testing & Verification

### Automated Tests
- [`DartFullLspModeTest.kt`](third_party/src/test/java/com/jetbrains/lang/dart/lsp/DartFullLspModeTest.kt): covers Full LSP descriptor & command-line generation, workspace `analysisExcludedFolders`, `DartLsp4jClient` `showMessageRequest` & `notifyProgress`, widget & editor-listener EDT safety, analytics attribution, and a real `dart language-server --protocol=lsp` `initialize` -> `initialized` -> `shutdown` handshake test.
- Run with a local Dart SDK:
  ```bash
  DART_HOME="$(pwd)/dart-sdk" ./gradlew :test --tests "com.jetbrains.lang.dart.lsp.DartFullLspModeTest"
  ```

### Manual Verification (`./gradlew runIde`)
1. Launch the sandbox IDE with `./gradlew runIde` and open a Dart project.
2. Confirm `dart language-server --protocol=lsp` is running and no legacy `analysis_server.dart.snapshot` process exists (`ps aux | grep analysis_server`).
3. Verify the **Language Services** status bar widget displays **Dart Analysis Server**, and **Settings | Languages & Frameworks | Dart** hides the "Turn on experimental LSP features" checkbox.
4. Exercise diagnostics (editor, **Dart Analysis** tool window, Project View squiggles, busy spinner), semantic highlighting, completion, hover, Go to Definition / Implementation / Super, Find Usages, Rename (including a conflict prompt), Quick Fixes / Code Actions, Formatting, Optimize Imports, Inlay Hints, Closing Labels, Restart Analysis Server, and Reanalyze.
