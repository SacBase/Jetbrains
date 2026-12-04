package org.sacbase.jetbrains.phases

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.ListPopup
import com.intellij.openapi.ui.popup.ListSeparator
import com.intellij.openapi.ui.popup.PopupStep
import com.intellij.openapi.ui.popup.util.BaseListPopupStep
import com.intellij.openapi.vfs.VirtualFile
import java.io.File
import javax.swing.Icon

object SacPhaseActions {
    const val SHOW = "org.sacbase.sac.phases.Show"
    const val SHOW_LAST = "org.sacbase.sac.phases.ShowLast"
    const val NEXT = "org.sacbase.sac.phases.Next"
    const val PREVIOUS = "org.sacbase.sac.phases.Previous"
    const val NEXT_MAJOR = "org.sacbase.sac.phases.NextMajor"
    const val PREVIOUS_MAJOR = "org.sacbase.sac.phases.PreviousMajor"
    const val REGENERATE = "org.sacbase.sac.phases.Regenerate"
    const val SAVE = "org.sacbase.sac.phases.Save"
    const val DIFF = "org.sacbase.sac.phases.Diff"
    const val DIFF_PREVIOUS = "org.sacbase.sac.phases.DiffPrevious"
}

/**
 * One row of the phase chooser. Phases head their group; subphases and cycles are indented once,
 * cycle phases twice. Choosing a cycle phase asks for the pass.
 */
data class SacPhaseItem(val spec: SacPhaseSpec, val text: String, val group: String?, val passes: Int) {
    val choosesPass: Boolean get() = spec.cyclePhase != null
}

/**
 * The searchable phase chooser: every stage of `sac2c -h break` in compile order, grouped by
 * phase. Type to filter by name or description. [preselect] (the last choice) is selected.
 */
class SacPhaseStep(
    title: String,
    list: SacPhaseList,
    maxPasses: Int,
    private val preselect: SacPhaseSpec?,
    private val onChosen: (SacPhaseSpec) -> Unit,
) : BaseListPopupStep<SacPhaseItem>(title, items(list, maxPasses)) {

    init {
        val index = preselect?.let { last -> values.indexOfFirst { it.spec == last.withoutPass } }
        defaultOptionIndex = index?.takeIf { it >= 0 } ?: 0
    }

    override fun getTextFor(value: SacPhaseItem): String = value.text

    override fun getIconFor(value: SacPhaseItem): Icon? = when {
        value.spec.subphase == null -> AllIcons.Nodes.Folder
        value.choosesPass -> AllIcons.Actions.Refresh
        else -> null
    }

    override fun getSeparatorAbove(value: SacPhaseItem): ListSeparator? = value.group?.let { ListSeparator(it) }

    override fun isSpeedSearchEnabled(): Boolean = true

    override fun hasSubstep(selectedValue: SacPhaseItem): Boolean = selectedValue.choosesPass

    override fun onChosen(selectedValue: SacPhaseItem, finalChoice: Boolean): PopupStep<*>? {
        if (!selectedValue.choosesPass) {
            return doFinalStep { onChosen(selectedValue.spec) }
        }
        return PassStep(selectedValue, preselect?.takeIf { it.withoutPass == selectedValue.spec }?.pass, onChosen)
    }

    /** Picks the pass of a cycle phase (`-bopt:cyc:cf:<pass>`). */
    class PassStep(item: SacPhaseItem, preselect: Int?, private val onChosen: (SacPhaseSpec) -> Unit) :
        BaseListPopupStep<Int>("Pass of ${item.spec.value}", (1..item.passes).toList()) {
        private val spec = item.spec

        init {
            defaultOptionIndex = ((preselect ?: 1) - 1).coerceIn(0, item.passes - 1)
        }

        override fun getTextFor(value: Int): String = "Pass $value"

        override fun isSpeedSearchEnabled(): Boolean = true

        override fun onChosen(selectedValue: Int, finalChoice: Boolean): PopupStep<*>? =
            doFinalStep { onChosen(spec.copy(pass = selectedValue)) }
    }

    companion object {
        fun items(list: SacPhaseList, maxPasses: Int): List<SacPhaseItem> = buildList {
            for (phase in list.phases) {
                val group = "${phase.name}${phase.number?.let { " ($it)" } ?: ""}: ${phase.description}"
                add(SacPhaseItem(SacPhaseSpec(phase.name), "${phase.name}  ${phase.description} (whole phase)", group, maxPasses))
                for (sub in phase.subphases) {
                    val subSpec = SacPhaseSpec(phase.name, sub.name)
                    val suffix = if (sub.isCycle) " (whole cycle)" else ""
                    add(SacPhaseItem(subSpec, "    ${subSpec.value}  ${sub.description}$suffix", null, maxPasses))
                    for (cycle in sub.cyclePhases) {
                        val spec = SacPhaseSpec(phase.name, sub.name, cycle.name)
                        add(SacPhaseItem(spec, "        ${spec.value}  ${cycle.description}", null, maxPasses))
                    }
                }
            }
        }
    }
}

/** Base for the phase actions: they apply to the .sac file in the editor or its phase tab. */
abstract class SacPhaseAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    protected fun file(e: AnActionEvent): VirtualFile? = e.getData(CommonDataKeys.VIRTUAL_FILE)

    protected fun source(e: AnActionEvent): VirtualFile? = SacPhaseViewer.sourceOf(file(e))

    protected fun viewer(e: AnActionEvent): SacPhaseFile? = file(e) as? SacPhaseFile

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null && source(e) != null
    }

    companion object {
        /** Shows the phase chooser for [source], preselecting [preselect], and calls [then] with the choice. */
        fun choosePhase(project: Project, source: VirtualFile, title: String, preselect: SacPhaseSpec?, e: AnActionEvent?, then: (SacPhaseSpec) -> Unit) {
            SacPhaseViewer.withPhaseList(project, source) { list ->
                val step = SacPhaseStep(title, list, SacPhaseRunner.maxPasses(File(source.path)), preselect, then)
                val popup: ListPopup = JBPopupFactory.getInstance().createListPopup(step, 20)
                val editor = e?.getData(CommonDataKeys.EDITOR)
                if (editor != null && editor.component.isShowing) popup.showInBestPositionFor(editor) else popup.showCenteredInCurrentWindow(project)
            }
        }
    }
}

/** Show sac2c Phase Output…: choose a phase and open what sac2c prints after it. */
class ShowSacPhaseAction : SacPhaseAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val source = source(e) ?: return
        val current = viewer(e)?.spec ?: SacPhaseService.getInstance(project).lastPhase
        val focus = SacPhaseViewer.functionAtCaret(e.getData(CommonDataKeys.EDITOR))
        choosePhase(project, source, "Show Output After sac2c Phase", current, e) { spec ->
            SacPhaseViewer.show(project, source, spec, focusFunction = focus)
        }
    }
}

/** Show Last sac2c Phase Output: the last chosen phase again, for the file in the editor. */
class ShowLastSacPhaseAction : SacPhaseAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val source = source(e) ?: return
        val focus = SacPhaseViewer.functionAtCaret(e.getData(CommonDataKeys.EDITOR))
        val last = SacPhaseService.getInstance(project).lastPhase
        if (last == null) {
            choosePhase(project, source, "Show Output After sac2c Phase", null, e) { SacPhaseViewer.show(project, source, it, focusFunction = focus) }
            return
        }
        SacPhaseViewer.show(project, source, last, focusFunction = focus)
    }
}

/** Base for actions that only work in a phase tab. */
abstract class SacPhaseTabAction : SacPhaseAction() {
    override fun update(e: AnActionEvent) {
        val viewer = viewer(e)
        e.presentation.isVisible = e.project != null && viewer != null
        e.presentation.isEnabled = viewer != null && (viewer.spec != null || viewer.running != null)
    }
}

class NextSacPhaseAction : SacPhaseTabAction() {
    override fun actionPerformed(e: AnActionEvent) {
        SacPhaseViewer.navigate(e.project ?: return, viewer(e) ?: return, +1)
    }
}

class PreviousSacPhaseAction : SacPhaseTabAction() {
    override fun actionPerformed(e: AnActionEvent) {
        SacPhaseViewer.navigate(e.project ?: return, viewer(e) ?: return, -1)
    }
}

class NextMajorSacPhaseAction : SacPhaseTabAction() {
    override fun actionPerformed(e: AnActionEvent) {
        SacPhaseViewer.navigate(e.project ?: return, viewer(e) ?: return, +1, major = true)
    }
}

class PreviousMajorSacPhaseAction : SacPhaseTabAction() {
    override fun actionPerformed(e: AnActionEvent) {
        SacPhaseViewer.navigate(e.project ?: return, viewer(e) ?: return, -1, major = true)
    }
}

/**
 * Ctrl+[ / Ctrl+] also move to the code block start / end in the default keymap. In a phase tab
 * the phase actions win.
 */
class SacPhaseActionPromoter : com.intellij.openapi.actionSystem.ActionPromoter {
    override fun promote(actions: List<com.intellij.openapi.actionSystem.AnAction>, context: com.intellij.openapi.actionSystem.DataContext): List<com.intellij.openapi.actionSystem.AnAction> {
        if (CommonDataKeys.VIRTUAL_FILE.getData(context) !is SacPhaseFile) return emptyList()
        return actions.filter { it is SacPhaseTabAction }
    }
}

class RegenerateSacPhaseAction : SacPhaseTabAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val viewer = viewer(e) ?: return
        val spec = viewer.running ?: viewer.spec ?: return
        SacPhaseViewer.show(e.project ?: return, viewer.source, spec, force = true)
    }
}

class SaveSacPhaseAction : SacPhaseTabAction() {
    override fun update(e: AnActionEvent) {
        super.update(e)
        viewer(e)?.savedName?.let { e.presentation.text = "Save as $it" }
    }

    override fun actionPerformed(e: AnActionEvent) {
        SacPhaseViewer.save(e.project ?: return, viewer(e) ?: return)
    }
}

/** Compare the shown phase with the one before it. */
class DiffWithPreviousSacPhaseAction : SacPhaseTabAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val viewer = viewer(e) ?: return
        val spec = viewer.spec ?: return
        SacPhaseViewer.withPhaseList(project, viewer.source) { list ->
            val previous = list.step(spec, -1, SacPhaseRunner.maxPasses(File(viewer.source.path)))
            if (previous == null) {
                org.sacbase.jetbrains.SacNotifications.notify(project, "${spec.value} is the first phase.")
            } else {
                SacPhaseViewer.compare(project, viewer.source, previous, spec)
            }
        }
    }
}

/** Compare Two sac2c Phases…: choose two phases and open the diff of their output. */
class DiffSacPhasesAction : SacPhaseAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val source = source(e) ?: return
        val state = SacPhaseService.getInstance(project).state
        val firstDefault = SacPhaseSpec.parse(state.lastCompareFrom) ?: SacPhaseService.getInstance(project).lastPhase
        choosePhase(project, source, "Compare: First Phase", firstDefault, e) { from ->
            val secondDefault = SacPhaseSpec.parse(state.lastCompareTo) ?: viewer(e)?.spec
            choosePhase(project, source, "Compare ${from.value} With", secondDefault, e) { to ->
                SacPhaseViewer.compare(project, source, from, to)
            }
        }
    }
}
