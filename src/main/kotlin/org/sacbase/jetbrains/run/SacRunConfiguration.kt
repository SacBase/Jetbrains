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
    LocatableConfigurationBase<SacRunConfigurationOptions>(project, factory, name),
    com.intellij.execution.runners.RunConfigurationWithSuppressedDefaultRunAction {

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
    var buildBeforeRun: BuildBeforeRun
        get() = BuildBeforeRun.of(options.buildBeforeRun)
        set(value) { options.buildBeforeRun = value.id }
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

    /** True when the SaC file is a module or class: Build makes a library next to it, and there is nothing to run. */
    fun buildsLibrary(): Boolean {
        val source = sourcePath() ?: return false
        return source.isFile && libraryKind(source) != null
    }

    /** Run and Debug cannot start a library, so the toolbar hides their buttons instead of greying them out. */
    override fun hideDisabledExecutorButtons(): Boolean = buildsLibrary()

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
        val libraryKind = libraryKind(source)
        if (libraryKind != null) {
            throw RuntimeConfigurationError("${source.name} is a $libraryKind, so it can't be run. Build it with the hammer next to `$libraryKind`.")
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
                notifyIfOutdated()
                val handler = KillableColoredProcessHandler(SacRunCommands.compileAndRun(this@SacRunConfiguration))
                ProcessTerminatedListener.attach(handler)
                handler.addProcessListener(refreshOutputOnExit())
                return handler
            }
        }
    }

    /**
     * When Run is about to start a program older than its source or a module it uses (and the build mode will not
     * rebuild it), a friendly balloon offers to build and run, or to rebuild outdated programs
     * from now on. Nothing blocks: the old program runs meanwhile.
     */
    private fun notifyIfOutdated() {
        val mode = buildBeforeRun
        if (mode != BuildBeforeRun.NEVER && mode != BuildBeforeRun.IF_MISSING) return
        val source = sourcePath() ?: return
        val program = runCatching { SacRunCommands.programFile(this) }.getOrNull() ?: return
        if (!program.exists()) return

        val check = runCatching { SacRunCommands.outdatedCheckCommand(this) }.getOrNull()
        if (check == null) {
            if (source.lastModified() > program.lastModified()) showOutdated(source, program)
            return
        }
        // Asking sac2c for the modules takes a moment, so the check runs beside the program.
        com.intellij.openapi.application.ApplicationManager.getApplication().executeOnPooledThread {
            val output = com.intellij.execution.process.CapturingProcessHandler(check).runProcess(10_000)
            val isOutdated = !output.isTimeout && output.exitCode == 0
            if (isOutdated) showOutdated(source, program)
        }
    }

    private fun showOutdated(source: File, program: File) {
        val configuration = this
        val notification = com.intellij.notification.NotificationGroupManager.getInstance().getNotificationGroup("SaC").createNotification(
            "${source.name} or a module it uses changed since its last build",
            "Running the previous version of ${program.name}.",
            com.intellij.notification.NotificationType.INFORMATION,
        )
        notification.addAction(com.intellij.notification.NotificationAction.createSimpleExpiring("Build and run") {
            runCatching {
                val handler = KillableColoredProcessHandler(SacRunCommands.compileAndRun(configuration, BuildBeforeRun.ALWAYS))
                ProcessTerminatedListener.attach(handler)
                com.intellij.execution.RunContentExecutor(project, handler).withTitle(configuration.name).withActivateToolWindow(true).run()
            }
        })
        notification.addAction(com.intellij.notification.NotificationAction.createSimpleExpiring("Rebuild automatically when source or modules changed") {
            configuration.buildBeforeRun = BuildBeforeRun.IF_OUTDATED
        })
        notification.notify(project)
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
        val flags = sac2cFlags(configuration, debug)
        // A module or class library goes next to its source (sac2c's working directory), so no -o.
        if (configuration.buildsLibrary()) return flags + source.name
        return flags + listOf("-o", outputArgument(configuration, local), source.name)
    }

    /** The flags of [sac2cArgs], without `-o <program>` and the file name. */
    private fun sac2cFlags(configuration: SacRunConfiguration, debug: Boolean = false): List<String> {
        val source = source(configuration)
        return buildList {
            addAll(SacSettings.getInstance().extraArgs)
            if (configuration.useSourceFlags) addAll(org.sacbase.jetbrains.compiler.Sac2cCommands.sourceFlags(source))
            addAll(SacSettings.splitArgs(configuration.sac2cFlags))
            if (debug && "-g" !in this) add("-g")
        }
    }

    /**
     * A shell function `sac_outdated` that succeeds when [program] must be rebuilt: it is missing,
     * [sourceName] is newer, or a module or class library the program uses is newer. sac2c inlines
     * and specialises module code into the program, so a changed library means a recompile.
     *
     * `sac2c -M` lists the libraries by file name only (`libLibMod.dylib`, `libLibTree.dylib`), so
     * they are looked up the way sac2c finds them: `<dir>/<TARGET_ENV>/<SBI>/` and
     * `<dir>/tree/<TARGET_ENV>/<SBI>/` for the `-L`/`-T` directories, then LIBPATH and TREEPATH.
     * If sac2c cannot tell, the program counts as outdated so the real build shows the error.
     * Runs in the source directory, like the compile.
     */
    internal fun outdatedCheck(sac2c: String, flags: List<String>, sourceName: String, program: String): String {
        val q = org.sacbase.jetbrains.compiler.Sac2cCommands::shellQuote
        val sac2cWithFlags = (listOf(sac2c) + flags).joinToString(" ") { q(it) }
        val flagDirectories = q(libraryDirectories(flags).joinToString(":"))
        return """
            sac_library() {
              sac_ifs=${'$'}IFS; IFS=:
              for sac_dir in ${'$'}sac_dirs; do
                for sac_file in "${'$'}sac_dir/${'$'}sac_env/${'$'}sac_sbi/${'$'}1" "${'$'}sac_dir/tree/${'$'}sac_env/${'$'}sac_sbi/${'$'}1"; do
                  if [ -e "${'$'}sac_file" ]; then IFS=${'$'}sac_ifs; printf '%s\n' "${'$'}sac_file"; return 0; fi
                done
              done
              IFS=${'$'}sac_ifs
              return 1
            }
            sac_outdated() {
              [ -x ${q(program)} ] || return 0
              [ ${q(sourceName)} -nt ${q(program)} ] && return 0
              sac_deps=${'$'}($sac2cWithFlags -M ${q(sourceName)} 2>/dev/null) || return 0
              sac_env=${'$'}($sac2cWithFlags -C TARGET_ENV 2>/dev/null) || return 0
              sac_sbi=${'$'}($sac2cWithFlags -C SBI 2>/dev/null) || return 0
              sac_dirs=$flagDirectories:${'$'}($sac2cWithFlags -C LIBPATH 2>/dev/null):${'$'}($sac2cWithFlags -C TREEPATH 2>/dev/null)
              for sac_name in ${'$'}sac_deps; do
                sac_file=${'$'}(sac_library "${'$'}sac_name") || continue
                [ "${'$'}sac_file" -nt ${q(program)} ] && return 0
              done
              return 1
            }
        """.trimIndent()
    }

    /** The directories given with `-L <dir>` and `-T <dir>` (or `-L<dir>`, `-T<dir>`). */
    private fun libraryDirectories(flags: List<String>): List<String> = buildList {
        flags.forEachIndexed { index, flag ->
            val isPathOption = flag == "-L" || flag == "-T"
            val isJoinedPathOption = flag.length > 2 && (flag.startsWith("-L") || flag.startsWith("-T"))
            when {
                isPathOption -> flags.getOrNull(index + 1)?.let(::add)
                isJoinedPathOption -> add(flag.substring(2))
            }
        }
    }

    /**
     * Local check (not on Windows) whether the program is older than its source or a module it
     * uses; exit code 0 means outdated. Null when only the source can be compared.
     */
    fun outdatedCheckCommand(configuration: SacRunConfiguration): GeneralCommandLine? {
        val isLocalUnix = backend() == "local" && !com.intellij.openapi.util.SystemInfo.isWindows
        if (!isLocalUnix) return null
        val source = source(configuration)
        val sac2c = org.sacbase.jetbrains.compiler.Sac2cCommands.localSac2c(source)
        val check = outdatedCheck(sac2c, sac2cFlags(configuration), source.name, programFile(configuration).absolutePath)
        return GeneralCommandLine("/bin/sh", "-c", "$check\nsac_outdated").withWorkDirectory(source.parentFile)
    }

    private fun backend(): String = SacSettings.getInstance().state.executionBackend ?: "local"

    fun workingDirectory(configuration: SacRunConfiguration): File =
        configuration.workingDirectory.takeIf { it.isNotBlank() }
            ?.let { File(SacSettings.resolvePath(it, configuration.project)) }
            ?: source(configuration).parentFile

    /** Local sac2c invocation, used before debugging. */
    fun compile(configuration: SacRunConfiguration, debug: Boolean): GeneralCommandLine {
        val source = source(configuration)
        if (!configuration.buildsLibrary()) outputDirectory(configuration).mkdirs()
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
     * One shell script that runs the program, compiling it first as [mode] says, so compiler
     * errors and program output share the console. The exit code is the compiler's on failure,
     * else the program's.
     */
    fun compileAndRun(configuration: SacRunConfiguration, mode: BuildBeforeRun = configuration.buildBeforeRun): GeneralCommandLine {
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
            val program = java.io.File(exe)
            val build = when (mode) {
                BuildBeforeRun.ALWAYS -> true
                BuildBeforeRun.NEVER -> false
                BuildBeforeRun.IF_MISSING -> !program.exists()
                // cmd.exe has no easy way to run the module check of [outdatedCheck]; only the source is compared here.
                BuildBeforeRun.IF_OUTDATED -> !program.exists() || source.lastModified() > program.lastModified()
            }
            val script = if (build) "$compile && $run" else run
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
        val builtProgram = if (local) programFile(configuration).absolutePath else programPath
        val sourceName = q(source.name)
        val outdatedCheck = outdatedCheck(sac2c, sac2cFlags(configuration), source.name, builtProgram)
        // A gentle note when the program that runs is older than the source or modules it was built from.
        val staleNote = "if sac_outdated; then printf 'Note: %s or a module it uses was changed after %s was built, so this runs the previous version. " +
            "Press Build (the hammer) to update it, or set Build before run to \"${BuildBeforeRun.IF_OUTDATED.label}\" in the run configuration.\\n' $sourceName ${q(programPath)}; fi"
        val missing = "printf 'There is no program yet at %s; press Build (the hammer) first, or choose another Build before run option.\\n' ${q(programPath)}; exit 1"
        val prepare = when (mode) {
            BuildBeforeRun.ALWAYS -> build
            BuildBeforeRun.NEVER -> "if [ -x ${q(builtProgram)} ]; then\n$staleNote\nelse $missing; fi"
            BuildBeforeRun.IF_MISSING -> "if [ -x ${q(builtProgram)} ]; then\n$staleNote\nelse\n$build\nfi"
            BuildBeforeRun.IF_OUTDATED -> "if sac_outdated; then\n$build\nfi"
        }
        val script = listOf(
            outdatedCheck,
            prepare,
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

/** "module" or "class" when [source] declares one (sac2c builds a library from it, not a program), else null. */
internal fun libraryKind(source: File): String? {
    val lines = runCatching { source.readLines() }.getOrNull() ?: return null
    val declaration = org.sacbase.jetbrains.compiler.SourceFlags.moduleLine(lines)?.let { lines[it] } ?: return null
    return if (declaration.trimStart().startsWith("class")) "class" else "module"
}
