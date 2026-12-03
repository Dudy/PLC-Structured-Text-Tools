package de.podolak.tools.twincat.st.editor

import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.fileTypes.SyntaxHighlighter
import com.intellij.openapi.options.colors.AttributesDescriptor
import com.intellij.openapi.options.colors.ColorDescriptor
import com.intellij.openapi.options.colors.ColorSettingsPage
import de.podolak.tools.twincat.st.lang.StLanguage
import de.podolak.tools.twincat.st.lang.TcIcons
import javax.swing.Icon

/**
 * Settings page (`Settings | Editor | Color Scheme | TwinCAT Structured Text`) exposing all
 * [StSyntaxHighlighter] color descriptors and an idiomatic TwinCAT 3.1 Structured Text preview.
 */
class StColorSettingsPage : ColorSettingsPage {

    override fun getIcon(): Icon = TcIcons.ST_FILE

    override fun getHighlighter(): SyntaxHighlighter = StSyntaxHighlighter()

    override fun getDemoText(): String = DEMO_TEXT

    override fun getAdditionalHighlightingTagToDescriptorMap(): Map<String, TextAttributesKey>? = null

    override fun getAttributeDescriptors(): Array<AttributesDescriptor> = DESCRIPTORS

    override fun getColorDescriptors(): Array<ColorDescriptor> = ColorDescriptor.EMPTY_ARRAY

    override fun getDisplayName(): String = StLanguage.displayName

    companion object {
        private val DESCRIPTORS: Array<AttributesDescriptor> = arrayOf(
            AttributesDescriptor("Keyword", StSyntaxHighlighter.KEYWORD),
            AttributesDescriptor("Built-in type", StSyntaxHighlighter.BUILTIN_TYPE),
            AttributesDescriptor("Identifier", StSyntaxHighlighter.IDENTIFIER),
            AttributesDescriptor("Literals//Boolean and null", StSyntaxHighlighter.CONSTANT),
            AttributesDescriptor("Literals//Number", StSyntaxHighlighter.NUMBER),
            AttributesDescriptor("Literals//Time and date literal", StSyntaxHighlighter.TIME_LITERAL),
            AttributesDescriptor("Literals//String", StSyntaxHighlighter.STRING),
            AttributesDescriptor("TwinCAT//Pragma", StSyntaxHighlighter.PRAGMA),
            AttributesDescriptor("TwinCAT//Direct address (%I, %Q, %M)", StSyntaxHighlighter.DIRECT_ADDRESS),
            AttributesDescriptor("Comments//Line comment", StSyntaxHighlighter.LINE_COMMENT),
            AttributesDescriptor("Comments//Block comment", StSyntaxHighlighter.BLOCK_COMMENT),
            AttributesDescriptor("Braces and Operators//Operator", StSyntaxHighlighter.OPERATOR),
            AttributesDescriptor("Braces and Operators//Parentheses", StSyntaxHighlighter.PARENTHESES),
            AttributesDescriptor("Braces and Operators//Brackets", StSyntaxHighlighter.BRACKETS),
            AttributesDescriptor("Braces and Operators//Comma", StSyntaxHighlighter.COMMA),
            AttributesDescriptor("Braces and Operators//Semicolon", StSyntaxHighlighter.SEMICOLON),
            AttributesDescriptor("Braces and Operators//Dot", StSyntaxHighlighter.DOT),
            AttributesDescriptor("Bad character", StSyntaxHighlighter.BAD_CHARACTER),
        )

        private val DEMO_TEXT: String = """
            {attribute 'qualified_only'}
            (* TwinCAT 3.1 Conveyor Controller
               (* nested comment: IEC 61131-3 OOP preview *)
            *)
            FUNCTION_BLOCK PUBLIC FB_Conveyor EXTENDS FB_BaseUnit IMPLEMENTS I_Conveyor
            VAR_INPUT
                bEnable       : BOOL := FALSE;
                fTargetSpeed  : LREAL := 1.5;
                tStartupDelay : TIME := T#500ms;
            END_VAR
            VAR_OUTPUT
                bRunning      : BOOL;
                nStatusMask   : WORD := 16#FF;
            END_VAR
            VAR
                bLimitSwitch  AT %IX0.0 : BOOL;
                bMotorOut     AT %Q*    : BOOL;
                tCycleBudget  : LTIME := LTIME#1s;
                sLabel        : STRING(80) := 'Conveyor A';
                wsInfo        : WSTRING(40) := "TwinCAT 3.1";
                pSetpoint     : POINTER TO LREAL := NULL;
                aSamples      : ARRAY[0..3] OF DINT := [1, 2, 3, 4];
                nIdx          : INT;
            END_VAR

            // Main cyclic control logic
            {region 'Control Logic'}
            IF bEnable AND bLimitSwitch THEN
                THIS^.bRunning := TRUE;
                bMotorOut := TRUE;
                FOR nIdx := 0 TO 3 DO
                    aSamples[nIdx] := nIdx * 10;
                END_FOR
            ELSIF pSetpoint <> NULL THEN
                bRunning := FALSE;
            ELSE
                bMotorOut := FALSE;
            END_IF
            {endregion}

            METHOD PUBLIC Reset : BOOL
            VAR_INPUT
                bClearMask : BOOL := TRUE;
            END_VAR
            IF bClearMask THEN
                nStatusMask := 16#00;
            END_IF
            bRunning := FALSE;
            Reset := TRUE;
            END_METHOD
            END_FUNCTION_BLOCK
        """.trimIndent()
    }
}
