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
 * Every `// sac2c: …` line in the comment block directly above `main` (or above `module Foo;` /
 * `class Foo;` in a module or class file) counts, and so does a line
 * that holds nothing but flags (`// -check sp -b sim:ivs`). The sac2c test
 * suite's `// SAC_TEST|SAC2C_FLAGS += …` lines are picked up as well (anywhere in the file), so
 * those tests run the way the test harness runs them; make variables such as `$(X)` are skipped.
 */
object SourceFlags {
    private val MAIN_DEFINITION = Regex("""^\s*(?:inline\s+)?[A-Za-z_][\w\[\].,:]*\s+main\s*\(""")
    private val MODULE_DECLARATION = Regex("""^\s*(?:module|class)\s+[A-Za-z_]\w*\s*;""")
    private val FLAGS_COMMENT = Regex("""^\s*//\s*sac2c\s*:(.*)$""")
    private val BARE_FLAGS_COMMENT = Regex("""^\s*//\s*(-[A-Za-z].*)$""")
    private val SAC_TEST_FLAGS = Regex("""^\s*//\s*SAC_TEST\|\s*SAC2C_FLAGS\s*\+?=(.*)$""")

    /** Zero-based line of the `main` definition, or null. */
    fun mainLine(lines: List<String>): Int? = lines.indexOfFirst { MAIN_DEFINITION.containsMatchIn(it) }.takeIf { it >= 0 }

    /** Zero-based line of the `module Foo;` or `class Foo;` declaration, or null. */
    fun moduleLine(lines: List<String>): Int? = lines.indexOfFirst { MODULE_DECLARATION.containsMatchIn(it) }.takeIf { it >= 0 }

    /** True for module and class implementations, which sac2c compiles into a library. */
    fun isModule(text: String): Boolean = moduleLine(text.lines()) != null

    fun parse(text: String): List<String> {
        val lines = text.lines()
        val flags = mutableListOf<String>()

        lines.forEach { line ->
            SAC_TEST_FLAGS.find(line)?.let { flags += split(it.groupValues[1]) }
        }

        val declaration = mainLine(lines) ?: moduleLine(lines) ?: return flags
        val commentBlock = mutableListOf<String>()
        var index = declaration - 1
        while (index >= 0 && lines[index].trimStart().startsWith("//")) {
            commentBlock.add(0, lines[index])
            index--
        }
        commentBlock.forEach { line ->
            (FLAGS_COMMENT.find(line) ?: BARE_FLAGS_COMMENT.find(line))?.let { flags += split(it.groupValues[1]) }
        }
        return flags
    }

    private val BARE_FLAGS_START = Regex("""^\s*//\s*(-.*)$""")

    /**
     * Column where the flags of line [index] start when that line holds flags: a `// sac2c:` line
     * (anywhere, so flags can be written before `main` is), a `SAC_TEST|SAC2C_FLAGS` line, or a
     * `// -flag` line in the comment block above `main` / `module`. Null for other lines.
     */
    fun flagsColumn(lines: List<String>, index: Int): Int? {
        val line = lines.getOrNull(index) ?: return null
        (FLAGS_COMMENT.find(line) ?: SAC_TEST_FLAGS.find(line))?.let { return it.groups[1]!!.range.first }
        val bare = BARE_FLAGS_START.find(line) ?: return null
        val declaration = mainLine(lines) ?: moduleLine(lines) ?: return null
        if (index >= declaration || (index until declaration).any { !lines[it].trimStart().startsWith("//") }) return null
        return bare.groups[1]!!.range.first
    }

    private fun split(value: String): List<String> =
        ParametersListUtil.parse(value.trim()).filterNot { it.contains("$(") || it.isBlank() }
}
