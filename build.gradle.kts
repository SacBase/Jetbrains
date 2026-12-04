import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.jvm") version "2.4.21"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = providers.gradleProperty("pluginGroup").get()
version = providers.gradleProperty("pluginVersion").get()

/** The VS Code extension checkout that holds the shared language server, grammars and docs. */
val sacVscodeDir: File = file(providers.gradleProperty("sacVscodeDir").get())
if (!sacVscodeDir.resolve("src/lsp-server/server.ts").isFile) {
    throw GradleException(
        "SaC VS Code extension sources not found in $sacVscodeDir. " +
            "Run `git submodule update --init` (or pass -PsacVscodeDir=<path to a vscode checkout>).",
    )
}
val languageServerDir: File = file("language-server")
val bundledServerFile = layout.buildDirectory.file("language-server/server.js")
val textMateBundleDir = layout.buildDirectory.dir("textmate/sac")

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    intellijPlatform {
        val localPath = providers.gradleProperty("platformLocalPath").orNull
        if (localPath != null) {
            local(localPath)
        } else {
            create(
                IntelliJPlatformType.fromCode(providers.gradleProperty("platformType").get()),
                providers.gradleProperty("platformVersion").get(),
            )
        }
        bundledPlugin("org.jetbrains.plugins.textmate")
        bundledPlugin("com.intellij.nativeDebug")
        testBundledPlugin("tanvd.grazi")
        pluginVerifier()
        testFramework(TestFrameworkType.Platform)
    }
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.opentest4j:opentest4j:1.3.0")
}

java {
    sourceCompatibility = JavaVersion.VERSION_25
    targetCompatibility = JavaVersion.VERSION_25
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_25)
    }
}

intellijPlatform {
    pluginConfiguration {
        ideaVersion {
            sinceBuild = providers.gradleProperty("pluginSinceBuild")
            untilBuild = providers.gradleProperty("pluginUntilBuild").map { it.ifBlank { null } }
        }
        changeNotes = providers.fileContents(layout.projectDirectory.file("CHANGES.html")).asText
    }
    buildSearchableOptions = false

    pluginVerification {
        ides {
            val localPath = providers.gradleProperty("platformLocalPath").orNull
            if (localPath != null) {
                local(file(localPath))
            } else {
                create(
                    IntelliJPlatformType.fromCode(providers.gradleProperty("platformType").get()),
                    providers.gradleProperty("platformVersion").get(),
                )
            }
        }
    }
}

/** Installs the npm dependencies of the language server wrapper (esbuild + vscode-languageserver). */
val installLanguageServerDeps = tasks.register<Exec>("installLanguageServerDeps") {
    group = "sac"
    description = "Runs npm ci for the bundled language server."
    workingDir = languageServerDir
    commandLine("npm", "ci", "--no-audit", "--no-fund")
    inputs.file(languageServerDir.resolve("package-lock.json"))
    outputs.dir(languageServerDir.resolve("node_modules"))
}

/** Bundles the SaC language server (VS Code extension sources + JetBrains entry) into one JS file. */
val bundleLanguageServer = tasks.register<Exec>("bundleLanguageServer") {
    group = "sac"
    description = "Bundles the SaC language server with esbuild."
    dependsOn(installLanguageServerDeps)
    workingDir = languageServerDir
    val outFile = bundledServerFile.get().asFile
    commandLine("node", "build.mjs", "--vscode", sacVscodeDir.absolutePath, "--out", outFile.absolutePath)
    inputs.dir(languageServerDir.resolve("src"))
    inputs.file(languageServerDir.resolve("build.mjs"))
    inputs.dir(sacVscodeDir.resolve("src"))
    outputs.file(outFile)
}

/**
 * Builds a TextMate bundle (VS Code layout) from the extension's grammars and language
 * configuration. The TextMate plugin reads a trimmed package.json containing only what it needs.
 */
val generateTextMateBundle = tasks.register("generateTextMateBundle") {
    group = "sac"
    description = "Assembles the SaC TextMate bundle from the VS Code extension."
    val vscodeDir = sacVscodeDir
    val outputDir = textMateBundleDir.get().asFile
    inputs.file(vscodeDir.resolve("package.json"))
    inputs.file(vscodeDir.resolve("language-configuration.json"))
    inputs.dir(vscodeDir.resolve("syntaxes"))
    outputs.dir(outputDir)

    doLast {
        outputDir.deleteRecursively()
        outputDir.mkdirs()

        @Suppress("UNCHECKED_CAST")
        val manifest = JsonSlurper().parse(vscodeDir.resolve("package.json")) as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val contributes = manifest["contributes"] as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val grammars = (contributes["grammars"] as List<Map<String, Any?>>)
            // Injections into C and Markdown would leak into CLion's own editors; keep the SaC languages only.
            .filter { it["language"] != null && it["injectTo"] == null }

        val trimmed = linkedMapOf(
            "name" to manifest["name"],
            "displayName" to manifest["displayName"],
            "version" to manifest["version"],
            "contributes" to linkedMapOf(
                "languages" to contributes["languages"],
                "grammars" to grammars,
                // Snippets become Live Templates instead (see generateLiveTemplates).
            ),
        )
        outputDir.resolve("package.json").writeText(JsonOutput.prettyPrint(JsonOutput.toJson(trimmed)))

        vscodeDir.resolve("language-configuration.json").copyTo(outputDir.resolve("language-configuration.json"))
        vscodeDir.resolve("syntaxes").copyRecursively(outputDir.resolve("syntaxes"))
        SacGrammarAdditions.apply(outputDir.resolve("syntaxes/sac.tmLanguage.json"))
    }
}

/**
 * Reserved words of the sac2c lexer (src/libsac2c/scanparse/keywords.def) that the vendored VS Code
 * grammar does not highlight yet. Applied to the bundled copy so the submodule stays untouched;
 * upstream SacBase/vscode should get the same change in syntaxes/sac.tmLanguage.json.
 */
object SacGrammarAdditions {
    /** Attributes that can start a function definition or declaration (parser.c, handle_function). */
    private const val FUNCTION_ATTRIBUTES = "inline|noinline|specialize|thread"

    /** Other statement/declaration keywords: with-loops, `local with`, module headers, spawn, ... */
    private const val EXTRA_KEYWORDS = "with|local|module|builtin|nested|deprecated|spawn|rspawn"

    /** Basic types; the grammar only knew the C ones (C itself covers short, long and unsigned). */
    private const val GRAMMAR_TYPES = "int|bool|char|float|double|void"
    private const val ALL_TYPES = "$GRAMMAR_TYPES|byte|ubyte|short|ushort|uint|longlong|ulonglong|long|ulong|floatvec|SACarg"

    /** Every pragma handle_pragmas accepts. */
    private const val PRAGMAS = "linkobj|linksign|linkwith|linkname|cudalinkname|header|sacarg|effect|ctype|gpumem|" +
        "gpukernel|nocuda|noinline|copyfun|freefun|refcounting|refcountdots|mutcthreadfun|wlcomp|safe"

    /** Begin/end rules that can span a comment: function headers, import lists and shape calls. */
    private val RULES_SPANNING_COMMENTS = listOf("sac-functions", "sac-module-imports", "sac-shape-function-calls")

    fun apply(grammarFile: File) {
        var text = grammarFile.readText()
        // Types appear in several begin/match regexes (types, shaped types, function headers).
        check(text.contains(GRAMMAR_TYPES)) { "sac.tmLanguage.json no longer lists `$GRAMMAR_TYPES`; update SacGrammarAdditions" }
        text = text.replace(GRAMMAR_TYPES, ALL_TYPES)

        @Suppress("UNCHECKED_CAST")
        val grammar = JsonSlurper().parseText(text) as MutableMap<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val repository = grammar["repository"] as MutableMap<String, Any?>

        // The function-header rules run from the return type to `{` and only match shapes and the name
        // inside, so a comment after the parameters (`int f(int a) // note`) was not a comment.
        repository["sac-comments"] = mapOf(
            "patterns" to listOf(
                mapOf(
                    "name" to "comment.block.sac",
                    "begin" to "/\\*",
                    "beginCaptures" to mapOf("0" to mapOf("name" to "punctuation.definition.comment.begin.sac")),
                    "end" to "\\*/",
                    "endCaptures" to mapOf("0" to mapOf("name" to "punctuation.definition.comment.end.sac")),
                    // One token per word, so hover and brace highlights cover a word, not the whole comment.
                    "patterns" to listOf(mapOf("name" to "comment.word.sac", "match" to "(?:[^\\s*]|\\*(?!/))+")),
                ),
                mapOf("name" to "comment.line.double-slash.sac", "match" to "//.*$"),
            ),
        )
        for (ruleName in RULES_SPANNING_COMMENTS) {
            @Suppress("UNCHECKED_CAST")
            val rules = (repository.getValue(ruleName) as Map<String, Any?>)["patterns"] as List<MutableMap<String, Any?>>
            for (rule in rules.filter { it.containsKey("begin") }) {
                @Suppress("UNCHECKED_CAST")
                val patterns = (rule["patterns"] as List<Any?>?).orEmpty()
                rule["patterns"] = listOf(mapOf("include" to "#sac-comments")) + patterns
            }
        }

        // Without these, the text between the header's matches is one token (`(Mooi m, `), and the TextMate brace
        // matcher, which takes any token that starts with `(` or ends with `)` as a brace, highlighted it whole.
        // Splitting identifiers into tokens of their own also keeps hover and brace highlights to one word.
        repository["sac-header-punctuation"] = mapOf(
            "patterns" to listOf(
                mapOf("name" to "punctuation.section.parens.begin.bracket.round.sac", "match" to "\\("),
                mapOf("name" to "punctuation.section.parens.end.bracket.round.sac", "match" to "\\)"),
                mapOf("name" to "punctuation.separator.delimiter.sac", "match" to ","),
                mapOf("name" to "meta.identifier.sac", "match" to "[A-Za-z_]\\w*"),
            ),
        )
        @Suppress("UNCHECKED_CAST")
        val headerRules = (repository.getValue("sac-functions") as Map<String, Any?>)["patterns"] as List<MutableMap<String, Any?>>
        for (rule in headerRules.filter { it.containsKey("begin") }) {
            @Suppress("UNCHECKED_CAST")
            rule["patterns"] = (rule["patterns"] as List<Any?>?).orEmpty() + mapOf("include" to "#sac-header-punctuation")
        }

        repository["sac-function-attributes"] = mapOf(
            "patterns" to listOf(mapOf("name" to "storage.modifier.sac", "match" to "\\b($FUNCTION_ATTRIBUTES)\\b")),
        )
        @Suppress("UNCHECKED_CAST")
        val keywords = (repository["sac-keywords"] as Map<String, Any?>)["patterns"] as MutableList<Any?>
        keywords += mapOf("name" to "keyword.control.sac", "match" to "\\b($EXTRA_KEYWORDS)\\b")

        @Suppress("UNCHECKED_CAST")
        val pragma = ((repository["sac-pragmas"] as Map<String, Any?>)["patterns"] as List<MutableMap<String, Any?>>).single()
        pragma["match"] = "#\\s*pragma\\s+($PRAGMAS)\\b"

        // Include the attributes right before the keywords, both at top level and in the source.sac injection.
        @Suppress("UNCHECKED_CAST")
        val injections = grammar["injections"] as Map<String, Map<String, Any?>>
        @Suppress("UNCHECKED_CAST")
        val patternLists = listOf(grammar["patterns"], injections.getValue("L:source.sac - comment - string")["patterns"])
            .map { it as MutableList<Map<String, Any?>> }
        for (patterns in patternLists) {
            val index = patterns.indexOfFirst { it["include"] == "#sac-keywords" }
            check(index >= 0) { "sac.tmLanguage.json pattern list without #sac-keywords" }
            patterns.add(index, mapOf("include" to "#sac-function-attributes"))
        }

        grammarFile.writeText(JsonOutput.prettyPrint(JsonOutput.toJson(grammar)))
    }
}

// ---------------------------------------------------------------------------------------------
// VS Code snippets -> IntelliJ Live Templates
// ---------------------------------------------------------------------------------------------

/** VS Code snippet parsing and conversion (an object, so task actions do not capture the script). */
object VsCodeSnippets {
    /** A parsed piece of a VS Code snippet body. */
    sealed interface SnippetPart {
        data class Text(val value: String) : SnippetPart
        data class Tabstop(val index: Int, val default: List<SnippetPart>, val choices: List<String> = emptyList()) : SnippetPart
    }

    /** Parses `${1:default}`, `${1|a,b|}`, `$1`, `${0}` and `\$` escapes (nested placeholders allowed). */
    fun parseSnippet(body: String): List<SnippetPart> {
        var pos = 0
        fun parse(untilBrace: Boolean): List<SnippetPart> {
            val parts = mutableListOf<SnippetPart>()
            val text = StringBuilder()
            fun flush() { if (text.isNotEmpty()) { parts += SnippetPart.Text(text.toString()); text.clear() } }
            while (pos < body.length) {
                val c = body[pos]
                when {
                    c == '\\' && pos + 1 < body.length && body[pos + 1] in "$}\\" -> { text.append(body[pos + 1]); pos += 2 }
                    untilBrace && c == '}' -> { pos++; flush(); return parts }
                    c == '$' && pos + 1 < body.length && body[pos + 1].isDigit() -> {
                        val start = pos + 1
                        pos = start
                        while (pos < body.length && body[pos].isDigit()) pos++
                        flush(); parts += SnippetPart.Tabstop(body.substring(start, pos).toInt(), emptyList())
                    }
                    c == '$' && body.startsWith("\${", pos) && pos + 2 < body.length && body[pos + 2].isDigit() -> {
                        pos += 2
                        val start = pos
                        while (pos < body.length && body[pos].isDigit()) pos++
                        val index = body.substring(start, pos).toInt()
                        flush()
                        when {
                            body.startsWith(":", pos) -> { pos++; parts += SnippetPart.Tabstop(index, parse(untilBrace = true)) }
                            body.startsWith("|", pos) -> {
                                val end = body.indexOf("|}", pos + 1)
                                val choices = body.substring(pos + 1, end).split(',')
                                pos = end + 2
                                parts += SnippetPart.Tabstop(index, listOf(SnippetPart.Text(choices.first())), choices)
                            }
                            else -> { pos++; parts += SnippetPart.Tabstop(index, emptyList()) }
                        }
                    }
                    else -> { text.append(c); pos++ }
                }
            }
            flush()
            return parts
        }
        return parse(untilBrace = false)
    }

    fun plainText(parts: List<SnippetPart>): String = parts.joinToString("") {
        when (it) {
            is SnippetPart.Text -> it.value
            is SnippetPart.Tabstop -> plainText(it.default)
        }
    }

    /** [base] with [overrides] applied: same name replaces in place, new names go after their predecessor in [overrides]. */
    fun merge(base: Map<String, Map<String, Any?>>, overrides: Map<String, Map<String, Any?>>): Map<String, Map<String, Any?>> {
        val names = base.keys.toMutableList()
        var previous: String? = null
        for (name in overrides.keys) {
            if (name !in names) names.add(previous?.let { names.indexOf(it) + 1 } ?: names.size, name)
            previous = name
        }
        return names.associateWith { overrides[it] ?: base.getValue(it) }
    }

    fun xmlAttr(value: String): String = value
        .replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;").replace("\n", "&#10;").replace("\t", "&#9;")

    /**
     * One `<template>` per usable prefix. Tab stops become variables `$VARn$` (same number = same
     * variable, tab order by number), `$0` becomes `$END$`, and a `$0` default stays as text before it.
     */
    fun liveTemplatesXml(snippets: Map<String, Map<String, Any?>>, contextId: String): String {
        val out = StringBuilder("<templateSet group=\"SaC\">\n")
        for ((name, snippet) in snippets) {
            val prefixes = when (val prefix = snippet["prefix"]) {
                is String -> listOf(prefix)
                is List<*> -> prefix.filterIsInstance<String>()
                else -> emptyList()
            }.filter { Regex("[A-Za-z_][A-Za-z0-9_]*").matches(it) }
            val body = when (val raw = snippet["body"]) {
                is String -> raw
                is List<*> -> raw.joinToString("\n")
                else -> continue
            }

            val defaults = sortedMapOf<Int, SnippetPart.Tabstop>()
            val text = StringBuilder()
            fun render(parts: List<SnippetPart>) {
                for (part in parts) when (part) {
                    is SnippetPart.Text -> text.append(part.value.replace("$", "$$"))
                    is SnippetPart.Tabstop -> if (part.index == 0) {
                        render(part.default)
                        text.append("\$END$")
                    } else {
                        if (part.index !in defaults || (defaults.getValue(part.index).default.isEmpty() && part.default.isNotEmpty())) {
                            defaults[part.index] = part
                        }
                        text.append("\$VAR${part.index}$")
                    }
                }
            }
            render(parseSnippet(body))

            val description = (snippet["description"] as? String) ?: name
            for (prefix in prefixes) {
                out.append("  <template name=\"${xmlAttr(prefix)}\" value=\"${xmlAttr(text.toString())}\" description=\"${xmlAttr(description)}\" toReformat=\"false\" toShortenFQNames=\"false\">\n")
                for ((index, tabstop) in defaults) {
                    val expression = if (tabstop.choices.isNotEmpty()) "enum(${tabstop.choices.joinToString(",") { "\"$it\"" }})" else ""
                    val default = "\"${plainText(tabstop.default).replace("\"", "\\\"")}\""
                    out.append("    <variable name=\"VAR$index\" expression=\"${xmlAttr(expression)}\" defaultValue=\"${xmlAttr(default)}\" alwaysStopAt=\"true\"/>\n")
                }
                out.append("    <context>\n      <option name=\"$contextId\" value=\"true\"/>\n    </context>\n  </template>\n")
            }
        }
        return out.append("</templateSet>\n").toString()
    }
}

val liveTemplatesDir = layout.buildDirectory.dir("generated/liveTemplates")

/** Converts the extension's snippets to Live Templates (abbreviation + Tab, Cmd+J). */
val generateLiveTemplates = tasks.register("generateLiveTemplates") {
    group = "sac"
    description = "Converts the VS Code snippets into IntelliJ Live Templates."
    val snippetsFile = sacVscodeDir.resolve("snippets/sac.code-snippets")
    // Corrected and extra snippets (same format, meant for upstream SacBase/vscode): an entry with
    // the same name replaces the vendored one, a new one follows the entry before it in this file.
    val overridesFile = file("snippets/sac-overrides.code-snippets")
    val outputDir = liveTemplatesDir.get().asFile
    inputs.file(snippetsFile)
    inputs.file(overridesFile)
    outputs.dir(outputDir)

    doLast {
        @Suppress("UNCHECKED_CAST")
        val snippets = JsonSlurper().parse(snippetsFile) as Map<String, Map<String, Any?>>
        @Suppress("UNCHECKED_CAST")
        val overrides = JsonSlurper().parse(overridesFile) as Map<String, Map<String, Any?>>
        val target = outputDir.resolve("liveTemplates/SaC.xml")
        target.parentFile.mkdirs()
        target.writeText(VsCodeSnippets.liveTemplatesXml(VsCodeSnippets.merge(snippets, overrides), "SAC"))
    }
}

sourceSets {
    main {
        resources.srcDir(liveTemplatesDir)
    }
}

tasks.named("processResources") {
    dependsOn(generateLiveTemplates)
}

/** Adds the language server, TextMate bundle and hover docs next to the plugin jar. */
fun org.jetbrains.intellij.platform.gradle.tasks.PrepareSandboxTask.addSacResources() {
    dependsOn(bundleLanguageServer, generateTextMateBundle)
    val pluginDirName = project.name
    from(bundledServerFile) { into("$pluginDirName/language-server") }
    from(textMateBundleDir) { into("$pluginDirName/textmate/sac") }
    // Hover documentation is looked up under <extensionPath>/docs by the language server.
    from(sacVscodeDir.resolve("docs")) {
        into("$pluginDirName/docs")
        exclude("private/**")
    }
}

tasks {
    prepareSandbox { addSacResources() }
    prepareTestSandbox { addSacResources() }
    test {
        systemProperty("idea.log.debug.categories", "#com.intellij.platform.lsp")
    }
}
