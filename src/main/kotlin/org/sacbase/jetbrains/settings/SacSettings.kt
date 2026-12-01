package org.sacbase.jetbrains.settings

import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.util.execution.ParametersListUtil
import java.io.File

/**
 * Application-level SaC settings. Mirrors the `sac.*` settings of the VS Code extension; the
 * language server receives them through `workspace/configuration` (see [toWorkspaceConfiguration]).
 */
@Service(Service.Level.APP)
@State(name = "SacSettings", storages = [Storage("sac.xml")])
class SacSettings : SimplePersistentStateComponent<SacSettings.State>(State()) {

    class State : BaseState() {
        // Language server
        var languageServerEnabled by property(true)
        var nodePath by string("")

        // Diagnostics
        var diagnosticsMode by string(DiagnosticsMode.ON_SAVE.value)
        var diagnosticsDebounceMs by property(500)
        var diagnosticsDepth by string(DiagnosticsDepth.TYPECHECK.value)
        var diagnosticsPresentation by string("smart")
        var diagnosticsIncludeRelatedInformation by property(true)
        var diagnosticsIncludeStackInMessage by property(true)
        var diagnosticsMaxStackFrames by property(5)
        // Off by default: unlike VS Code's Problems panel, the IDE never shows LSP diagnostics for
        // files that are not open, so a project-wide scan only costs one sac2c run per file.
        var workspaceScanEnabled by property(false)
        var workspaceScanOnInitialize by property(true)
        var workspaceScanExcludeDirectories by string(".git, node_modules, out, build, cmake-build-debug, cmake-build-release")

        // Compiler
        var compilerPath by string("")
        var executionBackend by string("local")
        var wslDistribution by string("")
        var dockerImage by string("")
        var dockerRunArgs by string("")
        var compilerExtraArgs by string("")
        var compilerOutputBase by string("file-name")
        var messagingEnabled by property(true)
        var compilerTrace by string("off")

        // Formatter
        var formatEnabled by property(true)
        var formatIndentSize by property(4)
        var formatNormalizeGuards by property(true)
        var formatExpandInlineWithLoops by property(true)
        var formatExpandInlineComprehensions by property(true)
        var formatSplitInlineGuards by property(true)
    }

    enum class DiagnosticsMode(val value: String, val label: String) {
        ON_SAVE("onSave", "On save"),
        ON_TYPE("onType", "While typing"),
        BOTH("both", "While typing and on save"),
        MANUAL("manual", "Manual (off)"),
    }

    enum class DiagnosticsDepth(val value: String, val label: String) {
        TYPECHECK("typecheck", "Up to type checking (fast)"),
        FULL("full", "Full compile"),
    }

    val extraArgs: List<String> get() = splitArgs(state.compilerExtraArgs)
    val dockerArgs: List<String> get() = splitArgs(state.dockerRunArgs)

    /**
     * The `sac` configuration section in the shape the language server's `updateSettings()` expects.
     */
    fun toWorkspaceConfiguration(project: Project? = null): Map<String, Any?> {
        val s = state
        val excluded = s.workspaceScanExcludeDirectories.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
        return mapOf(
            "diagnostics" to mapOf(
                "mode" to s.diagnosticsMode,
                "debounceMs" to s.diagnosticsDebounceMs,
                "depth" to s.diagnosticsDepth,
                "presentation" to s.diagnosticsPresentation,
                "includeRelatedInformation" to s.diagnosticsIncludeRelatedInformation,
                "includeStackInMessage" to s.diagnosticsIncludeStackInMessage,
                "maxStackFrames" to s.diagnosticsMaxStackFrames,
                "workspaceScan" to mapOf(
                    "enabled" to s.workspaceScanEnabled,
                    "onInitialize" to s.workspaceScanOnInitialize,
                    "onConfigurationChange" to false,
                    "excludeDirectories" to excluded,
                ),
            ),
            "compiler" to mapOf(
                // Bundled compiler channels are a VS Code packaging feature; JetBrains uses a system sac2c.
                "channel" to "system",
                // Resolved here so the server gets an absolute path for project-relative settings
                // (empty, i.e. PATH, when a relative path does not exist in this project).
                "path" to compilerPathFor(project),
                "executionBackend" to s.executionBackend,
                "wsl" to mapOf("distribution" to s.wslDistribution.orEmpty()),
                "docker" to mapOf("image" to s.dockerImage.orEmpty(), "runArgs" to dockerArgs),
                "extraArgs" to extraArgs,
                "outputBase" to s.compilerOutputBase,
                "messaging" to mapOf("enabled" to s.messagingEnabled),
                "trace" to s.compilerTrace,
            ),
            "format" to mapOf(
                "enable" to s.formatEnabled,
                "indentSize" to s.formatIndentSize,
                "normalizeGuards" to s.formatNormalizeGuards,
                "expandInlineWithLoops" to s.formatExpandInlineWithLoops,
                "expandInlineComprehensions" to s.formatExpandInlineComprehensions,
                "splitInlineGuards" to s.formatSplitInlineGuards,
            ),
        )
    }

    /** sac2c path for the language server: the resolved setting, or "" to use PATH. */
    fun compilerPathFor(project: Project?): String {
        val configured = state.compilerPath?.takeIf { it.isNotBlank() } ?: return ""
        val resolved = resolvePath(configured, project)
        val relative = !File(configured.trim()).isAbsolute && !configured.trim().startsWith("~")
        return if (relative && !File(resolved).isFile) "" else resolved
    }

    companion object {
        fun getInstance(): SacSettings = service()

        /**
         * Resolves a configured path: absolute paths and `~/…` as written, anything else relative
         * to the root of [project] (e.g. `cmake-build-debug/sac2c_d` inside the sac2c checkout).
         */
        fun resolvePath(value: String, project: Project?): String {
            val trimmed = value.trim()
            val expanded = if (trimmed == "~" || trimmed.startsWith("~/")) System.getProperty("user.home") + trimmed.substring(1) else trimmed
            if (File(expanded).isAbsolute) {
                return expanded
            }
            val base = project?.basePath ?: return expanded
            return File(base, expanded).normalize().path
        }

        /** Splits a command-line style string, honouring quotes. */
        fun splitArgs(value: String?): List<String> =
            if (value.isNullOrBlank()) emptyList() else ParametersListUtil.parse(value)
    }
}
