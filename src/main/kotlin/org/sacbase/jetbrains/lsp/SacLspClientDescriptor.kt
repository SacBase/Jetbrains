package org.sacbase.jetbrains.lsp

import com.intellij.execution.ExecutionException
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.ProjectWideLspClientDescriptor
import com.intellij.platform.lsp.api.LspClient
import com.intellij.platform.lsp.api.customization.LspCodeLensCustomizer
import com.intellij.platform.lsp.api.customization.LspCodeLensSupport
import com.intellij.platform.lsp.api.customization.LspCustomization
import com.intellij.platform.lsp.api.customization.LspFormattingCustomizer
import com.intellij.platform.lsp.api.customization.LspFormattingSupport
import org.eclipse.lsp4j.Command
import org.eclipse.lsp4j.ConfigurationItem
import org.sacbase.jetbrains.ExecutableLocator
import org.sacbase.jetbrains.SacPlugin
import org.sacbase.jetbrains.settings.SacSettings
import java.awt.event.MouseEvent
import java.nio.file.Files
import java.nio.file.Path

/**
 * Runs the bundled SaC language server (`language-server/server.js`) with Node.js over stdio.
 */
class SacLspClientDescriptor(project: Project) : ProjectWideLspClientDescriptor(project, "SaC") {

    override fun isSupportedFile(file: VirtualFile): Boolean = SacPlugin.isSacFile(file)

    override fun createCommandLine(): GeneralCommandLine {
        val node = ExecutableLocator.node(project) ?: throw ExecutionException("Node.js executable not found; configure it in Settings | Languages & Frameworks | SaC")
        val script = SacPlugin.languageServerScript
        if (!Files.isRegularFile(script)) {
            throw ExecutionException("Bundled SaC language server is missing: $script")
        }

        return GeneralCommandLine(node.absolutePath, script.toString(), "--stdio")
            .withWorkDirectory(project.basePath?.takeIf { Files.isDirectory(Path.of(it)) })
            .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE)
    }

    /** `extensionPath` is where the server looks for `docs/` (hover documentation). */
    override fun createInitializationOptions(): Any = mapOf("extensionPath" to SacPlugin.installPath.toString())

    override val lspCustomization: LspCustomization = object : LspCustomization() {
        // The IDE has no formatter of its own for SaC, so always let the server handle Reformat Code.
        override val formattingCustomizer: LspFormattingCustomizer = object : LspFormattingSupport() {
            override fun shouldFormatThisFileExclusivelyByServer(
                file: VirtualFile,
                ideCanFormatThisFileItself: Boolean,
                serverExplicitlyWantsToFormatThisFile: Boolean,
            ): Boolean = SacPlugin.isSacFile(file) && SacSettings.getInstance().state.formatEnabled
        }

        // "3 overloads in 2 files" / "5 usages" above functions: list the locations on click.
        override val codeLensCustomizer: LspCodeLensCustomizer = object : LspCodeLensSupport() {
            override fun codeLensClicked(client: LspClient, file: VirtualFile, command: Command, event: MouseEvent?) {
                if (command.command == SacLocationsPopup.COMMAND) {
                    SacLocationsPopup.show(project, command.arguments, event)
                } else {
                    super.codeLensClicked(client, file, command, event)
                }
            }
        }
    }

    override fun getWorkspaceConfiguration(item: ConfigurationItem): Any? = when (item.section) {
        "sac" -> SacSettings.getInstance().toWorkspaceConfiguration(project)
        null, "" -> mapOf("sac" to SacSettings.getInstance().toWorkspaceConfiguration(project))
        else -> null
    }
}
