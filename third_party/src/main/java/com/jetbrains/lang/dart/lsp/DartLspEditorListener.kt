/*
 * Copyright 2026 The Chromium Authors. All rights reserved.
 * Use of this source code is governed by a BSD-style license that can be
 * found in the LICENSE file.
 */
package com.jetbrains.lang.dart.lsp

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.fileTypes.FileTypeRegistry
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.ModalityUiUtil
import com.intellij.util.concurrency.AppExecutorUtil
import com.jetbrains.lang.dart.DartFileType
import com.jetbrains.lang.dart.ide.errorTreeView.DartProblemsView
import com.jetbrains.lang.dart.sdk.DartSdkUpdateChecker
import com.jetbrains.lang.dart.util.PubspecYamlUtil

/**
 * Keeps [DartProblemsView]'s active file in sync and triggers [DartSdkUpdateChecker] when running
 * in Full LSP mode (responsibilities previously handled by `DartAnalysisServerService`'s editor listener).
 *
 * [DartSdkUpdateChecker.mayBeCheckForSdkUpdate] resolves `DartSdk` (which may touch VFS on cold
 * project startup), so it is dispatched off the EDT.
 */
internal class DartLspEditorListener(private val project: Project) : FileEditorManagerListener {
    override fun fileOpened(source: FileEditorManager, file: VirtualFile) {
        if (!DartFullLspMode.isEnabled(project)) return
        if (PubspecYamlUtil.PUBSPEC_YAML == file.name ||
            FileTypeRegistry.getInstance().isFileOfType(file, DartFileType.INSTANCE)
        ) {
            AppExecutorUtil.getAppExecutorService().execute {
                ApplicationManager.getApplication().runReadAction {
                    if (!project.isDisposed) {
                        DartSdkUpdateChecker.mayBeCheckForSdkUpdate(project)
                    }
                }
            }
        }
        updateProblemsViewCurrentFile()
    }

    override fun selectionChanged(event: FileEditorManagerEvent) {
        if (!DartFullLspMode.isEnabled(project)) return
        updateProblemsViewCurrentFile()
    }

    override fun fileClosed(source: FileEditorManager, file: VirtualFile) {
        if (!DartFullLspMode.isEnabled(project)) return
        updateProblemsViewCurrentFile()
    }

    private fun updateProblemsViewCurrentFile() {
        ModalityUiUtil.invokeLaterIfNeeded(ModalityState.nonModal(), project.disposed) {
            if (!project.isDisposed) {
                DartProblemsView.getInstance(project).setCurrentFile(getCurrentLocalOpenFile(project))
            }
        }
    }
}

internal fun getCurrentLocalOpenFile(project: Project): VirtualFile? {
    if (project.isDisposed) return null
    val files = FileEditorManager.getInstance(project).selectedFiles
    return files.firstOrNull { it.isInLocalFileSystem }
}
