package org.sacbase.demo

import com.intellij.codeInsight.CodeInsightSettings
import com.intellij.codeInsight.lookup.Lookup
import com.intellij.codeInsight.lookup.LookupManager
import com.intellij.codeInsight.lookup.impl.LookupImpl
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.ui.DialogWrapper
import java.awt.Window
import javax.swing.JDialog
import com.intellij.openapi.command.CommandProcessor
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.actionSystem.EditorActionManager
import com.intellij.openapi.editor.actionSystem.TypedAction
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.ex.EditorSettingsExternalizable
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.WindowManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.awt.Frame
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JFrame

private val LOG = logger<DemoActivity>()

/** The EDT in any modality, so the script also runs while a first-start dialog is open. */
private val ANY_EDT get() = Dispatchers.EDT + ModalityState.any().asContextElement()

/** Closes promotion popups and balloons (the MCP server offer, notifications). */
private fun closePopups(frame: JFrame) {
    com.intellij.openapi.ui.popup.JBPopupFactory.getInstance().getChildPopups(frame.rootPane).forEach { it.cancel() }
    com.intellij.notification.NotificationsManager.getNotificationsManager()
        .getNotificationsOfType(com.intellij.notification.Notification::class.java, null).forEach { it.expire() }
}

/** Closes first-start dialogs (toolchains and the like) that would cover the editor. */
private fun closeDialogs() {
    for (window in Window.getWindows()) {
        if (window is JDialog && window.isShowing) {
            val wrapper = DialogWrapper.findInstance(window.rootPane)
            if (wrapper != null) wrapper.close(DialogWrapper.CANCEL_EXIT_CODE) else window.dispose()
        }
    }
}

/**
 * Hides the Air plugin's "New Session" main-toolbar button (listing the plugin as disabled
 * does not remove it) by swapping its actions for hidden ones.
 */
private fun hideAgentToolbar() {
    val actions = com.intellij.openapi.actionSystem.ActionManager.getInstance()
    for (id in listOf("AgentThreads.MainToolbar.NewThread", "AgentThreads.MainToolbar.InstallAgent", "AgentThreads.MainToolbar.Activity")) {
        if (actions.getAction(id) == null) continue
        actions.replaceAction(id, object : com.intellij.openapi.actionSystem.AnAction() {
            override fun getActionUpdateThread() = com.intellij.openapi.actionSystem.ActionUpdateThread.BGT
            override fun update(e: com.intellij.openapi.actionSystem.AnActionEvent) { e.presentation.isEnabledAndVisible = false }
            override fun actionPerformed(e: com.intellij.openapi.actionSystem.AnActionEvent) = Unit
        })
    }
}

/** Runs the scripted demo when the IDE was started with -Dsac.demo.out=<frames folder>. */
class DemoActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        val out = System.getProperty("sac.demo.out") ?: return
        val fileName = System.getProperty("sac.demo.file") ?: "hello.sac"
        val outDir = Path.of(out)
        hideAgentToolbar()
        Files.createDirectories(outDir)
        try {
            DemoScript(project, outDir).run(fileName)
            Files.writeString(outDir.resolve("done.txt"), "ok")
        } catch (e: Throwable) {
            LOG.error("SaC demo failed", e)
            Files.writeString(outDir.resolve("done.txt"), "failed: ${e.stackTraceToString()}")
        }
        if (System.getProperty("sac.demo.exit") != "false") {
            withContext(ANY_EDT) { ApplicationManager.getApplication().exit(true, true, false) }
        }
    }
}

private class DemoScript(private val project: Project, private val out: Path) {
    private lateinit var editor: Editor

    private val charDelay = System.getProperty("sac.demo.charDelay")?.toLong() ?: 55L

    suspend fun run(fileName: String) {
        DumbService.getInstance(project).waitForSmartMode()
        val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(Path.of(project.basePath!!, fileName))
            ?: error("$fileName not found in the project")
        val frame = withContext(ANY_EDT) {
            EditorSettingsExternalizable.getInstance().isBlinkCaret = false
            // Brackets are typed out in full by the script.
            CodeInsightSettings.getInstance().AUTOINSERT_PAIR_BRACKET = false
            CodeInsightSettings.getInstance().AUTOINSERT_PAIR_QUOTE = false
            val tw = ToolWindowManager.getInstance(project)
            tw.toolWindowIds.forEach { tw.getToolWindow(it)?.hide() }
            val frame = WindowManager.getInstance().getFrame(project) as JFrame
            frame.extendedState = Frame.NORMAL
            frame.setBounds(80, 60, Integer.getInteger("sac.demo.width", 1000), Integer.getInteger("sac.demo.height", 680))
            editor = FileEditorManager.getInstance(project).openTextEditor(
                com.intellij.openapi.fileEditor.OpenFileDescriptor(project, file, 0), true,
            )!!
            frame
        }
        // Let the language server start and the window settle; close what CLion opens on first start.
        repeat(Integer.getInteger("sac.demo.warmup", 12000) / 500) {
            withContext(ANY_EDT) {
                closeDialogs()
                val editors = FileEditorManager.getInstance(project)
                editors.openFiles.filter { it != file }.forEach(editors::closeFile)
                closePopups(frame)
            }
            delay(500)
        }
        // Reopen the file: a tab opened before the TextMate bundle loaded stays plain text, and then
        // live templates and highlighting are missing.
        withContext(Dispatchers.EDT) {
            val editors = FileEditorManager.getInstance(project)
            editors.closeFile(file)
            editor = editors.openTextEditor(com.intellij.openapi.fileEditor.OpenFileDescriptor(project, file, 0), true)!!
            // A completion list closes as soon as its editor loses focus, so bring the IDE to the front.
            com.intellij.ui.AppIcon.getInstance().requestFocus(frame)
            frame.toFront()
            com.intellij.openapi.wm.IdeFocusManager.getInstance(project).requestFocus(editor.contentComponent, true)
        }
        delay(2000)

        System.getProperty("sac.demo.scene")?.let { scene ->
            Screenshots(project, editor, file, frame, out).take(scene)
            return
        }

        val recorder = FrameRecorder(frame, out, System.getProperty("sac.demo.scale")?.toDouble() ?: 1.0)
        coroutineScope {
            val recording = launch(ANY_EDT) {
                while (isActive) {
                    closeDialogs()
                    // Keep the red "IDE error occurred" balloon out of the recording.
                    com.intellij.diagnostic.MessagePool.getInstance().clearErrors()
                    recorder.capture()
                    delay(60)
                }
            }
            script()
            recording.cancel()
        }
        recorder.finish(holdLastMs = 2500)
    }

    // ---------------------------------------------------------------- the scene

    private suspend fun script() {
        pause(800)
        // 1. A whole program from the sac_main live template.
        type("sac_m")
        choose("sac_main")
        pause(1200)

        // 2. A function above main, on the blank line under the imports.
        // Two Enters first, so the function is typed with a blank line above and below it.
        edt { moveToStartOfLineAfter("use Array") }
        pause(300)
        newline("")
        newline("")
        edt { editor.caretModel.moveToOffset(editor.document.getLineEndOffset(editor.document.getLineNumber(editor.caretModel.offset) - 1)) }
        type("int[.] squares(int[.] v)")
        newline("")
        type("{")
        newline("    ")
        type("return { [i] -> v[i] * v[i] };")
        newline("")
        type("}")
        pause(900)

        // 3. Array:: completion inside main.
        edt { moveToEndOfLineContaining("printf(") }
        pause(400)
        newline("    ")
        type("v = Array::io")
        choose("iota")
        type("(10);")
        newline("    ")
        type("print(squares(v));")
        pause(900)

        // 4. sac2c flags in the comment directly above main.
        edt { moveToEndOfLineContaining("int main"); moveToStartOfLineAfter("int[.] squares", lines = 4) }
        pause(300)
        newline("")
        pause(300)
        type("// sac2c: -che")
        choose("-check")
        type(System.getProperty("sac.demo.check") ?: "sp")
        hideLookup()
        pause(1200)

        // 5. Run.
        edt {
            moveToEndOfLineContaining("int main")
            closePopups(WindowManager.getInstance().getFrame(project) as JFrame)
        }
        pause(500)
        edt {
            val action = ActionManager.getInstance().getAction("RunClass")
            ActionManager.getInstance().tryToExecute(action, null, editor.contentComponent, ActionPlaces.UNKNOWN, true)
        }
        // Keep the Project view closed (CLion opens it when the run creates .sac_build/).
        repeat(Integer.getInteger("sac.demo.runWait", 12000) / 100) {
            edt { ToolWindowManager.getInstance(project).getToolWindow("Project")?.takeIf { it.isVisible }?.hide() }
            delay(100)
        }
    }

    // ---------------------------------------------------------------- helpers

    private suspend fun <T> edt(block: () -> T): T = withContext(Dispatchers.EDT) { block() }

    private suspend fun pause(ms: Long) = delay(ms)

    private suspend fun type(text: String) {
        for (c in text) {
            edt {
                CommandProcessor.getInstance().executeCommand(project, {
                    TypedAction.getInstance().actionPerformed(editor, c, (editor as EditorEx).dataContext)
                }, "Typing", null)
            }
            delay(charDelay + (if (c == ' ') 30 else 0))
        }
    }

    /** Enter, then the line's indentation set to [indent] whatever the IDE inserted. */
    private suspend fun newline(indent: String) {
        hideLookup()
        edt {
            CommandProcessor.getInstance().executeCommand(project, {
                EditorActionManager.getInstance().getActionHandler("EditorEnter")
                    .execute(editor, editor.caretModel.currentCaret, (editor as EditorEx).dataContext)
            }, "Enter", null)
            val doc = editor.document
            val line = doc.getLineNumber(editor.caretModel.offset)
            val start = doc.getLineStartOffset(line)
            val end = doc.getLineEndOffset(line)
            val rest = doc.getText(com.intellij.openapi.util.TextRange(editor.caretModel.offset, end))
            WriteCommandAction.runWriteCommandAction(project) {
                doc.replaceString(start, end, indent + rest.trimStart())
            }
            editor.caretModel.moveToOffset(start + indent.length)
        }
        delay(charDelay * 2)
    }

    /** Waits for the completion list to offer [item], walks down to it and accepts it. */
    /** Waits for the completion list to offer [item], walks down to it and accepts it; false if it never came within [waitMs]. */
    private suspend fun choose(item: String, waitMs: Long = 15000): Boolean {
        val deadline = System.currentTimeMillis() + waitMs
        var lookup: LookupImpl? = null
        while (System.currentTimeMillis() < deadline) {
            val current = edt { LookupManager.getInstance(project).activeLookup as LookupImpl? }
            lookup = current
            if (current != null && edt { current.items.any { it.lookupString == item } }) break
            if (current == null && edt { textBeforeCaret().endsWith(item) }) {
                delay(500)
                return true
            }
            if (waitMs >= 15000 && lookup == null && System.currentTimeMillis() > deadline - 12000) {
                // No popup yet: ask for completion explicitly, as Ctrl+Space would.
                edt {
                    val action = ActionManager.getInstance().getAction("CodeCompletion")
                    ActionManager.getInstance().tryToExecute(action, null, editor.contentComponent, ActionPlaces.UNKNOWN, true)
                }
                delay(1500)
            }
            delay(100)
        }
        val found = lookup
        if (found == null || !edt { found.items.any { it.lookupString == item } }) {
            if (waitMs < 15000) { hideLookup(); return false }
        }
        val active = lookup ?: error("no completion list for $item")
        delay(700)
        repeat(20) {
            if (edt { active.currentItem?.lookupString } == item) return@repeat
            edt {
                EditorActionManager.getInstance().getActionHandler("EditorDown")
                    .execute(editor, editor.caretModel.currentCaret, (editor as EditorEx).dataContext)
            }
            delay(250)
        }
        check(edt { active.currentItem?.lookupString } == item) { "could not select $item; items: ${edt { active.items.map { it.lookupString } }}" }
        delay(400)
        edt {
            CommandProcessor.getInstance().executeCommand(project, { active.finishLookup(Lookup.NORMAL_SELECT_CHAR) }, "Complete", null)
        }
        delay(500)
        return true
    }

    private suspend fun hideLookup() = edt { LookupManager.getInstance(project).hideActiveLookup() }

    private fun textBeforeCaret(): String = editor.document.immutableCharSequence.subSequence(0, editor.caretModel.offset).toString()

    /** Caret to the start of the line [lines] below the first line containing [text]. */
    private fun moveToStartOfLineAfter(text: String, lines: Int = 1) {
        val doc = editor.document
        val offset = doc.text.indexOf(text)
        check(offset >= 0) { "$text not in the file" }
        editor.caretModel.moveToOffset(doc.getLineStartOffset(doc.getLineNumber(offset) + lines))
    }

    private fun moveToEndOfLineContaining(text: String) {
        val doc = editor.document
        val offset = doc.text.indexOf(text)
        check(offset >= 0) { "$text not in the file" }
        editor.caretModel.moveToOffset(doc.getLineEndOffset(doc.getLineNumber(offset)))
    }
}
