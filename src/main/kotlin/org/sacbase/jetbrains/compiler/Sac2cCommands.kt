package org.sacbase.jetbrains.compiler

import com.intellij.execution.ExecutionException
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectLocator
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.vfs.LocalFileSystem
import org.sacbase.jetbrains.ExecutableLocator
import org.sacbase.jetbrains.settings.SacSettings
import java.io.File

/**
 * Builds sac2c command lines for the compile / run actions. Port of `createInvocation()` in the
 * VS Code extension (`src/sac2c/invoke/compiler.ts`), honouring the local, wsl and docker backends.
 *
 * Commands always run in the source file's directory and refer to the file by name, which keeps the
 * same script valid inside WSL and Docker.
 */
object Sac2cCommands {

    /**
     * Executable name produced for [source] (`foo` for `foo.sac`, or `a`). The nearest `.sac-config`
     * (`OutputBase: a | file-name`) wins over the IDE setting, as in the VS Code extension.
     */
    fun outputBaseName(source: File): String {
        val mode = SacConfigFile.outputBase(source) ?: SacSettings.getInstance().state.compilerOutputBase
        return if (mode == "a") "a" else source.nameWithoutExtension
    }

    /** Files sac2c leaves next to the source; removed after a run, like in VS Code. */
    fun artifactNames(source: File): List<String> {
        val base = outputBaseName(source)
        return listOf(base, "$base.c", "$base.i", "$base.o")
    }

    /** Flags written in the file itself (see [SourceFlags]). */
    fun sourceFlags(source: File): List<String> =
        runCatching { SourceFlags.parse(source.readText()) }.getOrDefault(emptyList())

    /**
     * Module and class files get no `-o`: sac2c then writes the library into its working directory
     * (`host/…` and `tree/…`, which it creates), where programs next to it find it by default.
     */
    private fun sac2cArgs(source: File): List<String> {
        val isModule = runCatching { SourceFlags.isModule(source.readText()) }.getOrDefault(false)
        val output = if (isModule) emptyList() else listOf("-o", outputBaseName(source))
        return SacSettings.getInstance().extraArgs + sourceFlags(source) + output + source.name
    }

    /** The open project containing [source], used to resolve a relative sac2c path. */
    private fun projectOf(source: File): Project? {
        val file = LocalFileSystem.getInstance().findFileByIoFile(source) ?: return null
        return ProjectLocator.getInstance().guessProjectForFile(file)
    }

    internal fun localSac2c(source: File): String {
        val configured = SacSettings.getInstance().state.compilerPath
        return ExecutableLocator.sac2c(projectOf(source))?.absolutePath
            ?: throw ExecutionException(
                if (configured.isNullOrBlank()) {
                    "sac2c not found on PATH. Install it or set its path in Settings | Languages & Frameworks | SaC."
                } else {
                    "sac2c not found at '${SacSettings.resolvePath(configured, projectOf(source))}' (Settings | Languages & Frameworks | SaC)."
                },
            )
    }

    /** Compiles [source] into an executable next to it, or into a library for a module or class. */
    fun compile(source: File): GeneralCommandLine {
        val settings = SacSettings.getInstance()
        return when (settings.state.executionBackend) {
            "wsl" -> inWsl(source, listOf(remoteSac2c()) + sac2cArgs(source))
            "docker" -> inDocker(source, listOf(remoteSac2c()) + sac2cArgs(source))
            else -> GeneralCommandLine(listOf(localSac2c(source)) + sac2cArgs(source)).inDirectoryOf(source)
        }
    }

    /**
     * Compiles [source], runs the executable and removes the generated files afterwards. Banners
     * separate the compiler output from the program output in the Run tool window.
     */
    fun compileAndRun(source: File): GeneralCommandLine {
        val settings = SacSettings.getInstance()
        val backend = settings.state.executionBackend
        val executable = outputBaseName(source)

        if (backend == "local" && SystemInfo.isWindows) {
            val compile = compile(source).commandLineString
            return GeneralCommandLine("cmd.exe", "/c", "$compile && .\\$executable.exe").inDirectoryOf(source)
        }

        val sac2c = if (backend == "local") localSac2c(source) else remoteSac2c()

        val compile = (listOf(sac2c) + sac2cArgs(source)).joinToString(" ") { shellQuote(it) }
        val cleanup = artifactNames(source).joinToString(" ") { shellQuote(it) }
        val program = shellQuote("./$executable")
        val script = listOf(
            compile,
            "status=\$?",
            "if [ \$status -ne 0 ]; then printf '\\n=== Compilation failed (exit code %s) ===\\n' \$status; rm -f $cleanup; exit \$status; fi",
            "printf '\\n=== Running ./%s ===\\n\\n' ${shellQuote(executable)}",
            program,
            "status=\$?",
            "printf '\\n'",
            "rm -f $cleanup",
            "exit \$status",
        ).joinToString("; ")
        val shell = listOf("sh", "-c", script)

        return when (backend) {
            "wsl" -> inWsl(source, shell)
            "docker" -> inDocker(source, shell)
            else -> GeneralCommandLine(listOf("/bin/sh", "-c", script)).inDirectoryOf(source)
        }
    }

    internal fun remoteSac2c(): String = SacSettings.getInstance().state.compilerPath?.takeIf { it.isNotBlank() } ?: "sac2c"

    internal fun inWsl(source: File, command: List<String>): GeneralCommandLine {
        if (!SystemInfo.isWindows) {
            throw ExecutionException("The wsl backend is for Windows hosts. Use the local backend on Linux/macOS.")
        }
        val distribution = SacSettings.getInstance().state.wslDistribution.orEmpty().trim()
        val args = buildList {
            add("wsl.exe")
            if (distribution.isNotEmpty()) addAll(listOf("-d", distribution))
            add("--")
            addAll(command)
        }
        return GeneralCommandLine(args).inDirectoryOf(source)
    }

    internal fun inDocker(source: File, command: List<String>): GeneralCommandLine {
        val settings = SacSettings.getInstance()
        val image = settings.state.dockerImage.orEmpty().trim()
        if (image.isEmpty()) {
            throw ExecutionException("Set a Docker image in Settings | Languages & Frameworks | SaC to use the docker backend.")
        }
        val dir = source.parentFile.absolutePath
        val args = listOf("docker", "run", "--rm", "-v", "$dir:/work", "-w", "/work") + settings.dockerArgs + image + command
        return GeneralCommandLine(args).inDirectoryOf(source)
    }

    internal fun GeneralCommandLine.inDirectoryOf(source: File): GeneralCommandLine =
        withWorkDirectory(source.parentFile).withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE)

    internal fun shellQuote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"
}
