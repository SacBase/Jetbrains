package org.sacbase.jetbrains.compiler

import com.intellij.util.execution.ParametersListUtil

/**
 * Per-file sac2c flags written in the source, used by Run / Compile:
 *
 * ```
 * // sac2c: -check tc -noprelude
 * int main()
 * ```
 *
 * Every `// sac2c: …` line in the comment block directly above `main` counts, and so does a line
 * that holds nothing but flags (`// -check sp -b sim:ivs`). The sac2c test
 * suite's `// SAC_TEST|SAC2C_FLAGS += …` lines are picked up as well (anywhere in the file), so
 * those tests run the way the test harness runs them; make variables such as `$(X)` are skipped.
 */
object SourceFlags {
    private val MAIN_DEFINITION = Regex("""^\s*(?:inline\s+)?[A-Za-z_][\w\[\].,:]*\s+main\s*\(""")
    private val FLAGS_COMMENT = Regex("""^\s*//\s*sac2c\s*:(.*)$""")
    private val BARE_FLAGS_COMMENT = Regex("""^\s*//\s*(-[A-Za-z].*)$""")
    private val SAC_TEST_FLAGS = Regex("""^\s*//\s*SAC_TEST\|\s*SAC2C_FLAGS\s*\+?=(.*)$""")

    /** Zero-based line of the `main` definition, or null. */
    fun mainLine(lines: List<String>): Int? = lines.indexOfFirst { MAIN_DEFINITION.containsMatchIn(it) }.takeIf { it >= 0 }

    fun parse(text: String): List<String> {
        val lines = text.lines()
        val flags = mutableListOf<String>()

        lines.forEach { line ->
            SAC_TEST_FLAGS.find(line)?.let { flags += split(it.groupValues[1]) }
        }

        val main = mainLine(lines) ?: return flags
        val commentBlock = mutableListOf<String>()
        var index = main - 1
        while (index >= 0 && lines[index].trimStart().startsWith("//")) {
            commentBlock.add(0, lines[index])
            index--
        }
        commentBlock.forEach { line ->
            (FLAGS_COMMENT.find(line) ?: BARE_FLAGS_COMMENT.find(line))?.let { flags += split(it.groupValues[1]) }
        }
        return flags
    }

    private fun split(value: String): List<String> =
        ParametersListUtil.parse(value.trim()).filterNot { it.contains("$(") || it.isBlank() }
}
