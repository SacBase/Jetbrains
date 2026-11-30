package org.sacbase.jetbrains.compiler

import org.sacbase.jetbrains.SacPlugin
import java.io.File

/**
 * Reads per-project overrides from the nearest `.sac-config` (port of `src/extension/config/settings.ts`).
 */
object SacConfigFile {

    /** `"a"` or `"file-name"` from the nearest `.sac-config` above [source], or null when unset. */
    fun outputBase(source: File): String? {
        val config = findNearest(source) ?: return null
        val lines = runCatching { config.readLines() }.getOrDefault(emptyList())

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) {
                continue
            }

            val separator = line.indexOf(':')
            if (separator < 0) {
                continue
            }

            val key = line.substring(0, separator).trim().lowercase()
            val value = line.substring(separator + 1).trim().lowercase()
            if (key == "outputbase" || key == "compiler.outputbase") {
                when (value) {
                    "a" -> return "a"
                    "file-name", "filename" -> return "file-name"
                }
            }
        }

        return null
    }

    private fun findNearest(source: File): File? =
        generateSequence(source.absoluteFile.parentFile) { it.parentFile }
            .map { File(it, SacPlugin.COMPILER_CONFIG_FILENAME) }
            .firstOrNull { it.isFile }
}
