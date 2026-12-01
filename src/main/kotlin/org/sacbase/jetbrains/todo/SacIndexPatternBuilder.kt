package org.sacbase.jetbrains.todo

import com.intellij.lang.Language
import com.intellij.lexer.Lexer
import com.intellij.lexer.LexerBase
import com.intellij.psi.PsiFile
import com.intellij.psi.impl.search.IndexPatternBuilder
import com.intellij.psi.tree.IElementType
import com.intellij.psi.tree.TokenSet
import org.sacbase.jetbrains.SacPlugin

/**
 * Tells the platform where comments are in .sac files, so TODO / FIXME (and the other patterns in
 * Settings | Editor | TODO) are highlighted in comments and listed in the TODO tool window.
 * .sac files are TextMate files, whose own builder does not find SaC comments.
 */
class SacIndexPatternBuilder : IndexPatternBuilder {
    override fun getIndexingLexer(file: PsiFile): Lexer? =
        if (file.virtualFile?.let(SacPlugin::isSacFile) == true) SacCommentLexer() else null

    override fun getCommentTokenSet(file: PsiFile): TokenSet? =
        if (file.virtualFile?.let(SacPlugin::isSacFile) == true) COMMENTS else null

    override fun getCommentStartDelta(tokenType: IElementType?): Int = 0

    override fun getCommentEndDelta(tokenType: IElementType?): Int = if (tokenType == BLOCK_COMMENT) 2 else 0

    companion object {
        val LINE_COMMENT = IElementType("SAC_LINE_COMMENT", Language.ANY)
        val BLOCK_COMMENT = IElementType("SAC_BLOCK_COMMENT", Language.ANY)
        val CODE = IElementType("SAC_CODE", Language.ANY)
        val STRING = IElementType("SAC_STRING", Language.ANY)
        val COMMENTS: TokenSet = TokenSet.create(LINE_COMMENT, BLOCK_COMMENT)
    }
}

/** Splits SaC source into line comments, block comments, string/char literals and other code. */
class SacCommentLexer : LexerBase() {
    private var buffer: CharSequence = ""
    private var end = 0
    private var tokenStart = 0
    private var tokenEnd = 0
    private var tokenType: IElementType? = null

    override fun start(buffer: CharSequence, startOffset: Int, endOffset: Int, initialState: Int) {
        this.buffer = buffer
        this.end = endOffset
        tokenEnd = startOffset
        advance()
    }

    override fun getState(): Int = 0
    override fun getTokenType(): IElementType? = tokenType
    override fun getTokenStart(): Int = tokenStart
    override fun getTokenEnd(): Int = tokenEnd
    override fun getBufferSequence(): CharSequence = buffer
    override fun getBufferEnd(): Int = end

    override fun advance() {
        tokenStart = tokenEnd
        if (tokenStart >= end) {
            tokenType = null
            return
        }
        var i = tokenStart
        val c = buffer[i]
        val next = if (i + 1 < end) buffer[i + 1] else '\u0000'
        when {
            c == '/' && next == '/' -> {
                while (i < end && buffer[i] != '\n') i++
                tokenType = SacIndexPatternBuilder.LINE_COMMENT
            }
            c == '/' && next == '*' -> {
                i += 2
                while (i < end && !(buffer[i] == '*' && i + 1 < end && buffer[i + 1] == '/')) i++
                i = minOf(end, i + 2)
                tokenType = SacIndexPatternBuilder.BLOCK_COMMENT
            }
            c == '"' || c == '\'' -> {
                i++
                while (i < end && buffer[i] != c && buffer[i] != '\n') i += if (buffer[i] == '\\') 2 else 1
                i = minOf(end, i + 1)
                tokenType = SacIndexPatternBuilder.STRING
            }
            else -> {
                while (i < end) {
                    val ch = buffer[i]
                    if (ch == '"' || ch == '\'') break
                    if (ch == '/' && i + 1 < end && (buffer[i + 1] == '/' || buffer[i + 1] == '*')) break
                    i++
                }
                tokenType = SacIndexPatternBuilder.CODE
            }
        }
        tokenEnd = i
    }
}
