package org.sacbase.jetbrains

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.psi.codeStyle.CodeStyleManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.UsefulTestCase
import com.intellij.testFramework.fixtures.CodeInsightTestFixture
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import com.intellij.testFramework.fixtures.impl.TempDirTestFixtureImpl
import org.jetbrains.plugins.textmate.TextMateService
import org.sacbase.jetbrains.lsp.SacLspIntegrationProvider
import org.sacbase.jetbrains.settings.SacSettings
import java.nio.file.Files

/**
 * End-to-end check inside a headless IDE: the plugin's resources are in place, .sac files get the
 * TextMate grammar, and the bundled language server starts, reports sac2c diagnostics and formats.
 */
class SacPluginIntegrationTest : UsefulTestCase() {

    private lateinit var fixture: CodeInsightTestFixture

    override fun setUp() {
        super.setUp()
        val projectBuilder = IdeaTestFixtureFactory.getFixtureFactory().createFixtureBuilder(name)
        fixture = IdeaTestFixtureFactory.getFixtureFactory().createCodeInsightFixture(projectBuilder.fixture, TempDirTestFixtureImpl())
        fixture.setUp()
        SacSettings.getInstance().state.diagnosticsMode = SacSettings.DiagnosticsMode.ON_TYPE.value
        // Headless IDEs do not load TextMate bundles on startup; a real IDE does.
        TextMateService.getInstance().reloadEnabledBundles()
        waitUntil("TextMate bundles to load") {
            com.intellij.openapi.fileTypes.FileTypeManager.getInstance()
                .getFileTypeByFile(com.intellij.testFramework.LightVirtualFile("probe.sac")).name.equals("textmate", ignoreCase = true)
        }
    }

    override fun tearDown() {
        try {
            fixture.tearDown()
        } finally {
            super.tearDown()
        }
    }

    fun testBundledResourcesArePresent() {
        assertTrue("server.js missing at ${SacPlugin.languageServerScript}", Files.isRegularFile(SacPlugin.languageServerScript))
        assertTrue(Files.isRegularFile(SacPlugin.installPath.resolve("textmate/sac/package.json")))
        assertTrue(Files.isDirectory(SacPlugin.installPath.resolve("docs/builtins")))
    }

    fun testSacFilesUseTextMateGrammar() {
        val file = fixture.addFileToProject("example.sac", "int main() { return 0; }\n").virtualFile
        assertEquals("textmate", file.fileType.name.lowercase())

        // The SaC grammar must produce more than one token kind (keywords, numbers, punctuation...).
        val highlighter = com.intellij.openapi.fileTypes.SyntaxHighlighterFactory.getSyntaxHighlighter(file.fileType, fixture.project, file)
        val lexer = highlighter!!.highlightingLexer
        lexer.start("int main() { return 0; }")
        val tokenTypes = mutableSetOf<String>()
        while (lexer.tokenType != null) {
            tokenTypes += lexer.tokenType.toString()
            lexer.advance()
        }
        println("TextMate token types: $tokenTypes")
        assertTrue("expected SaC scopes, got $tokenTypes", tokenTypes.any { it.contains("sac") })
    }

    fun testLanguageServerReportsSac2cDiagnostics() {
        // Missing semicolon after `return 0` -> sac2c parse error.
        openAndWaitForServer("broken.sac", "int main()\n{\n    return 0\n}\n")

        var errors = emptyList<String>()
        waitUntil("sac2c diagnostics") {
            errors = fixture.doHighlighting().filter { it.severity.name == "ERROR" }.mapNotNull { it.description }
            errors.isNotEmpty()
        }
        println("Diagnostics: $errors")
        assertTrue(errors.any { it.contains("expected") })
    }

    fun testLanguageServerFormatsDocument() {
        openAndWaitForServer("messy.sac", "int main()\n{\nreturn 0;\n}\n")

        waitUntil("formatting") {
            WriteCommandAction.runWriteCommandAction(fixture.project) {
                CodeStyleManager.getInstance(fixture.project).reformat(fixture.file)
            }
            fixture.editor.document.text == "int main()\n{\n    return 0;\n}\n"
        }
    }

    fun testGoToDefinitionAndStructureView() {
        openAndWaitForServer(
            "nav.sac",
            "/**\n * Increment scalar.\n */\nint inc(int x)\n{\n    return _add_SxS_(x, 1);\n}\n\nint main()\n{\n    return inc(0);\n}\n",
        )

        // Ask the running server through the IDE's LSP client (the same channel the editor uses).
        val client = LspClientManager.getInstance(fixture.project).getClients(SacLspIntegrationProvider::class.java).single()
        val document = fixture.editor.document
        val callOffset = document.text.indexOf("inc(0)") + 1
        val callLine = document.getLineNumber(callOffset)
        val position = org.eclipse.lsp4j.Position(callLine, callOffset - document.getLineStartOffset(callLine))
        val identifier = org.eclipse.lsp4j.TextDocumentIdentifier(client.getDocumentIdentifier(fixture.file.virtualFile).uri)

        // Retry: the didOpen for the file may still be in flight right after the server reports Running.
        var definition: Any? = null
        waitUntil("definition") {
            definition = client.sendRequestSync(15_000) { server ->
                server.textDocumentService.definition(org.eclipse.lsp4j.DefinitionParams(identifier, position))
            }
            definition != null
        }
        println("Definition: $definition")
        assertTrue("definition should point at line 3: $definition", definition.toString().contains("line = 3"))

        val hover = client.sendRequestSync(15_000) { server ->
            server.textDocumentService.hover(org.eclipse.lsp4j.HoverParams(identifier, position))
        }
        println("Hover: ${hover?.contents}")
        assertTrue("hover should show the doc comment: $hover", hover?.contents.toString().contains("Increment scalar."))

        var names = emptyList<String>()
        waitUntil("structure view") {
            val builder = com.intellij.lang.LanguageStructureViewBuilder.getInstance().getStructureViewBuilder(fixture.file)
                as? com.intellij.ide.structureView.TreeBasedStructureViewBuilder
            val model = builder?.createStructureViewModel(fixture.editor)
            names = model?.root?.children?.mapNotNull { it.presentation.presentableText }.orEmpty()
            model?.let { com.intellij.openapi.util.Disposer.dispose(it) }
            names.containsAll(listOf("inc", "main"))
        }
        println("Structure view: $names")
    }

    fun testRunActionCompilesRunsAndCleansUp() {
        val source = fixture.addFileToProject("exitcode.sac", "int main()\n{\n    return 3;\n}\n").virtualFile
        val sourceFile = java.io.File(source.path)

        val output = com.intellij.execution.process.CapturingProcessHandler(
            org.sacbase.jetbrains.compiler.Sac2cCommands.compileAndRun(sourceFile),
        ).runProcess(180_000)
        println("Run output (exit ${output.exitCode}): ${output.stdout}${output.stderr}")

        assertEquals("program exit code should pass through", 3, output.exitCode)
        val leftovers = org.sacbase.jetbrains.compiler.Sac2cCommands.artifactNames(sourceFile)
            .map { java.io.File(sourceFile.parentFile, it) }
            .filter { it.exists() }
        assertTrue("generated files should be removed: $leftovers", leftovers.isEmpty())
    }

    fun testGoToVariableDefinitionAndLocalUsages() {
        openAndWaitForServer(
            "vars.sac",
            """
            |int[.] scale(int[.] vec, int factor)
            |{
            |    result = with {
            |        (. <= iv=[i] < .) : vec[iv] * factor + i;
            |    } : genarray(shape(vec), 0);
            |    total = 0;
            |    if (total == factor) {
            |        total = 1;
            |    }
            |    return result + total;
            |}
            |
            |objdef counter theCounter = to_counter(0);
            |
            |int main()
            |{
            |    result = from_counter(theCounter);
            |    return result;
            |}
            |""".trimMargin(),
        )

        val client = LspClientManager.getInstance(fixture.project).getClients(SacLspIntegrationProvider::class.java).single()
        val identifier = org.eclipse.lsp4j.TextDocumentIdentifier(client.getDocumentIdentifier(fixture.file.virtualFile).uri)
        val document = fixture.editor.document

        /** Definition line (0-based) of the [occurrence]-th match of [token] in the file. */
        fun definitionLine(token: String, occurrence: Int): Int {
            var offset = -1
            repeat(occurrence + 1) { offset = document.text.indexOf(token, offset + 1) }
            val line = document.getLineNumber(offset)
            val position = org.eclipse.lsp4j.Position(line, offset - document.getLineStartOffset(line) + 1)
            var result: Any? = null
            waitUntil("definition of $token") {
                result = client.sendRequestSync(15_000) { server ->
                    server.textDocumentService.definition(org.eclipse.lsp4j.DefinitionParams(identifier, position))
                }
                result != null
            }
            return Regex("line = (\\d+)").find(result.toString())!!.groupValues[1].toInt()
        }

        assertEquals("parameter", 0, definitionLine("factor", 1))          // `* factor` in the with-loop
        assertEquals("with-loop index", 3, definitionLine("iv", 1))       // `vec[iv]`
        assertEquals("first assignment", 5, definitionLine("total", 1))   // `if (total == ...`
        assertEquals("with-loop result", 2, definitionLine("result", 1))  // `return result + total`
        assertEquals("other function's local", 16, definitionLine("result", 3)) // `return result;` in main
        assertEquals("objdef global", 12, definitionLine("theCounter", 1))     // use inside main

        // Find usages of a local stays inside its function.
        val offset = document.text.indexOf("total")
        val line = document.getLineNumber(offset)
        val references = client.sendRequestSync(15_000) { server ->
            server.textDocumentService.references(
                org.eclipse.lsp4j.ReferenceParams(
                    identifier,
                    org.eclipse.lsp4j.Position(line, offset - document.getLineStartOffset(line) + 1),
                    org.eclipse.lsp4j.ReferenceContext(true),
                ),
            )
        }
        assertEquals("total occurs 4 times in scale()", 4, references?.size)
    }

    private fun openAndWaitForServer(name: String, text: String) {
        fixture.addFileToProject(name, text)
        fixture.configureFromTempProjectFile(name)
        waitUntil("language server to start") {
            LspClientManager.getInstance(fixture.project).getClients(SacLspIntegrationProvider::class.java)
                .any { it.state.toString() == "Running" }
        }
    }

    private fun waitUntil(what: String, timeoutMs: Long = 30_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) {
                return
            }
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            Thread.sleep(200)
        }
        fail("Timed out waiting for $what")
    }

    override fun runInDispatchThread(): Boolean = true
}
