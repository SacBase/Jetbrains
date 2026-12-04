package org.sacbase.jetbrains.flags

import com.intellij.execution.ExecutionException
import com.intellij.openapi.progress.ProgressIndicator
import org.sacbase.jetbrains.phases.SacPhaseRunner
import org.sacbase.jetbrains.settings.SacSettings
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * What the sac2c binary used for a file says about itself: its options (`sac2c -h all`) and its
 * targets. Both are cached per binary (path and modification time, or the remote backend), so a
 * rebuilt sac2c is asked again.
 */
object Sac2cHelp {
    private val options = ConcurrentHashMap<String, Sac2cOptions>()
    private val targets = ConcurrentHashMap<String, List<String>>()

    @Throws(ExecutionException::class)
    fun options(source: File, indicator: ProgressIndicator? = null): Sac2cOptions {
        val key = SacPhaseRunner.sac2cIdentity(source)
        options[key]?.let { return it }
        val output = SacPhaseRunner.run(SacPhaseRunner.command(source, listOf("-h", "all")), indicator)
        val parsed = Sac2cOptions.parse(output.stdout)
        if (parsed.isEmpty()) {
            throw ExecutionException("Could not read the options from `sac2c -h all` (exit code ${output.exitCode}).\n${output.stderr.take(2000)}")
        }
        options[key] = parsed
        return parsed
    }

    /**
     * Names of the targets in the sac2crc files, for `-target`. A sac2c with `-completions targets`
     * lists them itself; otherwise the files are read: the installation's sac2crc (from
     * `sac2c -h features`) and the files next to it, and `~/.sac2crc` (a file or a folder).
     */
    fun targets(source: File, indicator: ProgressIndicator? = null): List<String> {
        // ~/.sac2crc can change without sac2c changing.
        val key = SacPhaseRunner.sac2cIdentity(source) + "|" + userRcStamp()
        targets[key]?.let { return it }
        val listed = runCatching { SacPhaseRunner.run(SacPhaseRunner.command(source, listOf("-completions", "targets")), indicator) }.getOrNull()
        val names = if (listed != null && listed.exitCode == 0 && listed.stdout.isNotBlank() && TARGET_NAMES.matches(listed.stdout.trim())) {
            listed.stdout.lines().map { it.trim() }.filter { it.isNotEmpty() }
        } else if ((SacSettings.getInstance().state.executionBackend ?: "local") == "local") {
            val features = runCatching { SacPhaseRunner.run(SacPhaseRunner.command(source, listOf("-h", "features")), indicator).stdout }.getOrDefault("")
            targetsInFiles(rcFiles(features))
        } else {
            emptyList()
        }
        targets[key] = names
        return names
    }

    private val TARGET_NAMES = Regex("""[\w.+-]+(\s+[\w.+-]+)*""")
    private val RC_PATH = Regex("""path to sac2crc:\s*(\S+)""")
    private val TARGET_LINE = Regex("""^\s*target\s+([A-Za-z_][\w.+-]*)""", RegexOption.MULTILINE)

    private fun userRcStamp(): String {
        val home = File(System.getProperty("user.home"), ".sac2crc")
        val files = if (home.isDirectory) home.listFiles().orEmpty().sortedBy { it.name } else listOf(home)
        return files.joinToString(";") { "${it.name}:${it.length()}:${it.lastModified()}" }
    }

    private fun rcFiles(features: String): List<File> {
        val files = mutableListOf<File>()
        RC_PATH.findAll(features).map { File(it.groupValues[1]) }.filter { it.isFile }.forEach { rc ->
            rc.parentFile?.listFiles { file -> file.isFile && file.name.startsWith("sac2crc") }?.sortedBy { it.name }?.let { files += it }
        }
        val home = File(System.getProperty("user.home"), ".sac2crc")
        when {
            home.isFile -> files += home
            home.isDirectory -> home.listFiles { file -> file.isFile }?.sortedBy { it.name }?.let { files += it }
        }
        return files.distinct()
    }

    internal fun targetsInFiles(files: List<File>): List<String> =
        files.flatMap { file -> runCatching { TARGET_LINE.findAll(file.readText()).map { it.groupValues[1] }.toList() }.getOrDefault(emptyList()) }
            .distinct()

    fun clearCache() {
        options.clear()
        targets.clear()
    }
}
