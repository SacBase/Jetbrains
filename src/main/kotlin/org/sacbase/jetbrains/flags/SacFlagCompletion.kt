package org.sacbase.jetbrains.flags

import com.intellij.codeInsight.AutoPopupController
import com.intellij.codeInsight.completion.CompletionContributor
import com.intellij.codeInsight.completion.CompletionParameters
import com.intellij.codeInsight.completion.CompletionResultSet
import com.intellij.codeInsight.completion.InsertHandler
import com.intellij.codeInsight.completion.InsertionContext
import com.intellij.codeInsight.completion.PrioritizedLookupElement
import com.intellij.codeInsight.editorActions.TypedHandlerDelegate
import com.intellij.codeInsight.lookup.CharFilter
import com.intellij.codeInsight.lookup.Lookup
import com.intellij.codeInsight.lookup.LookupElement
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.icons.AllIcons
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiFile
import org.sacbase.jetbrains.SacPlugin
import org.sacbase.jetbrains.compiler.SourceFlags
import org.sacbase.jetbrains.phases.SacFunctions
import org.sacbase.jetbrains.phases.SacPhaseRunner
import java.io.File

/**
 * Where the caret is in a line of sac2c flags (`// sac2c: -check tc -b`).
 *
 * @property token the flag or value being typed, from the last space to the caret.
 * @property previous the word before it, e.g. `-check` when a value of `-check` is typed.
 * @property otherFlags the file's sac2c flags without [token], for phase lists that depend on them.
 */
data class SacFlagContext(val token: String, val previous: String?, val otherFlags: List<String>)

object SacFlagContexts {
    /** The flag context at [offset] in SaC [text], or null when [offset] is not in a line of sac2c flags. */
    fun at(text: CharSequence, offset: Int): SacFlagContext? {
        if (offset < 0 || offset > text.length) return null
        val lineStart = text.lastIndexOf('\n', offset - 1) + 1
        val lineEnd = text.indexOf('\n', offset).let { if (it < 0) text.length else it }
        if (!text.substring(lineStart, lineEnd).contains("//")) return null
        val string = text.toString()
        val lines = string.lines()
        val lineIndex = string.substring(0, lineStart).count { it == '\n' }
        val column = SourceFlags.flagsColumn(lines, lineIndex) ?: return null
        if (offset - lineStart < column) return null

        val typed = string.substring(lineStart + column, offset)
        val tokenStart = typed.indexOfLast { it.isWhitespace() } + 1
        val token = typed.substring(tokenStart)
        val previous = typed.substring(0, tokenStart).trim().split(Regex("""\s+""")).lastOrNull()?.takeIf { it.isNotEmpty() }
        // The token runs on after the caret up to the next space; leave all of it out.
        var tokenEnd = offset
        while (tokenEnd < lineEnd && !string[tokenEnd].isWhitespace()) tokenEnd++
        val without = string.substring(0, lineStart + column + tokenStart) + string.substring(tokenEnd)
        return SacFlagContext(token, previous, SourceFlags.parse(without))
    }
}

/** What a completion item shows in the documentation popup. */
data class SacFlagDoc(val title: String, val section: String?, val body: String)

/**
 * Completion of sac2c flags and their values in `// sac2c: …` comments: flag names from
 * `sac2c -h all` (with their help section and description), and values where sac2c lists them:
 * phases for `-b`, the file's functions for `-printfun`, letters for `-check`, choices,
 * optimisation names, targets and folders.
 */
class SacFlagCompletionContributor : CompletionContributor() {

    override fun fillCompletionVariants(parameters: CompletionParameters, result: CompletionResultSet) {
        val file = parameters.originalFile.virtualFile ?: return
        if (!file.extension.equals(SacPlugin.SAC_EXTENSION, ignoreCase = true) || !file.isInLocalFileSystem) return
        val document = parameters.editor.document
        val context = SacFlagContexts.at(document.charsSequence, parameters.offset) ?: return
        val items = try {
            SacFlagItems(File(file.path), document.charsSequence.toString(), context).items(isAutoPopup = parameters.invocationCount == 0)
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: Exception) {
            LOG.info("sac2c flag completion failed", e)
            emptyList()
        }
        val matching = result.withPrefixMatcher(context.token)
        // `-b` and `-no…` add values written onto the flag, and mask letters depend on the token: ask again as it grows.
        matching.restartCompletionOnAnyPrefixChange()
        matching.addAllElements(items)
        // Words of the file and other completions make no sense between flags.
        result.stopHere()
    }

    companion object {
        private val LOG = logger<SacFlagCompletionContributor>()
    }
}

/** Builds the completion items for one [context]. */
class SacFlagItems(private val source: File, private val text: String, private val context: SacFlagContext) {

    private val indicator get() = ProgressManager.getInstance().progressIndicator

    fun items(isAutoPopup: Boolean): List<LookupElement> {
        val options = Sac2cHelp.options(source, indicator)
        val token = context.token
        val previous = context.previous?.let { options.option(it) }
        if (previous != null && previous.takesArgument && !token.startsWith("-")) {
            return values(previous, options, joinedTo = null)
        }
        if (!token.startsWith("-") && (token.isNotEmpty() || isAutoPopup)) return emptyList()

        val result = mutableListOf<LookupElement>()
        val shown = options.options.filter { it.name !in Sac2cOptions.NOT_FOR_SOURCES }
        shown.forEachIndexed { index, option -> result += prioritized(flagItem(option), shown.size - index) }
        // Values written onto their flag: `-bopt:cyc:cf`, `-nocf`.
        if (token.startsWith("-b")) options.option("-b")?.let { result += values(it, options, joinedTo = "-b") }
        for (flag in listOf("-no", "-do")) {
            if (token.length >= 3 && token.startsWith(flag)) options.option(flag)?.let { result += values(it, options, joinedTo = flag) }
        }
        return result
    }

    private fun flagItem(option: Sac2cOption): LookupElement {
        val argument = option.argument?.let { if (option.joined) it else " $it" }.orEmpty()
        val tail = argument + option.summary.takeIf { it.isNotEmpty() }?.let { "  " + shorten(it, 70) }.orEmpty()
        return LookupElementBuilder.create(SacFlagDoc(option.synopsis, option.section, option.description.joinToString("\n")), option.name)
            .withIcon(AllIcons.Nodes.Parameter)
            .withTailText(tail, true)
            .withTypeText(option.section.removeSuffix(" options").removeSuffix(" OPTIONS"), true)
            .withInsertHandler(if (option.takesArgument) ARGUMENT_FOLLOWS(option.joined) else null)
    }

    /** Values of [option]; with [joinedTo] they are written onto that flag (`-bopt:cyc`). */
    private fun values(option: Sac2cOption, options: Sac2cOptions, joinedTo: String?): List<LookupElement> {
        val prefix = joinedTo.orEmpty()
        val name = option.name
        val elements: List<LookupElement> = when (name) {
            "-b", "-printstart", "-printstop" -> phaseItems(prefix)
            "-printfun" -> SacFunctions.definedFunctions(text).map { valueItem(prefix + it, it, "function in this file", null, name) }
            "-target", "-t" -> Sac2cHelp.targets(source, indicator).map { valueItem(prefix + it, it, null, "target", name) }
            "-I", "-L", "-T", "-E", "-cppI" -> folderItems()
            "-no", "-do" -> {
                val verb = if (name == "-no") "Disable" else "Enable"
                listOf(valueItem(prefix + "opt", "opt", "$verb all optimisations", null, name)) +
                    options.optimisations.map { valueItem(prefix + it.value, it.value, it.description, null, name) }
            }
            else -> {
                val mask = option.maskLetters
                if (mask != null) maskItems(option, mask) else option.values.map { valueItem(prefix + it.value, it.value, it.description, null, name) }
            }
        }
        return elements.mapIndexed { index, element -> prioritized(element, elements.size - index) }
    }

    private fun phaseItems(prefix: String): List<LookupElement> {
        val list = SacPhaseRunner.phaseList(source, SacPhaseRunner.flags(context.otherFlags), indicator)
        return buildList {
            for (phase in list.phases) {
                val number = phase.number?.let { "phase $it" }
                add(valueItem(prefix + phase.name, phase.name, phase.description, number, "-b", bold = true))
                for (sub in phase.subphases) {
                    val spec = "${phase.name}:${sub.name}"
                    add(valueItem(prefix + spec, spec, sub.description, if (sub.isCycle) "cycle" else null, "-b"))
                    for (cycle in sub.cyclePhases) {
                        val cycleSpec = "$spec:${cycle.name}"
                        add(valueItem(prefix + cycleSpec, cycleSpec, cycle.description, "add :n for pass n", "-b"))
                    }
                }
            }
        }
    }

    /** Letters of a flag mask such as `-check sp` that the token does not have yet. */
    private fun maskItems(option: Sac2cOption, letters: String): List<LookupElement> {
        val token = context.token
        return letters.filter { it !in token }.map { letter ->
            val description = option.values.firstOrNull { it.value == letter.toString() }?.description
            LookupElementBuilder.create(SacFlagDoc("${option.name} $letter", option.section, description.orEmpty()), token + letter)
                .withPresentableText(letter.toString())
                .withTailText(description?.let { "  " + shorten(it, 80) }, true)
                .withTypeText(option.name, true)
                .withInsertHandler(REOPEN)
        }
    }

    /** Sub-folders of the folder typed so far, relative to the source file's folder. */
    private fun folderItems(): List<LookupElement> {
        val token = context.token
        val folderPart = token.substring(0, token.lastIndexOf('/') + 1)
        val base = when {
            folderPart.startsWith("/") -> File(folderPart)
            folderPart == "~/" || folderPart.startsWith("~/") -> File(System.getProperty("user.home"), folderPart.removePrefix("~/"))
            else -> File(source.parentFile, folderPart)
        }
        val showHidden = token.substring(folderPart.length).startsWith(".")
        val folders = base.listFiles { file -> file.isDirectory && (showHidden || !file.name.startsWith(".")) }.orEmpty().sortedBy { it.name }
        return folders.map { folder ->
            LookupElementBuilder.create(SacFlagDoc(folder.path, null, ""), folderPart + folder.name + "/")
                .withPresentableText(folder.name + "/")
                .withIcon(AllIcons.Nodes.Folder)
                .withInsertHandler(REOPEN)
        }
    }

    private fun valueItem(lookup: String, shown: String, description: String?, type: String?, flag: String, bold: Boolean = false): LookupElement =
        LookupElementBuilder.create(SacFlagDoc("$flag $shown", null, description.orEmpty()), lookup)
            .withPresentableText(shown)
            .withBoldness(bold)
            .withTailText(description?.takeIf { it.isNotEmpty() }?.let { "  " + shorten(it, 80) }, true)
            .withTypeText(type, true)

    private fun prioritized(element: LookupElement, priority: Int): LookupElement = PrioritizedLookupElement.withPriority(element, priority.toDouble())

    private fun shorten(text: String, max: Int): String = if (text.length <= max) text else text.take(max - 1).trimEnd() + "…"

    private companion object {
        /** After a flag that takes an argument: a space (unless written onto the flag) and the values. */
        @Suppress("FunctionName")
        fun ARGUMENT_FOLLOWS(joined: Boolean) = InsertHandler<LookupElement> { context, _ ->
            if (!joined) {
                val document = context.document
                val offset = context.tailOffset
                if (offset >= document.textLength || document.charsSequence[offset] != ' ') document.insertString(offset, " ")
                context.editor.caretModel.moveToOffset(offset + 1)
            }
            reopen(context)
        }

        val REOPEN = InsertHandler<LookupElement> { context, _ -> reopen(context) }

        fun reopen(context: InsertionContext) {
            context.setLaterRunnable { AutoPopupController.getInstance(context.project).scheduleAutoPopup(context.editor) }
        }
    }
}

/** Keeps the lookup open while flag characters (`-`, `:`, `/`, …) are typed. */
class SacFlagCharFilter : CharFilter() {
    override fun acceptChar(c: Char, prefixLength: Int, lookup: Lookup): Result? {
        if (c !in FLAG_CHARACTERS && !c.isLetterOrDigit()) return null
        if (lookup.items.none { it.`object` is SacFlagDoc }) return null
        return Result.ADD_TO_PREFIX
    }

    private companion object {
        const val FLAG_CHARACTERS = "-_:/.~+*,="
    }
}

/** Opens completion while a flag or value is typed in a `// sac2c:` line, and after the space behind a flag. */
class SacFlagTypedHandler : TypedHandlerDelegate() {
    override fun checkAutoPopup(charTyped: Char, project: Project, editor: Editor, file: PsiFile): Result {
        if (charTyped != '-' && charTyped != ' ' && charTyped != ':' && charTyped != '/' && !charTyped.isLetterOrDigit()) return Result.CONTINUE
        if (file.virtualFile?.extension?.equals(SacPlugin.SAC_EXTENSION, ignoreCase = true) != true) return Result.CONTINUE
        val document = editor.document
        val offset = editor.caretModel.offset
        val line = document.getLineNumber(offset)
        val lineText = document.charsSequence.subSequence(document.getLineStartOffset(line), document.getLineEndOffset(line))
        if (!lineText.contains("//")) return Result.CONTINUE
        val text = StringBuilder(document.charsSequence).insert(offset, charTyped)
        val context = SacFlagContexts.at(text, offset + 1) ?: return Result.CONTINUE
        // After a space, only a flag that takes a value is worth a popup.
        if (charTyped == ' ' && context.previous?.startsWith("-") != true) return Result.CONTINUE
        AutoPopupController.getInstance(project).scheduleAutoPopup(editor)
        return Result.STOP
    }
}
