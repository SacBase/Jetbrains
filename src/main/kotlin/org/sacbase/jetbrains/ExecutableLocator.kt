package org.sacbase.jetbrains

import com.intellij.openapi.project.Project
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

    /**
     * [configured] wins when set (absolute, `~/…`, or relative to [project]'s root); otherwise PATH
     * and common install folders are searched.
     *
     * The settings are shared by all projects, so a relative path (say `cmake-build-debug/sac2c_d`
     * for the sac2c checkout) only exists in some of them; elsewhere the PATH lookup is used.
     * An absolute path that does not exist is an error (null), not silently replaced.
     */
    fun find(name: String, configured: String?, project: Project? = null): File? {
        if (!configured.isNullOrBlank()) {
            val resolved = File(SacSettings.resolvePath(configured, project))
            if (resolved.isFile && resolved.canExecute()) {
                return resolved
            }
            val relative = !File(configured.trim()).isAbsolute && !configured.trim().startsWith("~")
            if (!relative) {
                return null
            }
        }

        val exeName = if (SystemInfo.isWindows) "$name.exe" else name
        // EnvironmentUtil holds the login-shell environment on macOS, so PATH matches the terminal's.
        val pathDirs = EnvironmentUtil.getValue("PATH").orEmpty().split(File.pathSeparatorChar).filter { it.isNotBlank() }
        return (pathDirs + COMMON_DIRS).asSequence().map { File(it, exeName) }.firstOrNull { it.isFile && it.canExecute() }
    }

    fun node(project: Project? = null): File? = find("node", SacSettings.getInstance().state.nodePath, project)

    fun sac2c(project: Project? = null): File? = find("sac2c", SacSettings.getInstance().state.compilerPath, project)
}
