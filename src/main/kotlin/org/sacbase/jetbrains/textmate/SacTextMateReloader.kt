package org.sacbase.jetbrains.textmate

import com.intellij.ide.plugins.DynamicPluginListener
import com.intellij.ide.plugins.IdeaPluginDescriptor
import org.jetbrains.plugins.textmate.TextMateService
import org.sacbase.jetbrains.SacPlugin

/**
 * The TextMate plugin reads bundle providers when it starts, so a plugin installed or updated
 * without an IDE restart would leave .sac files unhighlighted. Reload the bundles when this
 * plugin is (un)loaded dynamically.
 */
class SacTextMateReloader : DynamicPluginListener {
    override fun pluginLoaded(pluginDescriptor: IdeaPluginDescriptor) {
        if (pluginDescriptor.pluginId.idString == SacPlugin.ID) {
            TextMateService.getInstance().reloadEnabledBundles()
        }
    }

    override fun pluginUnloaded(pluginDescriptor: IdeaPluginDescriptor, isUpdate: Boolean) {
        if (pluginDescriptor.pluginId.idString == SacPlugin.ID) {
            TextMateService.getInstance().reloadEnabledBundles()
        }
    }
}
