package org.sacbase.jetbrains.textmate

import org.jetbrains.plugins.textmate.api.TextMateBundleProvider
import org.sacbase.jetbrains.SacPlugin

/**
 * Registers the SaC TextMate bundle (grammars, snippets, brackets/comments) shipped with the plugin.
 * The bundle is assembled from the VS Code extension at build time.
 */
class SacTextMateBundleProvider : TextMateBundleProvider {
    override fun getBundles(): List<TextMateBundleProvider.PluginBundle> =
        listOf(TextMateBundleProvider.PluginBundle("SaC", SacPlugin.installPath.resolve("textmate").resolve("sac")))
}
