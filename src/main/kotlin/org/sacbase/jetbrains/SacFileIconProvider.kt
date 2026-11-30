package org.sacbase.jetbrains

import com.intellij.ide.FileIconProvider
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import javax.swing.Icon

/**
 * Gives .sac files the SaC logo and the config files its blue / purple variants (same as the VS Code
 * icon theme); the TextMate file type only has a generic icon.
 */
class SacFileIconProvider : FileIconProvider {
    override fun getIcon(file: VirtualFile, flags: Int, project: Project?): Icon? = when {
        SacPlugin.isSacFile(file) -> SacIcons.FILE
        file.name == SacPlugin.FORMAT_CONFIG_FILENAME -> SacIcons.FORMAT_CONFIG
        file.name == SacPlugin.COMPILER_CONFIG_FILENAME -> SacIcons.COMPILER_CONFIG
        else -> null
    }
}
