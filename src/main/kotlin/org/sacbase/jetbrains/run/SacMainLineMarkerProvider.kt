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
import org.sacbase.jetbrains.actions.SacFileAction
import org.sacbase.jetbrains.compiler.SourceFlags

/**
 * Run button in the gutter next to `main` in .sac files: click runs the file's SaC run
 * configuration (creating a temporary one if there is none), right-click also offers Debug and
 * Compile. All use the file's `// sac2c: …` flags (see [SourceFlags]).
 *
 * .sac files are TextMate files whose PSI is a single leaf holding the whole text, so the marker
 * is attached to that leaf with the text range of the `main` name.
 */
class SacMainLineMarkerProvider : LineMarkerProvider {

    override fun getLineMarkerInfo(element: PsiElement): LineMarkerInfo<*>? {
        if (element.firstChild != null) {
            return null
        }
        val file = element.containingFile?.virtualFile ?: return null
        if (!SacPlugin.isSacFile(file)) {
            return null
        }

        val text = element.text
        val lines = text.lines()
        val mainLine = SourceFlags.mainLine(lines) ?: return null
        val lineStart = lines.take(mainLine).sumOf { it.length + 1 }
        val nameStart = lineStart + Regex("""\bmain\b""").find(lines[mainLine])!!.range.first
        val range = TextRange(nameStart, nameStart + "main".length).shiftRight(element.textRange.startOffset)

        return MainLineMarkerInfo(element, range, file)
    }

    private class MainLineMarkerInfo(element: PsiElement, range: TextRange, private val file: VirtualFile) :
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
                FileAction("Compile ${file.name}", COMPILE_ACTION_ID),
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

        /** Runs the Compile action for this marker's file, independent of the editor selection. */
        private inner class FileAction(text: String, private val actionId: String) :
            DumbAwareAction(text, null, ActionManager.getInstance().getAction(actionId)?.templatePresentation?.icon) {
            override fun actionPerformed(e: AnActionEvent) {
                val project = e.project ?: return
                val action = ActionManager.getInstance().getAction(actionId) as? SacFileAction ?: return
                FileDocumentManager.getInstance().saveAllDocuments()
                action.launch(project, file)
            }
        }
    }

    companion object {
        const val RUN_ACTION_ID = "org.sacbase.sac.RunFile"
        const val COMPILE_ACTION_ID = "org.sacbase.sac.CompileFile"
    }
}
