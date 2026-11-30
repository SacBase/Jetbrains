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
            untilBuild = provider { null }
        }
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
 * Builds a TextMate bundle (VS Code layout) from the extension's grammars, snippets and language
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
    inputs.dir(vscodeDir.resolve("snippets"))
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
                "snippets" to contributes["snippets"],
            ),
        )
        outputDir.resolve("package.json").writeText(JsonOutput.prettyPrint(JsonOutput.toJson(trimmed)))

        vscodeDir.resolve("language-configuration.json").copyTo(outputDir.resolve("language-configuration.json"))
        vscodeDir.resolve("syntaxes").copyRecursively(outputDir.resolve("syntaxes"))
        vscodeDir.resolve("snippets").copyRecursively(outputDir.resolve("snippets"))
    }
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
