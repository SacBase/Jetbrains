package org.sacbase.jetbrains.phases

/**
 * A sac2c break specifier, `<phase>:<subphase>:<cyclephase>:<pass>` (see `sac2c -h break`).
 * `-b` + [value] stops compilation after that stage and prints the program as it is then.
 */
data class SacPhaseSpec(val phase: String, val subphase: String? = null, val cyclePhase: String? = null, val pass: Int? = null) {

    /** `opt:cyc:cf:2`. */
    val value: String get() = listOfNotNull(phase, subphase, cyclePhase, pass?.toString()).joinToString(":")

    /** The sac2c argument, `-bopt:cyc:cf:2`. */
    val breakArgument: String get() = "-b$value"

    /** Used in file names: `opt_cyc_cf_2`. */
    val fileTag: String get() = value.replace(':', '_')

    /** The same stage without the pass number. */
    val withoutPass: SacPhaseSpec get() = copy(pass = null)

    override fun toString(): String = value

    companion object {
        private val PART = Regex("""[A-Za-z_][\w]*""")

        /** Parses `opt:cyc:cf:2` (with or without a leading `-b`); null when malformed. */
        fun parse(text: String?): SacPhaseSpec? {
            val trimmed = text?.trim()?.removePrefix("-b")?.takeIf { it.isNotEmpty() } ?: return null
            val parts = trimmed.split(':')
            if (parts.size > 4 || parts.take(3).any { !PART.matches(it) }) return null
            val pass = if (parts.size == 4) parts[3].toIntOrNull()?.takeIf { it > 0 } ?: return null else null
            return SacPhaseSpec(parts[0], parts.getOrNull(1), parts.getOrNull(2), pass)
        }
    }
}

/** The compiler's phases, subphases and cycle phases, in the order sac2c runs them. */
class SacPhaseList(val phases: List<Phase>) {

    data class Phase(val name: String, val number: Int?, val description: String, val subphases: List<Subphase>)

    /** A subphase; with [cyclePhases] it is an optimisation cycle whose passes can be selected. */
    data class Subphase(val name: String, val description: String, val cyclePhases: List<CyclePhase>) {
        val isCycle: Boolean get() = cyclePhases.isNotEmpty()
    }

    data class CyclePhase(val name: String, val description: String)

    fun isEmpty(): Boolean = phases.isEmpty()

    fun phase(spec: SacPhaseSpec): Phase? = phases.firstOrNull { it.name == spec.phase }

    fun subphase(spec: SacPhaseSpec): Subphase? = spec.subphase?.let { name -> phase(spec)?.subphases?.firstOrNull { it.name == name } }

    /** True when [spec] names stages that exist in this list. */
    fun contains(spec: SacPhaseSpec): Boolean {
        val phase = phase(spec) ?: return false
        if (spec.subphase == null) return spec.cyclePhase == null && spec.pass == null
        val sub = phase.subphases.firstOrNull { it.name == spec.subphase } ?: return false
        if (spec.cyclePhase == null) return spec.pass == null
        return sub.cyclePhases.any { it.name == spec.cyclePhase }
    }

    /** What the compiler does in that stage, e.g. "Applying constant folding (fun based), pass 2". */
    fun describe(spec: SacPhaseSpec): String {
        val phase = phase(spec) ?: return spec.value
        val sub = subphase(spec) ?: return phase.description
        val cycle = spec.cyclePhase?.let { name -> sub.cyclePhases.firstOrNull { it.name == name } } ?: return sub.description
        return cycle.description + (spec.pass?.let { ", pass $it" } ?: "") + " (in ${sub.description.replaceFirstChar { it.lowercase() }})"
    }

    /**
     * Every stage in the order sac2c reaches it, for next / previous navigation. A cycle phase
     * appears once per pass (1..[maxPasses]), followed by the end of the cycle. A phase with
     * subphases is reached at its last subphase, so it is not listed separately.
     */
    fun timeline(maxPasses: Int): List<SacPhaseSpec> = buildList {
        for (phase in phases) {
            for (sub in phase.subphases) {
                if (sub.isCycle) {
                    for (pass in 1..maxPasses.coerceAtLeast(1)) {
                        sub.cyclePhases.forEach { add(SacPhaseSpec(phase.name, sub.name, it.name, pass)) }
                    }
                }
                add(SacPhaseSpec(phase.name, sub.name))
            }
            if (phase.subphases.isEmpty()) add(SacPhaseSpec(phase.name))
        }
    }

    /** The stage [delta] steps after (or before, when negative) [spec], or null past either end. */
    fun step(spec: SacPhaseSpec, delta: Int, maxPasses: Int): SacPhaseSpec? {
        val timeline = timeline(maxPasses)
        val normalised = when {
            spec.cyclePhase != null -> spec.copy(pass = (spec.pass ?: 1).coerceIn(1, maxPasses.coerceAtLeast(1)))
            else -> spec
        }
        var index = timeline.indexOf(normalised)
        if (index < 0 && spec.subphase == null) {
            index = timeline.indexOfLast { it.phase == spec.phase }
        }
        if (index < 0) return null
        return timeline.getOrNull(index + delta)
    }

    /**
     * The "major phase" of a stage for skipping: its phase, except that each optimisation cycle
     * (all passes and its end) is a major phase of its own.
     */
    private fun majorKey(spec: SacPhaseSpec): String =
        if (spec.cyclePhase != null || subphase(spec)?.isCycle == true) "${spec.phase}:${spec.subphase}" else spec.phase

    /**
     * The first stage of the major phase [delta] major phases after (or before) the one holding
     * [spec]. A phase interrupted by a cycle (opt before and after `cyc`) counts as two.
     */
    fun stepMajor(spec: SacPhaseSpec, delta: Int, maxPasses: Int): SacPhaseSpec? {
        val timeline = timeline(maxPasses)
        val start = step(spec, 0, maxPasses)?.let { timeline.indexOf(it) } ?: return null
        // First index of each run of stages with the same major key.
        val groupStarts = timeline.indices.filter { it == 0 || majorKey(timeline[it]) != majorKey(timeline[it - 1]) }
        val group = groupStarts.indexOfLast { it <= start }
        return groupStarts.getOrNull(group + delta)?.let { timeline[it] }
    }

    companion object {
        private val ENTRY = Regex("""^([ *]*)([A-Za-z_]\w*)\s*(?:\|\s*(\d+)\s*)?:\s*(.*?)\s*$""")

        /**
         * Parses the `BREAK OPTION SPECIFIERS` section of `sac2c -h break`:
         *
         * ```
         *     opt | 11 : Running SAC optimizations
         *       dfr      : Removing dead functions
         *       cyc      : Optimization cycle
         *         cf       : Applying constant folding (fun based)
         * ```
         */
        fun parse(helpOutput: String): SacPhaseList {
            val lines = helpOutput.lines()
            val start = lines.indexOfFirst { it.contains("BREAK OPTION SPECIFIERS") }
            if (start < 0) return SacPhaseList(emptyList())

            data class MutableSub(val name: String, val description: String, val indent: Int, val cycle: MutableList<CyclePhase> = mutableListOf())
            data class MutablePhase(val name: String, val number: Int?, val description: String, val subs: MutableList<MutableSub> = mutableListOf())

            val result = mutableListOf<MutablePhase>()
            for (line in lines.drop(start + 1)) {
                val match = ENTRY.find(line) ?: continue
                val indent = match.groupValues[1].length
                val name = match.groupValues[2]
                val number = match.groupValues[3].toIntOrNull()
                val description = match.groupValues[4]
                if (number != null) {
                    result += MutablePhase(name, number, description)
                    continue
                }
                val phase = result.lastOrNull() ?: continue
                val subIndent = phase.subs.firstOrNull()?.indent
                val current = phase.subs.lastOrNull()
                if (subIndent != null && indent > subIndent && current != null) {
                    current.cycle += CyclePhase(name, description)
                } else {
                    phase.subs += MutableSub(name, description, indent)
                }
            }
            return SacPhaseList(
                result.map { phase ->
                    Phase(phase.name, phase.number, phase.description, phase.subs.map { Subphase(it.name, it.description, it.cycle.toList()) })
                },
            )
        }
    }
}

/** Finds functions in SaC sources and in sac2c's printed programs, to keep the view on one function. */
object SacFunctions {
    private val NAME_BEFORE_PAREN = Regex("""(?:[A-Za-z_]\w*::)?([A-Za-z_]\w*|[-+*/%<>=!&|^~]+)\s*\(""")
    private val KEYWORDS = setOf("if", "while", "for", "do", "with", "return", "switch")

    /** A top-level function definition: its name and the range from its header to its closing brace. */
    data class FunctionRange(val name: String, val start: Int, val end: Int)

    /**
     * Name of the top-level function whose header or body contains [offset] in SaC [text], or
     * null outside functions. Comments, strings and characters are skipped when matching braces.
     */
    fun enclosingFunction(text: String, offset: Int): String? =
        functionRanges(text).lastOrNull { offset in it.start..it.end }?.name

    /** Names of the functions defined in SaC [text], in order, each once. */
    fun definedFunctions(text: String): List<String> = functionRanges(text).map { it.name }.distinct()

    /** Top-level function definitions in [text]; an unfinished one at the end runs to the end of the text. */
    fun functionRanges(text: String): List<FunctionRange> {
        val result = mutableListOf<FunctionRange>()
        var depth = 0
        var headerStart = 0
        var functionStart = -1
        var functionName: String? = null
        var i = 0
        val n = text.length
        while (i < n) {
            val c = text[i]
            when {
                c == '/' && i + 1 < n && text[i + 1] == '/' -> {
                    i = text.indexOf('\n', i).let { if (it < 0) n else it }
                    continue
                }
                c == '/' && i + 1 < n && text[i + 1] == '*' -> {
                    i = text.indexOf("*/", i + 2).let { if (it < 0) n else it + 2 }
                    continue
                }
                c == '"' || c == '\'' -> {
                    var j = i + 1
                    while (j < n && text[j] != c && text[j] != '\n') j += if (text[j] == '\\') 2 else 1
                    i = j + 1
                    continue
                }
                c == '#' && depth == 0 && (i == 0 || text[i - 1] == '\n') -> {
                    i = text.indexOf('\n', i).let { if (it < 0) n else it }
                    headerStart = i
                    continue
                }
                c == '{' -> {
                    if (depth == 0) {
                        functionName = headerName(stripComments(text.substring(headerStart, i)))
                        functionStart = headerStart
                    }
                    depth++
                }
                c == '}' -> {
                    depth = (depth - 1).coerceAtLeast(0)
                    if (depth == 0) {
                        functionName?.let { result += FunctionRange(it, functionStart, i) }
                        functionName = null
                        headerStart = i + 1
                    }
                }
                c == ';' && depth == 0 -> headerStart = i + 1
            }
            i++
        }
        // An unfinished function at the end of the file.
        if (depth > 0) functionName?.let { result += FunctionRange(it, functionStart, Int.MAX_VALUE) }
        return result
    }

    private fun stripComments(header: String): String =
        header.replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), " ").replace(Regex("""//[^\n]*"""), " ")

    private fun headerName(header: String): String? =
        NAME_BEFORE_PAREN.findAll(header).map { it.groupValues[1] }.firstOrNull { it !in KEYWORDS }

    /** `* Mod::name(...) [ body ]` lines that sac2c prints above every function. */
    private val PRINTED_HEADER = Regex("""(?m)^ \* (?:([\w]+)::)?(\S+?)\(\.\.\.\) \[ (\w+) \]""")

    /**
     * Offset in sac2c's printed [program] where function [name] starts (its header comment),
     * preferring the body over wrappers and the program's own namespace (`_MAIN`) over others.
     */
    fun printedFunctionOffset(program: String, name: String): Int? {
        val matches = PRINTED_HEADER.findAll(program).filter { it.groupValues[2] == name }.toList()
        val best = matches.sortedWith(
            compareBy(
                { if (it.groupValues[3] == "body") 0 else 1 },
                { if (it.groupValues[1].isEmpty() || it.groupValues[1] == "_MAIN") 0 else 1 },
            ),
        ).firstOrNull() ?: return null
        // Start at the `/*****` line above the header.
        val lineStart = program.lastIndexOf('\n', best.range.first - 1).coerceAtLeast(0)
        val previousLine = program.lastIndexOf('\n', lineStart - 1) + 1
        return if (program.startsWith("/*", previousLine)) previousLine else best.range.first
    }

    /** The function whose printed header precedes [offset] in sac2c's printed [program]. */
    fun printedFunctionAt(program: String, offset: Int): String? {
        // The caret may be on the `/*****` line just above a header.
        val lineStart = program.lastIndexOf('\n', (offset - 1).coerceAtLeast(0)).let { if (offset == 0 || it < 0) 0 else it + 1 }
        val nextLineEnd = program.indexOf('\n', program.indexOf('\n', offset).let { if (it < 0) program.length else it + 1 })
        val limit = if (program.startsWith("/*", lineStart)) (if (nextLineEnd < 0) program.length else nextLineEnd) else offset
        return PRINTED_HEADER.findAll(program).lastOrNull { it.range.first <= limit }?.groupValues?.get(2)
    }
}
