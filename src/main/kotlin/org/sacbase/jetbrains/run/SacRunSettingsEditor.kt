package org.sacbase.jetbrains.run

import com.intellij.execution.configuration.EnvironmentVariablesComponent
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.ui.RawCommandLineEditor
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.Row
import com.intellij.ui.dsl.builder.panel
import org.sacbase.jetbrains.SacPlugin
import org.sacbase.jetbrains.settings.SacSettings
import javax.swing.JComponent

class SacRunSettingsEditor(private val project: Project) : SettingsEditor<SacRunConfiguration>() {

    private val sourceFile = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(
            project,
            FileChooserDescriptorFactory.createSingleFileDescriptor(SacPlugin.SAC_EXTENSION).withTitle("Choose SaC File"),
        )
    }
    private val sac2cFlags = RawCommandLineEditor()
    private val useSourceFlags = JBCheckBox("Also use the file's // sac2c: flags")
    private val buildBeforeRun = com.intellij.openapi.ui.ComboBox(BuildBeforeRun.entries.toTypedArray())
    private val programArguments = RawCommandLineEditor()
    private val workingDirectory = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(project, FileChooserDescriptorFactory.createSingleFolderDescriptor().withTitle("Choose Working Directory"))
    }
    private val environment = EnvironmentVariablesComponent()
    private val outputDirectory = TextFieldWithBrowseButton().apply {
        addBrowseFolderListener(project, FileChooserDescriptorFactory.createSingleFolderDescriptor().withTitle("Choose Output Directory"))
    }

    private lateinit var outputDirectoryRow: Row

    init {
        sourceFile.textField.document.addDocumentListener(object : com.intellij.ui.DocumentAdapter() {
            override fun textChanged(e: javax.swing.event.DocumentEvent) = updateOutputDirectoryVisibility()
        })
    }

    /** A module or class library is written next to its source, so the output directory does not apply. */
    private fun updateOutputDirectoryVisibility() {
        if (!::outputDirectoryRow.isInitialized) return
        val path = sourceFile.text.trim()
        val source = path.takeIf { it.isNotEmpty() }?.let { java.io.File(SacSettings.resolvePath(it, project)) }
        val isLibrary = source != null && source.isFile && libraryKind(source) != null
        outputDirectoryRow.visible(!isLibrary)
    }

    override fun resetEditorFrom(configuration: SacRunConfiguration) {
        sourceFile.text = configuration.sourceFile
        sac2cFlags.text = configuration.sac2cFlags
        useSourceFlags.isSelected = configuration.useSourceFlags
        buildBeforeRun.selectedItem = configuration.buildBeforeRun
        programArguments.text = configuration.programArguments
        workingDirectory.text = configuration.workingDirectory
        environment.envs = configuration.envs
        environment.isPassParentEnvs = configuration.passParentEnvs
        outputDirectory.text = configuration.outputDirectory
    }

    override fun applyEditorTo(configuration: SacRunConfiguration) {
        configuration.sourceFile = sourceFile.text.trim()
        configuration.sac2cFlags = sac2cFlags.text.trim()
        configuration.useSourceFlags = useSourceFlags.isSelected
        configuration.buildBeforeRun = buildBeforeRun.selectedItem as? BuildBeforeRun ?: BuildBeforeRun.IF_OUTDATED
        configuration.programArguments = programArguments.text.trim()
        configuration.workingDirectory = workingDirectory.text.trim()
        configuration.envs = environment.envs
        configuration.passParentEnvs = environment.isPassParentEnvs
        configuration.outputDirectory = outputDirectory.text.trim()
    }

    override fun createEditor(): JComponent = panel {
        row("SaC file:") { cell(sourceFile).align(AlignX.FILL).comment("Absolute, or relative to the project root") }
        row("sac2c flags:") {
            cell(sac2cFlags).align(AlignX.FILL)
                .comment("Added after the flags in Settings | Languages & Frameworks | SaC. Debug adds -g.")
        }
        row("") { cell(useSourceFlags) }
        row("Build before run:") {
            cell(buildBeforeRun).comment("When Run compiles the program first. Build (the hammer) always recompiles.")
        }
        row("Program arguments:") { cell(programArguments).align(AlignX.FILL) }
        row("Working directory:") { cell(workingDirectory).align(AlignX.FILL).comment("Empty: the SaC file's directory") }
        row(environment.label) { cell(environment.component).align(AlignX.FILL) }
        outputDirectoryRow = row("Output directory:") {
            cell(outputDirectory).align(AlignX.FILL)
                .comment("Where sac2c writes the program and its generated C. Relative to the SaC file's directory.")
        }
        updateOutputDirectoryVisibility()
    }
}
