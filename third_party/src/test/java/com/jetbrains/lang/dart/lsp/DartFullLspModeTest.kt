/*
 * Copyright 2026 The Chromium Authors. All rights reserved.
 * Use of this source code is governed by a BSD-style license that can be
 * found in the LICENSE file.
 */
package com.jetbrains.lang.dart.lsp

import com.intellij.ide.util.PropertiesComponent
import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.io.FileUtil
import com.intellij.platform.dartlsp.api.LspCommunicationChannel
import com.intellij.platform.dartlsp.api.LspServer
import com.intellij.platform.dartlsp.api.LspServerDescriptor
import com.intellij.platform.dartlsp.api.LspServerNotificationsHandler
import com.intellij.platform.dartlsp.api.LspServerSupportProvider
import com.intellij.platform.dartlsp.api.customization.LspCodeActionsSupport
import com.intellij.platform.dartlsp.api.customization.LspCommandsSupport
import com.intellij.platform.dartlsp.api.customization.LspCompletionSupport
import com.intellij.platform.dartlsp.api.customization.LspDiagnosticsSupport
import com.intellij.platform.dartlsp.api.customization.LspDocumentSymbolSupport
import com.intellij.platform.dartlsp.api.customization.LspFindReferencesSupport
import com.intellij.platform.dartlsp.api.customization.LspFormattingSupport
import com.intellij.platform.dartlsp.api.customization.LspGoToDefinitionSupport
import com.intellij.platform.dartlsp.api.customization.LspGoToImplementationSupport
import com.intellij.platform.dartlsp.api.customization.LspOptimizeImportsSupport
import com.intellij.platform.dartlsp.api.customization.LspRenameSupport
import com.intellij.platform.dartlsp.api.customization.LspSemanticTokensSupport
import com.intellij.platform.dartlsp.api.customization.LspSignatureHelpSupport
import com.intellij.testFramework.PlatformTestUtil
import com.jetbrains.lang.dart.DartCodeInsightFixtureTestCase
import com.jetbrains.lang.dart.SettingsReportInfo
import com.jetbrains.lang.dart.analyzer.DartAnalysisServerMessages
import com.jetbrains.lang.dart.analyzer.DartAnalysisServerService
import com.jetbrains.lang.dart.buildSettingsData
import com.jetbrains.lang.dart.sdk.DartConfigurable
import com.jetbrains.lang.dart.sdk.DartSdk
import com.jetbrains.lang.dart.sdk.DartSdkUtil
import org.eclipse.lsp4j.CodeActionKind
import org.eclipse.lsp4j.InitializeResult
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.MessageActionItem
import org.eclipse.lsp4j.MessageType
import org.eclipse.lsp4j.ProgressParams
import org.eclipse.lsp4j.ShowMessageRequestParams
import org.eclipse.lsp4j.WorkDoneProgressBegin
import org.eclipse.lsp4j.WorkDoneProgressEnd
import org.eclipse.lsp4j.jsonrpc.RemoteEndpoint
import org.eclipse.lsp4j.jsonrpc.json.JsonRpcMethod
import org.eclipse.lsp4j.jsonrpc.json.MessageJsonHandler
import org.eclipse.lsp4j.jsonrpc.json.StreamMessageConsumer
import org.eclipse.lsp4j.jsonrpc.json.StreamMessageProducer
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.jsonrpc.services.ServiceEndpoints
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class DartFullLspModeTest : DartCodeInsightFixtureTestCase() {

    override fun tearDown() {
        try {
            DartFullLspMode.enabledInTests = null
            PropertiesComponent.getInstance(project).unsetValue("dart.lsp.experimental.enabled")
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    fun testUnitTestModeDefaultsToDisabledAndRespectsOverride() {
        DartFullLspMode.enabledInTests = null
        assertFalse(DartFullLspMode.isEnabled(project))

        DartFullLspMode.enabledInTests = true
        assertTrue(DartFullLspMode.isEnabled(project))

        DartFullLspMode.enabledInTests = false
        assertFalse(DartFullLspMode.isEnabled(project))
    }

    fun testDescriptorFullLspModeConfigurationAndFeatureGates() {
        // Explicitly turn OFF the legacy experimental checkbox; Full LSP mode must still enable all LSP features.
        DartConfigurable.setExperimentalLspFeaturesEnabled(project, false)
        assertFalse(DartConfigurable.isExperimentalLspFeaturesSettingEnabled(project))

        DartFullLspMode.enabledInTests = true

        assertFalse(
            "Persisted experimental checkbox setting should remain false",
            DartConfigurable.isExperimentalLspFeaturesSettingEnabled(project)
        )
        assertTrue(
            "Effective experimental LSP features flag must be true in Full LSP mode",
            DartConfigurable.isExperimentalLspFeaturesEnabled(project)
        )
        assertFalse(
            "Legacy DAS serverReadyForRequest() must return false in Full LSP mode",
            DartAnalysisServerService.getInstance(project).serverReadyForRequest()
        )

        val descriptor = DartLspServerDescriptor(project)
        assertTrue(descriptor.isFullLsp)
        assertEquals("Dart Analysis Server", descriptor.presentableName)
        assertEquals(LspCommunicationChannel.StdIO, descriptor.lspCommunicationChannel)

        val initParams = descriptor.createInitializeParams()
        assertNotNull("processId must be populated for dart language-server", initParams.processId)
        assertTrue(initParams.processId > 0)
        @Suppress("DEPRECATION")
        assertNotNull("rootUri must be populated for dart language-server", initParams.rootUri)

        val caps = initParams.capabilities
        assertEquals(true, caps.window?.workDoneProgress)
        val kinds = caps.textDocument?.codeAction?.codeActionLiteralSupport?.codeActionKind?.valueSet.orEmpty()
        assertTrue(kinds.contains(CodeActionKind.QuickFix))
        assertTrue(kinds.contains(CodeActionKind.RefactorExtract))
        assertTrue(kinds.contains(CodeActionKind.RefactorInline))
        assertTrue(kinds.contains(CodeActionKind.RefactorRewrite))
        assertTrue(kinds.contains(CodeActionKind.SourceOrganizeImports))
        assertTrue(kinds.contains(CodeActionKind.SourceFixAll))
        assertTrue(kinds.contains("source.sortMembers"))

        assertNotNull(caps.textDocument?.semanticTokens)
        assertEquals(
            mapOf(
                "closingLabels" to emptyMap<String, Any>(),
                "supportsWindowShowMessageRequest" to true,
            ),
            caps.experimental,
        )
        assertEquals(
            mapOf("closingLabels" to true, "allowOpenUri" to true),
            descriptor.createInitializationOptions(),
        )

        val custom = descriptor.lspCustomization
        assertTrue(custom.goToDefinitionCustomizer is LspGoToDefinitionSupport)
        assertTrue(custom.goToImplementationCustomizer is LspGoToImplementationSupport)
        assertTrue(custom.completionCustomizer is LspCompletionSupport)
        assertTrue(custom.semanticTokensCustomizer is LspSemanticTokensSupport)
        assertTrue(custom.diagnosticsCustomizer is LspDiagnosticsSupport)
        assertTrue(custom.codeActionsCustomizer is LspCodeActionsSupport)
        assertTrue(custom.commandsCustomizer is LspCommandsSupport)
        assertTrue(custom.formattingCustomizer is LspFormattingSupport)
        assertTrue(custom.findReferencesCustomizer is LspFindReferencesSupport)
        assertTrue(custom.optimizeImportsCustomizer is LspOptimizeImportsSupport)
        assertTrue(custom.inlayHintCustomizer is DartLspInlayHintSupport)
        assertTrue(custom.signatureHelpCustomizer is LspSignatureHelpSupport)
        assertTrue(custom.documentSymbolCustomizer is LspDocumentSymbolSupport)
        assertTrue(custom.renameCustomizer is LspRenameSupport)
    }

    fun testCreateFullLspCommandLine() {
        val tempSdkDir = FileUtil.createTempDirectory("fake-dart-sdk", null, true)
        val binDir = File(tempSdkDir, "bin").apply { mkdirs() }
        val dartExeName = if (System.getProperty("os.name").lowercase().contains("win")) "dart.exe" else "dart"
        val dartExe = File(binDir, dartExeName).apply {
            writeText("#!/bin/sh\n")
            setExecutable(true)
        }
        val sdk = createSdk(FileUtil.toSystemIndependentName(tempSdkDir.absolutePath), "3.14.1")

        val cmdWithSuppress = DartLspServerDescriptor.createFullLspCommandLine(
            sdk = sdk,
            suppressAnalytics = true,
            workDirectory = tempSdkDir.absolutePath,
        )
        assertEquals(dartExe.absolutePath, cmdWithSuppress.exePath)
        assertEquals(tempSdkDir.absolutePath, cmdWithSuppress.workDirectory?.absolutePath)
        val params1 = cmdWithSuppress.parametersList.parameters
        assertTrue(params1.contains("language-server"))
        assertTrue(params1.contains("--protocol=lsp"))
        assertTrue(params1.any { it.startsWith("--client-id=") })
        assertTrue(params1.any { it.startsWith("--client-version=") })
        assertTrue(params1.contains("--suppress-analytics"))

        val cmdWithoutSuppress = DartLspServerDescriptor.createFullLspCommandLine(
            sdk = sdk,
            suppressAnalytics = false,
        )
        assertFalse(cmdWithoutSuppress.parametersList.parameters.contains("--suppress-analytics"))
    }

    fun testWorkspaceConfigurationIncludesAnalysisExcludedFoldersOnlyInFullLspMode() {
        DartFullLspMode.enabledInTests = false
        val bridgeSection = DartLspWorkspaceConfiguration.buildDartSection(project)
        assertFalse(
            "Bridge mode should not include analysisExcludedFolders",
            bridgeSection.has(DartLspWorkspaceConfiguration.ANALYSIS_EXCLUDED_FOLDERS_KEY)
        )

        DartFullLspMode.enabledInTests = true
        val fullSection = DartLspWorkspaceConfiguration.buildDartSection(project)
        assertTrue(
            "Full LSP mode must include analysisExcludedFolders",
            fullSection.has(DartLspWorkspaceConfiguration.ANALYSIS_EXCLUDED_FOLDERS_KEY)
        )
        assertTrue(fullSection.get(DartLspWorkspaceConfiguration.ANALYSIS_EXCLUDED_FOLDERS_KEY).isJsonArray)
    }

    fun testLsp4jClientShowMessageRequestCompletesOnActionAndExpiry() {
        val notifications = mutableListOf<Notification>()
        project.messageBus.connect(testRootDisposable).subscribe(Notifications.TOPIC, object : Notifications {
            override fun notify(notification: Notification) {
                notifications += notification
            }
        })

        var superShowMessageRequestCalls = 0
        val handler = createMockHandler(
            onShowMessageRequest = {
                superShowMessageRequestCalls++
                CompletableFuture.completedFuture(null)
            }
        )
        val client = DartLsp4jClient(project, handler)

        // 1. Clicking an action completes the future with the matching MessageActionItem.
        val params = ShowMessageRequestParams().apply {
            type = MessageType.Warning
            message = "Class 'Foo' already declares 'bar'."
            actions = listOf(MessageActionItem("Rename Anyway"), MessageActionItem("Cancel"))
        }
        val choiceFuture = client.showMessageRequest(params)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()

        assertEquals(1, notifications.size)
        val firstNotification = notifications.last()
        assertEquals(listOf("Rename Anyway", "Cancel"), firstNotification.actions.map { it.templatePresentation.text })
        val event = AnActionEvent.createFromDataContext("test", null, DataContext.EMPTY_CONTEXT)
        firstNotification.actions[0].actionPerformed(event)
        assertEquals(MessageActionItem("Rename Anyway"), choiceFuture.get(2, TimeUnit.SECONDS))

        // 2. Expiring a notification without clicking completes the future with null (never hangs server).
        val expireFuture = client.showMessageRequest(params)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        val secondNotification = notifications.last()
        secondNotification.expire()
        assertNull(expireFuture.get(2, TimeUnit.SECONDS))

        // 3. Empty actions notifies and completes with null without delegating to super (IJPL-265167).
        val emptyParams = ShowMessageRequestParams().apply {
            type = MessageType.Info
            message = "FYI"
            actions = emptyList()
        }
        val emptyFuture = client.showMessageRequest(emptyParams)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertNull(emptyFuture.get(2, TimeUnit.SECONDS))
        assertEquals(0, superShowMessageRequestCalls)
    }

    fun testLsp4jClientNotifyProgressAnalyzingPublishesAnalysisMessages() {
        val events = mutableListOf<Boolean>()
        project.messageBus.connect(testRootDisposable).subscribe(
            DartAnalysisServerMessages.DART_ANALYSIS_TOPIC,
            object : DartAnalysisServerMessages.DartAnalysisNotifier {
                override fun analysisStarted() {
                    events += true
                }

                override fun analysisFinished() {
                    events += false
                }
            }
        )

        val forwardedProgress = mutableListOf<ProgressParams>()
        val handler = createMockHandler(onNotifyProgress = { forwardedProgress += it })
        val client = DartLsp4jClient(project, handler)

        val beginAnalyzing = ProgressParams(
            Either.forLeft("ANALYZING"),
            Either.forLeft(WorkDoneProgressBegin().apply { title = "Analyzing…" })
        )
        val endAnalyzing = ProgressParams(
            Either.forLeft("ANALYZING"),
            Either.forLeft(WorkDoneProgressEnd())
        )
        val otherProgress = ProgressParams(
            Either.forLeft("OTHER_TOKEN"),
            Either.forLeft(WorkDoneProgressBegin().apply { title = "Other" })
        )

        client.notifyProgress(beginAnalyzing)
        client.notifyProgress(otherProgress)
        client.notifyProgress(endAnalyzing)

        assertEquals(listOf(true, false), events)
        assertEquals(3, forwardedProgress.size)
    }

    fun testServerSupportProviderBehaviorByMode() {
        val dartFile = myFixture.addFileToProject("lib/app.dart", "void main() {}").virtualFile
        val textFile = myFixture.addFileToProject("README.txt", "hello").virtualFile
        val provider = DartLspServerSupportProvider()

        // Bridge mode: fileOpened is a no-op and status bar widget is hidden.
        DartFullLspMode.enabledInTests = false
        var startedDescriptor: LspServerDescriptor? = null
        val starter = object : LspServerSupportProvider.LspServerStarter {
            override fun ensureServerStarted(descriptor: LspServerDescriptor) {
                startedDescriptor = descriptor
            }
        }
        provider.fileOpened(project, dartFile, starter)
        assertNull(startedDescriptor)
        assertEmpty(provider.createLspWidgetItems(project, dartFile))

        // Full LSP mode: non-Dart files ignored; Dart files trigger ensureServerStarted when SDK is sufficient.
        DartFullLspMode.enabledInTests = true
        assertTrue(DartLspService.canStartServer(project))
        provider.fileOpened(project, textFile, starter)
        assertNull(startedDescriptor)

        provider.fileOpened(project, dartFile, starter)
        val dartDescriptor = startedDescriptor as? DartLspServerDescriptor
        assertNotNull("Expected DartLspServerDescriptor for Dart file in Full LSP mode", dartDescriptor)
        assertTrue(dartDescriptor!!.isFullLsp)
        assertEquals(LspCommunicationChannel.StdIO, dartDescriptor.lspCommunicationChannel)

        // Widget visibility uses descriptor.isFullLsp directly (no EDT SDK lookup).
        DartFullLspMode.enabledInTests = false
        val bridgeDescriptor = DartLspServerDescriptor(project)
        val bridgeServer = createMockLspServer(bridgeDescriptor)
        val fullLspServer = createMockLspServer(dartDescriptor)
        assertNull(provider.createLspServerWidgetItem(bridgeServer, dartFile))
        assertNotNull(provider.createLspServerWidgetItem(fullLspServer, dartFile))
    }

    fun testEditorListenerDispatchesOffEdt() {
        DartFullLspMode.enabledInTests = true
        val dartFile = myFixture.addFileToProject("lib/editor_listener_test.dart", "void main() {}").virtualFile
        val listener = DartLspEditorListener(project)
        val editorManager = FileEditorManager.getInstance(project)

        listener.fileOpened(editorManager, dartFile)
        listener.selectionChanged(FileEditorManagerEvent(editorManager, null, null, null, dartFile, null, null))
        listener.fileClosed(editorManager, dartFile)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
    }

    fun testSettingsDataIncludesFullLspModeEnabled() {
        val enabledData = buildSettingsData(
            project = project,
            info = SettingsReportInfo(
                sdk = null,
                dartSupportEnabled = true,
                sdkVersion = "3.14.1",
                experimentalLspFeaturesEnabled = false,
                fullLspModeEnabled = true,
            ),
            productCode = "IU",
            pluginVersion = { null },
        )
        assertEquals(true, enabledData.data["fullLspModeEnabled"])
        assertEquals(false, enabledData.data["experimentalLspFeaturesEnabled"])
    }

    fun testRealDartLanguageServerInitializeHandshake() {
        val realSdkHome = findLocalRealDartSdk() ?: return
        val sdkVersion = DartSdkUtil.getSdkVersion(realSdkHome) ?: return
        val realSdk = createSdk(FileUtil.toSystemIndependentName(realSdkHome), sdkVersion)

        DartFullLspMode.enabledInTests = true
        val descriptor = DartLspServerDescriptor(project)
        val initParams = descriptor.createInitializeParams()

        val tempWorkspace = FileUtil.createTempDirectory("dart-full-lsp-handshake", null, true)
        File(tempWorkspace, "pubspec.yaml").writeText("name: handshake_test\nenvironment:\n  sdk: '>=3.0.0 <4.0.0'\n")
        File(tempWorkspace, "lib").mkdirs()
        File(tempWorkspace, "lib/main.dart").writeText("void main() {}\n")
        val workspaceUri = tempWorkspace.toURI().toString().trimEnd('/')
        @Suppress("DEPRECATION")
        initParams.rootUri = workspaceUri
        @Suppress("DEPRECATION")
        initParams.rootPath = tempWorkspace.absolutePath
        initParams.workspaceFolders = listOf(org.eclipse.lsp4j.WorkspaceFolder(workspaceUri, tempWorkspace.name))

        val commandLine = DartLspServerDescriptor.createFullLspCommandLine(
            sdk = realSdk,
            suppressAnalytics = true,
            workDirectory = tempWorkspace.absolutePath,
        )
        val process = commandLine.createProcess()
        try {
            val client = createMinimalClient()
            val supportedMethods: MutableMap<String, JsonRpcMethod> =
                LinkedHashMap(ServiceEndpoints.getSupportedMethods(DartLanguageServer::class.java))
            supportedMethods.putAll(ServiceEndpoints.getSupportedMethods(client.javaClass))
            val jsonHandler = MessageJsonHandler(supportedMethods) { it.disableHtmlEscaping() }
            val remoteEndpoint = RemoteEndpoint(
                StreamMessageConsumer(process.outputStream, jsonHandler),
                ServiceEndpoints.toEndpoint(client),
            )
            jsonHandler.methodProvider = remoteEndpoint
            val server = ServiceEndpoints.toServiceObject(remoteEndpoint, DartLanguageServer::class.java)

            val readerThread = thread(isDaemon = true, name = "test-dart-lsp-reader") {
                try {
                    StreamMessageProducer(process.inputStream, jsonHandler).use { it.listen(remoteEndpoint) }
                } catch (_: Throwable) {
                    // Process terminated at end of test.
                }
            }

            val result: InitializeResult = server.initialize(initParams).get(30, TimeUnit.SECONDS)
            val caps = result.capabilities
            assertNotNull("Server should return capabilities", caps)
            assertNotNull("hoverProvider should be advertised", caps.hoverProvider)
            assertNotNull("definitionProvider should be advertised", caps.definitionProvider)
            assertNotNull("implementationProvider should be advertised", caps.implementationProvider)
            assertNotNull("semanticTokensProvider should be advertised", caps.semanticTokensProvider)
            assertNotNull("codeActionProvider should be advertised", caps.codeActionProvider)
            assertNotNull("completionProvider should be advertised", caps.completionProvider)

            server.initialized(InitializedParams())
            server.shutdown().get(10, TimeUnit.SECONDS)
            server.exit()
            process.waitFor(5, TimeUnit.SECONDS)
            readerThread.join(2000)
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
            }
        }
    }

    private fun findLocalRealDartSdk(): String? {
        val candidates = listOfNotNull(
            System.getProperty("dart.sdk"),
            System.getenv("dart.sdk"),
            System.getenv("DART_HOME"),
            File("dart-sdk").absolutePath,
            File("../dart-sdk").absolutePath,
        )
        return candidates.firstOrNull { path ->
            DartSdkUtil.isDartSdkHome(path) && DartSdkUtil.getSdkVersion(path) != null
        }
    }

    private fun createSdk(homePath: String, version: String): DartSdk {
        val ctor = DartSdk::class.java.getDeclaredConstructor(String::class.java, String::class.java)
        ctor.isAccessible = true
        return ctor.newInstance(homePath, version)
    }

    private fun createMockLspServer(descriptor: LspServerDescriptor): LspServer {
        return Proxy.newProxyInstance(
            LspServer::class.java.classLoader,
            arrayOf(LspServer::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getDescriptor" -> descriptor
                "getProject" -> project
                "getState" -> com.intellij.platform.dartlsp.api.LspServerState.Running
                "getProviderClass" -> DartLspServerSupportProvider::class.java
                else -> null
            }
        } as LspServer
    }

    private fun createMinimalClient(): DartLanguageClient {
        val handler = createMockHandler()
        return DartLsp4jClient(project, handler)
    }

    private fun createMockHandler(
        onShowMessageRequest: (ShowMessageRequestParams) -> CompletableFuture<MessageActionItem> = {
            CompletableFuture.completedFuture(null)
        },
        onNotifyProgress: (ProgressParams) -> Unit = {},
    ): LspServerNotificationsHandler {
        return Proxy.newProxyInstance(
            LspServerNotificationsHandler::class.java.classLoader,
            arrayOf(LspServerNotificationsHandler::class.java),
        ) { _, method, args ->
            when (method.name) {
                "showMessageRequest" -> onShowMessageRequest(args[0] as ShowMessageRequestParams)
                "notifyProgress" -> {
                    onNotifyProgress(args[0] as ProgressParams)
                    null
                }
                "configuration" -> CompletableFuture.completedFuture(emptyList<Any?>())
                "registerCapability", "unregisterCapability", "createProgress" -> CompletableFuture.completedFuture(null)
                else -> if (CompletableFuture::class.java.isAssignableFrom(method.returnType)) {
                    CompletableFuture.completedFuture(null)
                } else {
                    null
                }
            }
        } as LspServerNotificationsHandler
    }
}
