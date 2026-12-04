package org.sacbase.jetbrains

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.vfs.VirtualFile
import java.nio.file.Path

/**
 * Plugin-wide constants and helpers.
 */
object SacPlugin {
    const val ID = "org.sacbase.sac"
    const val NOTIFICATION_GROUP = "SaC"
    const val SAC_EXTENSION = "sac"
    const val FORMAT_CONFIG_FILENAME = ".sac-format"
    const val COMPILER_CONFIG_FILENAME = ".sac-config"

    /**
     * Install directory of this plugin. Besides the jars it holds `language-server/`, `textmate/`
     * and `docs/` (see `prepareSandbox` in build.gradle.kts).
     */
    val installPath: Path by lazy {
        // <plugin>/lib/<plugin>.jar -> <plugin>
        val jar = PathManager.getJarPathForClass(SacPlugin::class.java) ?: error("Cannot locate the SaC plugin jar")
        Path.of(jar).parent.parent
    }

    val languageServerScript: Path
        get() = installPath.resolve("language-server").resolve("server.js")

    fun isSacFile(file: VirtualFile): Boolean = !file.isDirectory && file.extension.equals(SAC_EXTENSION, ignoreCase = true)

    /** A tab showing sac2c's output after a phase: SaC-like text that is not a source file. */
    fun isPhaseOutput(file: VirtualFile): Boolean = file is org.sacbase.jetbrains.phases.SacPhaseFile
}
