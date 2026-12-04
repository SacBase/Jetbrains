package org.sacbase.jetbrains.run

import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.codeInsight.daemon.LineMarkerProvider
import com.intellij.execution.Executor
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import org.sacbase.jetbrains.SacPlugin
import org.sacbase.jetbrains.actions.CompileSacFileAction
import org.sacbase.jetbrains.compiler.SourceFlags

/**
 * Run and Build buttons in the gutter next to `main` in .sac files: Run runs the file's SaC run
 * configuration (creating a temporary one if there is none), right-click also offers Debug and
 * Build; the hammer builds without running. All use the file's `// sac2c: …` flags (see [SourceFlags]).
 *
 * Module and class files never run, so they only get a hammer next to the `module` or `class`
 * keyword. It compiles the library like Tools | SaC | Compile File, without a run configuration.
 *
 * .sac files are TextMate files whose PSI is a single leaf holding the whole text, so the marker
 * is attached to that leaf with the text range of the `main` name or the `module` / `class` keyword.
 */
class SacMainLineMarkerProvider : LineMarkerProvider {

    override fun getLineMarkerInfo(element: PsiElement): LineMarkerInfo<*>? {
        if (element.firstChild != null) {
            return null
        }
        val file = element.containingFile?.virtualFile ?: return null
        if (!SacPlugin.isSacFile(file) || SacPlugin.isPhaseOutput(file)) {
            return null
        }

        val lines = element.text.lines()
        val mainLine = SourceFlags.mainLine(lines)
        if (mainLine != null) {
            return MainLineMarkerInfo(element, rangeOf(element, lines, mainLine, MAIN_NAME), file)
        }
        val moduleLine = SourceFlags.moduleLine(lines) ?: return null
        return ModuleBuildLineMarkerInfo(element, rangeOf(element, lines, moduleLine, MODULE_KEYWORD), file)
    }

    /** Text range of the first match of [word] on line [line] of [element]. */
    private fun rangeOf(element: PsiElement, lines: List<String>, line: Int, word: Regex): TextRange {
        val lineStart = lines.take(line).sumOf { it.length + 1 }
        val match = word.find(lines[line])!!.range
        return TextRange(lineStart + match.first, lineStart + match.last + 1).shiftRight(element.textRange.startOffset)
    }

    /** A second marker on the same line: the hammer, which builds without running. */
    override fun collectSlowLineMarkers(elements: MutableList<out PsiElement>, result: MutableCollection<in LineMarkerInfo<*>>) {
        for (element in elements) {
            val run = getLineMarkerInfo(element) as? MainLineMarkerInfo ?: continue
            result.add(BuildLineMarkerInfo(element, TextRange(run.startOffset, run.endOffset), run.file))
        }
    }

    private class BuildLineMarkerInfo(element: PsiElement, range: TextRange, private val file: VirtualFile) :
        LineMarkerInfo<PsiElement>(
            element,
            range,
            AllIcons.Actions.Compile,
            { "Build ${file.name}" },
            { _, elt -> elt.project.let { SacBuild.build(it, SacRunConfigurationProducer.settingsFor(it, file).configuration as SacRunConfiguration) } },
            GutterIconRenderer.Alignment.LEFT,
            { "Build ${file.name}" },
        )

    /** The hammer next to `module` / `class`: compiles the library in the source file's directory. */
    private class ModuleBuildLineMarkerInfo(element: PsiElement, range: TextRange, private val file: VirtualFile) :
        LineMarkerInfo<PsiElement>(
            element,
            range,
            AllIcons.Actions.Compile,
            { "Build ${file.name}" },
            { _, elt ->
                FileDocumentManager.getInstance().saveAllDocuments()
                val compile = ActionManager.getInstance().getAction(COMPILE_ACTION_ID) as CompileSacFileAction
                compile.launch(elt.project, file)
            },
            GutterIconRenderer.Alignment.CENTER,
            { "Build ${file.name}" },
        )

    private class MainLineMarkerInfo(element: PsiElement, range: TextRange, val file: VirtualFile) :
        LineMarkerInfo<PsiElement>(
            element,
            range,
            AllIcons.RunConfigurations.TestState.Run,
            { "Run ${file.name}" },
            null,
            GutterIconRenderer.Alignment.CENTER,
            { "Run ${file.name}" },
        ) {

        override fun createGutterRenderer(): GutterIconRenderer = object : LineMarkerGutterIconRenderer<PsiElement>(this) {
            override fun getClickAction(): AnAction = ConfigurationAction(DefaultRunExecutor.getRunExecutorInstance())
            override fun getPopupMenuActions(): ActionGroup = DefaultActionGroup(
                ConfigurationAction(DefaultRunExecutor.getRunExecutorInstance()),
                ConfigurationAction(DefaultDebugExecutor.getDebugExecutorInstance()),
                object : DumbAwareAction("Build ${file.name}", "Compile without running", AllIcons.Actions.Compile) {
                    override fun actionPerformed(e: AnActionEvent) {
                        val project = e.project ?: return
                        SacBuild.build(project, SacRunConfigurationProducer.settingsFor(project, file).configuration as SacRunConfiguration)
                    }
                },
            )
            override fun isNavigateAction(): Boolean = true
        }

        /** Runs or debugs this file's SaC run configuration. */
        private inner class ConfigurationAction(private val executor: Executor) :
            DumbAwareAction("${executor.actionName} ${file.name}", null, executor.icon) {
            override fun actionPerformed(e: AnActionEvent) {
                val project = e.project ?: return
                FileDocumentManager.getInstance().saveAllDocuments()
                SacRunConfigurationProducer.launch(project, file, executor)
            }
        }

    }

    companion object {
        private val MAIN_NAME = Regex("""\bmain\b""")
        private val MODULE_KEYWORD = Regex("""\b(?:module|class)\b""")

        const val RUN_ACTION_ID = "org.sacbase.sac.RunFile"
        const val COMPILE_ACTION_ID = "org.sacbase.sac.CompileFile"
    }
}
