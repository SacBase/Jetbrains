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

    fun testFunctionAttributesAndSacKeywordsAreHighlighted() {
        val source = "noinline int f() { return with { } : genarray([1], 0)[0]; }\n" +
            "specialize int g(int[2] a);\ninline ulong h(byte b) { return 0ul; }\n#pragma linkwith \"m\"\n"
        val file = fixture.addFileToProject("attributes.sac", source).virtualFile
        val lexer = com.intellij.openapi.fileTypes.SyntaxHighlighterFactory
            .getSyntaxHighlighter(file.fileType, fixture.project, file)!!.highlightingLexer
        lexer.start(source)
        val scopes = mutableMapOf<String, String>()
        while (lexer.tokenType != null) {
            scopes.putIfAbsent(source.substring(lexer.tokenStart, lexer.tokenEnd).trim(), lexer.tokenType.toString())
            lexer.advance()
        }
        for (word in listOf("noinline", "specialize", "inline")) {
            assertTrue("$word: ${scopes[word]}", scopes[word].orEmpty().contains("storage.modifier"))
        }
        assertTrue("with: ${scopes["with"]}", scopes["with"].orEmpty().contains("keyword.control"))
        for (type in listOf("ulong", "byte")) {
            assertTrue("$type: ${scopes[type]}", scopes[type].orEmpty().contains("storage.type"))
        }
        assertTrue("pragma: $scopes", scopes.any { it.key.startsWith("#pragma linkwith") && it.value.contains("pragma") })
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
            "/**\n * Increment scalar.\n */\nint inc(int x)\n{\n    return _add_SxS_(x, 1);\n}\n\nint main()\n{\n    return inc(0);\n}\n" +
                "\ntypedef double[2] complex;\n\nstruct Point {\n  int x;\n  int[2] y;\n};\n",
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
        var pointFields = emptyList<String>()
        waitUntil("structure view") {
            val builder = com.intellij.lang.LanguageStructureViewBuilder.getInstance().getStructureViewBuilder(fixture.file)
                as? com.intellij.ide.structureView.TreeBasedStructureViewBuilder
            val model = builder?.createStructureViewModel(fixture.editor)
            val roots = model?.root?.children.orEmpty()
            names = roots.mapNotNull { it.presentation.presentableText }
            pointFields = roots.firstOrNull { it.presentation.presentableText == "Point" }
                ?.children?.mapNotNull { it.presentation.presentableText }.orEmpty()
            model?.let { com.intellij.openapi.util.Disposer.dispose(it) }
            names.containsAll(listOf("inc", "main", "complex", "Point")) && pointFields == listOf("x", "y")
        }
        println("Structure view: $names, Point fields: $pointFields")
    }

    fun testRunActionCompilesRunsAndCleansUp() {
        val source = fixture.addFileToProject("exitcode.sac", "int main()\n{\n    return 3;\n}\n").virtualFile
        val sourceFile = java.io.File(source.path)

        val output = com.intellij.execution.process.CapturingProcessHandler(
            org.sacbase.jetbrains.compiler.Sac2cCommands.compileAndRun(sourceFile),
        ).runProcess(180_000)
        println("Run output (exit ${output.exitCode}): ${output.stdout}${output.stderr}")

        assertEquals("program exit code should pass through", 3, output.exitCode)
        assertTrue("program output is announced: ${output.stdout}", output.stdout.contains("=== Running ./exitcode ==="))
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

    fun testRunGutterOnMainAndSourceFlags() {
        val text = "int helper()\n{\n    return 1;\n}\n\n// Runs with extra checks\n// sac2c: -check tc -noprelude\nint main()\n{\n    return helper();\n}\n"
        val file = fixture.addFileToProject("gutter.sac", text).virtualFile
        fixture.configureFromTempProjectFile("gutter.sac")

        val gutters = fixture.findAllGutters()
        println("Gutters: ${gutters.map { it.tooltipText }}")
        assertEquals("exactly one run marker, on main", 1, gutters.count { it.tooltipText == "Run gutter.sac" })
        assertEquals("and a build marker next to it", 1, gutters.count { it.tooltipText == "Build gutter.sac" })

        assertEquals(listOf("-check", "tc", "-noprelude"), org.sacbase.jetbrains.compiler.SourceFlags.parse(text))
        val commandLine = org.sacbase.jetbrains.compiler.Sac2cCommands.compile(java.io.File(file.path)).parametersList.list
        assertTrue("flags reach sac2c: $commandLine", commandLine.containsAll(listOf("-check", "tc", "-noprelude")))

        assertEquals(
            "a comment line holding only flags counts too",
            listOf("-check", "sp", "-b", "sim:ivs"),
            org.sacbase.jetbrains.compiler.SourceFlags.parse("// fixme hi\n\n// -check sp -b sim:ivs\nint main()\n{\n    return 0;\n}\n"),
        )
        assertEquals("prose is not flags", emptyList<String>(), org.sacbase.jetbrains.compiler.SourceFlags.parse("// run with care\nint main() { return 0; }\n"))

        val sacTest = "// SAC_TEST|SAC2C_FLAGS += -noprelude -ecc \$(EXTRA)\nint main() { return 0; }\n"
        assertEquals(listOf("-noprelude", "-ecc"), org.sacbase.jetbrains.compiler.SourceFlags.parse(sacTest))
    }

    fun testCompletionAndVariableTypeHover() {
        openAndWaitForServer(
            "complete.sac",
            """
            |struct Point { int x; double[2] y; };
            |
            |struct Point origin()
            |{
            |    return Point{0, [0.0, 0.0]};
            |}
            |
            |int main()
            |{
            |    p = origin();
            |    n = [1, 2, 3];
            |    return p.<caret>;
            |}
            |""".trimMargin().replace("<caret>", ""),
        )
        val document = fixture.editor.document
        fixture.editor.caretModel.moveToOffset(document.text.indexOf("p.;") + 2)

        var fields = emptyList<String>()
        waitUntil("struct field completion") {
            val lookups = fixture.completeBasic().orEmpty()
            println("Lookup objects: " + lookups.take(5).map { "${it.lookupString}:${it.`object`.javaClass.name}:${it.javaClass.name}" })
            fields = lookups.map { it.lookupString }
            fields.containsAll(listOf("x", "y"))
        }
        println("Completion after p.: $fields")

        val client = LspClientManager.getInstance(fixture.project).getClients(SacLspIntegrationProvider::class.java).single()
        val identifier = org.eclipse.lsp4j.TextDocumentIdentifier(client.getDocumentIdentifier(fixture.file.virtualFile).uri)
        fun hoverAt(token: String): String {
            val offset = document.text.indexOf(token)
            val line = document.getLineNumber(offset)
            val hover = client.sendRequestSync(15_000) { server ->
                server.textDocumentService.hover(
                    org.eclipse.lsp4j.HoverParams(identifier, org.eclipse.lsp4j.Position(line, offset - document.getLineStartOffset(line))),
                )
            }
            return hover?.contents?.right?.value.orEmpty()
        }
        val pHover = hoverAt("p = origin")
        val nHover = hoverAt("n = [1")
        println("Hover p: $pHover\nHover n: $nHover")
        assertTrue(pHover, pHover.contains("struct Point p"))
        assertTrue(nHover, nHover.contains("int[3] n"))
    }

    fun testDeclarationsWithMatchingArgumentCountComeFirst() {
        openAndWaitForServer(
            "overloads.sac",
            "int f(int a, int b)\n{\n    return a;\n}\n\nint f(int a)\n{\n    return a;\n}\n\nint main()\n{\n    return f(1) + f(1, 2);\n}\n",
        )
        val client = LspClientManager.getInstance(fixture.project).getClients(SacLspIntegrationProvider::class.java).single()
        val identifier = org.eclipse.lsp4j.TextDocumentIdentifier(client.getDocumentIdentifier(fixture.file.virtualFile).uri)
        val document = fixture.editor.document

        fun targets(call: String): List<String> {
            val offset = document.text.indexOf(call) + 1
            val line = document.getLineNumber(offset)
            val result = client.sendRequestSync(15_000) { server ->
                server.textDocumentService.definition(
                    org.eclipse.lsp4j.DefinitionParams(identifier, org.eclipse.lsp4j.Position(line, offset - document.getLineStartOffset(line) - 1)),
                )
            }
            return result?.left.orEmpty().map { "${it.uri.substringAfterLast('/')}:${it.range.start.line}" }
        }

        // (Other files are not covered here: the headless project's workspace root is not its temp dir.)
        assertEquals(listOf("overloads.sac:5", "overloads.sac:0"), targets("f(1)"))
        assertEquals("overloads.sac:0", targets("f(1, 2)").first())
    }

    fun testRelativeCompilerPathResolvesAgainstProjectRoot() {
        val base = fixture.project.basePath!!
        assertEquals(java.io.File(base, "cmake-build-debug/sac2c_d").path, SacSettings.resolvePath("cmake-build-debug/sac2c_d", fixture.project))
        assertEquals("/opt/sac/bin/sac2c", SacSettings.resolvePath("/opt/sac/bin/sac2c", fixture.project))
        assertEquals(System.getProperty("user.home") + "/bin/sac2c", SacSettings.resolvePath("~/bin/sac2c", fixture.project))

        // The language server receives the resolved, absolute path when it exists in the project,
        // and falls back to PATH ("") when a relative path does not exist in this project.
        val tool = java.io.File(base, "build/sac2c")
        tool.parentFile.mkdirs()
        tool.writeText("#!/bin/sh\nexec sac2c \"$@\"\n")
        tool.setExecutable(true)
        SacSettings.getInstance().state.compilerPath = "build/sac2c"
        try {
            assertEquals(tool.path, SacSettings.getInstance().compilerPathFor(fixture.project))
            assertEquals(tool.path, org.sacbase.jetbrains.ExecutableLocator.sac2c(fixture.project)?.path)
            SacSettings.getInstance().state.compilerPath = "not/there/sac2c"
            assertEquals("", SacSettings.getInstance().compilerPathFor(fixture.project))
            assertNotNull("falls back to PATH", org.sacbase.jetbrains.ExecutableLocator.sac2c(fixture.project))
            SacSettings.getInstance().state.compilerPath = "/definitely/missing/sac2c"
            assertNull("a wrong absolute path is reported, not replaced", org.sacbase.jetbrains.ExecutableLocator.sac2c(fixture.project))
        } finally {
            SacSettings.getInstance().state.compilerPath = ""
            tool.delete()
        }
    }

    fun testSnippetsExpandAsLiveTemplates() {
        fixture.addFileToProject("snippets.sac", "int main()\n{\n    x = ;\n    return 0;\n}\n")
        fixture.configureFromTempProjectFile("snippets.sac")
        val sacTemplates = com.intellij.codeInsight.template.impl.TemplateSettings.getInstance().templates.filter { it.groupName == "SaC" }
        println("SaC live templates: ${sacTemplates.map { it.key }}")
        assertTrue(sacTemplates.map { it.key }.containsAll(listOf("sac_main", "tc", "with_gen", "sac_module")))

        fixture.editor.caretModel.moveToOffset(fixture.editor.document.text.indexOf("x = ") + 4)
        fixture.type("tc")
        fixture.performEditorAction(com.intellij.openapi.actionSystem.IdeActions.ACTION_EXPAND_LIVE_TEMPLATE_BY_TAB)
        com.intellij.codeInsight.template.impl.TemplateManagerImpl.getTemplateState(fixture.editor)?.gotoEnd(false)
        println("After tc + Tab: ${fixture.editor.document.text.lines()[2]}")
        assertTrue(fixture.editor.document.text.contains("x = { iv -> expression | iv < shape };"))
    }

    /** The with-loop templates (fixed and added in snippets/sac-overrides.code-snippets) expand to valid generators. */
    fun testWithLoopLiveTemplates() {
        val expected = mapOf(
            "with_gen" to "x = with {\n    (0 * shp <= iv < shp) : expression;\n} : genarray(shp, 0);",
            "with_gen_block" to "x = with {\n    (0 * shp <= iv < shp step [1] width [1]) {\n        x = expression;\n    } : x;\n} : genarray(shp, 0);",
            "with_mod" to "x = with {\n    (0 * shp <= iv < shp) : new_value;\n} : modarray(original_array);",
            "with_fold" to "x = with {\n    (0 * shp <= iv < shp) : expression;\n} : fold(+, 0);",
        )
        for ((key, text) in expected) {
            fixture.addFileToProject("$key.sac", "int main()\n{\n    x = ;\n    return 0;\n}\n")
            fixture.configureFromTempProjectFile("$key.sac")
            fixture.editor.caretModel.moveToOffset(fixture.editor.document.text.indexOf("x = ") + 4)
            fixture.type(key)
            fixture.performEditorAction(com.intellij.openapi.actionSystem.IdeActions.ACTION_EXPAND_LIVE_TEMPLATE_BY_TAB)
            com.intellij.codeInsight.template.impl.TemplateManagerImpl.getTemplateState(fixture.editor)?.gotoEnd(false)
            val document = fixture.editor.document.text
            println("After $key + Tab:\n$document")
            // Continuation lines get the indentation of the line the template was expanded on.
            assertTrue("$key expanded to:\n$document", document.contains(text.replace("\n", "\n    ")))
        }
    }

    fun testStructureViewNestsInnerStructs() {
        openAndWaitForServer(
            "nested.sac",
            "struct Hoi {\n int a;\n char b;\n struct Hoi2 {\n  int a;\n  char b;\n } hi;\n};\n\nint main()\n{\n    return 0;\n}\n",
        )

        fun tree(element: com.intellij.ide.util.treeView.smartTree.TreeElement): String {
            val children = element.children
            val name = element.presentation.presentableText.orEmpty()
            return if (children.isEmpty()) name else "$name(${children.joinToString(", ") { tree(it) }})"
        }

        var outline = ""
        waitUntil("structure view with nested struct") {
            val builder = com.intellij.lang.LanguageStructureViewBuilder.getInstance().getStructureViewBuilder(fixture.file)
                as? com.intellij.ide.structureView.TreeBasedStructureViewBuilder
            val model = builder?.createStructureViewModel(fixture.editor)
            outline = model?.root?.children.orEmpty().joinToString(", ") { tree(it) }
            model?.let { com.intellij.openapi.util.Disposer.dispose(it) }
            outline.contains("Hoi2")
        }
        println("Structure view: $outline")
        assertEquals("Hoi(a, b, Hoi2(a, b), hi), main", outline)
    }

    fun testSpellingAndTodosInComments() {
        val text = "// TODO: check the recieved value\n/* FIXME later */\nint main()\n{\n    TODOx = 1; // fine\n    return 0;\n}\n"
        fixture.addFileToProject("todo.sac", text)
        fixture.configureFromTempProjectFile("todo.sac")
        fixture.enableInspections(com.intellij.grazie.spellcheck.GrazieSpellCheckingInspection())

        val infos = fixture.doHighlighting()
        val typos = infos.filter { it.inspectionToolId == "SpellCheckingInspection" }.map { it.text }
        println("Typos: $typos")
        val todos = com.intellij.psi.search.PsiTodoSearchHelper.getInstance(fixture.project).findTodoItems(fixture.file)
            .map { fixture.editor.document.getText(it.textRange).trim() }
        println("TODO items: $todos")
        assertEquals(listOf("recieved"), typos)
        assertEquals("TODO and FIXME in comments, not TODOx in code", listOf("FIXME later", "TODO: check the recieved value"), todos.sorted())
        assertTrue("TODO is highlighted in the editor", infos.any { it.type.attributesKey == com.intellij.openapi.editor.colors.CodeInsightColors.TODO_DEFAULT_ATTRIBUTES })
    }

    private fun lspIdentifier(): Pair<com.intellij.platform.lsp.api.LspClient, org.eclipse.lsp4j.TextDocumentIdentifier> {
        val client = LspClientManager.getInstance(fixture.project).getClients(SacLspIntegrationProvider::class.java).single()
        return client to org.eclipse.lsp4j.TextDocumentIdentifier(client.getDocumentIdentifier(fixture.file.virtualFile).uri)
    }

    private fun positionOf(token: String, delta: Int = 1): org.eclipse.lsp4j.Position {
        val document = fixture.editor.document
        val offset = document.text.indexOf(token) + delta
        val line = document.getLineNumber(offset)
        return org.eclipse.lsp4j.Position(line, offset - document.getLineStartOffset(line))
    }

    private fun hoverText(position: org.eclipse.lsp4j.Position): String {
        val (client, identifier) = lspIdentifier()
        val hover = client.sendRequestSync(15_000) { server -> server.textDocumentService.hover(org.eclipse.lsp4j.HoverParams(identifier, position)) }
        return hover?.contents?.right?.value.orEmpty()
    }

    fun testModuleNamesNavigateAndHover() {
        fixture.addFileToProject("geo/flat/Geo.sac", "/*\n * Flat geometry.\n */\nmodule Geo;\n\nexport all;\n")
        fixture.addFileToProject("geo/round/Geo.sac", "#pragma safe\n\nmodule Geo;\n\nuse Array: all;\n\n/** Round geometry. */\n\nint area(int r)\n{\n    return r;\n}\n")
        openAndWaitForServer("usegeo.sac", "use Geo: all;\n\nint main()\n{\n    return Geo::area(1);\n}\n")
        val (client, identifier) = lspIdentifier()

        val targets = client.sendRequestSync(15_000) { server ->
            server.textDocumentService.definition(org.eclipse.lsp4j.DefinitionParams(identifier, positionOf("Geo:")))
        }?.left.orEmpty().map { it.uri.substringAfter("/geo/") + ":" + it.range.start.line }
        println("Module targets: $targets")
        assertEquals(setOf("flat/Geo.sac:3", "round/Geo.sac:2"), targets.toSet())

        val hover = hoverText(positionOf("Geo:"))
        println("Module hover: $hover")
        assertTrue(hover, hover.contains("2 modules named `Geo`"))
        assertTrue(hover, hover.contains("Flat geometry."))
        assertTrue("the header comment is the one before the first definition: $hover", hover.contains("Round geometry."))

        val qualified = client.sendRequestSync(15_000) { server ->
            server.textDocumentService.definition(org.eclipse.lsp4j.DefinitionParams(identifier, positionOf("Geo::area")))
        }?.left.orEmpty()
        assertEquals("Geo:: also navigates to the module", 2, qualified.size)
    }

    fun testFunctionHoverShowsOnlyMatchingOverloads() {
        val text = "/** Scalar version. */\nint foo(int x) { return x; }\n\n/** Vector version. */\nint foo(int[.] v) { return 0; }\n\n" +
            "// Square matrices only.\nint foo(int[n,n] m) { return 0; }\n\n/** Any rank. */\nint foo(int[d:shp] a) { return 0; }\n\n" +
            "double foo(double x) { return x; }\n\nint main()\n{\n    v = [1, 2];\n    a = foo(1);\n    b = foo(v);\n    c = foo([[1, 2, 3], [4, 5, 6]]);\n    return 0;\n}\n"
        openAndWaitForServer("overloads.sac", text)

        val scalar = hoverText(positionOf("a = foo", 5))
        println("Hover foo(1): $scalar")
        assertTrue(scalar, scalar.contains("2 overloads of `foo` can match this call") && scalar.contains("(3 ruled out)"))
        assertTrue("current file first, documented first: $scalar", scalar.indexOf("Scalar version.") in 0 until scalar.indexOf("Any rank."))

        val vector = hoverText(positionOf("b = foo", 5))
        println("Hover foo(v): $vector")
        assertTrue(vector, vector.contains("Vector version.") && vector.contains("Any rank.") && !vector.contains("Square") && !vector.contains("Scalar"))

        val matrix = hoverText(positionOf("c = foo", 5))
        println("Hover foo(2x3): $matrix")
        assertTrue("int[n,n] cannot take a 2x3 matrix: $matrix", !matrix.contains("Square") && matrix.contains("Any rank."))
    }

    fun testCodeLensesCountOverloadsAndUsages() {
        fixture.addFileToProject("more.sac", "int foo(double x) { return 1; }\n\nint bar() { return foo(1.0) + foo(2.0); }\n")
        openAndWaitForServer("lens.sac", "int foo(int x) { return x; }\n\nint foo(int[.] v) { return 0; }\n\nint main()\n{\n    return foo(1);\n}\n")
        val (client, identifier) = lspIdentifier()
        var titles = emptyList<String>()
        waitUntil("code lenses") {
            titles = client.sendRequestSync(15_000) { server ->
                server.textDocumentService.codeLens(org.eclipse.lsp4j.CodeLensParams(identifier))
            }.orEmpty().map { "${it.range.start.line}:${it.command.title}" }
            titles.isNotEmpty()
        }
        println("Code lenses: $titles")
        assertEquals(listOf("0:3 overloads in 2 files", "0:3 usages", "2:3 overloads in 2 files", "2:3 usages"), titles.filter { !it.startsWith("4:") })
        assertTrue("main gets no usages lens: $titles", titles.none { it.startsWith("4:") && it.contains("usage") })
    }

    fun testFunctionsWithTypePatternGuards() {
        val text = "/** Guarded. */\ndouble goo(double[x] b, double[y] a) | (x > 0 ? 1 : y) > 15 {\n    return a;\n}\n\n" +
            "int main()\n{\n    r = goo([1.0], [2.0]);\n    return 0;\n}\n"
        openAndWaitForServer("guard.sac", text)
        val (client, identifier) = lspIdentifier()

        var lenses = emptyList<String>()
        waitUntil("code lenses") {
            lenses = client.sendRequestSync(15_000) { server ->
                server.textDocumentService.codeLens(org.eclipse.lsp4j.CodeLensParams(identifier))
            }.orEmpty().map { "${it.range.start.line}:${it.command.title}" }
            lenses.isNotEmpty()
        }
        println("Guard lenses: $lenses")
        assertTrue(lenses.toString(), "1:1 usage" in lenses)

        val symbols = client.sendRequestSync(15_000) { server ->
            server.textDocumentService.documentSymbol(org.eclipse.lsp4j.DocumentSymbolParams(identifier))
        }.orEmpty().map { it.right?.name ?: it.left?.name }
        assertTrue("structure view lists the guarded function: $symbols", "goo" in symbols)

        val hover = hoverText(positionOf("r = goo", 5))
        assertTrue(hover, hover.contains("double goo(double[x] b, double[y] a)") && hover.contains("Guarded."))
    }

    fun testCompletionAfterModuleQualifier() {
        fixture.addFileToProject("geo/Geo.sac", "module Geo;\n\nexport all;\n\nint area(int r)\n{\n    return r;\n}\n\nint perimeter(int r)\n{\n    return r;\n}\n")
        openAndWaitForServer("qualified.sac", "use Geo: all;\n\nint main()\n{\n    x = Geo::\n    return 0;\n}\n")
        val (client, identifier) = lspIdentifier()
        val items = client.sendRequestSync(15_000) { server ->
            server.textDocumentService.completion(org.eclipse.lsp4j.CompletionParams(identifier, positionOf("Geo::\n", 5)))
        }?.let { it.left ?: it.right?.items }.orEmpty().map { it.label }
        println("Geo:: completion: $items")
        assertEquals(listOf("area", "perimeter"), items.sorted())
    }

    fun testExternalFunctionDeclarationsCompleteHoverAndNavigate() {
        // `external` declarations end in `;`, not a body; they were left out of completion, hover and go to declaration.
        fixture.addFileToProject(
            "ext/Mooi.sac",
            "class Mooi;\n\nclasstype int;\n\nexport all;\n\n/** Implemented in C. */\nexternal int foo2(int a);\n    #pragma linkname \"c_foo2\"\n\nexternal int, Mooi pair(Mooi m);\n\n" +
                "Mooi getMooi()\n{\n    return to_Mooi(1);\n}\n",
        )
        openAndWaitForServer("ext/main.sac", "use Mooi: all;\n\nint main()\n{\n    x = foo2(1);\n    y = \n    return x;\n}\n")
        val (client, identifier) = lspIdentifier()

        val items = client.sendRequestSync(15_000) { server ->
            server.textDocumentService.completion(org.eclipse.lsp4j.CompletionParams(identifier, positionOf("y = ", 4)))
        }?.let { it.left ?: it.right?.items }.orEmpty().associate { it.label to it.detail }
        println("Completion with externals: ${items.filterKeys { it in setOf("foo2", "pair", "getMooi") }}")
        assertEquals("external int foo2(int a)", items["foo2"])
        assertEquals("external int, Mooi pair(Mooi m)", items["pair"])
        assertTrue(items.containsKey("getMooi"))

        val hover = hoverText(positionOf("foo2(1)", 0))
        println("Hover external: $hover")
        assertTrue(hover, hover.contains("external int foo2(int a)") && hover.contains("Implemented in C."))

        val targets = client.sendRequestSync(15_000) { server ->
            server.textDocumentService.definition(org.eclipse.lsp4j.DefinitionParams(identifier, positionOf("foo2(1)", 0)))
        }?.left.orEmpty().map { it.uri.substringAfterLast('/') + ":" + it.range.start.line }
        assertEquals(listOf("Mooi.sac:7"), targets)
    }

    private fun addModulesAAndB() {
        fixture.addFileToProject("mods/A.sac", "module A;\n\nexport all;\n\n/** From A. */\nint f(int x)\n{\n    return x;\n}\n\nint g(int x)\n{\n    return x;\n}\n")
        fixture.addFileToProject("mods/B.sac", "module B;\n\nexport all;\n\n/** From B. */\nint f(int x)\n{\n    return x;\n}\n\nint h(int x)\n{\n    return x;\n}\n")
        fixture.addFileToProject("mods/C.sac", "module C;\n\nimport B: all;\n\nexport all;\n")
    }

    fun testOverloadsLimitedToImportedModules() {
        addModulesAAndB()
        // A program (no module) with its own f, like the sac2c test suite's mini-stdlib.sac.
        fixture.addFileToProject("tests/mini.sac", "int f(int x)\n{\n    return x;\n}\n")
        openAndWaitForServer("usea.sac", "use A: all;\n\nint main()\n{\n    return f(1);\n}\n")
        val hover = hoverText(positionOf("f(1)", 0))
        println("Hover with use A: $hover")
        assertTrue(hover, hover.contains("From A.") && !hover.contains("From B."))

        val (client, identifier) = lspIdentifier()
        val targets = client.sendRequestSync(15_000) { server ->
            server.textDocumentService.definition(org.eclipse.lsp4j.DefinitionParams(identifier, positionOf("f(1)", 0)))
        }?.left.orEmpty().map { it.uri.substringAfterLast('/') }
        assertEquals(listOf("A.sac"), targets)
    }

    fun testOverloadsReachedThroughReexports() {
        addModulesAAndB()
        openAndWaitForServer("usec.sac", "use C: all;\n\nint main()\n{\n    return f(1);\n}\n")
        val hover = hoverText(positionOf("f(1)", 0))
        assertTrue("C imports and exports B: $hover", hover.contains("From B.") && !hover.contains("From A."))

        WriteCommandAction.runWriteCommandAction(fixture.project) {
            fixture.editor.document.setText("int main()\n{\n    return C::f(1) + C::nothere(2);\n}\n")
            com.intellij.psi.PsiDocumentManager.getInstance(fixture.project).commitDocument(fixture.editor.document)
        }
        val (client, identifier) = lspIdentifier()
        fun targets(token: String): List<String> {
            var result = emptyList<String>()
            waitUntil("definition of $token") {
                result = client.sendRequestSync(15_000) { server ->
                    server.textDocumentService.definition(org.eclipse.lsp4j.DefinitionParams(identifier, positionOf(token, 3)))
                }?.left.orEmpty().map { it.uri.substringAfterLast('/') + ":" + it.range.start.line }
                result.isNotEmpty()
            }
            return result
        }
        assertEquals("C::f goes to B, which C passes on", listOf("B.sac:5"), targets("C::f"))
        assertEquals("an unknown C::name goes to module C", listOf("C.sac:0"), targets("C::nothere"))
    }

    fun testProvideAllPassesImportsOn() {
        addModulesAAndB()
        // P provides (rather than exports) everything it imports from B.
        fixture.addFileToProject("mods/P.sac", "module P;\n\nimport B: all;\n\nprovide all;\n")
        openAndWaitForServer("Provider.sac", "module Provider;\n\nimport A: all;\nuse B: { h };\n\nprovide all;\n")
        var messages = emptyList<String>()
        waitUntil("unused import hints") {
            messages = fixture.doHighlighting(com.intellij.lang.annotation.HighlightSeverity.INFORMATION).mapNotNull { it.description }.filter { it.contains("used") }
            messages.isNotEmpty()
        }
        assertEquals("import + provide all passes A on; use does not pass B on", listOf("Unused use of B"), messages)

        // Through P, calls reach B's f, not A's.
        WriteCommandAction.runWriteCommandAction(fixture.project) {
            fixture.editor.document.setText("use P: all;\n\nint main()\n{\n    return f(1);\n}\n")
            com.intellij.psi.PsiDocumentManager.getInstance(fixture.project).commitDocument(fixture.editor.document)
        }
        var hover = ""
        waitUntil("hover through P") {
            hover = hoverText(positionOf("f(1)", 0))
            hover.contains("From B.")
        }
        assertFalse(hover, hover.contains("From A."))
    }

    fun testImportsOfAModuleThatExportsAllAreUsed() {
        addModulesAAndB()
        openAndWaitForServer("Reexport.sac", "module Reexport;\n\nimport A: all;\nuse B: { h };\n\nexport all;\n")
        var messages = emptyList<String>()
        waitUntil("unused import hints") {
            messages = fixture.doHighlighting(com.intellij.lang.annotation.HighlightSeverity.INFORMATION).mapNotNull { it.description }.filter { it.contains("used") }
            messages.isNotEmpty()
        }
        println("Re-export hints: $messages")
        assertEquals("import + export all passes A on; use does not pass B on", listOf("Unused use of B"), messages)
    }

    fun testUnusedImportsAndImportQuickFix() {
        addModulesAAndB()
        fixture.addFileToProject("mods/D.sac", "module D;\n\nexport all;\n\nint k(int x)\n{\n    return x;\n}\n")
        openAndWaitForServer("imports.sac", "use A: { f, g };\nuse D: all;\n\nint main()\n{\n    return f(1);\n}\n")
        val (client, identifier) = lspIdentifier()

        var messages = emptyList<String>()
        waitUntil("unused import hints") {
            val all = fixture.doHighlighting(com.intellij.lang.annotation.HighlightSeverity.INFORMATION)
            messages = all.mapNotNull { it.description }.filter { it.contains("used") }
            messages.size >= 2
        }
        println("Unused import hints: $messages")
        assertTrue(messages.toString(), messages.any { it.contains("g from A is never used") })
        assertTrue(messages.toString(), messages.any { it.contains("Unused use of D") })

        // Missing import: h is only in B (and C, which passes B on); B comes first since the file already uses it.
        WriteCommandAction.runWriteCommandAction(fixture.project) {
            val document = fixture.editor.document
            document.setText("use A: { f };\n\nint main()\n{\n    return f(1) + h(2);\n}\n")
            com.intellij.psi.PsiDocumentManager.getInstance(fixture.project).commitDocument(document)
        }
        var titles = emptyList<String>()
        waitUntil("import quick fixes") {
            titles = client.sendRequestSync(15_000) { server ->
                server.textDocumentService.codeAction(
                    org.eclipse.lsp4j.CodeActionParams(identifier, org.eclipse.lsp4j.Range(positionOf("h(2)", 0), positionOf("h(2)", 0)), org.eclipse.lsp4j.CodeActionContext(emptyList())),
                )
            }.orEmpty().mapNotNull { it.right?.title }
            titles.isNotEmpty()
        }
        println("Import quick fixes: $titles")
        assertEquals(listOf("Import 'h' from B (use B: { h })", "Import 'h' from C (use C: { h })"), titles)
    }

    fun testNewSacFileKinds() {
        val action = com.intellij.openapi.actionSystem.ActionManager.getInstance().getAction("org.sacbase.sac.NewFile")
        assertTrue("registered in New: $action", action is org.sacbase.jetbrains.actions.NewSacFileAction)
        val newGroup = com.intellij.openapi.actionSystem.ActionManager.getInstance().getAction("NewGroup") as com.intellij.openapi.actionSystem.DefaultActionGroup
        assertTrue(newGroup.getChildActionsOrStubs().any { com.intellij.openapi.actionSystem.ActionManager.getInstance().getId(it) == "org.sacbase.sac.NewFile" })

        val directory = fixture.psiManager.findDirectory(fixture.tempDirFixture.findOrCreateDir("newfiles"))!!
        fun create(kind: String, name: String): String {
            val method = action.javaClass.getDeclaredMethod("createFile", String::class.java, String::class.java, com.intellij.psi.PsiDirectory::class.java)
            method.isAccessible = true
            val file = method.invoke(action, name, kind, directory) as com.intellij.psi.PsiFile
            val editor = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(fixture.project).selectedTextEditor!!
            // Accept the template fields as they are.
            com.intellij.codeInsight.template.impl.TemplateManagerImpl.getTemplateState(editor)?.gotoEnd(false)
            assertEquals(name.removeSuffix(".sac") + ".sac", file.name)
            return editor.document.text
        }
        assertEquals("int main()\n{\n    return 0;\n}\n", create(org.sacbase.jetbrains.actions.NewSacFileAction.KIND_MAIN, "prog"))
        assertEquals("module Geometry;\n\nexport all;\n\n\n", create(org.sacbase.jetbrains.actions.NewSacFileAction.KIND_MODULE, "Geometry.sac"))
        val editor = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(fixture.project).selectedTextEditor!!
        assertEquals("caret on the empty line below export all", 4, editor.caretModel.logicalPosition.line)
        assertEquals("class Counter;\n\nclasstype int;\n\nexport all;\n\n\n", create(org.sacbase.jetbrains.actions.NewSacFileAction.KIND_CLASS, "Counter"))
    }

    fun testPragmaEffectCompletesObjdefs() {
        fixture.addFileToProject("io/Term.sac", "module Term;\n\nexport all;\n\nobjdef int TheScreen = 0;\n")
        openAndWaitForServer(
            "effects.sac",
            "objdef int counter = 0;\n\nint main()\n{\n    return 0;\n}\n\nint tick()\n#pragma effect \n{\n    return 0;\n}\n",
        )
        val (client, identifier) = lspIdentifier()
        val items = client.sendRequestSync(15_000) { server ->
            server.textDocumentService.completion(org.eclipse.lsp4j.CompletionParams(identifier, positionOf("#pragma effect ", 15)))
        }?.let { it.left ?: it.right?.items }.orEmpty().map { it.label }
        println("pragma effect completion: $items")
        assertTrue(items.toString(), items.containsAll(listOf("counter", "TheScreen", "Term::TheScreen")))
        assertFalse("only objdefs: $items", items.contains("main") || items.contains("return"))
    }

    fun testPragmaCompletionFollowsWhereSac2cAcceptsPragmas() {
        openAndWaitForServer(
            "pragmas.sac",
            "external int puts(string s);\n#pragma linkname \"puts\"\n#\n\n" +
                "int main()\n{\n    a = with {\n        #pragma wlcomp Scheduling(\n        ([0] <= iv < [3]) : 1;\n    } : genarray([3], 0);\n" +
                "    b = 1 + #\n    return 0;\n}\n",
        )
        val (client, identifier) = lspIdentifier()
        fun labelsAt(position: org.eclipse.lsp4j.Position): List<String> = client.sendRequestSync(15_000) { server ->
            server.textDocumentService.completion(org.eclipse.lsp4j.CompletionParams(identifier, position))
        }?.let { it.left ?: it.right?.items }.orEmpty().map { it.label }

        // `#` after an external function declaration: its pragmas, minus the linkname already given.
        val afterDeclaration = labelsAt(positionOf("\"puts\"\n#\n", 8))
        println("pragmas after external declaration: $afterDeclaration")
        assertTrue(afterDeclaration.toString(), afterDeclaration.containsAll(listOf("#pragma linkwith", "#pragma effect", "#pragma noinline")))
        assertFalse("linkname given once already: $afterDeclaration", afterDeclaration.contains("#pragma linkname"))
        assertFalse("with-loop pragma: $afterDeclaration", afterDeclaration.contains("#pragma wlcomp"))

        // Inside `Scheduling(` the schedulers; `#` in the middle of an expression offers nothing.
        val schedulers = labelsAt(positionOf("Scheduling(", 11))
        assertEquals(listOf("Block", "Static", "Self", "Affinity"), schedulers)
        val inExpression = labelsAt(positionOf("1 + #", 5))
        assertTrue("no pragma inside an expression: $inExpression", inExpression.isEmpty())

        // In the editor: `#` right after `with {` completes to the with-loop pragmas.
        fixture.editor.caretModel.moveToOffset(fixture.editor.document.text.indexOf("with {") + "with {".length)
        fixture.type("\n#")
        waitUntil("with-loop pragma completion") {
            fixture.completeBasic().orEmpty().map { it.lookupString }.contains("#pragma nocuda")
        }
    }

    fun testPrimitiveFunctionsCompleteAndGetTheirOwnColor() {
        openAndWaitForServer(
            "prf.sac",
            "int main()\n{\n    // _sub_SxS_(1, 2)\n    x = _add_SxS_(1, _bogus_(2));\n    y = _ad\n    return x;\n}\n",
        )
        val (client, identifier) = lspIdentifier()

        val completion = client.sendRequestSync(15_000) { server ->
            server.textDocumentService.completion(org.eclipse.lsp4j.CompletionParams(identifier, positionOf("y = _ad", 7)))
        }?.let { it.left ?: it.right?.items }.orEmpty()
        val add = completion.firstOrNull { it.label == "_add_SxS_" }
        assertNotNull("prfs complete after _: ${completion.map { it.label }}", add)
        assertEquals("primitive _add_SxS_(scalar, scalar)", add!!.detail)
        val plainCompletion = client.sendRequestSync(15_000) { server ->
            server.textDocumentService.completion(org.eclipse.lsp4j.CompletionParams(identifier, positionOf("return x", 7)))
        }?.let { it.left ?: it.right?.items }.orEmpty().map { it.label }
        assertFalse("prfs only after _: $plainCompletion", plainCompletion.any { it.startsWith("_add_") })

        // Only the call of a known prf is a token; the commented one and _bogus_ are not.
        val tokens = client.sendRequestSync(15_000) { server ->
            server.textDocumentService.semanticTokensFull(org.eclipse.lsp4j.SemanticTokensParams(identifier))
        }!!.data
        val addPosition = positionOf("_add_SxS_(1", 0)
        assertEquals(listOf(addPosition.line, addPosition.character, "_add_SxS_".length, 0, 1), tokens)

        val customizer = org.sacbase.jetbrains.lsp.SacLspClientDescriptor(fixture.project).lspCustomization.semanticTokensCustomizer as com.intellij.platform.lsp.api.customization.LspSemanticTokensSupport
        assertEquals(
            org.sacbase.jetbrains.highlighting.SacHighlighting.PRIMITIVE_FUNCTION,
            customizer.getTextAttributesKey("function", listOf("defaultLibrary")),
        )
    }

    fun testCommentsAfterFunctionHeadersAreComments() {
        val source = "class Mooi;\n\nclasstype int;\n\nexport all;\n\n" +
            "int, Mooi checkMooi(Mooi mooi, int a) /* | (a > 4)*/\n{\n    return (a, mooi);\n}\n\n" +
            "int, Mooi  checkMooi(int a) // | (a > 3)\n{\n    return (a, mooi);\n}\n"
        val file = fixture.addFileToProject("comments.sac", source).virtualFile
        val lexer = com.intellij.openapi.fileTypes.SyntaxHighlighterFactory
            .getSyntaxHighlighter(file.fileType, fixture.project, file)!!.highlightingLexer
        lexer.start(source)
        val scopesByOffset = mutableMapOf<Int, String>()
        val tokenTexts = mutableListOf<String>()
        while (lexer.tokenType != null) {
            tokenTexts += source.substring(lexer.tokenStart, lexer.tokenEnd)
            for (offset in lexer.tokenStart until lexer.tokenEnd) {
                scopesByOffset[offset] = lexer.tokenType.toString()
            }
            lexer.advance()
        }
        for (comment in listOf("/* | (a > 4)*/", "// | (a > 3)")) {
            val start = source.indexOf(comment)
            val scopes = (start until start + comment.length).map { scopesByOffset[it].orEmpty() }.toSet()
            assertTrue("$comment: $scopes", scopes.all { it.contains("comment") })
        }
        // The brace matcher takes a token starting with `(` or ending with `)` as a brace and highlights it whole.
        val headerBraceTokens = tokenTexts.filter { it.trim().startsWith("(") || it.trim().endsWith(")") }.take(2)
        assertEquals("header parentheses are tokens of their own: $tokenTexts", listOf("(", ")"), headerBraceTokens)
    }

    fun testTypesCompleteInFunctionHeadersAndGetTheirOwnColor() {
        openAndWaitForServer("types.sac", "class Mooi;\n\nclasstype int;\n\nexport all;\n\nint, Mooi foo(M\n")
        val (client, identifier) = lspIdentifier()

        fun completionAt(position: org.eclipse.lsp4j.Position) = client.sendRequestSync(15_000) { server ->
            server.textDocumentService.completion(org.eclipse.lsp4j.CompletionParams(identifier, position))
        }?.let { it.left ?: it.right?.items }.orEmpty().sortedBy { it.sortText ?: it.label }.map { it.label }
        var afterM = emptyList<String>()
        waitUntil("type completion") {
            afterM = completionAt(positionOf("foo(M", 5))
            afterM.isNotEmpty()
        }
        assertEquals("the class first: $afterM", "Mooi", afterM.firstOrNull())
        assertEquals("then the basic types, int first: $afterM", "int", afterM.getOrNull(1))
        assertFalse("only types in a parameter type: $afterM", afterM.contains("foo") || afterM.contains("return"))
        val afterParen = completionAt(positionOf("foo(M", 4))
        assertEquals(afterM, afterParen)

        val tokens = client.sendRequestSync(15_000) { server ->
            server.textDocumentService.semanticTokensFull(org.eclipse.lsp4j.SemanticTokensParams(identifier))
        }!!.data
        assertEquals("Mooi in `class Mooi;` and in the return types", listOf(0, 6, 4, 1, 0, 6, 5, 4, 1, 0), tokens)

        val customizer = org.sacbase.jetbrains.lsp.SacLspClientDescriptor(fixture.project).lspCustomization.semanticTokensCustomizer as com.intellij.platform.lsp.api.customization.LspSemanticTokensSupport
        assertEquals(org.sacbase.jetbrains.highlighting.SacHighlighting.USER_TYPE, customizer.getTextAttributesKey("type", emptyList()))
    }

    fun testFoldsFunctionsWithLoopsAndComments() {
        val text = "/**\n * Doc comment.\n */\nuse Array: all;\n// first\n// second\nint main()\n{\n" +
            "    a = with {\n        ([0] <= iv < [10]) : iv[0];\n    } : genarray([10], 0);\n" +
            "    s = \"{ not a block\";\n    return a[1];\n}\n"
        openAndWaitForServer("fold.sac", text)

        // Ask the IDE's folding builders for .sac files (the LSP one among them), as the editor does.
        fun regions(): Map<String, String> {
            val document = fixture.editor.document
            return com.intellij.lang.folding.LanguageFolding.INSTANCE.allForLanguageOrAny(fixture.file.language).flatMap { builder ->
                com.intellij.lang.folding.LanguageFolding.buildFoldingDescriptors(builder, fixture.file, document, false).map {
                    document.getText(it.range) to (it.placeholderText ?: "")
                }
            }.toMap()
        }

        var folds = emptyMap<String, String>()
        waitUntil("fold regions from the language server") {
            folds = regions()
            folds.size >= 4
        }
        println("Fold regions: $folds")
        assertEquals("/** … */", folds["/**\n * Doc comment.\n */"])
        assertEquals("// first …", folds["// first\n// second"])
        assertEquals("{…}", folds[text.substring(text.indexOf("{\n    a ="), text.lastIndexOf('}') + 1)])
        assertEquals(
            "{ … } : genarray(…)",
            folds["{\n        ([0] <= iv < [10]) : iv[0];\n    } : genarray([10], 0)"],
        )
        assertEquals("The brace in the string must not open a fold", 4, folds.size)
    }

    fun testRunConfigurationCompilesAndRunsWithArguments() {
        val text = "// sac2c: -noprelude\nint main()\n{\n    return 4;\n}\n"
        val source = fixture.addFileToProject("app/prog.sac", text).virtualFile
        fixture.configureFromTempProjectFile("app/prog.sac")

        // From context, as right-click | Run or the gutter button does.
        val context = com.intellij.execution.actions.ConfigurationContext.getFromContext(
            com.intellij.ide.DataManager.getInstance().getDataContext(fixture.editor.component),
            com.intellij.openapi.actionSystem.ActionPlaces.UNKNOWN,
        )
        val fromContext = context.configuration?.configuration as? org.sacbase.jetbrains.run.SacRunConfiguration
        assertNotNull("a SaC run configuration is offered for a file with main", fromContext)
        assertEquals(source.path, fromContext!!.sourcePath()?.path)
        assertEquals("prog", fromContext.name)

        val settings = org.sacbase.jetbrains.run.SacRunConfigurationProducer.settingsFor(fixture.project, source)
        val configuration = settings.configuration as org.sacbase.jetbrains.run.SacRunConfiguration
        configuration.checkConfiguration()
        configuration.sac2cFlags = "-check tc"
        configuration.programArguments = "one 'two words'"
        assertEquals(
            listOf("-noprelude", "-check", "tc", "-o", ".sac_build/prog", "prog.sac"),
            org.sacbase.jetbrains.run.SacRunCommands.sac2cArgs(configuration, debug = false, local = true),
        )
        assertTrue(org.sacbase.jetbrains.run.SacRunCommands.sac2cArgs(configuration, debug = true, local = true).contains("-g"))
        assertSame("the same configuration is found again", settings, org.sacbase.jetbrains.run.SacRunConfigurationProducer.settingsFor(fixture.project, source))

        assertEquals("rebuilds when source or modules changed by default", org.sacbase.jetbrains.run.BuildBeforeRun.IF_OUTDATED, configuration.buildBeforeRun)
        assertEquals(org.sacbase.jetbrains.run.BuildBeforeRun.IF_OUTDATED, org.sacbase.jetbrains.run.BuildBeforeRun.of(null))

        // Settings survive a save / load round trip, including a build mode other than the default.
        configuration.buildBeforeRun = org.sacbase.jetbrains.run.BuildBeforeRun.IF_MISSING
        val element = org.jdom.Element("configuration")
        configuration.writeExternal(element)
        configuration.buildBeforeRun = org.sacbase.jetbrains.run.BuildBeforeRun.IF_OUTDATED
        val copy = org.sacbase.jetbrains.run.SacRunConfigurationType.getInstance()
            .createTemplateConfiguration(fixture.project) as org.sacbase.jetbrains.run.SacRunConfiguration
        copy.readExternal(element)
        assertEquals("one 'two words'", copy.programArguments)
        assertEquals("-check tc", copy.sac2cFlags)
        assertEquals("a chosen build mode is kept", org.sacbase.jetbrains.run.BuildBeforeRun.IF_MISSING, copy.buildBeforeRun)

        val output = com.intellij.execution.process.CapturingProcessHandler(
            org.sacbase.jetbrains.run.SacRunCommands.compileAndRun(configuration),
        ).runProcess(180_000)
        println("Run configuration output (exit ${output.exitCode}): ${output.stdout}${output.stderr}")
        assertEquals("program exit code should pass through", 4, output.exitCode)
        assertTrue(output.stdout.contains("=== Running ./.sac_build/prog ==="))
        assertTrue("program kept for debugging", java.io.File(source.parent.path, ".sac_build/prog").canExecute())

        // Run again after editing the source: the existing program runs, with a note, nothing is rebuilt...
        val edited = java.io.File(source.path)
        edited.writeText(text.replace("return 4;", "return 9;"))
        edited.setLastModified(System.currentTimeMillis() + 5_000)
        fun run(mode: org.sacbase.jetbrains.run.BuildBeforeRun): com.intellij.execution.process.ProcessOutput {
            configuration.buildBeforeRun = mode
            return com.intellij.execution.process.CapturingProcessHandler(org.sacbase.jetbrains.run.SacRunCommands.compileAndRun(configuration)).runProcess(180_000)
        }
        val again = run(org.sacbase.jetbrains.run.BuildBeforeRun.IF_MISSING)
        assertEquals("the old program ran: ${again.stdout}", 4, again.exitCode)
        assertTrue(again.stdout, again.stdout.contains("was changed after") && again.stdout.contains("previous version"))
        assertEquals("never builds", 4, run(org.sacbase.jetbrains.run.BuildBeforeRun.NEVER).exitCode)
        // ...unless the mode says so.
        val outdated = run(org.sacbase.jetbrains.run.BuildBeforeRun.IF_OUTDATED)
        assertEquals("rebuilt because the source is newer: ${outdated.stdout}${outdated.stderr}", 9, outdated.exitCode)
        edited.setLastModified(System.currentTimeMillis() - 60_000)
        val upToDate = run(org.sacbase.jetbrains.run.BuildBeforeRun.IF_OUTDATED)
        assertEquals(9, upToDate.exitCode)
        assertFalse("not rebuilt when up to date: ${upToDate.stdout}", upToDate.stdout.contains("Loading SAC program") || upToDate.stderr.contains("Loading SAC program"))
        edited.writeText(text.replace("return 4;", "return 11;"))
        edited.setLastModified(System.currentTimeMillis() - 60_000)
        assertEquals("always rebuilds", 11, run(org.sacbase.jetbrains.run.BuildBeforeRun.ALWAYS).exitCode)
        configuration.buildBeforeRun = org.sacbase.jetbrains.run.BuildBeforeRun.IF_OUTDATED

        // Debug goes through the native debugger (Native Debugging Support is bundled with CLion).
        val runner = com.intellij.execution.runners.ProgramRunner.getRunner(com.intellij.execution.executors.DefaultDebugExecutor.EXECUTOR_ID, configuration)
        assertTrue("debug runner: $runner", runner is org.sacbase.jetbrains.run.debug.SacDebugRunner)
        val environment = com.intellij.execution.runners.ExecutionEnvironmentBuilder
            .create(com.intellij.execution.executors.DefaultDebugExecutor.getDebugExecutorInstance(), settings).build()
        assertTrue(configuration.getState(environment.executor, environment) is com.jetbrains.cidr.execution.CidrCommandLineState)
    }

    fun testDebugRunsProgramUnderLldb() {
        val source = fixture.addFileToProject("dbg.sac", "int main()\n{\n    return 5;\n}\n").virtualFile
        val settings = org.sacbase.jetbrains.run.SacRunConfigurationProducer.settingsFor(fixture.project, source)
        (settings.configuration as org.sacbase.jetbrains.run.SacRunConfiguration).sac2cFlags = "-noprelude"

        var exitCode: Int? = null
        var debugProcess: com.intellij.xdebugger.XDebugProcess? = null
        fixture.project.messageBus.connect(testRootDisposable).subscribe(
            com.intellij.execution.ExecutionManager.EXECUTION_TOPIC,
            object : com.intellij.execution.ExecutionListener {
                override fun processTerminated(executorId: String, env: com.intellij.execution.runners.ExecutionEnvironment, handler: com.intellij.execution.process.ProcessHandler, code: Int) {
                    exitCode = code
                }

                override fun processStarted(executorId: String, env: com.intellij.execution.runners.ExecutionEnvironment, handler: com.intellij.execution.process.ProcessHandler) {
                    debugProcess = com.intellij.xdebugger.XDebuggerManager.getInstance(fixture.project).debugSessions.firstOrNull()?.debugProcess
                }
            },
        )
        com.intellij.execution.ProgramRunnerUtil.executeConfiguration(settings, com.intellij.execution.executors.DefaultDebugExecutor.getDebugExecutorInstance())
        waitUntil("debugged program to exit", timeoutMs = 180_000) { exitCode != null }
        println("Debug exit code: $exitCode, debug process: $debugProcess")
        assertTrue("runs under the native debugger: $debugProcess", debugProcess is com.jetbrains.cidr.execution.debugger.CidrLocalDebugProcess)
        assertEquals(5, exitCode)
        assertTrue("built with -g", java.io.File(source.parent.path, ".sac_build/dbg").canExecute())
    }

    fun testBuildCompilesWithoutRunning() {
        val source = fixture.addFileToProject("build/me.sac", "// -noprelude\nint main()\n{\n    return 7;\n}\n").virtualFile
        val settings = org.sacbase.jetbrains.run.SacRunConfigurationProducer.settingsFor(fixture.project, source)
        val configuration = settings.configuration as org.sacbase.jetbrains.run.SacRunConfiguration
        val output = com.intellij.execution.process.CapturingProcessHandler(org.sacbase.jetbrains.run.SacBuild.commandLine(configuration)).runProcess(180_000)
        println("Build output (exit ${output.exitCode}): ${output.stdout}${output.stderr}")
        assertEquals("sac2c succeeds; the program (exit code 7) is not run", 0, output.exitCode)
        assertTrue(java.io.File(source.parent.path, ".sac_build/me").canExecute())

        com.intellij.execution.RunManager.getInstance(fixture.project).selectedConfiguration = settings
        val action = com.intellij.openapi.actionSystem.ActionManager.getInstance().getAction("org.sacbase.sac.BuildSelected")
        val event = com.intellij.testFramework.TestActionEvent.createTestEvent(action, com.intellij.openapi.actionSystem.impl.SimpleDataContext.getProjectContext(fixture.project))
        action.update(event)
        assertTrue("toolbar hammer shown for a SaC configuration", event.presentation.isEnabledAndVisible)
        assertEquals("Build 'me'", event.presentation.text)
    }

    fun testModuleBuildGutterCompilesLibraryNextToSource() {
        val text = "// sac2c: -noprelude\nmodule Lib;\n\nexport all;\n\nint one()\n{\n    return 1;\n}\n"
        val module = fixture.addFileToProject("modules/Lib.sac", text).virtualFile
        fixture.configureFromTempProjectFile("modules/Lib.sac")

        val gutters = fixture.findAllGutters()
        println("Module gutters: ${gutters.map { it.tooltipText }}")
        assertEquals("one build marker, on module", 1, gutters.count { it.tooltipText == "Build Lib.sac" })
        assertEquals("module files never run", 0, gutters.count { it.tooltipText == "Run Lib.sac" })

        val moduleFile = java.io.File(module.path)
        val commandLine = org.sacbase.jetbrains.compiler.Sac2cCommands.compile(moduleFile)
        assertFalse("no -o for a module: ${commandLine.parametersList.list}", "-o" in commandLine.parametersList.list)
        assertTrue("flags above module reach sac2c", "-noprelude" in commandLine.parametersList.list)
        val output = com.intellij.execution.process.CapturingProcessHandler(commandLine).runProcess(180_000)
        println("Module build output (exit ${output.exitCode}): ${output.stdout}${output.stderr}")
        assertEquals(0, output.exitCode)
        assertTrue("library goes to host/ next to the source", java.io.File(moduleFile.parentFile, "host").isDirectory)

        // A build-only configuration for a module (or class) is valid: no error, Run and Debug are just hidden.
        val runModule = org.sacbase.jetbrains.run.SacRunConfigurationType.getInstance()
            .createTemplateConfiguration(fixture.project) as org.sacbase.jetbrains.run.SacRunConfiguration
        runModule.sourceFile = moduleFile.path
        runModule.checkConfiguration()
        val classFile = java.io.File(fixture.addFileToProject("modules/Counter.sac", "class Counter;\n\nclasstype int;\n").virtualFile.path)
        runModule.sourceFile = classFile.path
        runModule.checkConfiguration()
        assertNull(com.intellij.execution.runners.ProgramRunner.getRunner(com.intellij.execution.executors.DefaultRunExecutor.EXECUTOR_ID, runModule))

        val program = fixture.addFileToProject("modules/uselib.sac", "// -noprelude\nuse Lib: all;\n\nint main()\n{\n    return one();\n}\n").virtualFile
        val programOutput = com.intellij.execution.process.CapturingProcessHandler(
            org.sacbase.jetbrains.compiler.Sac2cCommands.compile(java.io.File(program.path)),
        ).runProcess(180_000)
        println("Program using Lib (exit ${programOutput.exitCode}): ${programOutput.stdout}${programOutput.stderr}")
        assertEquals("a program next to the module finds it without -L/-T", 0, programOutput.exitCode)
    }

    fun testIfOutdatedRebuildsWhenAModuleChanged() {
        fun moduleText(result: Int) = "// sac2c: -noprelude\nmodule Lib;\n\nexport all;\n\nint one()\n{\n    return $result;\n}\n"
        val module = java.io.File(fixture.addFileToProject("withlib/Lib.sac", moduleText(1)).virtualFile.path)
        fun buildModule() {
            val output = com.intellij.execution.process.CapturingProcessHandler(org.sacbase.jetbrains.compiler.Sac2cCommands.compile(module)).runProcess(180_000)
            assertEquals("module builds: ${output.stdout}${output.stderr}", 0, output.exitCode)
        }
        buildModule()

        val source = fixture.addFileToProject("withlib/main.sac", "// sac2c: -noprelude\nuse Lib: all;\n\nint main()\n{\n    return one();\n}\n").virtualFile
        val configuration = org.sacbase.jetbrains.run.SacRunConfigurationProducer.settingsFor(fixture.project, source)
            .configuration as org.sacbase.jetbrains.run.SacRunConfiguration
        fun run(mode: org.sacbase.jetbrains.run.BuildBeforeRun): com.intellij.execution.process.ProcessOutput {
            configuration.buildBeforeRun = mode
            val output = com.intellij.execution.process.CapturingProcessHandler(org.sacbase.jetbrains.run.SacRunCommands.compileAndRun(configuration)).runProcess(180_000)
            println("Run with $mode (exit ${output.exitCode}): ${output.stdout}${output.stderr}")
            return output
        }
        val program = java.io.File(source.parent.path, ".sac_build/main")
        val past = System.currentTimeMillis() - 60_000
        java.io.File(source.path).setLastModified(past - 60_000)
        // The libraries were just built; make them older than the program will be.
        listOf("host", "tree").flatMap { java.io.File(module.parentFile, it).walk().filter { file -> file.isFile }.toList() }
            .forEach { it.setLastModified(past - 60_000) }

        assertEquals("first run builds the missing program", 1, run(org.sacbase.jetbrains.run.BuildBeforeRun.IF_OUTDATED).exitCode)
        program.setLastModified(past)
        assertEquals(1, run(org.sacbase.jetbrains.run.BuildBeforeRun.IF_OUTDATED).exitCode)
        assertEquals("not rebuilt while sources and modules are older", past, program.lastModified())
        val check = org.sacbase.jetbrains.run.SacRunCommands.outdatedCheckCommand(configuration)!!
        assertEquals("the balloon's check agrees", 1, com.intellij.execution.process.CapturingProcessHandler(check).runProcess(10_000).exitCode)

        // Change and rebuild only the module: the program inlined the old one(), so it must be rebuilt.
        module.writeText(moduleText(2))
        module.setLastModified(past - 60_000)
        buildModule()
        val stale = run(org.sacbase.jetbrains.run.BuildBeforeRun.IF_MISSING)
        assertEquals("the old program still runs without rebuilding", 1, stale.exitCode)
        assertTrue(stale.stdout, stale.stdout.contains("or a module it uses was changed after"))
        assertEquals("the balloon's check sees the module", 0, com.intellij.execution.process.CapturingProcessHandler(check).runProcess(10_000).exitCode)
        assertEquals("rebuilt with the new module", 2, run(org.sacbase.jetbrains.run.BuildBeforeRun.IF_OUTDATED).exitCode)
        assertTrue("program rebuilt", program.lastModified() > past)
    }

    fun testDiagnosticsRebuildAnOutdatedModuleBeforeChecking() {
        // A class built once, then given more functions (one `external`) without building it again:
        // sac2c reads the old library, so a check reported them as "not defined anywhere".
        val header = "// sac2c: -noprelude\nclass Mooi;\n\nclasstype int;\n\nexport all;\n\n"
        val getMooi = "Mooi getMooi()\n{\n    return to_Mooi(1);\n}\n"
        val module = java.io.File(fixture.addFileToProject("stale/Mooi.sac", header + getMooi).virtualFile.path)
        val build = com.intellij.execution.process.CapturingProcessHandler(org.sacbase.jetbrains.compiler.Sac2cCommands.compile(module)).runProcess(180_000)
        assertEquals("module builds: ${build.stdout}${build.stderr}", 0, build.exitCode)
        val libraries = listOf("host", "tree").flatMap { java.io.File(module.parentFile, it).walk().filter { file -> file.isFile }.toList() }
        val past = System.currentTimeMillis() - 120_000
        libraries.forEach { it.setLastModified(past) }
        module.writeText(header + "external int foo(int a);\n\n" + getMooi + "\nMooi raiseMooi(Mooi mooi)\n{\n    return to_Mooi(_add_SxS_(from_Mooi(mooi), 10));\n}\n")

        // `nope` really is undefined: its error shows the check ran.
        openAndWaitForServer(
            "stale/main.sac",
            "// sac2c: -noprelude\nuse Mooi: all;\n\nint main()\n{\n    mooi = raiseMooi(getMooi());\n    x = foo(1);\n    return nope(x);\n}\n",
        )
        var errors = emptyList<String>()
        waitUntil("sac2c diagnostics", timeoutMs = 180_000) {
            errors = fixture.doHighlighting().filter { it.severity.name == "ERROR" }.mapNotNull { it.description }
            errors.any { it.contains("'nope'") }
        }
        println("Diagnostics with an outdated module: $errors")
        assertFalse("functions added to the module are found: $errors", errors.any { it.contains("'raiseMooi'") || it.contains("'foo'") })
        assertTrue("library rebuilt", libraries.any { it.lastModified() > past })
    }

    fun testClassRunConfigurationBuildsLibraryAndCannotRun() {
        val text = "// sac2c: -noprelude\nclass Mooi;\n\nclasstype int;\n\nexport all;\n\nMooi make()\n{\n    return to_Mooi(1);\n}\n"
        val source = fixture.addFileToProject("play/Mooi.sac", text).virtualFile
        val configuration = org.sacbase.jetbrains.run.SacRunConfigurationType.getInstance()
            .createTemplateConfiguration(fixture.project) as org.sacbase.jetbrains.run.SacRunConfiguration
        configuration.sourceFile = source.path
        assertTrue(configuration.buildsLibrary())
        configuration.checkConfiguration() // no red cross on a build-only configuration

        val commandLine = org.sacbase.jetbrains.run.SacBuild.commandLine(configuration)
        assertFalse("no -o for a class: ${commandLine.parametersList.list}", "-o" in commandLine.parametersList.list)
        assertTrue("source flags still reach sac2c", "-noprelude" in commandLine.parametersList.list)
        val output = com.intellij.execution.process.CapturingProcessHandler(commandLine).runProcess(180_000)
        println("Class build output (exit ${output.exitCode}): ${output.stdout}${output.stderr}")
        assertEquals(0, output.exitCode)
        val dir = java.io.File(source.parent.path)
        assertTrue("library goes to host/ next to the source", java.io.File(dir, "host").isDirectory)
        assertFalse("no .sac_build for a class", java.io.File(dir, ".sac_build").exists())

        // No Run or Debug for a class: no runner takes it, and the toolbar hides the disabled buttons.
        val run = com.intellij.execution.executors.DefaultRunExecutor.EXECUTOR_ID
        val debug = com.intellij.execution.executors.DefaultDebugExecutor.EXECUTOR_ID
        assertNull(com.intellij.execution.runners.ProgramRunner.getRunner(run, configuration))
        assertNull(com.intellij.execution.runners.ProgramRunner.getRunner(debug, configuration))
        assertTrue(configuration.hideDisabledExecutorButtons())

        // A program configuration keeps both.
        val program = fixture.addFileToProject("play/prog.sac", "int main()\n{\n    return 0;\n}\n").virtualFile
        val programConfiguration = org.sacbase.jetbrains.run.SacRunConfigurationProducer.settingsFor(fixture.project, program)
            .configuration as org.sacbase.jetbrains.run.SacRunConfiguration
        assertTrue(com.intellij.execution.runners.ProgramRunner.getRunner(run, programConfiguration) is org.sacbase.jetbrains.run.SacRunProgramRunner)
        assertNotNull(com.intellij.execution.runners.ProgramRunner.getRunner(debug, programConfiguration))
        assertFalse(programConfiguration.hideDisabledExecutorButtons())
    }

    fun testRunConfigurationReportsCompileErrors() {
        val source = fixture.addFileToProject("broken.sac", "int main()\n{\n    return nope;\n}\n").virtualFile
        val configuration = org.sacbase.jetbrains.run.SacRunConfigurationProducer.settingsFor(fixture.project, source)
            .configuration as org.sacbase.jetbrains.run.SacRunConfiguration
        val output = com.intellij.execution.process.CapturingProcessHandler(
            org.sacbase.jetbrains.run.SacRunCommands.compileAndRun(configuration),
        ).runProcess(180_000)
        assertTrue(output.exitCode != 0)
        assertTrue(output.stdout.contains("=== Compilation failed"))
    }

    private fun openAndWaitForServer(name: String, text: String) {
        fixture.addFileToProject(name, text)
        fixture.configureFromTempProjectFile(name)
        waitUntil("language server to start") {
            LspClientManager.getInstance(fixture.project).getClients(SacLspIntegrationProvider::class.java)
                .any { it.state.toString() == "Running" }
        }
        // The didOpen for the file can arrive after the server reports Running; wait until the
        // server knows the document (it then returns symbols for it).
        val client = LspClientManager.getInstance(fixture.project).getClients(SacLspIntegrationProvider::class.java).single()
        val identifier = org.eclipse.lsp4j.TextDocumentIdentifier(client.getDocumentIdentifier(fixture.file.virtualFile).uri)
        if (Regex("""\w+\s*\([^)]*\)\s*\{""").containsMatchIn(text)) {
            waitUntil("server to open $name") {
                client.sendRequestSync(15_000) { server ->
                    server.textDocumentService.documentSymbol(org.eclipse.lsp4j.DocumentSymbolParams(identifier))
                }.orEmpty().isNotEmpty()
            }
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
