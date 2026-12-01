package org.sacbase.jetbrains.run

import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.execution.configurations.LocatableRunConfigurationOptions
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.configurations.SimpleConfigurationType
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.NotNullLazyValue
import org.sacbase.jetbrains.SacIcons

/** Run | Edit Configurations… | + | SaC: compile a .sac file with sac2c, then run or debug the program. */
class SacRunConfigurationType : SimpleConfigurationType(
    ID,
    "SaC",
    "Compile a SaC program with sac2c, then run or debug it",
    NotNullLazyValue.createValue { SacIcons.FILE },
) {
    override fun createTemplateConfiguration(project: Project): RunConfiguration =
        SacRunConfiguration(project, this, "SaC")

    override fun getOptionsClass(): Class<out BaseState> = SacRunConfigurationOptions::class.java

    override fun isEditableInDumbMode(): Boolean = true

    companion object {
        const val ID = "SacRunConfiguration"

        fun getInstance(): SacRunConfigurationType = ConfigurationTypeUtil.findConfigurationType(SacRunConfigurationType::class.java)

        val factory: ConfigurationFactory get() = getInstance()
    }
}

class SacRunConfigurationOptions : LocatableRunConfigurationOptions() {
    /** The .sac file with `main`; absolute, or relative to the project root. */
    var sourceFile by string("")

    /** Extra sac2c flags for this configuration (after the global ones from Settings). */
    var sac2cFlags by string("")

    /** Also pass the file's own `// sac2c: …` flags (see SourceFlags). */
    var useSourceFlags by property(true)

    /** Recompile before every Run; off: Run starts the existing program and builds only when there is none. */
    var alwaysRebuild by property(false)

    var programArguments by string("")

    /** Where the program runs; empty means the source file's directory. */
    var workingDirectory by string("")

    var envs by map<String, String>()

    var passParentEnvs by property(true)

    /** Where sac2c writes the program and its generated C; relative paths are under the source file's directory. */
    var outputDirectory by string(SacRunConfiguration.DEFAULT_OUTPUT_DIRECTORY)
}
