package org.sacbase.jetbrains.run

import com.intellij.execution.ExecutionException
import com.intellij.execution.Executor
import com.intellij.execution.configurations.CommandLineState
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.LocatableConfigurationBase
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RuntimeConfigurationError
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.process.KillableColoredProcessHandler
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessTerminatedListener
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import org.sacbase.jetbrains.SacPlugin
import org.sacbase.jetbrains.settings.SacSettings
import java.io.File

/**
 * A saved way to run a SaC program: the source file, sac2c flags, program arguments, working
 * directory and environment. Run compiles and then runs the program in one console; Debug (with
 * the Native Debugging Support plugin, as in CLion) compiles with `-g` and starts the program under
 * LLDB.
 */
class SacRunConfiguration(project: Project, factory: ConfigurationFactory, name: String) :
    LocatableConfigurationBase<SacRunConfigurationOptions>(project, factory, name) {

    public override fun getOptions(): SacRunConfigurationOptions = super.getOptions() as SacRunConfigurationOptions

    var sourceFile: String
        get() = options.sourceFile.orEmpty()
        set(value) { options.sourceFile = value }
    var sac2cFlags: String
        get() = options.sac2cFlags.orEmpty()
        set(value) { options.sac2cFlags = value }
    var useSourceFlags: Boolean
        get() = options.useSourceFlags
        set(value) { options.useSourceFlags = value }
    var alwaysRebuild: Boolean
        get() = options.alwaysRebuild
        set(value) { options.alwaysRebuild = value }
    var programArguments: String
        get() = options.programArguments.orEmpty()
        set(value) { options.programArguments = value }
    var workingDirectory: String
        get() = options.workingDirectory.orEmpty()
        set(value) { options.workingDirectory = value }
    var envs: Map<String, String>
        get() = options.envs
        set(value) {
            options.envs.clear()
            options.envs.putAll(value)
        }
    var passParentEnvs: Boolean
        get() = options.passParentEnvs
        set(value) { options.passParentEnvs = value }
    var outputDirectory: String
        get() = options.outputDirectory.orEmpty()
        set(value) { options.outputDirectory = value }

    /** The source file as an absolute path, or null when none is set. */
    fun sourcePath(): File? = sourceFile.takeIf { it.isNotBlank() }?.let { File(SacSettings.resolvePath(it, project)) }

    override fun getConfigurationEditor(): SettingsEditor<out RunConfiguration> = SacRunSettingsEditor(project)

    override fun suggestedName(): String? = sourcePath()?.nameWithoutExtension

    override fun checkConfiguration() {
        val source = sourcePath() ?: throw RuntimeConfigurationError("Choose the SaC file to run")
        if (!source.isFile) {
            throw RuntimeConfigurationError("SaC file not found: $source")
        }
        if (!source.name.endsWith(".${SacPlugin.SAC_EXTENSION}", ignoreCase = true)) {
            throw RuntimeConfigurationError("${source.name} is not a .sac file")
        }
    }

    override fun getState(executor: Executor, environment: ExecutionEnvironment): RunProfileState {
        if (executor.id == DefaultDebugExecutor.EXECUTOR_ID) {
            val support = DEBUG_SUPPORT.extensionList.firstOrNull()
                ?: throw ExecutionException("Debugging SaC programs needs the Native Debugging Support plugin (bundled with CLion).")
            return support.createState(this, environment)
        }
        return object : CommandLineState(environment) {
            override fun startProcess(): ProcessHandler {
                val handler = KillableColoredProcessHandler(SacRunCommands.compileAndRun(this@SacRunConfiguration))
                ProcessTerminatedListener.attach(handler)
                handler.addProcessListener(refreshOutputOnExit())
                return handler
            }
        }
    }

    /** Shows the compiled program and generated C in the project view once the process ends. */
    fun refreshOutputOnExit(): com.intellij.execution.process.ProcessListener = object : com.intellij.execution.process.ProcessListener {
        override fun processTerminated(event: com.intellij.execution.process.ProcessEvent) {
            val dir = SacRunCommands.outputDirectory(this@SacRunConfiguration)
            LocalFileSystem.getInstance().refreshAndFindFileByIoFile(dir.parentFile)?.let { VfsUtil.markDirtyAndRefresh(true, true, true, it) }
        }
    }

    companion object {
        const val DEFAULT_OUTPUT_DIRECTORY = ".sac-build"

        val DEBUG_SUPPORT: ExtensionPointName<SacDebugSupport> = ExtensionPointName.create("org.sacbase.sac.debugSupport")
    }
}

/** Starts a [SacRunConfiguration] under a native debugger; implemented in the optional nativeDebug part of the plugin. */
interface SacDebugSupport {
    fun createState(configuration: SacRunConfiguration, environment: ExecutionEnvironment): RunProfileState
}

/** Builds the command lines a [SacRunConfiguration] runs. */
object SacRunCommands {

    fun source(configuration: SacRunConfiguration): File {
        val source = configuration.sourcePath() ?: throw ExecutionException("No SaC file set in run configuration '${configuration.name}'")
        if (!source.isFile) {
            throw ExecutionException("SaC file not found: $source")
        }
        return source
    }

    /** Absolute output directory; relative settings are under the source file's directory. */
    fun outputDirectory(configuration: SacRunConfiguration): File {
        val source = configuration.sourcePath() ?: return File(configuration.project.basePath ?: ".")
        val value = configuration.outputDirectory.trim().ifEmpty { SacRunConfiguration.DEFAULT_OUTPUT_DIRECTORY }
        val expanded = if (value == "~" || value.startsWith("~/")) System.getProperty("user.home") + value.substring(1) else value
        val dir = File(expanded)
        return (if (dir.isAbsolute) dir else File(source.parentFile, expanded)).normalize()
    }

    /** The program as sac2c names it (`foo` for `foo.sac`, or `a` with `OutputBase: a`). */
    fun programFile(configuration: SacRunConfiguration): File =
        File(outputDirectory(configuration), org.sacbase.jetbrains.compiler.Sac2cCommands.outputBaseName(source(configuration)))

    /**
     * Output path as given to sac2c, which runs in the source directory. Inside WSL or Docker only
     * the source directory is shared, so the output must be below it there.
     */
    private fun outputArgument(configuration: SacRunConfiguration, local: Boolean): String {
        val source = source(configuration)
        val program = programFile(configuration)
        val relative = program.relativeToOrNull(source.parentFile)?.path?.takeUnless { it.startsWith("..") }
        return when {
            relative != null -> relative.replace(File.separatorChar, '/')
            local -> program.absolutePath
            else -> throw ExecutionException("With the WSL or Docker backend the output directory must be inside ${source.parentFile}")
        }
    }

    /** sac2c arguments: global extra args, the file's `// sac2c:` flags, this configuration's flags, then `-o` and the file. */
    fun sac2cArgs(configuration: SacRunConfiguration, debug: Boolean, local: Boolean): List<String> {
        val source = source(configuration)
        return buildList {
            addAll(SacSettings.getInstance().extraArgs)
            if (configuration.useSourceFlags) addAll(org.sacbase.jetbrains.compiler.Sac2cCommands.sourceFlags(source))
            addAll(SacSettings.splitArgs(configuration.sac2cFlags))
            if (debug && "-g" !in this) add("-g")
            addAll(listOf("-o", outputArgument(configuration, local), source.name))
        }
    }

    private fun backend(): String = SacSettings.getInstance().state.executionBackend ?: "local"

    fun workingDirectory(configuration: SacRunConfiguration): File =
        configuration.workingDirectory.takeIf { it.isNotBlank() }
            ?.let { File(SacSettings.resolvePath(it, configuration.project)) }
            ?: source(configuration).parentFile

    /** Local sac2c invocation, used before debugging. */
    fun compile(configuration: SacRunConfiguration, debug: Boolean): GeneralCommandLine {
        val source = source(configuration)
        outputDirectory(configuration).mkdirs()
        return with(org.sacbase.jetbrains.compiler.Sac2cCommands) {
            GeneralCommandLine(listOf(localSac2c(source)) + sac2cArgs(configuration, debug, local = true)).inDirectoryOf(source)
        }
    }

    /** The compiled program with its arguments, working directory and environment (local backend). */
    fun program(configuration: SacRunConfiguration): GeneralCommandLine =
        GeneralCommandLine(listOf(programFile(configuration).absolutePath) + SacSettings.splitArgs(configuration.programArguments))
            .withWorkDirectory(workingDirectory(configuration))
            .withEnvironmentOf(configuration)

    private fun GeneralCommandLine.withEnvironmentOf(configuration: SacRunConfiguration): GeneralCommandLine =
        withEnvironment(configuration.envs).withParentEnvironmentType(
            if (configuration.passParentEnvs) GeneralCommandLine.ParentEnvironmentType.CONSOLE else GeneralCommandLine.ParentEnvironmentType.NONE,
        )

    /**
     * One shell script that runs the program, compiling it first when it does not exist yet (or
     * always, with "Always rebuild before run"), so compiler errors and program output share the
     * console. The exit code is the compiler's on failure, else the program's.
     */
    fun compileAndRun(configuration: SacRunConfiguration): GeneralCommandLine {
        val source = source(configuration)
        val backend = backend()
        val local = backend == "local"
        val commands = org.sacbase.jetbrains.compiler.Sac2cCommands
        val q = commands::shellQuote
        val sac2c = if (local) commands.localSac2c(source) else commands.remoteSac2c()
        val output = outputArgument(configuration, local)
        val outputDir = output.substringBeforeLast('/', ".")
        val programPath = if (output.startsWith("/")) output else "./$output"
        val compileArgs = listOf(sac2c) + sac2cArgs(configuration, debug = false, local = local)
        val programArgs = SacSettings.splitArgs(configuration.programArguments)

        if (local && com.intellij.openapi.util.SystemInfo.isWindows) {
            outputDirectory(configuration).mkdirs()
            val quote = { arg: String -> "\"$arg\"" }
            val exe = programFile(configuration).absolutePath + ".exe"
            val compile = compileArgs.joinToString(" ", transform = quote)
            val run = (listOf(exe) + programArgs).joinToString(" ", transform = quote)
            val script = if (configuration.alwaysRebuild || !java.io.File(exe).exists()) "$compile && $run" else run
            return GeneralCommandLine("cmd.exe", "/c", script).withWorkDirectory(source.parentFile).withEnvironmentOf(configuration)
        }

        val workDir = if (local) q(workingDirectory(configuration).absolutePath) else "."
        val program = if (local) programFile(configuration).absolutePath else programPath
        // Without "Always rebuild", an existing program runs as it is (Build recompiles it).
        val build = listOf(
            "mkdir -p ${q(outputDir)}",
            compileArgs.joinToString(" ") { q(it) },
            "status=\$?",
            "if [ \$status -ne 0 ]; then printf '\\n=== Compilation failed (exit code %s) ===\\n' \$status; exit \$status; fi",
        ).joinToString("\n")
        val builtProgram = q(if (local) programFile(configuration).absolutePath else programPath)
        val script = listOf(
            if (configuration.alwaysRebuild) build
            else "if [ -x $builtProgram ]; then printf '=== %s exists, not rebuilding (use Build to recompile) ===\\n' ${q(programPath)}; else\n$build\nfi",
            "printf '\\n=== Running %s ===\\n\\n' ${q(programPath)}",
            "cd $workDir || exit 1",
            "exec " + (listOf(program) + programArgs).joinToString(" ") { q(it) },
        ).joinToString("\n")

        return when (backend) {
            "wsl" -> commands.inWsl(source, listOf("sh", "-c", script))
            "docker" -> commands.inDocker(source, listOf("sh", "-c", script))
            else -> GeneralCommandLine("/bin/sh", "-c", script).withWorkDirectory(source.parentFile).withEnvironmentOf(configuration)
        }
    }
}
