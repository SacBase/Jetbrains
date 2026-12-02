package org.sacbase.jetbrains.actions

import com.intellij.execution.ExecutionException
import com.intellij.execution.RunContentExecutor
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.KillableColoredProcessHandler
import com.intellij.execution.process.ProcessTerminatedListener
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import org.sacbase.jetbrains.SacNotifications
import org.sacbase.jetbrains.SacPlugin
import org.sacbase.jetbrains.compiler.Sac2cCommands
import java.io.File

/**
 * Base for actions that run sac2c on the selected .sac file(s) and show the output in the Run tool window.
 */
abstract class SacFileAction(private val verb: String) : DumbAwareAction() {

    abstract fun commandLine(source: File): GeneralCommandLine

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null && selectedSacFiles(e).isNotEmpty()
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        FileDocumentManager.getInstance().saveAllDocuments()
        selectedSacFiles(e).forEach { launch(project, it) }
    }

    /** Runs this action's sac2c command for [file] in the Run tool window. */
    fun launch(project: Project, file: VirtualFile) {
        val source = File(file.path)
        try {
            val handler = KillableColoredProcessHandler(commandLine(source))
            ProcessTerminatedListener.attach(handler)
            // Refresh so generated binaries and module libraries (host/, tree/) show up in the project view.
            handler.addProcessListener(object : com.intellij.execution.process.ProcessListener {
                override fun processTerminated(event: com.intellij.execution.process.ProcessEvent) {
                    VfsUtil.markDirtyAndRefresh(true, true, true, file.parent)
                }
            })
            RunContentExecutor(project, handler)
                .withTitle("SaC: $verb ${file.name}")
                .withRerun { launch(project, file) }
                .withActivateToolWindow(true)
                .run()
        } catch (error: ExecutionException) {
            SacNotifications.notifyWithSettings(project, error.message ?: "Failed to start sac2c", NotificationType.ERROR)
        }
    }

    private fun selectedSacFiles(e: AnActionEvent): List<VirtualFile> {
        val files = e.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY)?.toList()
            ?: listOfNotNull(e.getData(CommonDataKeys.VIRTUAL_FILE))
        return files.filter { SacPlugin.isSacFile(it) && it.isInLocalFileSystem }
    }
}

/** Tools | SaC | Compile File: `sac2c -o <name> <file>`, or `sac2c <file>` for a module or class. */
class CompileSacFileAction : SacFileAction("compile") {
    override fun commandLine(source: File): GeneralCommandLine = Sac2cCommands.compile(source)
}

/** Tools | SaC | Run File: compile, run the program, then clean up generated files. */
class RunSacFileAction : SacFileAction("run") {
    override fun commandLine(source: File): GeneralCommandLine = Sac2cCommands.compileAndRun(source)
}
