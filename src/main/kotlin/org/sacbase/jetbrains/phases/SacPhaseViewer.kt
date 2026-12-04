package org.sacbase.jetbrains.phases

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.execution.ExecutionException
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.command.CommandProcessor
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.LogicalPosition
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.openapi.fileEditor.impl.EditorTabTitleProvider
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.EditorNotificationPanel
import com.intellij.ui.EditorNotificationProvider
import com.intellij.ui.EditorNotifications
import org.sacbase.jetbrains.SacPlugin
import java.io.File
import java.util.function.Function
import javax.swing.JComponent

/** The SaC (TextMate) file type, or plain text before the TextMate bundles are loaded. */
internal fun sacFileType(): com.intellij.openapi.fileTypes.FileType =
    // TextMate assigns its file type per file, not per name pattern.
    FileTypeManager.getInstance().getFileTypeByFile(LightVirtualFile("phase.sac")).takeUnless { it.isBinary }
        ?: com.intellij.openapi.fileTypes.PlainTextFileType.INSTANCE

/**
 * The read-only tab that shows what sac2c prints after a phase for [source]. There is one per
 * source file; switching phases replaces its text.
 */
class SacPhaseFile(val source: VirtualFile) : LightVirtualFile(source.nameWithoutExtension + ".phase.sac", sacFileType(), "") {
    /** The phase on screen (null until the first result arrives). */
    @Volatile var spec: SacPhaseSpec? = null
    @Volatile var description: String = ""
    @Volatile var command: String = ""
    @Volatile var running: SacPhaseSpec? = null
    @Volatile var failed: Boolean = false
    /** Bumped for every request, so an older run that finishes late is ignored. */
    @Volatile var generation: Int = 0
    /** The source was saved while a run was going on: run again when it finishes. */
    @Volatile var staleWhileRunning: Boolean = false

    /** File name used by Save: `foo.opt_cyc_cf_2.sac` for `foo.sac`. */
    val savedName: String? get() = spec?.let { "${source.nameWithoutExtension}.${it.fileTag}.sac" }
}

/**
 * Per-project state of the phase viewer: the last chosen phases (kept in the workspace file) and
 * the open viewer tabs. Open viewers follow their source: saving it runs the phase again.
 */
@Service(Service.Level.PROJECT)
@State(name = "SacPhaseViewer", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
class SacPhaseService(private val project: Project) : SimplePersistentStateComponent<SacPhaseService.PhaseState>(PhaseState()), Disposable {

    class PhaseState : BaseState() {
        var lastPhase by string()
        var lastCompareFrom by string()
        var lastCompareTo by string()
    }

    private val viewers = mutableMapOf<String, SacPhaseFile>()

    var lastPhase: SacPhaseSpec?
        get() = SacPhaseSpec.parse(state.lastPhase)
        set(value) { state.lastPhase = value?.value }

    init {
        project.messageBus.connect(this).subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) {
                val changed = events.filterIsInstance<VFileContentChangeEvent>().mapNotNull { synchronized(viewers) { viewers[it.file.path] } }
                changed.distinct().forEach { viewer ->
                    if (!FileEditorManager.getInstance(project).isFileOpen(viewer)) return@forEach
                    if (viewer.running != null) {
                        viewer.staleWhileRunning = true
                    } else {
                        viewer.spec?.let { ApplicationManager.getApplication().invokeLater({ SacPhaseViewer.show(project, viewer.source, it, saveFirst = false) }, project.disposed) }
                    }
                }
            }
        })
    }

    fun viewerFor(source: VirtualFile): SacPhaseFile = synchronized(viewers) {
        viewers[source.path]?.takeIf { it.source == source } ?: SacPhaseFile(source).also { viewers[source.path] = it }
    }

    fun openViewer(source: VirtualFile): SacPhaseFile? = synchronized(viewers) { viewers[source.path] }

    override fun dispose() = Unit

    companion object {
        fun getInstance(project: Project): SacPhaseService = project.service()
    }
}

/** Opening, updating, saving and comparing phase output. */
object SacPhaseViewer {

    /** The .sac file an action applies to: the source of a phase tab, or a local .sac file. */
    fun sourceOf(file: VirtualFile?): VirtualFile? = when {
        file is SacPhaseFile -> file.source
        file != null && SacPlugin.isSacFile(file) && file.isInLocalFileSystem -> file
        else -> null
    }

    /** The function to keep in view: the one at the caret of [editor] (a source or a phase tab). */
    fun functionAtCaret(editor: Editor?): String? {
        editor ?: return null
        val text = editor.document.immutableCharSequence.toString()
        val offset = editor.caretModel.offset
        val file = FileDocumentManager.getInstance().getFile(editor.document)
        return if (file is SacPhaseFile) SacFunctions.printedFunctionAt(text, offset) else SacFunctions.enclosingFunction(text, offset)
    }

    private fun saveSource(source: VirtualFile) {
        val documents = FileDocumentManager.getInstance()
        documents.getCachedDocument(source)?.takeIf { documents.isDocumentUnsaved(it) }?.let { documents.saveDocument(it) }
    }

    /** Loads the phase list in the background and hands it to [then] on the EDT. */
    fun withPhaseList(project: Project, source: VirtualFile, then: (SacPhaseList) -> Unit) {
        val file = File(source.path)
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "Reading sac2c phases", true) {
            private var list: SacPhaseList? = null
            override fun run(indicator: ProgressIndicator) {
                list = SacPhaseRunner.phaseList(file, indicator)
            }
            override fun onSuccess() { list?.let(then) }
            override fun onThrowable(error: Throwable) = notifyError(project, error)
        })
    }

    /**
     * Shows what sac2c prints after [spec] for [source] in the source's phase tab, keeping
     * [focusFunction] (default: the function shown now) in view. With [keepPosition] (next /
     * previous phase) the caret stays on the same line and the view does not scroll instead.
     */
    fun show(
        project: Project,
        source: VirtualFile,
        spec: SacPhaseSpec,
        force: Boolean = false,
        focusFunction: String? = null,
        saveFirst: Boolean = true,
        keepPosition: Boolean = false,
        onShown: (() -> Unit)? = null,
    ) {
        val viewer = SacPhaseService.getInstance(project).viewerFor(source)
        val generation = ++viewer.generation
        viewer.running = spec
        viewer.staleWhileRunning = false
        if (saveFirst) saveSource(source)
        SacPhaseService.getInstance(project).lastPhase = spec
        val focus = if (keepPosition) null else focusFunction ?: viewerEditor(project, viewer)?.let { functionAtCaret(it) }

        if (!FileEditorManager.getInstance(project).isFileOpen(viewer)) {
            setText(viewer, "/* Running ${SacPhaseRunner.describeCommand(File(source.path), spec)} … */\n")
            FileEditorManager.getInstance(project).openTextEditor(OpenFileDescriptor(project, viewer), true)
        } else if (saveFirst) {
            // Asked for from the source (not a refresh after saving it): bring the tab to the front.
            FileEditorManager.getInstance(project).openFile(viewer, true)
        }
        refreshPresentation(project, viewer)

        val file = File(source.path)
        val cached = if (force) null else runCatching { SacPhaseRunner.cached(file, spec) }.getOrNull()
        if (cached != null) {
            ApplicationManager.getApplication().executeOnPooledThread {
                val description = runCatching { SacPhaseRunner.phaseList(file).describe(spec) }.getOrDefault(spec.value)
                ApplicationManager.getApplication().invokeLater({ apply(project, viewer, generation, cached, description, focus, keepPosition, onShown) }, project.disposed)
            }
            return
        }

        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "sac2c ${spec.breakArgument} ${source.name}", true) {
            private var output: SacPhaseOutput? = null
            private var description = spec.value

            override fun run(indicator: ProgressIndicator) {
                description = runCatching { SacPhaseRunner.phaseList(file, indicator).describe(spec) }.getOrDefault(spec.value)
                output = SacPhaseRunner.output(file, spec, force, indicator)
            }

            override fun onSuccess() {
                output?.let { apply(project, viewer, generation, it, description, focus, keepPosition, onShown) }
            }

            override fun onCancel() = finish(project, viewer, generation)

            override fun onThrowable(error: Throwable) {
                if (generation == viewer.generation) {
                    viewer.failed = true
                    setText(viewer, "/*\n * ${error.message?.replace("*/", "* /")}\n */\n")
                }
                finish(project, viewer, generation)
                notifyError(project, error)
            }
        })
    }

    private fun apply(
        project: Project,
        viewer: SacPhaseFile,
        generation: Int,
        output: SacPhaseOutput,
        description: String,
        focus: String?,
        keepPosition: Boolean,
        onShown: (() -> Unit)?,
    ) {
        if (generation != viewer.generation) return
        viewer.spec = output.spec
        viewer.description = description
        viewer.command = output.command
        viewer.failed = !output.succeeded
        val editorBefore = viewerEditor(project, viewer)
        val position = editorBefore?.takeIf { keepPosition }?.let { it.caretModel.logicalPosition to it.scrollingModel.verticalScrollOffset }
        setText(viewer, output.displayText)
        finish(project, viewer, generation)
        viewerEditor(project, viewer)?.let { editor ->
            if (position != null) {
                // Same line and column (clamped to the new text), same scroll position.
                val document = editor.document
                val line = position.first.line.coerceIn(0, (document.lineCount - 1).coerceAtLeast(0))
                val lineLength = if (document.lineCount == 0) 0 else document.getLineEndOffset(line) - document.getLineStartOffset(line)
                editor.caretModel.moveToLogicalPosition(LogicalPosition(line, position.first.column.coerceAtMost(lineLength)))
                editor.selectionModel.removeSelection()
                editor.scrollingModel.disableAnimation()
                editor.scrollingModel.scrollVertically(position.second)
                editor.scrollingModel.enableAnimation()
            } else {
                val offset = focus?.let { SacFunctions.printedFunctionOffset(output.text, it) }?.let { it + (output.displayText.length - output.text.length) }
                scrollTo(editor, offset ?: 0)
            }
        }
        onShown?.invoke()
    }

    private fun finish(project: Project, viewer: SacPhaseFile, generation: Int) {
        if (generation != viewer.generation) return
        viewer.running = null
        refreshPresentation(project, viewer)
        if (viewer.staleWhileRunning) {
            viewer.staleWhileRunning = false
            viewer.spec?.let { show(project, viewer.source, it, saveFirst = false) }
        }
    }

    private fun scrollTo(editor: Editor, offset: Int) {
        val line = editor.document.getLineNumber(offset.coerceIn(0, editor.document.textLength))
        editor.caretModel.moveToLogicalPosition(LogicalPosition(line, 0))
        editor.selectionModel.removeSelection()
        editor.scrollingModel.disableAnimation()
        editor.scrollingModel.scrollVertically(editor.logicalPositionToXY(LogicalPosition(line, 0)).y)
        editor.scrollingModel.enableAnimation()
        editor.scrollingModel.scrollToCaret(ScrollType.MAKE_VISIBLE)
    }

    fun viewerEditor(project: Project, viewer: SacPhaseFile): Editor? =
        FileEditorManager.getInstance(project).getEditors(viewer).filterIsInstance<TextEditor>().firstOrNull()?.editor

    private fun setText(viewer: SacPhaseFile, text: String) {
        val document = FileDocumentManager.getInstance().getDocument(viewer)
        if (document == null) {
            viewer.setContent(null, text, false)
            return
        }
        WriteAction.run<RuntimeException> {
            CommandProcessor.getInstance().runUndoTransparentAction {
                document.setReadOnly(false)
                document.setText(text)
                document.setReadOnly(true)
            }
        }
    }

    private fun refreshPresentation(project: Project, viewer: SacPhaseFile) {
        FileDocumentManager.getInstance().getDocument(viewer)?.setReadOnly(true)
        for (editor in FileEditorManager.getInstance(project).getEditors(viewer)) {
            ((editor as? TextEditor)?.editor as? EditorEx)?.isViewer = true
        }
        FileEditorManagerEx.getInstanceEx(project).updateFilePresentation(viewer)
        EditorNotifications.getInstance(project).updateNotifications(viewer)
    }

    /** Shows the stage [delta] steps away from the one in [viewer]. */
    fun navigate(project: Project, viewer: SacPhaseFile, delta: Int, major: Boolean = false) {
        val current = viewer.running ?: viewer.spec ?: return
        withPhaseList(project, viewer.source) { list ->
            val passes = SacPhaseRunner.maxPasses(File(viewer.source.path))
            val next = if (major) list.stepMajor(current, delta, passes) else list.step(current, delta, passes)
            if (next == null) {
                notify(project, if (delta > 0) "${current.value} is the last phase." else "${current.value} is the first phase.", NotificationType.INFORMATION)
            } else {
                show(project, viewer.source, next, keepPosition = true)
            }
        }
    }

    /** Writes the shown program to `<name>.<phase>.sac` next to the source and returns that file. */
    fun save(project: Project, viewer: SacPhaseFile): VirtualFile? {
        val name = viewer.savedName ?: return null
        val directory = viewer.source.parent ?: return null
        val text = FileDocumentManager.getInstance().getDocument(viewer)?.text ?: return null
        val saved = WriteAction.compute<VirtualFile, java.io.IOException> {
            val target = directory.findChild(name) ?: directory.createChildData(this, name)
            VfsUtil.saveText(target, text)
            target
        }
        NotificationGroupManager.getInstance().getNotificationGroup(SacPlugin.NOTIFICATION_GROUP)
            .createNotification("Saved ${viewer.spec?.value} output as $name", NotificationType.INFORMATION)
            .addAction(NotificationAction.createSimpleExpiring("Open") { FileEditorManager.getInstance(project).openFile(saved, true) })
            .notify(project)
        return saved
    }

    /** The diff of what sac2c prints after [from] and after [to]. */
    fun diffRequest(project: Project, source: VirtualFile, from: SacPhaseOutput, to: SacPhaseOutput, list: SacPhaseList?): SimpleDiffRequest {
        val factory = DiffContentFactory.getInstance()
        val type = sacFileType()
        fun title(output: SacPhaseOutput) = "After ${output.spec.value}" + (list?.describe(output.spec)?.let { " ($it)" } ?: "")
        return SimpleDiffRequest(
            "${source.name}: ${from.spec.value} vs ${to.spec.value}",
            factory.create(project, from.displayText, type),
            factory.create(project, to.displayText, type),
            title(from),
            title(to),
        )
    }

    /** Opens CLion's diff viewer on the output after [from] and after [to]. */
    fun compare(project: Project, source: VirtualFile, from: SacPhaseSpec, to: SacPhaseSpec) {
        saveSource(source)
        val service = SacPhaseService.getInstance(project)
        service.state.lastCompareFrom = from.value
        service.state.lastCompareTo = to.value
        val file = File(source.path)
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "Comparing sac2c ${from.value} and ${to.value}", true) {
            private var request: SimpleDiffRequest? = null
            override fun run(indicator: ProgressIndicator) {
                val list = runCatching { SacPhaseRunner.phaseList(file, indicator) }.getOrNull()
                val a = SacPhaseRunner.output(file, from, indicator = indicator)
                val b = SacPhaseRunner.output(file, to, indicator = indicator)
                request = diffRequest(project, source, a, b, list)
            }
            override fun onSuccess() { request?.let { DiffManager.getInstance().showDiff(project, it) } }
            override fun onThrowable(error: Throwable) = notifyError(project, error)
        })
    }

    private fun notifyError(project: Project, error: Throwable) {
        if (error is ProcessCanceledException) return
        val message = (error as? ExecutionException)?.message ?: error.message ?: error.toString()
        org.sacbase.jetbrains.SacNotifications.notifyWithSettings(project, message, NotificationType.ERROR)
    }

    private fun notify(project: Project, message: String, type: NotificationType) =
        org.sacbase.jetbrains.SacNotifications.notify(project, message, type)
}

/** Tab title of a phase tab: `foo.sac @ opt:cyc:cf:2`. */
class SacPhaseTabTitleProvider : EditorTabTitleProvider, DumbAware {
    override fun getEditorTabTitle(project: Project, file: VirtualFile): String? {
        val viewer = file as? SacPhaseFile ?: return null
        val spec = viewer.running ?: viewer.spec
        return "${viewer.source.name} @ ${spec?.value ?: "…"}"
    }
}

/** Banner above a phase tab: which phase it shows and buttons for the phase actions. */
class SacPhaseNotificationProvider : EditorNotificationProvider, DumbAware {
    override fun collectNotificationData(project: Project, file: VirtualFile): Function<in FileEditor, out JComponent?>? {
        val viewer = file as? SacPhaseFile ?: return null
        return Function { editor ->
            val status = if (viewer.failed) EditorNotificationPanel.Status.Warning else EditorNotificationPanel.Status.Info
            object : EditorNotificationPanel(editor, status) {
                // Holding Shift turns Previous / Next into Previous / Next major phase.
                private var shift = false
                private val keyListener = java.awt.event.AWTEventListener { event ->
                    val down = (event as? java.awt.event.InputEvent)?.isShiftDown ?: return@AWTEventListener
                    if (down != shift) {
                        shift = down
                        previous.setHyperlinkText(if (down) "Previous major" else "Previous")
                        next.setHyperlinkText(if (down) "Next major" else "Next")
                    }
                }
                // HyperlinkLabel ignores Shift-clicks, so those are handled by a mouse listener.
                val previous = createActionLabel("Previous") { if (!shift) SacPhaseViewer.navigate(project, viewer, -1) }.also { onShiftClick(it, -1) }
                val next = createActionLabel("Next") { if (!shift) SacPhaseViewer.navigate(project, viewer, +1) }.also { onShiftClick(it, +1) }

                private fun onShiftClick(label: javax.swing.JComponent, delta: Int) {
                    label.addMouseListener(object : java.awt.event.MouseAdapter() {
                        override fun mouseReleased(e: java.awt.event.MouseEvent) {
                            if (e.isShiftDown && javax.swing.SwingUtilities.isLeftMouseButton(e) && label.contains(e.point)) {
                                SacPhaseViewer.navigate(project, viewer, delta, major = true)
                            }
                        }
                    })
                }

                override fun addNotify() {
                    super.addNotify()
                    java.awt.Toolkit.getDefaultToolkit().addAWTEventListener(keyListener, java.awt.AWTEvent.KEY_EVENT_MASK or java.awt.AWTEvent.MOUSE_EVENT_MASK)
                }

                override fun removeNotify() {
                    java.awt.Toolkit.getDefaultToolkit().removeAWTEventListener(keyListener)
                    super.removeNotify()
                }
            }.apply {
                val running = viewer.running
                text = when {
                    running != null -> "Running sac2c ${running.breakArgument}…"
                    viewer.spec != null -> "After ${viewer.spec?.value}: ${viewer.description}"
                    else -> "No phase yet"
                }
                toolTipText = viewer.command + "\nShift-click Previous / Next to skip a major phase"
                createActionLabel("Choose…", SacPhaseActions.SHOW)
                createActionLabel("Regenerate", SacPhaseActions.REGENERATE)
                createActionLabel("Diff with previous", SacPhaseActions.DIFF_PREVIOUS)
                createActionLabel("Diff…", SacPhaseActions.DIFF)
                createActionLabel("Save", SacPhaseActions.SAVE).toolTipText = viewer.savedName?.let { "Save as $it next to the source" }
            }
        }
    }
}
