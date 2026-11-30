package org.sacbase.jetbrains

import com.intellij.openapi.util.IconLoader
import javax.swing.Icon

/**
 * SaC logo icons, traced from the VS Code extension's `icons/logo*.png`. IconLoader picks the
 * `_dark` variants (light "C") automatically in dark themes.
 */
object SacIcons {
    @JvmField
    val FILE: Icon = IconLoader.getIcon("/icons/sac.svg", SacIcons::class.java)

    @JvmField
    val FORMAT_CONFIG: Icon = IconLoader.getIcon("/icons/sacFormat.svg", SacIcons::class.java)

    @JvmField
    val COMPILER_CONFIG: Icon = IconLoader.getIcon("/icons/sacConfig.svg", SacIcons::class.java)
}
