package org.sacbase.jetbrains.run

import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RunnerSettings
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.GenericProgramRunner
import com.intellij.execution.runners.showRunContent
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.openapi.fileEditor.FileDocumentManager

/**
 * Runs SaC run configurations, in place of the platform's default runner (which
 * [SacRunConfiguration] turns off). It does the same, but refuses module and class files, so the
 * toolbar has no Run button for them; Build (the hammer) makes their library.
 */
class SacRunProgramRunner : GenericProgramRunner<RunnerSettings>() {

    override fun getRunnerId(): String = "SacRunRunner"

    override fun canRun(executorId: String, profile: RunProfile): Boolean {
        val isRun = executorId == DefaultRunExecutor.EXECUTOR_ID
        val isSacProgram = profile is SacRunConfiguration && !profile.buildsLibrary()
        return isRun && isSacProgram
    }

    override fun doExecute(state: RunProfileState, environment: ExecutionEnvironment): RunContentDescriptor? {
        FileDocumentManager.getInstance().saveAllDocuments()
        return showRunContent(state.execute(environment.executor, this), environment)
    }
}
