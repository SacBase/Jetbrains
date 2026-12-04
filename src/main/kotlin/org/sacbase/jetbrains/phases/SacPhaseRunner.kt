package org.sacbase.jetbrains.phases

import com.intellij.execution.ExecutionException
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.execution.process.ProcessOutput
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.util.io.FileUtil
import org.sacbase.jetbrains.compiler.Sac2cBinary
import org.sacbase.jetbrains.compiler.Sac2cCommands
import org.sacbase.jetbrains.compiler.Sac2cCommands.inDirectoryOf
import org.sacbase.jetbrains.compiler.SourceFlags
import org.sacbase.jetbrains.settings.SacSettings
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/** What sac2c printed after a phase, or why it printed nothing. */
data class SacPhaseOutput(val spec: SacPhaseSpec, val text: String, val succeeded: Boolean, val message: String?, val command: String) {
    /** Text for the viewer: the program, or a comment explaining the failure. */
    val displayText: String
        get() = if (succeeded && message == null) text else buildString {
            append("/*\n * ").append(command).append('\n')
            message?.lines()?.forEach { append(" * ").append(it.replace("*/", "* /")).append('\n') }
            append(" */\n")
            if (text.isNotBlank()) append('\n').append(text)
        }
}

/**
 * Runs `sac2c -b<phase>` on a source file and caches the printed program.
 *
 * Results are cached by the file's content, the sac2c binary (path and modification time), the
 * backend, the flags (IDE extra arguments and the file's own `// sac2c:` flags) and the phase, so
 * switching back and forth between phases does not recompile. Libraries of used modules are not part
 * of the key; Regenerate bypasses the cache.
 */
object SacPhaseRunner {
    private const val DEFAULT_MAX_OPT_CYCLES = 10
    private const val TIMEOUT_MS = 300_000
    private const val CACHE_LIMIT = 200

    private val phaseLists = ConcurrentHashMap<String, SacPhaseList>()
    private val outputs = object : LinkedHashMap<String, SacPhaseOutput>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SacPhaseOutput>?): Boolean = size > CACHE_LIMIT
    }

    private val backend: String get() = SacSettings.getInstance().state.executionBackend ?: "local"

    /**
     * The sac2c used for [source] as a cache key: for a local sac2c its launcher and libsac2c
     * (path, size, modification time), so rebuilding sac2c, or only libsac2c, invalidates caches.
     */
    internal fun sac2cIdentity(source: File): String = if (backend == "local") {
        "local|" + Sac2cBinary.identity(File(Sac2cCommands.localSac2c(source)))
    } else {
        "$backend|${Sac2cCommands.remoteSac2c()}|${SacSettings.getInstance().state.dockerImage}|${SacSettings.getInstance().state.wslDistribution}"
    }

    internal fun command(source: File, args: List<String>): GeneralCommandLine = when (backend) {
        "wsl" -> Sac2cCommands.inWsl(source, listOf(Sac2cCommands.remoteSac2c()) + args)
        "docker" -> Sac2cCommands.inDocker(source, listOf(Sac2cCommands.remoteSac2c()) + args)
        else -> GeneralCommandLine(listOf(Sac2cCommands.localSac2c(source)) + args).inDirectoryOf(source)
    }

    /**
     * The phases sac2c runs for [source], from `sac2c <flags> -h break` (cached per binary and
     * flags). The list depends on the flags: `-check s` adds `sim:ivs`, for instance.
     */
    @Throws(ExecutionException::class)
    fun phaseList(source: File, indicator: ProgressIndicator? = null): SacPhaseList = phaseList(source, flags(source), indicator)

    /** The phase list for [flags] instead of the saved file's flags (completion in the flag comment while it is edited). */
    @Throws(ExecutionException::class)
    fun phaseList(source: File, flags: List<String>, indicator: ProgressIndicator?): SacPhaseList {
        val key = sac2cIdentity(source) + "|" + flags.joinToString("\u0000")
        phaseLists[key]?.let { return it }
        val output = run(command(source, flags + listOf("-h", "break")), indicator)
        val list = SacPhaseList.parse(output.stdout)
        if (list.isEmpty()) {
            throw ExecutionException("Could not read the phase list from `sac2c -h break` (exit code ${output.exitCode}).\n${output.stderr.take(2000)}")
        }
        phaseLists[key] = list
        return list
    }

    /** Flags for [source] without options that would change what a break prints or where output goes. */
    fun flags(source: File): List<String> = flags(Sac2cCommands.sourceFlags(source))

    /** IDE extra arguments plus [sourceFlags], without options that would change what a break prints or where output goes. */
    fun flags(sourceFlags: List<String>): List<String> {
        val all = SacSettings.getInstance().extraArgs + sourceFlags
        val result = mutableListOf<String>()
        var skipNext = false
        for (arg in all) {
            when {
                skipNext -> skipNext = false
                arg == "-b" || arg == "-o" || arg == "-fVAB" -> skipNext = true
                arg.startsWith("-b") && arg.length > 2 -> Unit
                arg == "-noPAB" || arg == "-doPAB" || arg == "-doVAB" -> Unit
                else -> result += arg
            }
        }
        return result
    }

    /** `-maxoptcyc <n>` from the flags, else sac2c's default of 10: the number of passes offered for cycle phases. */
    fun maxPasses(source: File): Int {
        val flags = flags(source)
        val index = flags.indexOf("-maxoptcyc")
        return flags.getOrNull(index + 1)?.takeIf { index >= 0 }?.toIntOrNull()?.takeIf { it > 0 } ?: DEFAULT_MAX_OPT_CYCLES
    }

    /** The command shown to the user, e.g. `sac2c -check tc -bopt:cyc:cf:2 foo.sac`. */
    fun describeCommand(source: File, spec: SacPhaseSpec): String =
        (listOf("sac2c") + flags(source) + spec.breakArgument + source.name).joinToString(" ")

    /** Cached output for [spec], or null when [source] changed (or was never run). */
    fun cached(source: File, spec: SacPhaseSpec): SacPhaseOutput? = synchronized(outputs) { outputs[cacheKey(source, spec)] }

    private fun cacheKey(source: File, spec: SacPhaseSpec): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(source.readBytes()).joinToString("") { "%02x".format(it) }
        return listOf(source.absolutePath, digest, sac2cIdentity(source), flags(source).joinToString("\u0000"), spec.value).joinToString("|")
    }

    /**
     * The program sac2c prints after [spec] for the saved contents of [source]. With [force] the
     * cache is skipped (and refreshed).
     */
    @Throws(ExecutionException::class)
    fun output(source: File, spec: SacPhaseSpec, force: Boolean = false, indicator: ProgressIndicator? = null): SacPhaseOutput {
        val key = cacheKey(source, spec)
        if (!force) synchronized(outputs) { outputs[key] }?.let { return it }

        val isModule = runCatching { SourceFlags.isModule(source.readText()) }.getOrDefault(false)
        val local = backend == "local"
        // A break never reaches code generation, but cg / icc breaks (and a pass number beyond the
        // last cycle) can: keep anything sac2c writes out of the source folder.
        val outputDir = if (local) FileUtil.createTempDirectory("sac-phase", null, true) else null
        val target = when {
            outputDir == null -> "/tmp/sac-phase-output"
            isModule -> outputDir.path
            else -> File(outputDir, source.nameWithoutExtension).path
        }
        val args = flags(source) + spec.breakArgument + listOf("-o", target) + source.name
        try {
            val output = run(command(source, args), indicator)
            val shown = describeCommand(source, spec)
            val result = when {
                output.isCancelled -> throw com.intellij.openapi.progress.ProcessCanceledException()
                output.isTimeout -> SacPhaseOutput(spec, "", false, "sac2c did not finish within ${TIMEOUT_MS / 1000} s.", shown)
                output.exitCode != 0 -> SacPhaseOutput(spec, output.stdout, false, "sac2c failed (exit code ${output.exitCode}):\n\n${output.stderr.trimEnd()}", shown)
                output.stdout.isBlank() -> SacPhaseOutput(
                    spec, "", true,
                    "sac2c printed no program after ${spec.value}.\nCode generation phases (cg, icc) print nothing; choose an earlier phase.",
                    shown,
                )
                else -> SacPhaseOutput(spec, output.stdout.replace("\r\n", "\n"), true, null, shown)
            }
            synchronized(outputs) { outputs[key] = result }
            return result
        } finally {
            outputDir?.let { FileUtil.delete(it) }
        }
    }

    internal fun run(commandLine: GeneralCommandLine, indicator: ProgressIndicator?): ProcessOutput {
        val handler = CapturingProcessHandler(commandLine)
        return if (indicator != null) handler.runProcessWithProgressIndicator(indicator, TIMEOUT_MS) else handler.runProcess(TIMEOUT_MS)
    }

    /** Forgets cached programs and phase lists (tests, settings changes). */
    fun clearCache() {
        synchronized(outputs) { outputs.clear() }
        phaseLists.clear()
    }
}
