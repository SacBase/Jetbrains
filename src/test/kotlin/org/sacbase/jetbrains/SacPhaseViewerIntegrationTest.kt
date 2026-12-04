package org.sacbase.jetbrains

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.impl.EditorTabTitleProvider
import com.intellij.openapi.keymap.KeymapManager
import com.intellij.openapi.ui.popup.PopupStep
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.UsefulTestCase
import com.intellij.testFramework.fixtures.CodeInsightTestFixture
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import com.intellij.testFramework.fixtures.impl.TempDirTestFixtureImpl
import org.jetbrains.plugins.textmate.TextMateService
import org.sacbase.jetbrains.phases.SacFunctions
import org.sacbase.jetbrains.phases.SacPhaseActions
import org.sacbase.jetbrains.phases.SacPhaseFile
import org.sacbase.jetbrains.phases.SacPhaseItem
import org.sacbase.jetbrains.phases.SacPhaseList
import org.sacbase.jetbrains.phases.SacPhaseRunner
import org.sacbase.jetbrains.phases.SacPhaseService
import org.sacbase.jetbrains.phases.SacPhaseSpec
import org.sacbase.jetbrains.phases.SacPhaseStep
import org.sacbase.jetbrains.phases.SacPhaseViewer
import org.sacbase.jetbrains.settings.SacSettings
import java.io.File

/**
 * The sac2c phase viewer in a headless IDE: the phase list from `sac2c -h break`, running a break,
 * the cache, the read-only tab with next / previous / save / refresh on save, the phase chooser and
 * the diff between two phases.
 */
class SacPhaseViewerIntegrationTest : UsefulTestCase() {

    private lateinit var fixture: CodeInsightTestFixture

    private val program = "typedef int number;\n\nint add(int a, int b)\n{\n    return _add_SxS_(a, b);\n}\n\n" +
        "int twice(int x)\n{\n    return add(x, x);\n}\n\n// sac2c: -noprelude -bpre\nint main()\n{\n    return twice(3);\n}\n"

    override fun setUp() {
        super.setUp()
        val projectBuilder = IdeaTestFixtureFactory.getFixtureFactory().createFixtureBuilder(name)
        fixture = IdeaTestFixtureFactory.getFixtureFactory().createCodeInsightFixture(projectBuilder.fixture, TempDirTestFixtureImpl())
        fixture.setUp()
        // The viewer does not need the language server.
        SacSettings.getInstance().state.languageServerEnabled = false
        SacPhaseRunner.clearCache()
        TextMateService.getInstance().reloadEnabledBundles()
        waitUntil("TextMate bundles to load", 30_000) {
            com.intellij.openapi.fileTypes.FileTypeManager.getInstance()
                .getFileTypeByFile(com.intellij.testFramework.LightVirtualFile("probe.sac")).name.equals("textmate", ignoreCase = true)
        }
    }

    override fun tearDown() {
        try {
            SacSettings.getInstance().state.languageServerEnabled = true
            FileEditorManager.getInstance(fixture.project).openFiles.forEach { FileEditorManager.getInstance(fixture.project).closeFile(it) }
            fixture.tearDown()
        } finally {
            super.tearDown()
        }
    }

    fun testBreakSpecifiers() {
        assertEquals(SacPhaseSpec("opt", "cyc", "cf", 2), SacPhaseSpec.parse("-bopt:cyc:cf:2"))
        assertEquals("-bopt:cyc:cf:2", SacPhaseSpec("opt", "cyc", "cf", 2).breakArgument)
        assertEquals("opt_cyc_cf_2", SacPhaseSpec.parse("opt:cyc:cf:2")!!.fileTag)
        assertEquals(SacPhaseSpec("tc"), SacPhaseSpec.parse("tc"))
        assertNull(SacPhaseSpec.parse("opt:cyc:cf:x"))
        assertNull(SacPhaseSpec.parse("opt:cyc:cf:2:3"))
        assertNull(SacPhaseSpec.parse(""))
    }

    fun testPhaseListParsesSac2cHelpInCompileOrder() {
        val source = File(fixture.addFileToProject("list.sac", program).virtualFile.path)
        val list = SacPhaseRunner.phaseList(source)
        val names = list.phases.map { it.name }
        println("sac2c phases: $names")
        for (expected in listOf("scp", "pre", "tc", "opt", "mem", "cg")) assertTrue("$expected in $names", expected in names)
        assertTrue(names.indexOf("scp") < names.indexOf("tc") && names.indexOf("tc") < names.indexOf("opt"))
        assertEquals(1, list.phases.first().number)

        val cyc = list.subphase(SacPhaseSpec("opt", "cyc"))!!
        assertTrue("cyc is an optimisation cycle", cyc.isCycle)
        assertTrue(cyc.cyclePhases.any { it.name == "cf" })
        assertFalse(list.subphase(SacPhaseSpec("opt", "dfr"))!!.isCycle)
        assertTrue(list.contains(SacPhaseSpec("opt", "cyc", "cf", 3)))
        assertFalse(list.contains(SacPhaseSpec("opt", "nosuch")))
        assertTrue(list.describe(SacPhaseSpec("opt", "cyc", "cf", 2)).contains("pass 2"))

        // Next / previous walk through cycle passes in order, then leave the cycle.
        val first = cyc.cyclePhases.first().name
        val last = cyc.cyclePhases.last().name
        val opt = list.phase(SacPhaseSpec("opt"))!!
        val beforeCycle = opt.subphases[opt.subphases.indexOf(cyc) - 1].name
        assertEquals(SacPhaseSpec("opt", "cyc", first, 1), list.step(SacPhaseSpec("opt", beforeCycle), +1, 3))
        assertEquals(SacPhaseSpec("opt", "cyc", first, 2), list.step(SacPhaseSpec("opt", "cyc", last, 1), +1, 3))
        assertEquals(SacPhaseSpec("opt", "cyc"), list.step(SacPhaseSpec("opt", "cyc", last, 3), +1, 3))
        assertEquals(SacPhaseSpec("opt", "cyc", last, 1), list.step(SacPhaseSpec("opt", "cyc", first, 2), -1, 3))
        assertNull(list.step(list.timeline(3).first(), -1, 3))

        // Major steps: to the first stage of the next phase; each cycle is a major phase of its own.
        val firstOf = { phase: String -> SacPhaseSpec(phase, list.phase(SacPhaseSpec(phase))!!.subphases.first().name) }
        assertEquals(firstOf("pre"), list.stepMajor(SacPhaseSpec("pretp", "ffc"), +1, 3))
        assertEquals(firstOf("pretp"), list.stepMajor(SacPhaseSpec("pre", "mose"), -1, 3))
        assertEquals("from opt into the cycle", SacPhaseSpec("opt", "cyc", first, 1), list.stepMajor(SacPhaseSpec("opt", "dfr"), +1, 3))
        assertEquals("over all passes of the cycle", "opt", list.stepMajor(SacPhaseSpec("opt", "cyc", "cf", 2), +1, 3)!!.phase)
        assertNotSame("cyc", list.stepMajor(SacPhaseSpec("opt", "cyc", "cf", 2), +1, 3)!!.subphase)
        assertEquals("back to the start of opt", firstOf("opt"), list.stepMajor(SacPhaseSpec("opt", "cyc", "cf", 2), -1, 3))
        assertEquals("tc as a whole steps like its last subphase", firstOf("exp"), list.stepMajor(SacPhaseSpec("tc"), +1, 3))
        assertNull(list.stepMajor(list.timeline(3).last(), +1, 3))
        assertNull(list.step(list.timeline(3).last(), +1, 3))
    }

    fun testPhaseListFollowsTheFilesFlags() {
        val plain = File(fixture.addFileToProject("plain.sac", "int main()\n{\n    return 0;\n}\n").virtualFile.path)
        val checked = File(fixture.addFileToProject("checked.sac", "// sac2c: -check s\nint main()\n{\n    return 0;\n}\n").virtualFile.path)
        assertFalse(SacPhaseRunner.phaseList(plain).contains(SacPhaseSpec("sim", "ivs")))
        assertTrue("-check s enables the stack trace phase", SacPhaseRunner.phaseList(checked).contains(SacPhaseSpec("sim", "ivs")))
    }

    fun testParserToleratesEnabledMarkers() {
        val help = "BREAK OPTION SPECIFIERS: (all, * indicates enabled phases)\n\n" +
            "  * scp | 1  : Loading SAC program\n      loc      : Locating source code\n" +
            "    opt | 11 : Running SAC optimizations\n    * dfr      : Removing dead functions\n" +
            "      cyc      : Optimization cycle\n      * cf       : Applying constant folding (fun based)\n" +
            "        vp       : Propagating variables (fun based)\n      lof      : Lifting\n"
        val list = SacPhaseList.parse(help)
        assertEquals(listOf("scp", "opt"), list.phases.map { it.name })
        assertEquals(listOf("dfr", "cyc", "lof"), list.phases[1].subphases.map { it.name })
        assertEquals(listOf("cf", "vp"), list.phases[1].subphases[1].cyclePhases.map { it.name })
    }

    fun testFunctionUnderCaretAndInPrintedProgram() {
        val offset = program.indexOf("add(x, x)")
        assertEquals("twice", SacFunctions.enclosingFunction(program, offset))
        assertEquals("add", SacFunctions.enclosingFunction(program, program.indexOf("_add_SxS_")))
        assertEquals("main", SacFunctions.enclosingFunction(program, program.indexOf("twice(3)")))
        assertNull("typedefs are not functions", SacFunctions.enclosingFunction(program, 3))
        val guarded = "int[n] f(int[n] a) | n > 0 /* { */\n{\n    return a;\n}\n"
        assertEquals("f", SacFunctions.enclosingFunction(guarded, guarded.indexOf("return")))

        val printed = "/****\n * _MAIN::twice(...) [ wrapper ]\n ****/\nint _MAIN::twice()\n{\n}\n" +
            "/****\n * _MAIN::twice(...) [ body ]\n ****/\nint _MAIN::twice( int x)\n{\n  return x;\n}\n"
        val at = SacFunctions.printedFunctionOffset(printed, "twice")!!
        assertTrue("body, not wrapper: ${printed.substring(at)}", printed.substring(at).startsWith("/****\n * _MAIN::twice(...) [ body ]"))
        assertEquals("twice", SacFunctions.printedFunctionAt(printed, printed.indexOf("return x")))
        assertEquals("on the line above the header", "twice", SacFunctions.printedFunctionAt(printed, 0))
    }

    fun testBreakRunsSac2cAndCachesPerSourceAndPhase() {
        val vfile = fixture.addFileToProject("cached.sac", program).virtualFile
        val source = File(vfile.path)
        val before = source.parentFile.list()!!.toSet()

        val tc = SacPhaseRunner.output(source, SacPhaseSpec("tc"))
        assertTrue(tc.message, tc.succeeded)
        assertNull(tc.message)
        assertTrue("printed program: ${tc.text.take(500)}", tc.text.contains("twice(...) [ body ]"))
        assertEquals("the -bpre in the file's flags is replaced", "sac2c -noprelude -btc cached.sac", tc.command)
        assertSame("second request comes from the cache", tc, SacPhaseRunner.output(source, SacPhaseSpec("tc")))
        assertNotSame("forced runs skip the cache", tc, SacPhaseRunner.output(source, SacPhaseSpec("tc"), force = true))

        val cycle = SacPhaseRunner.output(source, SacPhaseSpec("opt", "cyc", "cf", 2))
        assertTrue(cycle.message, cycle.succeeded)
        assertNotSame(tc.text, cycle.text)

        // Code generation prints nothing; sac2c's files stay out of the source folder.
        val cg = SacPhaseRunner.output(source, SacPhaseSpec("cg"))
        assertTrue(cg.succeeded)
        assertTrue(cg.displayText, cg.displayText.contains("printed no program"))
        assertEquals("nothing written next to the source", before, source.parentFile.list()!!.toSet())

        val bad = SacPhaseRunner.output(source, SacPhaseSpec("opt", "nosuch"))
        assertFalse(bad.succeeded)
        assertTrue(bad.displayText, bad.displayText.contains("Illegal"))

        source.writeText(program.replace("twice(3)", "twice(4)"))
        assertNull("a changed source misses the cache", SacPhaseRunner.cached(source, SacPhaseSpec("tc")))
        assertEquals(3, SacPhaseRunner.maxPasses(File(fixture.addFileToProject("cyc.sac", "// sac2c: -maxoptcyc 3\nint main()\n{\n    return 0;\n}\n").virtualFile.path)))
        assertEquals(10, SacPhaseRunner.maxPasses(source))
    }

    fun testPhaseTabFollowsCaretNavigatesSavesAndRefreshes() {
        val project = fixture.project
        fixture.configureByText("tab.sac", program)
        val source = fixture.file.virtualFile
        fixture.editor.caretModel.moveToOffset(fixture.editor.document.text.indexOf("add(x, x)"))
        val focus = SacPhaseViewer.functionAtCaret(fixture.editor)
        assertEquals("twice", focus)

        SacPhaseViewer.show(project, source, SacPhaseSpec("tc"), focusFunction = focus)
        val viewer = SacPhaseService.getInstance(project).openViewer(source)!!
        waitUntil("tc output") { viewer.spec == SacPhaseSpec("tc") && viewer.running == null }

        val editor = SacPhaseViewer.viewerEditor(project, viewer)!!
        assertTrue("read-only document", !editor.document.isWritable)
        assertTrue("viewer editor", (editor as EditorEx).isViewer)
        assertEquals("tab.sac @ tc", EditorTabTitleProvider.EP_NAME.extensionList.firstNotNullOf { it.getEditorTabTitle(project, viewer) })
        val caretLine = editor.document.getLineNumber(editor.caretModel.offset)
        val lineText = (caretLine..caretLine + 2).joinToString("\n") { editor.document.getText(com.intellij.openapi.util.TextRange(editor.document.getLineStartOffset(it), editor.document.getLineEndOffset(it))) }
        assertTrue("caret at twice's body: $lineText", lineText.contains("twice(...) [ body ]"))
        assertEquals(SacPhaseSpec("tc"), SacPhaseService.getInstance(project).lastPhase)
        assertFalse("phase output is not a source for the language server", org.sacbase.jetbrains.lsp.SacLspClientDescriptor(project).isSupportedFile(viewer))

        // Choosing a phase again from the source brings the tab back to the front.
        FileEditorManager.getInstance(project).openFile(source, true)
        assertEquals(source, FileEditorManager.getInstance(project).selectedFiles.first())
        SacPhaseViewer.show(project, source, SacPhaseSpec("tc"), focusFunction = focus)
        assertEquals(viewer, FileEditorManager.getInstance(project).selectedFiles.first())
        waitUntil("tc output again") { viewer.running == null }

        // Next / previous keep the caret on the same line and column instead of jumping to a function.
        val list = SacPhaseRunner.phaseList(File(source.path))
        val expected = list.step(SacPhaseSpec("tc"), +1, 10)!!
        // A line that is long in every phase: the twice header comment.
        val keptLine = editor.document.getLineNumber(SacFunctions.printedFunctionOffset(editor.document.text, "twice")!!) + 1
        editor.caretModel.moveToLogicalPosition(com.intellij.openapi.editor.LogicalPosition(keptLine, 2))
        SacPhaseViewer.navigate(project, viewer, +1)
        waitUntil("next phase") { viewer.spec == expected && viewer.running == null }
        assertEquals(com.intellij.openapi.editor.LogicalPosition(keptLine, 2), editor.caretModel.logicalPosition)
        SacPhaseViewer.navigate(project, viewer, -1)
        val previous = list.step(expected, -1, 10)!!
        waitUntil("previous phase") { viewer.spec == previous && viewer.running == null }
        assertEquals(com.intellij.openapi.editor.LogicalPosition(keptLine, 2), editor.caretModel.logicalPosition)

        // Regenerate still goes back to the function at the caret.
        val twiceOffset = SacFunctions.printedFunctionOffset(editor.document.text, "twice")!!
        editor.caretModel.moveToOffset(editor.document.text.indexOf("\n", twiceOffset + 80))
        SacPhaseViewer.show(project, source, previous, force = true)
        waitUntil("regenerate") { viewer.running == null }
        assertEquals(editor.document.getLineNumber(twiceOffset), editor.caretModel.logicalPosition.line)

        // Save as <name>.<phase>.sac next to the source.
        val saved = SacPhaseViewer.save(project, viewer)!!
        assertEquals("tab.${previous.fileTag}.sac", saved.name)
        assertEquals(source.parent, saved.parent)
        assertEquals(editor.document.text, String(saved.contentsToByteArray()))

        // Saving the source runs the phase again.
        WriteCommandAction.runWriteCommandAction(project) {
            fixture.editor.document.insertString(fixture.editor.document.textLength, "\nint thrice(int x)\n{\n    return add(x, add(x, x));\n}\n")
        }
        FileDocumentManager.getInstance().saveAllDocuments()
        waitUntil("refresh on save") { editor.document.text.contains("thrice(...)") }

        // Show Last uses the remembered phase.
        assertEquals(previous, SacPhaseService.getInstance(project).lastPhase)

        // Shift-clicking Next in the banner skips to the next major phase.
        waitUntil("refresh to finish") { viewer.running == null }
        val fileEditor = FileEditorManager.getInstance(project).getEditors(viewer).first()
        val panel = org.sacbase.jetbrains.phases.SacPhaseNotificationProvider().collectNotificationData(project, viewer)!!.apply(fileEditor)!!
        val nextLabel = com.intellij.util.ui.UIUtil.findComponentsOfType(panel, com.intellij.ui.HyperlinkLabel::class.java).first { it.text == "Next" }
        nextLabel.setSize(100, 20)
        val majorTarget = list.stepMajor(previous, +1, 10)!!
        nextLabel.dispatchEvent(java.awt.event.MouseEvent(nextLabel, java.awt.event.MouseEvent.MOUSE_RELEASED, System.currentTimeMillis(),
            java.awt.event.InputEvent.SHIFT_DOWN_MASK or java.awt.event.InputEvent.BUTTON1_DOWN_MASK, 5, 5, 1, false, java.awt.event.MouseEvent.BUTTON1))
        waitUntil("next major phase") { viewer.spec == majorTarget && viewer.running == null }
    }

    fun testPhaseChooserGroupsPhasesAndAsksForCyclePass() {
        val source = File(fixture.addFileToProject("chooser.sac", program).virtualFile.path)
        val list = SacPhaseRunner.phaseList(source)
        var chosen: SacPhaseSpec? = null
        val step = SacPhaseStep("Phase", list, 4, SacPhaseSpec("opt", "cyc", "cf", 3)) { chosen = it }

        val items: List<SacPhaseItem> = step.values
        assertEquals("one group per phase", list.phases.size, items.count { step.getSeparatorAbove(it) != null })
        assertEquals(SacPhaseSpec("opt", "cyc", "cf"), items[step.defaultOptionIndex].spec)
        assertTrue(step.isSpeedSearchEnabled)
        assertTrue("items are searchable by description", items.any { step.getTextFor(it).contains("constant folding") })

        val cf = items[step.defaultOptionIndex]
        assertTrue(step.hasSubstep(cf))
        val passes = step.onChosen(cf, true) as SacPhaseStep.PassStep
        assertEquals(listOf(1, 2, 3, 4), passes.values)
        assertEquals("last pass preselected", 2, passes.defaultOptionIndex)
        assertSame(PopupStep.FINAL_CHOICE, passes.onChosen(4, true))
        passes.finalRunnable!!.run()
        assertEquals(SacPhaseSpec("opt", "cyc", "cf", 4), chosen)

        val tc = items.first { it.spec == SacPhaseSpec("tc") }
        assertFalse(step.hasSubstep(tc))
        assertSame(PopupStep.FINAL_CHOICE, step.onChosen(tc, true))
        step.finalRunnable!!.run()
        assertEquals(SacPhaseSpec("tc"), chosen)
    }

    fun testDiffBetweenTwoPhases() {
        val vfile = fixture.addFileToProject("diff.sac", program).virtualFile
        val source = File(vfile.path)
        val from = SacPhaseRunner.output(source, SacPhaseSpec("scp"))
        val to = SacPhaseRunner.output(source, SacPhaseSpec("tc"))
        val request = SacPhaseViewer.diffRequest(fixture.project, vfile, from, to, SacPhaseRunner.phaseList(source))
        assertEquals("diff.sac: scp vs tc", request.title)
        assertTrue(request.contentTitles[0]!!.startsWith("After scp"))
        assertTrue(request.contentTitles[1]!!.startsWith("After tc"))
        val texts = request.contents.map { (it as com.intellij.diff.contents.DocumentContent).document.text }
        assertEquals(listOf(from.text, to.text), texts)
        assertTrue(texts[0] != texts[1])
    }

    fun testPhaseActionsAreRegistered() {
        val actions = ActionManager.getInstance()
        for (id in listOf(SacPhaseActions.SHOW, SacPhaseActions.SHOW_LAST, SacPhaseActions.NEXT, SacPhaseActions.PREVIOUS, SacPhaseActions.NEXT_MAJOR, SacPhaseActions.PREVIOUS_MAJOR,
            SacPhaseActions.REGENERATE, SacPhaseActions.SAVE, SacPhaseActions.DIFF, SacPhaseActions.DIFF_PREVIOUS)) {
            val action = actions.getAction(id)
            assertNotNull(id, action)
            assertFalse("$id has a name for Find Action", action.templatePresentation.text.isNullOrBlank())
        }
        val keymap = KeymapManager.getInstance().activeKeymap
        val shortcuts = { id: String -> keymap.getShortcuts(id).map { com.intellij.openapi.keymap.KeymapUtil.getShortcutText(it) } }
        println("Next: ${shortcuts(SacPhaseActions.NEXT)}, next major: ${shortcuts(SacPhaseActions.NEXT_MAJOR)}")
        assertTrue(shortcuts(SacPhaseActions.NEXT).any { it.contains("]") })
        assertTrue(shortcuts(SacPhaseActions.PREVIOUS_MAJOR).any { it.contains("[") })

        // Ctrl+] also moves to the code block end; in a phase tab the phase action wins.
        val source = fixture.addFileToProject("promote.sac", program).virtualFile
        val viewer = SacPhaseService.getInstance(fixture.project).viewerFor(source)
        val context = com.intellij.openapi.actionSystem.impl.SimpleDataContext.getSimpleContext(com.intellij.openapi.actionSystem.CommonDataKeys.VIRTUAL_FILE, viewer)
        val promoted = org.sacbase.jetbrains.phases.SacPhaseActionPromoter().promote(listOf(actions.getAction("EditorCodeBlockEnd"), actions.getAction(SacPhaseActions.NEXT)), context)
        assertEquals(listOf(actions.getAction(SacPhaseActions.NEXT)), promoted)
    }

    private fun waitUntil(what: String, timeoutMs: Long = 120_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) {
                return
            }
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            Thread.sleep(100)
        }
        fail("Timed out waiting for $what")
    }

    override fun runInDispatchThread(): Boolean = true
}
