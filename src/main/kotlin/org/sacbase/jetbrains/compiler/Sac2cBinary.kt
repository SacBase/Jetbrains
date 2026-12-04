package org.sacbase.jetbrains.compiler

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Tells whether a local sac2c changed, for caches of what it prints (`-h all`, `-h break`, targets).
 *
 * The `sac2c` executable is a small launcher: the compiler, its help text and its phase list are in
 * `libsac2c` (`libsac2c_p.dylib`, `libsac2c_d.so`, …), which a rebuild often replaces without
 * touching the launcher. The identity therefore covers the launcher (followed through symlinks,
 * as `/usr/local/bin/sac2c` is one) and every `libsac2c` it may load: next to it, in `lib/` next to
 * it, and in the folders `sac2c -h features` names (the installed and the build library).
 */
object Sac2cBinary {
    private val LIBRARY_PATH = Regex("""path to libsac2c:\s*(\S+)""")

    /** Library folders per launcher (path, size, modification time); the launcher has them built in. */
    private val libraryFolders = ConcurrentHashMap<String, List<File>>()

    fun identity(executable: File): String {
        val launcher = runCatching { executable.canonicalFile }.getOrDefault(executable.absoluteFile)
        val launcherStamp = stamp(launcher)
        val folders = libraryFolders.getOrPut(launcherStamp) { libraryFolders(launcher) }
        val libraries = folders.flatMap { folder ->
            folder.listFiles { file -> file.isFile && file.name.startsWith("libsac2c") }.orEmpty().sortedBy { it.name }
        }.distinct()
        return (listOf(launcherStamp) + libraries.map(::stamp)).joinToString(";")
    }

    private fun stamp(file: File): String = "${file.path}:${file.length()}:${file.lastModified()}"

    private fun libraryFolders(launcher: File): List<File> {
        val folders = mutableListOf<File>()
        launcher.parentFile?.let { folders += it; folders += File(it, "lib") }
        val features = runCatching {
            CapturingProcessHandler(GeneralCommandLine(launcher.path, "-h", "features")).runProcess(10_000).stdout
        }.getOrDefault("")
        LIBRARY_PATH.findAll(features).forEach { folders += File(it.groupValues[1]) }
        return folders.filter { it.isDirectory }.map { runCatching { it.canonicalFile }.getOrDefault(it) }.distinct()
    }

    /** Forgets the library folders (tests). */
    fun clearCache() = libraryFolders.clear()
}
