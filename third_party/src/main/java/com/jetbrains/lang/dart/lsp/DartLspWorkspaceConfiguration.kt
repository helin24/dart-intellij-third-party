/*
 * Copyright 2026 The Chromium Authors. All rights reserved.
 * Use of this source code is governed by a BSD-style license that can be
 * found in the LICENSE file.
 */
package com.jetbrains.lang.dart.lsp

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.intellij.application.options.CodeStyle
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootManager
import com.intellij.openapi.util.Computable
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.util.PathUtil
import com.intellij.util.io.URLUtil
import com.jetbrains.lang.dart.DartLanguage
import com.jetbrains.lang.dart.sdk.DartSdkLibUtil

internal object DartLspWorkspaceConfiguration {
    const val SECTION = "dart"
    const val LINE_LENGTH_KEY = "lineLength"
    const val ANALYSIS_EXCLUDED_FOLDERS_KEY = "analysisExcludedFolders"

    // A negative Dart-specific margin is not a width. Let the formatter select its default.
    fun lineLength(project: Project): Int? =
        CodeStyle.getSettings(project).getCommonSettings(DartLanguage.INSTANCE).RIGHT_MARGIN.takeIf { it >= 0 }

    fun excludedFolders(project: Project): List<String> = ApplicationManager.getApplication().runReadAction(Computable {
        if (project.isDisposed) return@Computable emptyList()
        val excluded = LinkedHashSet<String>()
        val dotIdeaPath = PathUtil.getParentPath(StringUtil.notNullize(project.projectFilePath))
        if (dotIdeaPath.endsWith("/.idea")) {
            excluded.add(FileUtil.toSystemDependentName(dotIdeaPath))
        }
        val filePrefix = URLUtil.FILE_PROTOCOL + URLUtil.SCHEME_SEPARATOR
        for (module in DartSdkLibUtil.getModulesWithDartSdkEnabled(project)) {
            if (module.isDisposed) continue
            for (contentEntry in ModuleRootManager.getInstance(module).contentEntries) {
                val contentEntryUrl = contentEntry.url
                if (!contentEntryUrl.startsWith(filePrefix)) continue
                for (excludedUrl in contentEntry.excludeFolderUrls) {
                    // Analysis Server knows about special 'packages' folders; no need to list them explicitly.
                    if (excludedUrl.startsWith(contentEntryUrl) && !excludedUrl.endsWith("/packages")) {
                        excluded.add(FileUtil.toSystemDependentName(VfsUtilCore.urlToPath(excludedUrl)))
                    }
                }
            }
        }
        excluded.sorted()
    })

    fun buildDartSection(project: Project): JsonObject =
        DartLspInlayHintsConfiguration.buildDartSection().apply {
            lineLength(project)?.let { addProperty(LINE_LENGTH_KEY, it) }
            if (DartFullLspMode.isEnabled(project)) {
                val folders = JsonArray()
                for (path in excludedFolders(project)) {
                    folders.add(path)
                }
                add(ANALYSIS_EXCLUDED_FOLDERS_KEY, folders)
            }
        }
}
