package org.sacbase.jetbrains.run.debug

import com.intellij.execution.ExecutionException
import com.intellij.execution.configurations.CommandLineState
import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.execution.process.KillableColoredProcessHandler
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessOutput
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.ThrowableComputable
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugSession
import com.jetbrains.cidr.execution.CidrCommandLineState
import com.jetbrains.cidr.execution.CidrLauncher
import com.jetbrains.cidr.execution.CidrRunner
import com.jetbrains.cidr.execution.TrivialRunParameters
import com.jetbrains.cidr.execution.debugger.CidrLocalDebugProcess
import com.jetbrains.cidr.execution.debugger.backend.lldb.LLDBDriverConfiguration
import org.sacbase.jetbrains.run.SacDebugSupport
import org.sacbase.jetbrains.run.SacRunCommands
import org.sacbase.jetbrains.run.SacRunConfiguration
import org.sacbase.jetbrains.settings.SacSettings

/**
 * Debug for SaC run configurations (loaded only when Native Debugging Support is present, as in
 * CLion): compiles with `-g` into the output directory, then starts the program under the bundled
 * LLDB. sac2c emits no `#line` mapping, so stepping happens in the generated C (`<output>/<name>.c`,
 * kept next to the program), where breakpoints can be set too.
 */
class SacNativeDebugSupport : SacDebugSupport {
    override fun createState(configuration: SacRunConfiguration, environment: ExecutionEnvironment): RunProfileState {
        val backend = SacSettings.getInstance().state.executionBackend ?: "local"
        if (backend != "local") {
            throw ExecutionException("Debugging needs the local sac2c backend (Settings | Languages & Frameworks | SaC); it is set to $backend.")
        }
        return CidrCommandLineState(environment, SacLauncher(configuration))
    }
}

private class SacLauncher(private val configuration: SacRunConfiguration) : CidrLauncher() {

    override fun getProject(): Project = configuration.project

    override fun createProcess(state: CommandLineState): ProcessHandler {
        compile(debug = false)
        return KillableColoredProcessHandler(SacRunCommands.program(configuration))
    }

    override fun createDebugProcess(state: CommandLineState, session: XDebugSession): XDebugProcess {
        compile(debug = true)
        val parameters = TrivialRunParameters(LLDBDriverConfiguration(), SacRunCommands.program(configuration))
        // Compiling runs in the background (under CLion's progress); the debug process must be created on the EDT.
        var process: XDebugProcess? = null
        var error: ExecutionException? = null
        ApplicationManager.getApplication().invokeAndWait({
            try {
                process = CidrLocalDebugProcess(parameters, session, state.consoleBuilder)
            } catch (e: ExecutionException) {
                error = e
            }
        }, ModalityState.defaultModalityState())
        error?.let { throw it }
        return process!!
    }

    /** Runs sac2c (with a progress dialog when called on the UI thread); compiler errors fail the launch. */
    private fun compile(debug: Boolean) {
        val commandLine = SacRunCommands.compile(configuration, debug)
        val run = ThrowableComputable<ProcessOutput, ExecutionException> { CapturingProcessHandler(commandLine).runProcessWithProgressIndicator(ProgressManager.getInstance().progressIndicator ?: com.intellij.openapi.progress.EmptyProgressIndicator()) }
        val output = if (ApplicationManager.getApplication().isDispatchThread) {
            ProgressManager.getInstance().runProcessWithProgressSynchronously(run, "Compiling ${SacRunCommands.source(configuration).name}", true, project)
        } else {
            run.compute()
        }
        com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshIoFiles(listOf(SacRunCommands.outputDirectory(configuration)), true, true, null)
        if (output.isCancelled) {
            throw ExecutionException("Compilation cancelled")
        }
        if (output.exitCode != 0) {
            val text = (output.stdout + output.stderr).lines().filter { it.isNotBlank() }.takeLast(40).joinToString("\n")
            throw ExecutionException("sac2c failed (exit code ${output.exitCode}):\n$text")
        }
    }
}

/** Runs [SacRunConfiguration]s with the Debug executor through CLion's native debugger plumbing. */
class SacDebugRunner : CidrRunner() {
    override fun getRunnerId(): String = "SacDebugRunner"

    override fun canRun(executorId: String, profile: RunProfile): Boolean =
        executorId == DefaultDebugExecutor.EXECUTOR_ID && profile is SacRunConfiguration && !profile.buildsLibrary()

    override fun doExecute(state: RunProfileState, environment: ExecutionEnvironment): RunContentDescriptor? =
        if (state is CidrCommandLineState) startDebugDescriptor(state, environment, false) else super.doExecute(state, environment)
}

/** Lets the native debugger evaluate expressions (as C) for SaC run configurations. */
class SacDebuggerLanguageSupport : com.jetbrains.cidr.execution.debugger.CidrDebuggerLanguageSupport() {
    override fun createEditor(project: Project, profile: RunProfile?): com.intellij.xdebugger.evaluation.XDebuggerEditorsProvider? =
        if (profile is SacRunConfiguration) createEditorProvider() else null

    override fun createEditor(profile: RunProfile?): com.intellij.xdebugger.evaluation.XDebuggerEditorsProvider? =
        if (profile is SacRunConfiguration) createEditorProvider() else null
}
