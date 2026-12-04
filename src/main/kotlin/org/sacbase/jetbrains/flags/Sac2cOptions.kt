package org.sacbase.jetbrains.flags

/** One value an option accepts, as `sac2c -h all` lists it (`s: Generate a stack trace …`). */
data class Sac2cOptionValue(val value: String, val description: String)

/**
 * A sac2c command line option as `sac2c -h all` describes it.
 *
 * @property name the option with its dash, `-check`.
 * @property argument how its argument is written in the help (`<n>`, `[acpsgtbmehdi]+`), or null when it takes none.
 * @property joined true when the argument follows without a space (`-b<spec>`).
 * @property description the help text, one entry per line, indented relative to the first line.
 * @property section the help section, e.g. `Runtime checking options`.
 * @property values the values listed in the help (letters of a mask, choices, `-d` keywords).
 */
data class Sac2cOption(
    val name: String,
    val argument: String?,
    val joined: Boolean,
    val description: List<String>,
    val section: String,
    val values: List<Sac2cOptionValue>,
) {
    val takesArgument: Boolean get() = argument != null

    /** Letters of a flag mask such as `-check [acpsgtbmehdi]+`; null for other options. */
    val maskLetters: String?
        get() {
            val bracket = MASK.matchEntire(argument ?: return null)?.groupValues?.get(1) ?: return null
            // Some masks list more letters than the bracket shows (`-trace v`).
            val extra = values.map { it.value }.filter { it.length == 1 && it[0].isLetter() && it !in bracket }
            return bracket + extra.joinToString("")
        }

    /** The first sentence of the description, for the completion list. */
    val summary: String
        get() {
            val text = description.takeWhile { it.isNotBlank() && VALUE_LINE.find(it) == null }.joinToString(" ") { it.trim() }
                .ifBlank { description.firstOrNull { it.isNotBlank() }?.trim().orEmpty() }
            val sentenceEnd = Regex("""\.(\s|$)""").find(text)?.range?.first
            return (if (sentenceEnd != null) text.substring(0, sentenceEnd) else text).removeSuffix(":").trim()
        }

    /** `-check [acpsgtbmehdi]+`, as the help writes it. */
    val synopsis: String get() = name + when {
        argument == null -> ""
        joined -> argument
        else -> " $argument"
    }

    internal companion object {
        val MASK = Regex("""\[([A-Za-z]+)]\+?""")
        val VALUE_LINE = Regex("""^(\s*)([A-Za-z0-9_+*]+)\s*:\s+(\S.*)$""")
    }
}

/** The options of one sac2c binary, parsed from `sac2c -h all`. */
class Sac2cOptions(val options: List<Sac2cOption>, val optimisations: List<Sac2cOptionValue>) {
    private val byName = options.associateBy { it.name }

    fun option(name: String): Sac2cOption? = byName[name]

    fun isEmpty(): Boolean = options.isEmpty()

    companion object {
        /** Options that print something and exit, or only make sense on a command line: no use in a source comment. */
        val NOT_FOR_SOURCES = setOf(
            "-h", "-help", "-copyright", "-V", "-VV", "-completions", "-libstat", "-prsc", "-plibsac2c", "-M", "-C",
            "-list-targets", "-stop", "-#",
        )

        private val SECTION = Regex("""^([A-Z][A-Z0-9 ()'/,&-]*[A-Z)]):(.*)$""")
        private val OPTION = Regex("""^ {4}(-[^\s<\[]+)(.*)$""")
        private val ANGLE_ARGUMENT = Regex("""^<[^>]*>(?:[=/,]?<[^>]*>|[=/,]\S*)*""")
        private val LITERAL_ARGUMENT = Regex("""^ (\S+)(?=\s{2,}|$)""")
        private val OPTIMISATION = Regex("""^ {6}(\*\|\*|\*\| | \|\*| {3}) (\S+)\s+(\S.*)$""")
        private val NOT_VALUES = setOf("NOTE", "Note", "Default", "default", "WARNING", "Example", "Options", "e.g")

        /**
         * Parses `sac2c -h all`. Options are the lines that start with `-` at four spaces; the lines
         * below them that are indented further are their description. A line `x: text` in a
         * description is a value the option accepts. The optimisation table (`*|* cf  constant
         * folding`) gives the names for `-no` / `-do`.
         */
        fun parse(helpOutput: String): Sac2cOptions {
            val lines = helpOutput.replace("\r\n", "\n").replace('\t', ' ').lines()
            val options = LinkedHashMap<String, Sac2cOption>()
            val rawOptimisations = mutableListOf<Triple<String, String, Boolean>>()
            var section = ""
            var i = 0
            while (i < lines.size) {
                val line = lines[i]
                val header = SECTION.find(line)
                if (header != null) {
                    section = sectionTitle(header.groupValues[1])
                    i++
                    continue
                }

                OPTIMISATION.find(line)?.takeIf { section == "Optimization options" }?.let { match ->
                    rawOptimisations += Triple(match.groupValues[2], match.groupValues[3].trim(), match.groupValues[1].endsWith("|*"))
                }

                val match = OPTION.find(line)
                if (match == null) {
                    i++
                    continue
                }
                val name = match.groupValues[1]
                var rest = match.groupValues[2]
                var argument: String? = null
                var literal = false
                val joined = rest.startsWith("<")
                val trimmed = rest.trimStart()
                val angle = ANGLE_ARGUMENT.find(trimmed)
                val mask = Sac2cOption.MASK.find(trimmed)?.takeIf { it.range.first == 0 }
                when {
                    angle != null -> {
                        argument = angle.value
                        rest = trimmed.substring(angle.value.length)
                    }
                    mask != null -> {
                        argument = mask.value
                        rest = trimmed.substring(mask.value.length)
                    }
                    else -> LITERAL_ARGUMENT.find(rest)?.let {
                        argument = it.groupValues[1]
                        literal = true
                        rest = rest.substring(it.value.length)
                    }
                }
                // `-printstart <phase_id> [-printstop <phase_id>]`: the bracket belongs to the synopsis.
                if (argument != null && rest.trimStart().startsWith("[")) {
                    val end = rest.indexOf(']')
                    if (end >= 0) rest = rest.substring(end + 1)
                }

                // The description: the rest of this line and every following line indented further.
                val inline = rest.trim()
                val block = mutableListOf<String>()
                var j = i + 1
                while (j < lines.size) {
                    val next = lines[j]
                    if (next.isNotBlank() && (indentOf(next) <= 4 || SECTION.containsMatchIn(next))) break
                    block += next
                    j++
                }
                while (block.isNotEmpty() && block.last().isBlank()) block.removeAt(block.lastIndex)
                val baseIndent = block.filter { it.isNotBlank() }.minOfOrNull { indentOf(it) } ?: 0
                val description = buildList {
                    if (inline.isNotEmpty()) add(inline)
                    block.forEach { add(if (it.isBlank()) "" else it.substring(minOf(baseIndent, indentOf(it)))) }
                }
                val values = values(if (inline.isNotEmpty()) listOf(" ".repeat(baseIndent) + inline) + block else block)

                val existing = options[name]
                if (literal) {
                    // `-d treecheck  Check syntax tree…`, `-check s  Generate a stack trace…`: a value of the option.
                    val value = Sac2cOptionValue(argument!!, description.joinToString(" ") { it.trim() }.trim())
                    options[name] = when {
                        existing == null -> Sac2cOption(name, "<value>", false, description, section, listOf(value))
                        existing.values.any { it.value == value.value } -> existing
                        else -> existing.copy(values = existing.values + value)
                    }
                } else if (existing == null) {
                    options[name] = Sac2cOption(name, argument, joined, description, section, values)
                }
                i = j
            }

            // Names longer than the table's column run into their description (`wls_aggressiveaggressive
            // loop scalarization`); the `-do…` / `-no…` options tell where the name ends.
            val flagNames = options.keys
            val optimisations = rawOptimisations.map { (name, description, enabledByDefault) ->
                val fixed = if (name.length > 8) {
                    (name.length downTo 2).map { name.substring(0, it) }.firstOrNull { "-do$it" in flagNames || "-no$it" in flagNames } ?: name
                } else name
                val text = if (fixed != name) name.substring(fixed.length) + " " + description else description
                Sac2cOptionValue(fixed, text.trim() + if (enabledByDefault) " (on by default)" else "")
            }
            return Sac2cOptions(options.values.toList(), optimisations)
        }

        /** `x: text` lines of a description at one indentation, with their continuation lines. */
        private fun values(block: List<String>): List<Sac2cOptionValue> {
            val result = mutableListOf<Sac2cOptionValue>()
            var valueIndent: Int? = null
            var current: Pair<String, StringBuilder>? = null
            var currentIndent = 0
            fun flush() {
                current?.let { (value, text) -> if (result.none { it.value == value }) result += Sac2cOptionValue(value, text.toString().trim()) }
                current = null
            }
            for (line in block) {
                if (line.isBlank()) {
                    continue
                }
                val indent = indentOf(line)
                val match = Sac2cOption.VALUE_LINE.find(line)?.takeIf { it.groupValues[2] !in NOT_VALUES }
                if (match != null && (valueIndent == null || kotlin.math.abs(indent - valueIndent) <= 2)) {
                    flush()
                    if (valueIndent == null) valueIndent = indent
                    current = match.groupValues[2] to StringBuilder(match.groupValues[3].trim())
                    currentIndent = indent
                } else if (current != null && indent > currentIndent) {
                    current!!.second.append(' ').append(line.trim())
                } else {
                    flush()
                }
            }
            flush()
            return result
        }

        private fun indentOf(line: String): Int = line.length - line.trimStart().length

        /** `RUNTIME CHECKING OPTIONS` → `Runtime checking options`. */
        private fun sectionTitle(raw: String): String {
            val lower = raw.trim().lowercase()
                .replace("(ffi)", "(FFI)").replace("sac", "SaC").replace("cuda", "CUDA").replace("fred fish's", "Fred Fish's")
            return lower.replaceFirstChar { it.uppercase() }
        }
    }
}
