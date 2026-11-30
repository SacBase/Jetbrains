package org.sacbase.jetbrains.actions

import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VfsUtil
import org.sacbase.jetbrains.SacNotifications
import org.sacbase.jetbrains.SacPlugin
import java.io.IOException

/**
 * Writes a default config file to the project root and opens it.
 */
abstract class GenerateConfigFileAction(private val fileName: String, private val content: String) : DumbAwareAction() {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project?.guessProjectDir() != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val root = project.guessProjectDir() ?: return
        val existing = root.findChild(fileName)

        if (existing != null) {
            val answer = Messages.showYesNoDialog(project, "$fileName already exists. Replace it?", "SaC", Messages.getWarningIcon())
            if (answer != Messages.YES) {
                return
            }
        }

        try {
            val file = WriteAction.compute<com.intellij.openapi.vfs.VirtualFile, IOException> {
                val target = existing ?: root.createChildData(this, fileName)
                VfsUtil.saveText(target, content)
                target
            }
            OpenFileDescriptor(project, file).navigate(true)
        } catch (error: IOException) {
            SacNotifications.notify(project, "Failed to generate $fileName: ${error.message}", NotificationType.ERROR)
        }
    }
}

class GenerateFormatConfigAction : GenerateConfigFileAction(
    SacPlugin.FORMAT_CONFIG_FILENAME,
    """
    |# SaC Formatter Configuration File
    |#
    |# This file configures how the SaC formatter processes .sac files.
    |# Keys are case-insensitive. Settings in this file override the IDE settings (Languages & Frameworks | SaC).
    |
    |# Number of spaces per indentation level (minimum 2).
    |IndentSize: 4
    |
    |# Normalize guard line prefixes to '| ' and ', ' with consistent spacing.
    |NormalizeGuards: true
    |
    |# Expand inline with-loop bodies to multiline style when formatting.
    |ExpandInlineWithLoops: true
    |
    |# Expand inline tensor comprehensions to multiline style when formatting.
    |ExpandInlineComprehensions: true
    |
    |# Split inline function guards/conditions onto separate lines when formatting.
    |SplitInlineGuards: true
    |""".trimMargin(),
)

class GenerateCompilerConfigAction : GenerateConfigFileAction(
    SacPlugin.COMPILER_CONFIG_FILENAME,
    """
    |# SaC Compiler Configuration File
    |#
    |# This file configures how the SaC compiler processes .sac files.
    |# Keys are case-insensitive. Settings in this file override the IDE settings (Languages & Frameworks | SaC).
    |
    |# Name of the produced executable: "file-name" (foo.sac -> foo) or "a".
    |OutputBase: file-name
    |""".trimMargin(),
)
