package org.sacbase.jetbrains.run

import com.intellij.execution.ProgramRunnerUtil
import com.intellij.execution.RunManager
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.Executor
import com.intellij.execution.actions.ConfigurationContext
import com.intellij.execution.actions.LazyRunConfigurationProducer
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Ref
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import org.sacbase.jetbrains.SacPlugin
import org.sacbase.jetbrains.compiler.SourceFlags

/**
 * Creates a SaC run configuration from context (right-click in a .sac file with `main`, or the
 * Run button next to `main`), and finds the existing one for a file.
 */
class SacRunConfigurationProducer : LazyRunConfigurationProducer<SacRunConfiguration>() {

    override fun getConfigurationFactory(): ConfigurationFactory = SacRunConfigurationType.factory

    override fun setupConfigurationFromContext(
        configuration: SacRunConfiguration,
        context: ConfigurationContext,
        sourceElement: Ref<PsiElement>,
    ): Boolean {
        val file = runnableFile(context) ?: return false
        configure(configuration, file)
        return true
    }

    override fun isConfigurationFromContext(configuration: SacRunConfiguration, context: ConfigurationContext): Boolean {
        val file = runnableFile(context) ?: return false
        return configuration.isFor(file)
    }

    private fun runnableFile(context: ConfigurationContext): VirtualFile? {
        val file = context.location?.virtualFile ?: context.psiLocation?.containingFile?.virtualFile ?: return null
        if (!SacPlugin.isSacFile(file) || !file.isInLocalFileSystem) {
            return null
        }
        val text = context.psiLocation?.containingFile?.text ?: return null
        return file.takeIf { SourceFlags.mainLine(text.lines()) != null }
    }

    companion object {
        fun configure(configuration: SacRunConfiguration, file: VirtualFile) {
            val base = configuration.project.basePath
            val relative = base?.let { FileUtil.getRelativePath(it, file.path, '/') }?.takeUnless { it.startsWith("..") }
            configuration.sourceFile = relative ?: file.path
            configuration.name = file.nameWithoutExtension
        }

        /** The saved configuration for [file], else a new temporary one (as a gutter Run creates). */
        fun settingsFor(project: Project, file: VirtualFile): RunnerAndConfigurationSettings {
            val runManager = RunManager.getInstance(project)
            runManager.getConfigurationSettingsList(SacRunConfigurationType.getInstance())
                .firstOrNull { (it.configuration as? SacRunConfiguration)?.isFor(file) == true }
                ?.let { return it }
            val settings = runManager.createConfiguration(file.nameWithoutExtension, SacRunConfigurationType.factory)
            configure(settings.configuration as SacRunConfiguration, file)
            runManager.setTemporaryConfiguration(settings)
            return settings
        }

        /** Selects and launches the configuration for [file] with [executor] (Run or Debug). */
        fun launch(project: Project, file: VirtualFile, executor: Executor) {
            val settings = settingsFor(project, file)
            RunManager.getInstance(project).selectedConfiguration = settings
            ProgramRunnerUtil.executeConfiguration(settings, executor)
        }
    }
}

fun SacRunConfiguration.isFor(file: VirtualFile): Boolean =
    sourcePath()?.let { FileUtil.pathsEqual(it.path, file.path) } == true
