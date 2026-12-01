package org.sacbase.jetbrains.settings

import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.BoundSearchableConfigurable
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bindIntText
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import org.sacbase.jetbrains.lsp.SacLspIntegrationProvider

/**
 * Settings | Languages & Frameworks | SaC.
 */
class SacConfigurable : BoundSearchableConfigurable("SaC", "org.sacbase.sac.settings") {

    private val settings get() = SacSettings.getInstance().state

    override fun createPanel(): DialogPanel = panel {
        group("Language Server") {
            row {
                checkBox("Enable the SaC language server (diagnostics, hover, navigation, formatting, structure)")
                    .bindSelected(settings::languageServerEnabled)
            }
            row("Node.js executable:") {
                textFieldWithBrowseButton(FileChooserDescriptorFactory.createSingleFileNoJarsDescriptor().withTitle("Node.js Executable"))
                    .bindText({ settings.nodePath.orEmpty() }, { settings.nodePath = it })
                    .align(AlignX.FILL)
                    .comment("Leave empty to use <code>node</code> from PATH (relative paths: from the project root). Node.js 18 or newer is required.")
            }
        }

        group("Compiler (sac2c)") {
            row("sac2c executable:") {
                textFieldWithBrowseButton(FileChooserDescriptorFactory.createSingleFileNoJarsDescriptor().withTitle("sac2c Executable"))
                    .bindText({ settings.compilerPath.orEmpty() }, { settings.compilerPath = it })
                    .align(AlignX.FILL)
                    .comment("Leave empty to use <code>sac2c</code> from PATH. A relative path is resolved against the project root, e.g. <code>cmake-build-debug/sac2c_d</code>.")
            }
            row("Execution backend:") {
                comboBox(listOf("local", "wsl", "docker"))
                    .bindItem({ settings.executionBackend ?: "local" }, { settings.executionBackend = it ?: "local" })
            }
            row("WSL distribution:") {
                textField().bindText({ settings.wslDistribution.orEmpty() }, { settings.wslDistribution = it })
                    .comment("Only for the wsl backend (Windows).")
            }
            row("Docker image:") {
                textField().bindText({ settings.dockerImage.orEmpty() }, { settings.dockerImage = it }).align(AlignX.FILL)
            }
            row("Docker run arguments:") {
                expandableTextField().bindText({ settings.dockerRunArgs.orEmpty() }, { settings.dockerRunArgs = it }).align(AlignX.FILL)
            }
            row("Extra sac2c arguments:") {
                expandableTextField().bindText({ settings.compilerExtraArgs.orEmpty() }, { settings.compilerExtraArgs = it })
                    .align(AlignX.FILL)
                    .comment("Passed to every sac2c invocation, e.g. <code>-L /path/to/lib</code>.")
            }
            row("Output name:") {
                comboBox(listOf("file-name", "a"))
                    .bindItem({ settings.compilerOutputBase ?: "file-name" }, { settings.compilerOutputBase = it ?: "file-name" })
                    .comment("<code>file-name</code>: foo.sac produces ./foo; <code>a</code>: produces ./a")
            }
            row {
                checkBox("Use structured messaging flags (-cti-*) for diagnostics").bindSelected(settings::messagingEnabled)
            }
            row("Trace:") {
                comboBox(listOf("off", "messages", "verbose"))
                    .bindItem({ settings.compilerTrace ?: "off" }, { settings.compilerTrace = it ?: "off" })
                    .comment("Logs compiler calls of the language server (Help | Show Log).")
            }
        }

        group("Diagnostics") {
            row("Run sac2c diagnostics:") {
                comboBox(SacSettings.DiagnosticsMode.entries.toList(), renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer { it?.label })
                    .bindItem(
                        { SacSettings.DiagnosticsMode.entries.firstOrNull { it.value == settings.diagnosticsMode } ?: SacSettings.DiagnosticsMode.ON_SAVE },
                        { settings.diagnosticsMode = (it ?: SacSettings.DiagnosticsMode.ON_SAVE).value },
                    )
                    .comment("Files are also checked when they are opened. <i>While typing</i> checks the unsaved editor text once you pause; <i>on save</i> checks right away when the file is saved.")
            }
            row("Typing pause (ms):") {
                intTextField(100..10_000).bindIntText(settings::diagnosticsDebounceMs)
                    .comment("How long to wait after the last keystroke before checking while typing.")
            }
            row("Check:") {
                comboBox(SacSettings.DiagnosticsDepth.entries.toList(), renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer { it?.label })
                    .bindItem(
                        { SacSettings.DiagnosticsDepth.entries.firstOrNull { it.value == settings.diagnosticsDepth } ?: SacSettings.DiagnosticsDepth.TYPECHECK },
                        { settings.diagnosticsDepth = (it ?: SacSettings.DiagnosticsDepth.TYPECHECK).value },
                    )
                    .comment("Type checking (<code>-btc</code>) finds parse, module and type errors in a fraction of a second. A full compile also runs the optimiser and the C compiler, which can take seconds, but reports the few errors found only there.")
            }
            row("Presentation:") {
                comboBox(listOf("smart", "expanded", "hybrid"))
                    .bindItem({ settings.diagnosticsPresentation ?: "smart" }, { settings.diagnosticsPresentation = it ?: "smart" })
            }
            row {
                checkBox("Include related information").bindSelected(settings::diagnosticsIncludeRelatedInformation)
            }
            row {
                checkBox("Include stack in message").bindSelected(settings::diagnosticsIncludeStackInMessage)
            }
            row("Max stack frames:") {
                intTextField(0..100).bindIntText(settings::diagnosticsMaxStackFrames)
            }
            row {
                checkBox("Scan all .sac files in the project").bindSelected(settings::workspaceScanEnabled)
                    .comment("Runs sac2c on every .sac file; results are only visible for open files.")
            }
            row {
                checkBox("Scan when the language server starts").bindSelected(settings::workspaceScanOnInitialize)
            }
            row("Excluded directories:") {
                textField().bindText({ settings.workspaceScanExcludeDirectories.orEmpty() }, { settings.workspaceScanExcludeDirectories = it })
                    .align(AlignX.FILL)
                    .comment("Comma-separated directory names skipped by the project scan and find usages.")
            }
        }

        group("Formatter") {
            row {
                checkBox("Enable the SaC formatter (Code | Reformat Code)").bindSelected(settings::formatEnabled)
            }
            row("Indent size:") {
                intTextField(2..16).bindIntText(settings::formatIndentSize)
            }
            row {
                checkBox("Normalize guards").bindSelected(settings::formatNormalizeGuards)
            }
            row {
                checkBox("Expand inline with-loops").bindSelected(settings::formatExpandInlineWithLoops)
            }
            row {
                checkBox("Expand inline tensor comprehensions").bindSelected(settings::formatExpandInlineComprehensions)
            }
            row {
                checkBox("Split inline guards").bindSelected(settings::formatSplitInlineGuards)
            }
            row {
                comment("A <code>.sac-format</code> file in the project overrides these values (Tools | SaC | Generate .sac-format).")
            }
        }
    }

    override fun apply() {
        super.apply()
        SacLspIntegrationProvider.restartAll()
    }
}
