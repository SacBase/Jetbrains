package org.sacbase.jetbrains

import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.UsefulTestCase
import com.intellij.testFramework.fixtures.CodeInsightTestFixture
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import com.intellij.testFramework.fixtures.impl.TempDirTestFixtureImpl
import org.jetbrains.plugins.textmate.TextMateService
import org.sacbase.jetbrains.compiler.Sac2cCommands
import org.sacbase.jetbrains.lsp.SacLspIntegrationProvider
import org.sacbase.jetbrains.settings.SacSettings
import java.io.File

/**
 * Same checks as [SacPluginIntegrationTest], but against a built SaC standard library.
 *
 * Looks for the stdlib in `-Dsac.stdlib.dir` or a sibling `../Stdlib` checkout and skips when
 * `lib/` is missing. sac2c finds the libraries through the plugin's "extra sac2c arguments"
 * (`-L <stdlib>/lib -T <stdlib>/lib`), which is also how users point the plugin at a local build.
 */
class SacStdlibIntegrationTest : UsefulTestCase() {

    private lateinit var fixture: CodeInsightTestFixture
    private val stdlibLib: File? = (System.getProperty("sac.stdlib.dir")?.let(::File) ?: File("../Stdlib"))
        .resolve("lib").canonicalFile.takeIf { it.resolve("host").isDirectory }

    override fun setUp() {
        super.setUp()
        val projectBuilder = IdeaTestFixtureFactory.getFixtureFactory().createFixtureBuilder(name)
        fixture = IdeaTestFixtureFactory.getFixtureFactory().createCodeInsightFixture(projectBuilder.fixture, TempDirTestFixtureImpl())
        fixture.setUp()
        TextMateService.getInstance().reloadEnabledBundles()

        val state = SacSettings.getInstance().state
        state.diagnosticsMode = SacSettings.DiagnosticsMode.ON_TYPE.value
        state.compilerExtraArgs = stdlibLib?.let { "-L \"$it\" -T \"$it\"" } ?: ""
    }

    override fun tearDown() {
        try {
            SacSettings.getInstance().state.compilerExtraArgs = ""
            fixture.tearDown()
        } finally {
            super.tearDown()
        }
    }

    override fun runInDispatchThread(): Boolean = true

    private fun stdlibAvailable(): Boolean {
        if (stdlibLib == null) {
            println("Skipping: no built SaC stdlib found (set -Dsac.stdlib.dir)")
        }
        return stdlibLib != null
    }

    fun testValidStdlibProgramHasNoErrors() {
        if (!stdlibAvailable()) return
        openAndWaitForServer("ok.sac", "use Array: all;\nuse StdIO: all;\n\nint main()\n{\n    a = iota(5);\n    print(a);\n    return sum(a);\n}\n")

        // Give sac2c time to run; a missing-library error would show up within this window.
        val deadline = System.currentTimeMillis() + 8_000
        var errors = emptyList<String>()
        while (System.currentTimeMillis() < deadline) {
            errors = fixture.doHighlighting().filter { it.severity.name == "ERROR" }.mapNotNull { it.description }
            if (errors.isNotEmpty()) break
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            Thread.sleep(200)
        }
        assertEmpty("valid program should compile cleanly against the stdlib: $errors", errors)
    }

    fun testStdlibTypeErrorIsReported() {
        if (!stdlibAvailable()) return
        // main() returns int[5] where int is declared -> type error from sac2c's type checker.
        openAndWaitForServer("typeerr.sac", "use Array: all;\n\nint main()\n{\n    a = iota(5);\n    return a;\n}\n")

        var errors = emptyList<String>()
        waitUntil("type error") {
            errors = fixture.doHighlighting().filter { it.severity.name == "ERROR" }.mapNotNull { it.description }
            errors.isNotEmpty()
        }
        println("Stdlib diagnostics: $errors")
        assertFalse("stdlib should be found: $errors", errors.any { it.contains("cannot find library") })
    }

    fun testRunStdlibProgram() {
        if (!stdlibAvailable()) return
        val source = fixture.addFileToProject(
            "hello.sac",
            "use Array: all;\nuse StdIO: all;\n\nint main()\n{\n    a = iota(5);\n    print(a);\n    return sum(a);\n}\n",
        ).virtualFile
        val sourceFile = File(source.path)

        val output = CapturingProcessHandler(Sac2cCommands.compileAndRun(sourceFile)).runProcess(300_000)
        println("Run output (exit ${output.exitCode}):\n${output.stdout.takeLast(400)}")
        assertEquals("sum(iota(5)) should be the exit code; stderr: ${output.stderr.takeLast(400)}", 10, output.exitCode)
        assertTrue(output.stdout.contains("0  1  2  3  4"))
    }

    fun testGoToStdlibDefinition() {
        if (!stdlibAvailable()) return
        // `format` is written out in Stdlib/src/structures/ArrayFormat.sac. Macro-generated functions
        // in .xsac files (sum, iota, ...) are not found by the source-based fallback.
        openAndWaitForServer("nav.sac", "use Array: all;\nuse StdIO: all;\n\nint main()\n{\n    s = format(true);\n    fprintf(stdout, \"%s\", s);\n    return 0;\n}\n")

        val client = LspClientManager.getInstance(fixture.project).getClients(SacLspIntegrationProvider::class.java).single()
        val document = fixture.editor.document
        val offset = document.text.indexOf("format(") + 1
        val line = document.getLineNumber(offset)
        val position = org.eclipse.lsp4j.Position(line, offset - document.getLineStartOffset(line))
        val identifier = org.eclipse.lsp4j.TextDocumentIdentifier(client.getDocumentIdentifier(fixture.file.virtualFile).uri)

        var definition: Any? = null
        waitUntil("stdlib definition", timeoutMs = 20_000) {
            definition = client.sendRequestSync(15_000) { server ->
                server.textDocumentService.definition(org.eclipse.lsp4j.DefinitionParams(identifier, position))
            }
            definition != null
        }
        println("Stdlib definition of format: ${definition.toString().take(400)}")
        assertTrue(definition.toString().contains("ArrayFormat.sac"))

        // Global object from the stdlib: `objdef TermFile stdout = createStdOut();` in TermFile.sac.
        val stdoutOffset = document.text.indexOf("stdout") + 1
        val stdoutLine = document.getLineNumber(stdoutOffset)
        val stdoutPosition = org.eclipse.lsp4j.Position(stdoutLine, stdoutOffset - document.getLineStartOffset(stdoutLine))
        val stdoutDefinition = client.sendRequestSync(15_000) { server ->
            server.textDocumentService.definition(org.eclipse.lsp4j.DefinitionParams(identifier, stdoutPosition))
        }
        println("Stdlib definition of stdout: ${stdoutDefinition.toString().take(400)}")
        assertTrue(stdoutDefinition.toString().contains("TermFile.sac"))
    }

    private fun openAndWaitForServer(name: String, text: String) {
        fixture.addFileToProject(name, text)
        fixture.configureFromTempProjectFile(name)
        waitUntil("language server to start") {
            LspClientManager.getInstance(fixture.project).getClients(SacLspIntegrationProvider::class.java)
                .any { it.state.toString() == "Running" }
        }
    }

    private fun waitUntil(what: String, timeoutMs: Long = 60_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            Thread.sleep(200)
        }
        fail("Timed out waiting for $what")
    }
}
