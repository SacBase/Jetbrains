package org.sacbase.jetbrains

import com.intellij.codeInsight.lookup.LookupElementPresentation
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.UsefulTestCase
import com.intellij.testFramework.fixtures.CodeInsightTestFixture
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import com.intellij.testFramework.fixtures.impl.TempDirTestFixtureImpl
import org.jetbrains.plugins.textmate.TextMateService
import org.sacbase.jetbrains.compiler.SourceFlags
import org.sacbase.jetbrains.flags.Sac2cHelp
import org.sacbase.jetbrains.flags.SacFlagContexts
import org.sacbase.jetbrains.flags.SacFlagDoc
import org.sacbase.jetbrains.flags.SacFlagDocumentationTarget
import org.sacbase.jetbrains.phases.SacFunctions
import org.sacbase.jetbrains.phases.SacPhaseRunner
import org.sacbase.jetbrains.settings.SacSettings
import java.io.File

/**
 * Completion of sac2c flags in `// sac2c:` comments, against the installed sac2c: the options
 * parsed from `sac2c -h all`, flag names with their sections, and the values of `-b`, `-printfun`,
 * `-check`, `-no`, `-mt_bind`, `-target` and `-T`.
 */
class SacFlagCompletionIntegrationTest : UsefulTestCase() {

    private lateinit var fixture: CodeInsightTestFixture

    private val functions = "int add(int a, int b)\n{\n    return _add_SxS_(a, b);\n}\n\nint twice(int x)\n{\n    return add(x, x);\n}\n\n"

    override fun setUp() {
        super.setUp()
        val projectBuilder = IdeaTestFixtureFactory.getFixtureFactory().createFixtureBuilder(name)
        fixture = IdeaTestFixtureFactory.getFixtureFactory().createCodeInsightFixture(projectBuilder.fixture, TempDirTestFixtureImpl())
        fixture.setUp()
        SacSettings.getInstance().state.languageServerEnabled = false
        SacPhaseRunner.clearCache()
        Sac2cHelp.clearCache()
        TextMateService.getInstance().reloadEnabledBundles()
        waitUntil("TextMate bundles to load", 30_000) {
            com.intellij.openapi.fileTypes.FileTypeManager.getInstance()
                .getFileTypeByFile(com.intellij.testFramework.LightVirtualFile("probe.sac")).name.equals("textmate", ignoreCase = true)
        }
    }

    override fun tearDown() {
        try {
            SacSettings.getInstance().state.languageServerEnabled = true
            fixture.tearDown()
        } finally {
            super.tearDown()
        }
    }

    fun testOptionsParsedFromSac2cHelp() {
        val source = File(fixture.addFileToProject("help.sac", "int main()\n{\n    return 0;\n}\n").virtualFile.path)
        val options = Sac2cHelp.options(source)
        println("sac2c options: ${options.options.size}, optimisations: ${options.optimisations.size}")
        options.options.forEach { println("  ${it.synopsis}  [${it.section}] ${it.summary} ${it.values.map { v -> v.value }}") }

        val check = options.option("-check")!!
        assertEquals("Runtime checking options", check.section)
        assertTrue(check.maskLetters!!.contains("s") && check.maskLetters!!.contains("t"))
        assertTrue(check.values.first { it.value == "s" }.description.contains("stack trace"))
        assertEquals("Incorporate runtime checks into executable program", check.summary)

        val breakOption = options.option("-b")!!
        assertTrue("-b<spec> is written onto the flag", breakOption.joined)
        assertEquals("-b<spec>", breakOption.synopsis)

        assertEquals(listOf("aks", "akd", "aud"), options.option("-specmode")!!.values.map { it.value })
        assertEquals(listOf("0", "1", "2", "3"), options.option("-O")!!.values.map { it.value })
        assertTrue(options.option("-mt_bind")!!.values.map { it.value }.containsAll(listOf("off", "simple", "env", "socket")))
        assertTrue(options.option("-d")!!.values.map { it.value }.containsAll(listOf("treecheck", "nocleanup", "cccall")))
        assertTrue("a description line is no value", options.option("-chkfreq")!!.values.none { it.value == "Default" })
        assertNull("-noprelude takes no argument", options.option("-noprelude")!!.argument)
        assertEquals("<phase_id>", options.option("-printstart")!!.argument)

        val optimisations = options.optimisations.associateBy { it.value }
        assertTrue(optimisations["cf"]!!.description.startsWith("constant folding"))
        assertTrue(optimisations["cf"]!!.description.endsWith("(on by default)"))
        assertFalse(optimisations["lacsi"]!!.description.endsWith("(on by default)"))
        assertTrue("name that runs into its description: ${optimisations.keys.filter { it.startsWith("wls") }}", "wls_aggressive" in optimisations)
        // Options that only print information are parsed but not offered.
        assertNotNull(options.option("-V"))
    }

    fun testFlagContext() {
        val text = "// sac2c: -check s -b\n// -noprelude -p\n// not flags -x\nint main()\n{\n    return 0;\n}\n"
        val afterB = SacFlagContexts.at(text, text.indexOf("-b") + 2)!!
        assertEquals("-b", afterB.token)
        assertEquals("s", afterB.previous)
        assertEquals("the edited token is left out", listOf("-check", "s", "-noprelude", "-p"), afterB.otherFlags)
        assertEquals("", SacFlagContexts.at(text, text.indexOf("-check") + 7)!!.token)
        assertEquals("-check", SacFlagContexts.at(text, text.indexOf("-check") + 7)!!.previous)
        assertNull("before the flags", SacFlagContexts.at(text, 3))
        assertEquals("-p", SacFlagContexts.at(text, text.indexOf("-p\n") + 2)!!.token)
        assertNull("a comment line that holds no flags", SacFlagContexts.at(text, text.indexOf("-x") + 2))
        assertNull("code", SacFlagContexts.at(text, text.indexOf("return") + 3))

        val lines = text.lines()
        assertEquals(3, SourceFlags.flagsColumn(lines, 1))
        assertNull(SourceFlags.flagsColumn(lines, 2))
        // A `// sac2c:` line counts before main is written.
        assertEquals(9, SourceFlags.flagsColumn(listOf("// sac2c: "), 0))
        assertEquals(listOf("add", "twice", "main"), SacFunctions.definedFunctions(functions + "int main() { return twice(1); }\n"))
    }

    fun testFlagNamesComplete() {
        complete("names.sac", "// sac2c: -noprelude -ch<caret>\nint main()\n{\n    return 0;\n}\n")
        val check = fixture.lookupElements!!.first { it.lookupString == "-check" }
        val presentation = LookupElementPresentation.renderElement(check)
        assertEquals("Runtime checking", presentation.typeText)
        assertTrue(presentation.tailText, presentation.tailText!!.contains("[acpsgtbmehdi]+") || presentation.tailText!!.contains("Incorporate runtime checks"))
        val doc = SacFlagDocumentationTarget.html(check.`object` as SacFlagDoc)
        assertTrue(doc, doc.contains("s: Generate a stack trace") && doc.contains("Runtime checking options"))
        assertFalse("-help is no use in a source comment", fixture.lookupElementStrings!!.contains("-help"))

        // Choosing it adds the space and leaves the caret for the value.
        fixture.lookup.currentItem = check
        fixture.finishLookup('\n')
        assertTrue(fixture.editor.document.text, fixture.editor.document.text.startsWith("// sac2c: -noprelude -check \n"))
    }

    fun testCheckLettersNotYetGiven() {
        val strings = complete("letters.sac", "// sac2c: -check s<caret>\nint main()\n{\n    return 0;\n}\n")
        assertTrue(strings.toString(), strings.containsAll(listOf("sp", "st", "sb")))
        assertFalse(strings.contains("ss"))
        assertTrue(complete("letters2.sac", "// sac2c: -check <caret>\nint main()\n{\n    return 0;\n}\n").containsAll(listOf("a", "s", "t")))
    }

    fun testBreakPhasesFollowTheOtherFlags() {
        val plain = complete("phases.sac", "// sac2c: -noprelude -b<caret>\nint main()\n{\n    return 0;\n}\n")
        assertTrue(plain.containsAll(listOf("-btc", "-bopt:cyc", "-bopt:cyc:cf", "-bpre:hse")))
        assertFalse("sim:ivs only exists with -check s", plain.contains("-bsim:ivs"))
        val checked = complete("phases2.sac", "// sac2c: -check s -b<caret>\nint main()\n{\n    return 0;\n}\n")
        assertTrue("-check s adds sim:ivs", checked.contains("-bsim:ivs"))
        // Also with a space after -b, and for -printstart.
        assertTrue(complete("phases3.sac", "// sac2c: -b opt:c<caret>\nint main()\n{\n    return 0;\n}\n").contains("opt:cyc"))
        assertTrue(complete("phases4.sac", "// sac2c: -printstart <caret>\nint main()\n{\n    return 0;\n}\n").contains("tc"))
    }

    fun testPrintfunOffersTheFilesFunctions() {
        val strings = complete("printfun.sac", functions + "// sac2c: -bpre -printfun <caret>\nint main()\n{\n    return twice(3);\n}\n")
        assertEquals(listOf("add", "twice", "main"), strings.filter { it in setOf("add", "twice", "main") })
    }

    fun testOptimisationsChoicesAndTargets() {
        assertTrue(complete("no.sac", "// sac2c: -no c<caret>\nint main()\n{\n    return 0;\n}\n").containsAll(listOf("cf", "cse")))
        val joined = complete("nojoined.sac", "// sac2c: -noc<caret>\nint main()\n{\n    return 0;\n}\n")
        assertTrue(joined.toString(), joined.containsAll(listOf("-nocf", "-nocse")))
        assertTrue(complete("dojoined.sac", "// sac2c: -do<caret>\nint main()\n{\n    return 0;\n}\n").contains("-doopt"))
        assertTrue(complete("mtbind.sac", "// sac2c: -mt_bind <caret>\nint main()\n{\n    return 0;\n}\n").containsAll(listOf("off", "simple", "numa")))
        // Bare `// -flags` lines above main count too.
        assertTrue(complete("bare.sac", "// -specmode a<caret>\nint main()\n{\n    return 0;\n}\n").containsAll(listOf("aks", "akd")))

        val source = File(fixture.addFileToProject("targets.sac", "int main()\n{\n    return 0;\n}\n").virtualFile.path)
        val targets = Sac2cHelp.targets(source)
        println("sac2c targets: $targets")
        assertTrue("targets from sac2crc: $targets", targets.contains("seq") || targets.contains("default_sbi"))
        val offered = complete("target.sac", "// sac2c: -target <caret>\nint main()\n{\n    return 0;\n}\n")
        assertTrue(offered.containsAll(targets.take(3)))
    }

    fun testLibraryFoldersComplete() {
        fixture.addFileToProject("folders/lib/tree/x.txt", "")
        fixture.addFileToProject("folders/lib2/y.txt", "")
        val strings = complete("folders/uses.sac", "// sac2c: -T li<caret>\nint main()\n{\n    return 0;\n}\n")
        assertTrue(strings.toString(), strings.containsAll(listOf("lib/", "lib2/")))
        assertEquals(listOf("lib/tree/"), complete("folders/uses2.sac", "// sac2c: -L lib/<caret> -T lib\nint main()\n{\n    return 0;\n}\n", single = true))
    }

    fun testNoCompletionOutsideFlagLines() {
        val strings = complete("outside.sac", "// just a -ch<caret> comment\nint main()\n{\n    return 0;\n}\n")
        assertFalse(strings.contains("-check"))
    }

    fun testHelpIsAskedAgainWhenSac2cOrLibsac2cIsRebuilt() {
        // A fake sac2c: a launcher that prints help.txt, with a libsac2c next to it, behind a symlink.
        val install = com.intellij.openapi.util.io.FileUtil.createTempDirectory("fake-sac2c", null, true)
        val launcher = File(install, "sac2c_p")
        launcher.writeText("#!/bin/sh\n[ \"$1 $2\" = \"-h all\" ] && cat '${install.path}/help.txt'\nexit 0\n")
        launcher.setExecutable(true)
        val library = File(install, "libsac2c_p.dylib").apply { writeText("v1") }
        val help = File(install, "help.txt")
        help.writeText("GENERAL COMPILER OPTIONS:\n\n    -first          The first flag.\n")
        val link = File(install, "bin/sac2c").apply { parentFile.mkdirs() }
        java.nio.file.Files.createSymbolicLink(link.toPath(), launcher.toPath())

        val settings = SacSettings.getInstance().state
        val previous = settings.compilerPath
        settings.compilerPath = link.path
        try {
            val source = File(fixture.addFileToProject("fake.sac", "int main()\n{\n    return 0;\n}\n").virtualFile.path)
            assertNotNull(Sac2cHelp.options(source).option("-first"))

            // Cached: a new help text alone is not read.
            help.writeText("GENERAL COMPILER OPTIONS:\n\n    -second         The second flag.\n")
            assertNotNull(Sac2cHelp.options(source).option("-first"))

            // Rebuilding only libsac2c (the launcher untouched) is noticed.
            library.writeText("v2, rebuilt")
            library.setLastModified(library.lastModified() + 5_000)
            assertNotNull("help read again after libsac2c changed", Sac2cHelp.options(source).option("-second"))

            // And so is rebuilding the launcher.
            help.writeText("GENERAL COMPILER OPTIONS:\n\n    -third          The third flag.\n")
            launcher.setLastModified(launcher.lastModified() + 10_000)
            assertNotNull("help read again after sac2c changed", Sac2cHelp.options(source).option("-third"))
        } finally {
            settings.compilerPath = previous
        }
    }

    /** Completion at the caret in a file on disk; with [single] the only item was inserted and the token is returned. */
    private fun complete(path: String, text: String, single: Boolean = false): List<String> {
        val caret = text.indexOf("<caret>")
        val file = fixture.addFileToProject(path, text.replace("<caret>", ""))
        fixture.configureFromExistingVirtualFile(file.virtualFile)
        fixture.editor.caretModel.moveToOffset(caret)
        val items = fixture.completeBasic()
        if (items == null) {
            val document = fixture.editor.document.text
            val line = document.substring(0, document.indexOf('\n'))
            val inserted = line.substring(0, fixture.editor.caretModel.offset).substringAfterLast(' ')
            assertTrue("one item inserted for $path", single)
            return listOf(inserted)
        }
        return items.map { it.lookupString }
    }

    private fun waitUntil(what: String, timeoutMs: Long = 60_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            Thread.sleep(100)
        }
        fail("Timed out waiting for $what")
    }
}

/** The completion popup opens by itself while flags are typed in a `// sac2c:` line (the typed handler). */
class SacFlagAutoPopupIntegrationTest : UsefulTestCase() {

    private lateinit var fixture: CodeInsightTestFixture
    private lateinit var tester: com.intellij.testFramework.fixtures.CompletionAutoPopupTester

    override fun runInDispatchThread(): Boolean = false

    override fun setUp() {
        super.setUp()
        com.intellij.testFramework.EdtTestUtil.runInEdtAndWait<Throwable> {
            val projectBuilder = IdeaTestFixtureFactory.getFixtureFactory().createFixtureBuilder(name)
            fixture = IdeaTestFixtureFactory.getFixtureFactory().createCodeInsightFixture(projectBuilder.fixture, TempDirTestFixtureImpl())
            fixture.setUp()
            SacSettings.getInstance().state.languageServerEnabled = false
            TextMateService.getInstance().reloadEnabledBundles()
        }
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline && !com.intellij.openapi.fileTypes.FileTypeManager.getInstance()
                .getFileTypeByFile(com.intellij.testFramework.LightVirtualFile("probe.sac")).name.equals("textmate", ignoreCase = true)) {
            Thread.sleep(100)
        }
        tester = com.intellij.testFramework.fixtures.CompletionAutoPopupTester(fixture)
    }

    override fun tearDown() {
        try {
            com.intellij.testFramework.EdtTestUtil.runInEdtAndWait<Throwable> {
                SacSettings.getInstance().state.languageServerEnabled = true
                fixture.tearDown()
            }
        } finally {
            super.tearDown()
        }
    }

    fun testPopupOpensWhileTypingFlagsAndValues() {
        com.intellij.testFramework.EdtTestUtil.runInEdtAndWait<Throwable> {
            val file = fixture.addFileToProject("popup.sac", "// sac2c: \nint main()\n{\n    return 0;\n}\n")
            fixture.configureFromExistingVirtualFile(file.virtualFile)
            fixture.editor.caretModel.moveToOffset("// sac2c: ".length)
        }
        tester.runWithAutoPopupEnabled { typeAndCheck() }
    }

    private fun typeAndCheck() {
        tester.typeWithPauses("-chec")
        val flags = com.intellij.testFramework.EdtTestUtil.runInEdtAndGet<List<String>, Throwable> { fixture.lookupElementStrings.orEmpty() }
        assertTrue("popup after typing -chec: $flags", flags.contains("-check"))

        tester.typeWithPauses("k ")
        val letters = com.intellij.testFramework.EdtTestUtil.runInEdtAndGet<List<String>, Throwable> { fixture.lookupElementStrings.orEmpty() }
        assertTrue("popup with the letters after `-check `: $letters", letters.containsAll(listOf("s", "t")))

        tester.typeWithPauses("st -b")
        val phases = com.intellij.testFramework.EdtTestUtil.runInEdtAndGet<List<String>, Throwable> { fixture.lookupElementStrings.orEmpty() }
        assertTrue("popup with phases after -b: ${phases.take(5)}", phases.contains("-btc"))
        tester.typeWithPauses("opt:cy")
        val cycle = com.intellij.testFramework.EdtTestUtil.runInEdtAndGet<List<String>, Throwable> { fixture.lookupElementStrings.orEmpty() }
        assertTrue("`:` keeps the popup open: ${cycle.take(5)}", cycle.contains("-bopt:cyc"))
    }
}
