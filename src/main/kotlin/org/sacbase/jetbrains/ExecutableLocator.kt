package org.sacbase.jetbrains

import com.intellij.openapi.util.SystemInfo
import com.intellij.util.EnvironmentUtil
import org.sacbase.jetbrains.settings.SacSettings
import java.io.File

/**
 * Finds executables (node, sac2c). GUI apps on macOS often start with a minimal PATH, so a few
 * common install locations are checked as well.
 */
object ExecutableLocator {
    private val COMMON_DIRS = listOf("/opt/homebrew/bin", "/usr/local/bin", "/usr/bin", "${System.getProperty("user.home")}/.local/bin")

    fun find(name: String, configured: String?): File? {
        if (!configured.isNullOrBlank()) {
            return File(configured).takeIf { it.canExecute() }
        }

        val exeName = if (SystemInfo.isWindows) "$name.exe" else name
        // EnvironmentUtil holds the login-shell environment on macOS, so PATH matches the terminal's.
        val pathDirs = EnvironmentUtil.getValue("PATH").orEmpty().split(File.pathSeparatorChar).filter { it.isNotBlank() }
        return (pathDirs + COMMON_DIRS).asSequence().map { File(it, exeName) }.firstOrNull { it.isFile && it.canExecute() }
    }

    fun node(): File? = find("node", SacSettings.getInstance().state.nodePath)

    fun sac2c(): File? = find("sac2c", SacSettings.getInstance().state.compilerPath)
}
