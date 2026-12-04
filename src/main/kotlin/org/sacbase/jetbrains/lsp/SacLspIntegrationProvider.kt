package org.sacbase.jetbrains.lsp

import com.intellij.notification.NotificationType
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspIntegrationProvider
import org.sacbase.jetbrains.ExecutableLocator
import org.sacbase.jetbrains.SacNotifications
import org.sacbase.jetbrains.SacPlugin
import org.sacbase.jetbrains.settings.SacSettings
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Starts the SaC language server when a .sac file is opened.
 */
class SacLspIntegrationProvider : LspIntegrationProvider {

    override fun fileOpened(project: Project, file: VirtualFile, clientStarter: LspIntegrationProvider.LspClientStarter) {
        if (!SacPlugin.isSacFile(file) || SacPlugin.isPhaseOutput(file) || !SacSettings.getInstance().state.languageServerEnabled) {
            return
        }

        if (ExecutableLocator.node(project) == null) {
            if (nodeWarningShown.compareAndSet(false, true)) {
                SacNotifications.notifyWithSettings(
                    project,
                    "Node.js was not found, so SaC diagnostics, hover, navigation and formatting are off. " +
                        "Install Node.js 18+ or set its path in the SaC settings.",
                    NotificationType.WARNING,
                )
            }
            return
        }

        clientStarter.ensureClientStarted(SacLspClientDescriptor(project))
    }

    companion object {
        private val nodeWarningShown = AtomicBoolean(false)

        /** Restarts the server in every open project so changed settings take effect. */
        fun restartAll() {
            nodeWarningShown.set(false)
            for (project in ProjectManager.getInstance().openProjects) {
                LspClientManager.getInstance(project).stopAndRestartClientsIfNeeded(SacLspIntegrationProvider::class.java)
            }
        }
    }
}
