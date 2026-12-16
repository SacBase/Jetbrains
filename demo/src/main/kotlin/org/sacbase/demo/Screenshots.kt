package org.sacbase.demo

import com.intellij.codeInsight.CodeInsightSettings
import com.intellij.codeInsight.lookup.LookupManager
import com.intellij.codeInsight.lookup.impl.LookupImpl
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.application.EDT
import com.intellij.openapi.command.CommandProcessor
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.actionSystem.EditorActionManager
import com.intellij.openapi.editor.actionSystem.TypedAction
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.sacbase.jetbrains.phases.SacPhaseSpec
import org.sacbase.jetbrains.phases.SacPhaseViewer
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JFrame

/** Still screenshots for the Marketplace Media section, one per -Dsac.demo.scene. */
internal class Screenshots(
    private val project: Project,
    private var editor: Editor,
    private val file: VirtualFile,
    private val frame: JFrame,
    private val out: Path,
) {
    private val program = """
        use StdIO : all;
        use Array : all;

        /* Squares every element of v. */
        int[.] squares(int[.] v)
        {
            return { [i] -> v[i] * v[i] };
        }

        // sac2c: -check tc
        int main ()
        {
            v = iota(10);
            print(squares(v));
            return sum(squares(v));
        }

    """.trimIndent()

    suspend fun take(scene: String) {
        when (scene) {
            "hover" -> {
                setText(program)
                delay(6000)
                caretAt("squares(v));\n    return")
                runAction("QuickJavaDoc")
                delay(5000)
            }
            "errors" -> {
                setText(program.replace("return sum(squares(v));", "return sum(squares(v)) + 1.5;"))
                save()
                // The language server checks on save; give sac2c time.
                delay(15000)
                caretAt(" sum(squares(v)) +")
                runAction("ShowErrorDescription")
                delay(3000)
            }
            "flags" -> {
                setText(program.replace("// sac2c: -check tc\n", "// sac2c: \n"))
                delay(5000)
                // The flag's help popup would sit past the window's right edge.
                CodeInsightSettings.getInstance().AUTO_POPUP_JAVADOC_INFO = false
                edt {
                    val offset = editor.document.text.indexOf("// sac2c: ") + "// sac2c: ".length
                    editor.caretModel.moveToOffset(offset)
                }
                type("-che")
                // Wait for the list, then select -check so its help opens beside it.
                fun isCheck(s: String?) = s == "-check" || s == "check"
                repeat(100) { attempt ->
                    if (attempt == 20 || attempt == 60) runAction("CodeCompletion")
                    val lookup = edt { LookupManager.getInstance(project).activeLookup as LookupImpl? }
                    if (lookup != null && edt { lookup.items.any { isCheck(it.lookupString) } }) {
                        repeat(10) {
                            if (isCheck(edt { lookup.currentItem?.lookupString })) return@repeat
                            edt {
                                EditorActionManager.getInstance().getActionHandler("EditorDown")
                                    .execute(editor, editor.caretModel.currentCaret, (editor as EditorEx).dataContext)
                            }
                            delay(200)
                        }
                        delay(2000)
                        // Flag completion logs a slow-operation error; keep its balloon out of the shot.
                        edt { com.intellij.diagnostic.MessagePool.getInstance().clearErrors() }
                        delay(1000)
                        shoot(scene)
                        return
                    }
                    delay(150)
                }
                error("no flag completion")
            }
            "phases" -> {
                setText(program)
                save()
                delay(3000)
                val spec = SacPhaseSpec.parse(System.getProperty("sac.demo.phase") ?: "opt") ?: error("bad phase")
                edt { SacPhaseViewer.show(project, file, spec, focusFunction = System.getProperty("sac.demo.focus") ?: "squares", saveFirst = false) }
                delay(20000)
            }
            else -> error("unknown scene $scene")
        }
        shoot(scene)
    }

    private suspend fun shoot(scene: String) {
        val recorder = FrameRecorder(frame, out.resolve(scene).also { Files.createDirectories(it) },
            System.getProperty("sac.demo.scale")?.toDouble() ?: 2.0)
        withContext(Dispatchers.EDT) { recorder.capture() }
        recorder.finish(0)
    }

    private suspend fun <T> edt(block: () -> T): T = withContext(Dispatchers.EDT) { block() }

    private suspend fun setText(text: String) = edt {
        WriteCommandAction.runWriteCommandAction(project) { editor.document.setText(text) }
        editor.caretModel.moveToOffset(0)
    }

    private suspend fun save() = edt { FileDocumentManager.getInstance().saveDocument(editor.document) }

    private suspend fun caretAt(text: String) = edt {
        val offset = editor.document.text.indexOf(text)
        check(offset >= 0) { "$text not in the file" }
        editor.caretModel.moveToOffset(offset + 1)
    }

    private suspend fun runAction(id: String) = edt {
        val action = ActionManager.getInstance().getAction(id)
        ActionManager.getInstance().tryToExecute(action, null, editor.contentComponent, ActionPlaces.UNKNOWN, true)
    }

    private suspend fun type(text: String) {
        for (c in text) {
            edt {
                CommandProcessor.getInstance().executeCommand(project, {
                    TypedAction.getInstance().actionPerformed(editor, c, (editor as EditorEx).dataContext)
                }, "Typing", null)
            }
            delay(80)
        }
    }
}
