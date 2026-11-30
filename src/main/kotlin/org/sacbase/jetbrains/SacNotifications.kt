package org.sacbase.jetbrains

import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import org.sacbase.jetbrains.settings.SacConfigurable

object SacNotifications {
    fun notify(project: Project?, content: String, type: NotificationType = NotificationType.INFORMATION) {
        NotificationGroupManager.getInstance().getNotificationGroup(SacPlugin.NOTIFICATION_GROUP)
            .createNotification(content, type)
            .notify(project)
    }

    /** Error notification with a shortcut to the SaC settings page. */
    fun notifyWithSettings(project: Project?, content: String, type: NotificationType = NotificationType.WARNING) {
        NotificationGroupManager.getInstance().getNotificationGroup(SacPlugin.NOTIFICATION_GROUP)
            .createNotification(content, type)
            .addAction(NotificationAction.createSimpleExpiring("Open SaC settings") {
                ShowSettingsUtil.getInstance().showSettingsDialog(project, SacConfigurable::class.java)
            })
            .notify(project)
    }
}
