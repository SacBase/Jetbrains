package org.sacbase.jetbrains.run

import com.intellij.execution.ExecutionException
import com.intellij.execution.RunContentExecutor
import com.intellij.execution.RunManager
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.KillableColoredProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.execution.process.ProcessTerminatedListener
import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import org.sacbase.jetbrains.SacNotifications
import org.sacbase.jetbrains.compiler.Sac2cCommands
import org.sacbase.jetbrains.settings.SacSettings

/**
 * Build = compile a SaC run configuration's program without running it. Uses the same flags and
 * output directory as Run, so a later Run or Debug starts from the same binary.
 */
object SacBuild {

    /** The sac2c invocation for [configuration] on the configured backend. */
    fun commandLine(configuration: SacRunConfiguration): GeneralCommandLine {
        val backend = SacSettings.getInstance().state.executionBackend ?: "local"
        if (backend == "local") {
            return SacRunCommands.compile(configuration, debug = false)
        }
        val source = SacRunCommands.source(configuration)
        val args = SacRunCommands.sac2cArgs(configuration, debug = false, local = false)
        val q = Sac2cCommands::shellQuote
        val compile = (listOf(Sac2cCommands.remoteSac2c()) + args).joinToString(" ") { q(it) }
        val script = if (configuration.buildsLibrary()) {
            compile
        } else {
            val output = args[args.indexOf("-o") + 1]
            "mkdir -p ${q(output.substringBeforeLast('/', "."))} && $compile"
        }
        return if (backend == "wsl") Sac2cCommands.inWsl(source, listOf("sh", "-c", script)) else Sac2cCommands.inDocker(source, listOf("sh", "-c", script))
    }

    /** "program <path>", or for a module or class "library Foo in <dir>/host and <dir>/tree" (relative to the project when inside it). */
    private fun builtDescription(project: Project, configuration: SacRunConfiguration): String {
        if (!configuration.buildsLibrary()) return SacRunCommands.programFile(configuration).path
        val source = SacRunCommands.source(configuration)
        val projectDir = project.basePath?.let { java.io.File(it) }
        val relative = projectDir?.let { source.parentFile.relativeToOrNull(it)?.path }?.takeUnless { it.startsWith("..") }
        val dir = when (relative) {
            null -> source.parentFile.path
            "" -> "."
            else -> relative
        }
        return "library ${source.nameWithoutExtension} in $dir/host and $dir/tree"
    }

    /** Compiles [configuration] in the Run tool window and reports where the program went. */
    fun build(project: Project, configuration: SacRunConfiguration) {
        FileDocumentManager.getInstance().saveAllDocuments()
        try {
            val built = builtDescription(project, configuration)
            val outputDirectory = if (configuration.buildsLibrary()) SacRunCommands.source(configuration).parentFile else SacRunCommands.programFile(configuration).parentFile
            val handler = KillableColoredProcessHandler(commandLine(configuration))
            ProcessTerminatedListener.attach(handler)
            handler.addProcessListener(object : ProcessListener {
                override fun processTerminated(event: ProcessEvent) {
                    val message = if (event.exitCode == 0) "\n=== Built $built ===\n" else "\n=== Build failed (exit code ${event.exitCode}) ===\n"
                    handler.notifyTextAvailable(message, ProcessOutputTypes.SYSTEM)
                    LocalFileSystem.getInstance().refreshIoFiles(listOf(outputDirectory), true, true, null)
                }
            })
            RunContentExecutor(project, handler)
                .withTitle("Build ${configuration.name}")
                .withRerun { build(project, configuration) }
                .withActivateToolWindow(true)
                .run()
        } catch (error: ExecutionException) {
            SacNotifications.notifyWithSettings(project, error.message ?: "Failed to start sac2c", NotificationType.ERROR)
        }
    }
}

/**
 * Hammer button next to Run in the toolbar: builds the selected SaC run configuration without
 * running it. Hidden for other configurations.
 */
class BuildSelectedSacConfigurationAction : DumbAwareAction() {
    init {
        templatePresentation.icon = AllIcons.Actions.Compile
        templatePresentation.text = "Build SaC Program"
        templatePresentation.description = "Compile the selected SaC run configuration without running it"
    }

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    private fun selected(e: AnActionEvent): SacRunConfiguration? =
        e.project?.let { RunManager.getInstance(it).selectedConfiguration?.configuration as? SacRunConfiguration }

    override fun update(e: AnActionEvent) {
        val configuration = selected(e)
        e.presentation.isEnabledAndVisible = configuration != null
        if (configuration != null) {
            e.presentation.text = "Build '${configuration.name}'"
        }
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        SacBuild.build(project, selected(e) ?: return)
    }
}
