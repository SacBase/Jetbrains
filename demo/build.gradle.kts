// A development-only plugin that types a scripted SaC session into a sandbox CLion and records
// it as frames for the Marketplace GIF. It is never shipped; scripts/record-demo.sh runs it.
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.intellij.platform")
}

version = "1.0"

repositories {
    mavenCentral()
    intellijPlatform { defaultRepositories() }
}

dependencies {
    intellijPlatform {
        val localPath = providers.gradleProperty("platformLocalPath").orNull
        if (localPath != null) local(localPath)
        else create(providers.gradleProperty("platformType").get(), providers.gradleProperty("platformVersion").get())
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_25
    targetCompatibility = JavaVersion.VERSION_25
}

kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_25) } }

intellijPlatform {
    buildSearchableOptions = false
    instrumentCode = false
}

// The SaC plugin as built by the root project (run `./gradlew buildPlugin` first).
val sacPluginZip = rootProject.layout.buildDirectory.file("distributions/sac-jetbrains-${rootProject.version}.zip")

dependencies {
    intellijPlatform { localPlugin(sacPluginZip.get().asFile.path) }
}

tasks {
    runIde {
        val project = providers.gradleProperty("demoProject").get()
        args(project)
        systemProperty("sac.demo.out", providers.gradleProperty("demoOut").get())
        systemProperty("sac.demo.file", providers.gradleProperty("demoFile").getOrElse("hello.sac"))
        providers.gradleProperty("demoCheck").orNull?.let { systemProperty("sac.demo.check", it) }
        // Extra settings as "key=value,key=value" (sac.demo.scene, sac.demo.width, ...).
        providers.gradleProperty("demoProps").orNull?.split(',')?.filter { '=' in it }?.forEach {
            systemProperty(it.substringBefore('='), it.substringAfter('='))
        }
        systemProperty("idea.trust.all.projects", "true")
        systemProperty("ide.show.tips.on.startup.default.value", "false")
        systemProperty("jb.consents.confirmation.enabled", "false")
        systemProperty("jb.privacy.policy.text", "<!--999.999-->")
        systemProperty("idea.initially.ask.config", "never")
        // The sandbox reports every logged error in a balloon that would cover the editor.
        systemProperty("idea.fatal.error.notification", "disabled")
    }
}
