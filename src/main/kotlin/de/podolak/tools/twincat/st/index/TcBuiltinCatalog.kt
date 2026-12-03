package de.podolak.tools.twincat.st.index

import java.util.Locale

/**
 * Built-in symbol catalog for Beckhoff TwinCAT 3.1 (Tc2_Standard, Tc2_System, Tc2_Utilities)
 * and IEC 61131-3 elementary data types, standard function blocks, system functions,
 * dynamic `*_TO_*` conversion functions, and `ADSLOG_MSGTYPE_*` global constants.
 *
 * All lookups are case-insensitive in accordance with IEC 61131-3.
 */
object TcBuiltinCatalog {

    const val BUILTIN_FILE_PATH: String = "<builtin>"

    private val functionBlockList: List<TcTypeSymbol> = listOf(
        builtinFb(
            name = "TON",
            documentation = "On-delay timer (Tc2_Standard). Sets Q to TRUE after IN has been TRUE continuously for duration PT.",
            variables = listOf(
                inputVar("IN", "BOOL", "TON", "Starts the on-delay timer on rising edge and holds it running while TRUE."),
                inputVar("PT", "TIME", "TON", "Preset delay duration before output Q becomes TRUE."),
                outputVar("Q", "BOOL", "TON", "TRUE once IN has remained TRUE for at least PT."),
                outputVar("ET", "TIME", "TON", "Elapsed time since IN became TRUE, clamped at PT."),
            ),
        ),
        builtinFb(
            name = "TOF",
            documentation = "Off-delay timer (Tc2_Standard). Holds Q TRUE for duration PT after IN transitions from TRUE to FALSE.",
            variables = listOf(
                inputVar("IN", "BOOL", "TOF", "Sets Q immediately while TRUE; starts off-delay on falling edge."),
                inputVar("PT", "TIME", "TOF", "Preset off-delay duration."),
                outputVar("Q", "BOOL", "TOF", "TRUE while IN is TRUE or while the off-delay timer is still running."),
                outputVar("ET", "TIME", "TOF", "Elapsed time since IN transitioned to FALSE, clamped at PT."),
            ),
        ),
        builtinFb(
            name = "TP",
            documentation = "Pulse timer (Tc2_Standard). Generates a pulse of fixed duration PT on Q when triggered by IN.",
            variables = listOf(
                inputVar("IN", "BOOL", "TP", "Trigger input starting a pulse of duration PT on a rising edge."),
                inputVar("PT", "TIME", "TP", "Pulse duration."),
                outputVar("Q", "BOOL", "TP", "TRUE for the duration of the generated pulse."),
                outputVar("ET", "TIME", "TP", "Elapsed pulse time."),
            ),
        ),
        builtinFb(
            name = "R_TRIG",
            documentation = "Rising edge detector (Tc2_Standard). Sets Q to TRUE for a single PLC cycle on a FALSE-to-TRUE transition of CLK.",
            variables = listOf(
                inputVar("CLK", "BOOL", "R_TRIG", "Input signal monitored for a rising edge."),
                outputVar("Q", "BOOL", "R_TRIG", "TRUE for one cycle when CLK transitions from FALSE to TRUE."),
            ),
        ),
        builtinFb(
            name = "F_TRIG",
            documentation = "Falling edge detector (Tc2_Standard). Sets Q to TRUE for a single PLC cycle on a TRUE-to-FALSE transition of CLK.",
            variables = listOf(
                inputVar("CLK", "BOOL", "F_TRIG", "Input signal monitored for a falling edge."),
                outputVar("Q", "BOOL", "F_TRIG", "TRUE for one cycle when CLK transitions from TRUE to FALSE."),
            ),
        ),
        builtinFb(
            name = "CTU",
            documentation = "Up counter (Tc2_Standard). Increments CV on each rising edge of CU and sets Q when CV >= PV.",
            variables = listOf(
                inputVar("CU", "BOOL", "CTU", "Count-up input (rising edge increments CV)."),
                inputVar("RESET", "BOOL", "CTU", "Resets counter value CV to 0 while TRUE."),
                inputVar("PV", "WORD", "CTU", "Preset target count value."),
                outputVar("Q", "BOOL", "CTU", "TRUE when CV >= PV."),
                outputVar("CV", "WORD", "CTU", "Current counter value."),
            ),
        ),
        builtinFb(
            name = "CTD",
            documentation = "Down counter (Tc2_Standard). Decrements CV on each rising edge of CD and sets Q when CV = 0.",
            variables = listOf(
                inputVar("CD", "BOOL", "CTD", "Count-down input (rising edge decrements CV)."),
                inputVar("LOAD", "BOOL", "CTD", "Loads PV into CV while TRUE."),
                inputVar("PV", "WORD", "CTD", "Preset start value loaded on LOAD."),
                outputVar("Q", "BOOL", "CTD", "TRUE when CV = 0."),
                outputVar("CV", "WORD", "CTD", "Current counter value."),
            ),
        ),
        builtinFb(
            name = "CTUD",
            documentation = "Up/down counter (Tc2_Standard). Counts up on CU and down on CD with independent RESET and LOAD inputs.",
            variables = listOf(
                inputVar("CU", "BOOL", "CTUD", "Count-up input (rising edge increments CV)."),
                inputVar("CD", "BOOL", "CTUD", "Count-down input (rising edge decrements CV)."),
                inputVar("RESET", "BOOL", "CTUD", "Resets CV to 0 while TRUE."),
                inputVar("LOAD", "BOOL", "CTUD", "Loads PV into CV while TRUE."),
                inputVar("PV", "WORD", "CTUD", "Preset count value."),
                outputVar("QU", "BOOL", "CTUD", "TRUE when CV >= PV."),
                outputVar("QD", "BOOL", "CTUD", "TRUE when CV = 0."),
                outputVar("CV", "WORD", "CTUD", "Current counter value."),
            ),
        ),
        builtinFb(
            name = "SR",
            documentation = "Bistable set-dominant flip-flop (Tc2_Standard). SET1 takes priority over RESET.",
            variables = listOf(
                inputVar("SET1", "BOOL", "SR", "Dominant set input."),
                inputVar("RESET", "BOOL", "SR", "Reset input."),
                outputVar("Q1", "BOOL", "SR", "Bistable output state."),
            ),
        ),
        builtinFb(
            name = "RS",
            documentation = "Bistable reset-dominant flip-flop (Tc2_Standard). RESET1 takes priority over SET.",
            variables = listOf(
                inputVar("SET", "BOOL", "RS", "Set input."),
                inputVar("RESET1", "BOOL", "RS", "Dominant reset input."),
                outputVar("Q1", "BOOL", "RS", "Bistable output state."),
            ),
        ),
        builtinFb(
            name = "NT_GetTime",
            documentation = "Reads the local Windows system time via ADS (Tc2_Utilities).",
            variables = listOf(
                inputVar("NETID", "T_AmsNetId", "NT_GetTime", "AMS NetId of the target TwinCAT system (empty string for local).", initialValue = "''"),
                inputVar("START", "BOOL", "NT_GetTime", "Starts reading system time on a rising edge."),
                inputVar("TMOUT", "TIME", "NT_GetTime", "ADS command timeout.", initialValue = "DEFAULT_ADS_TIMEOUT"),
                outputVar("BUSY", "BOOL", "NT_GetTime", "TRUE while the ADS request is in progress."),
                outputVar("ERR", "BOOL", "NT_GetTime", "TRUE if an ADS error occurred."),
                outputVar("ERRID", "UDINT", "NT_GetTime", "ADS error code when ERR is TRUE."),
                outputVar("TIMESTR", "TIMESTRUCT", "NT_GetTime", "Retrieved Windows local system time structure."),
            ),
        ),
        builtinFb(
            name = "FB_LocalSystemTime",
            documentation = "Continuously synchronizes and provides local TwinCAT system time (Tc2_Utilities).",
            variables = listOf(
                inputVar("sNetID", "T_AmsNetId", "FB_LocalSystemTime", "AMS NetId of the target system (empty for local).", initialValue = "''"),
                inputVar("bEnable", "BOOL", "FB_LocalSystemTime", "Enables periodic synchronization."),
                inputVar("dwCycle", "DWORD", "FB_LocalSystemTime", "Synchronization interval in seconds.", initialValue = "5"),
                inputVar("dwOpt", "DWORD", "FB_LocalSystemTime", "Optional synchronization flags.", initialValue = "1"),
                inputVar("tTimeout", "TIME", "FB_LocalSystemTime", "ADS request timeout.", initialValue = "DEFAULT_ADS_TIMEOUT"),
                inputVar("bGetTime", "BOOL", "FB_LocalSystemTime", "Triggers an immediate time update on rising edge."),
                outputVar("bValid", "BOOL", "FB_LocalSystemTime", "TRUE when systemTime holds a valid synchronized timestamp."),
                outputVar("systemTime", "TIMESTRUCT", "FB_LocalSystemTime", "Current synchronized local system time."),
                outputVar("tzID", "DWORD", "FB_LocalSystemTime", "Active daylight saving / timezone status identifier."),
            ),
        ),
        builtinFb(
            name = "ADSREAD",
            documentation = "Reads data from an ADS device by IndexGroup and IndexOffset (Tc2_System).",
            variables = listOf(
                inputVar("NETID", "T_AmsNetId", "ADSREAD", "AMS NetId of the target ADS device (empty string for local).", initialValue = "''"),
                inputVar("PORT", "T_AmsPort", "ADSREAD", "ADS port number of the target service (e.g. 851 for PLC runtime 1)."),
                inputVar("IDXGRP", "UDINT", "ADSREAD", "ADS index group."),
                inputVar("IDXOFFS", "UDINT", "ADSREAD", "ADS index offset."),
                inputVar("LEN", "UDINT", "ADSREAD", "Number of bytes to read into DESTADDR."),
                inputVar("DESTADDR", "PVOID", "ADSREAD", "Address of the destination buffer (typically ADR(var))."),
                inputVar("READ", "BOOL", "ADSREAD", "Starts the ADS read operation on a rising edge."),
                inputVar("TMOUT", "TIME", "ADSREAD", "ADS timeout.", initialValue = "DEFAULT_ADS_TIMEOUT"),
                outputVar("BUSY", "BOOL", "ADSREAD", "TRUE while the ADS read command is executing."),
                outputVar("ERR", "BOOL", "ADSREAD", "TRUE if the ADS read failed."),
                outputVar("ERRID", "UDINT", "ADSREAD", "ADS error code when ERR is TRUE."),
            ),
        ),
        builtinFb(
            name = "ADSWRITE",
            documentation = "Writes data to an ADS device by IndexGroup and IndexOffset (Tc2_System).",
            variables = listOf(
                inputVar("NETID", "T_AmsNetId", "ADSWRITE", "AMS NetId of the target ADS device (empty string for local).", initialValue = "''"),
                inputVar("PORT", "T_AmsPort", "ADSWRITE", "ADS port number of the target service."),
                inputVar("IDXGRP", "UDINT", "ADSWRITE", "ADS index group."),
                inputVar("IDXOFFS", "UDINT", "ADSWRITE", "ADS index offset."),
                inputVar("LEN", "UDINT", "ADSWRITE", "Number of bytes to write from SRCADDR."),
                inputVar("SRCADDR", "PVOID", "ADSWRITE", "Address of the source buffer (typically ADR(var))."),
                inputVar("WRITE", "BOOL", "ADSWRITE", "Starts the ADS write operation on a rising edge."),
                inputVar("TMOUT", "TIME", "ADSWRITE", "ADS timeout.", initialValue = "DEFAULT_ADS_TIMEOUT"),
                outputVar("BUSY", "BOOL", "ADSWRITE", "TRUE while the ADS write command is executing."),
                outputVar("ERR", "BOOL", "ADSWRITE", "TRUE if the ADS write failed."),
                outputVar("ERRID", "UDINT", "ADSWRITE", "ADS error code when ERR is TRUE."),
            ),
        ),
        builtinFb(
            name = "ADSREADWRITE",
            documentation = "Writes data to and reads data from an ADS device in a single atomic ADS request (Tc2_System).",
            variables = listOf(
                inputVar("NETID", "T_AmsNetId", "ADSREADWRITE", "AMS NetId of the target ADS device (empty string for local).", initialValue = "''"),
                inputVar("PORT", "T_AmsPort", "ADSREADWRITE", "ADS port number of the target service."),
                inputVar("IDXGRP", "UDINT", "ADSREADWRITE", "ADS index group."),
                inputVar("IDXOFFS", "UDINT", "ADSREADWRITE", "ADS index offset."),
                inputVar("WRITELEN", "UDINT", "ADSREADWRITE", "Number of bytes to write from SRCADDR."),
                inputVar("READLEN", "UDINT", "ADSREADWRITE", "Number of bytes to read into DESTADDR."),
                inputVar("SRCADDR", "PVOID", "ADSREADWRITE", "Address of the source write buffer."),
                inputVar("DESTADDR", "PVOID", "ADSREADWRITE", "Address of the destination read buffer."),
                inputVar("WRTRD", "BOOL", "ADSREADWRITE", "Starts the ADS read-write operation on a rising edge."),
                inputVar("TMOUT", "TIME", "ADSREADWRITE", "ADS timeout.", initialValue = "DEFAULT_ADS_TIMEOUT"),
                outputVar("BUSY", "BOOL", "ADSREADWRITE", "TRUE while the ADS read-write command is executing."),
                outputVar("ERR", "BOOL", "ADSREADWRITE", "TRUE if the ADS read-write failed."),
                outputVar("ERRID", "UDINT", "ADSREADWRITE", "ADS error code when ERR is TRUE."),
            ),
        ),
    )

    private val functionList: List<TcTypeSymbol> = listOf(
        // Beckhoff ADS Logging functions (Tc2_System)
        builtinFn(
            name = "ADSLOGSTR",
            returnType = "DINT",
            documentation = "Emits a formatted ADS log message with a STRING argument to the TwinCAT logger / message box (Tc2_System). Returns 0 on success or an ADS error code.",
            params = listOf(
                inputVar("msgCtrlMask", "DWORD", "ADSLOGSTR", "Bitmask of ADSLOG_MSGTYPE_* flags controlling severity and destination."),
                inputVar("msgFmtStr", "T_MaxString", "ADSLOGSTR", "Format string containing at most one '%s' placeholder."),
                inputVar("strArg", "T_MaxString", "ADSLOGSTR", "String argument substituted into msgFmtStr."),
            ),
        ),
        builtinFn(
            name = "ADSLOGDINT",
            returnType = "DINT",
            documentation = "Emits a formatted ADS log message with a DINT argument to the TwinCAT logger / message box (Tc2_System). Returns 0 on success or an ADS error code.",
            params = listOf(
                inputVar("msgCtrlMask", "DWORD", "ADSLOGDINT", "Bitmask of ADSLOG_MSGTYPE_* flags controlling severity and destination."),
                inputVar("msgFmtStr", "T_MaxString", "ADSLOGDINT", "Format string containing at most one '%d' placeholder."),
                inputVar("dintArg", "DINT", "ADSLOGDINT", "Signed 32-bit integer argument substituted into msgFmtStr."),
            ),
        ),
        builtinFn(
            name = "ADSLOGLREAL",
            returnType = "DINT",
            documentation = "Emits a formatted ADS log message with an LREAL argument to the TwinCAT logger / message box (Tc2_System). Returns 0 on success or an ADS error code.",
            params = listOf(
                inputVar("msgCtrlMask", "DWORD", "ADSLOGLREAL", "Bitmask of ADSLOG_MSGTYPE_* flags controlling severity and destination."),
                inputVar("msgFmtStr", "T_MaxString", "ADSLOGLREAL", "Format string containing at most one '%f' placeholder."),
                inputVar("lrealArg", "LREAL", "ADSLOGLREAL", "64-bit floating-point argument substituted into msgFmtStr."),
            ),
        ),
        // Core pointer / memory operators & functions (Tc2_System)
        builtinFn(
            name = "ADR",
            returnType = "PVOID",
            documentation = "Address operator returning the memory address (PVOID) of a variable, structure, array, or function block instance.",
            params = listOf(
                inputVar("in", "ANY", "ADR", "Variable or instance whose memory address is returned."),
            ),
        ),
        builtinFn(
            name = "SIZEOF",
            returnType = "UDINT",
            documentation = "Size operator returning the memory size in bytes occupied by a variable or data type.",
            params = listOf(
                inputVar("in", "ANY", "SIZEOF", "Variable or data type whose byte size is evaluated."),
            ),
        ),
        builtinFn(
            name = "REF",
            returnType = "REFERENCE TO ANY",
            documentation = "Reference operator creating a typed REFERENCE TO the given variable.",
            params = listOf(
                inputVar("in", "ANY", "REF", "Variable to bind to a reference."),
            ),
        ),
        builtinFn(
            name = "MEMCPY",
            returnType = "UDINT",
            documentation = "Copies n bytes from srcAddr to destAddr (Tc2_System). Buffers must not overlap; use MEMMOVE for overlapping regions.",
            params = listOf(
                inputVar("destAddr", "PVOID", "MEMCPY", "Destination memory address."),
                inputVar("srcAddr", "PVOID", "MEMCPY", "Source memory address."),
                inputVar("n", "UDINT", "MEMCPY", "Number of bytes to copy."),
            ),
        ),
        builtinFn(
            name = "MEMSET",
            returnType = "UDINT",
            documentation = "Fills n bytes starting at destAddr with fillByte (Tc2_System).",
            params = listOf(
                inputVar("destAddr", "PVOID", "MEMSET", "Destination memory address."),
                inputVar("fillByte", "BYTE", "MEMSET", "Byte value written to each position."),
                inputVar("n", "UDINT", "MEMSET", "Number of bytes to fill."),
            ),
        ),
        builtinFn(
            name = "MEMCMP",
            returnType = "DINT",
            documentation = "Compares n bytes at pBuf1 and pBuf2 (Tc2_System). Returns 0 if equal, <0 if pBuf1 < pBuf2, >0 if pBuf1 > pBuf2.",
            params = listOf(
                inputVar("pBuf1", "PVOID", "MEMCMP", "Address of first memory buffer."),
                inputVar("pBuf2", "PVOID", "MEMCMP", "Address of second memory buffer."),
                inputVar("n", "UDINT", "MEMCMP", "Number of bytes to compare."),
            ),
        ),
        builtinFn(
            name = "MEMMOVE",
            returnType = "UDINT",
            documentation = "Copies n bytes from srcAddr to destAddr safely even if memory regions overlap (Tc2_System).",
            params = listOf(
                inputVar("destAddr", "PVOID", "MEMMOVE", "Destination memory address."),
                inputVar("srcAddr", "PVOID", "MEMMOVE", "Source memory address."),
                inputVar("n", "UDINT", "MEMMOVE", "Number of bytes to move."),
            ),
        ),
        // TwinCAT string case helpers (Tc2_Utilities)
        builtinFn(
            name = "F_ToLCase",
            returnType = "T_MaxString",
            documentation = "Converts all uppercase ASCII characters in the input string to lowercase (Tc2_Utilities).",
            params = listOf(
                inputVar("in", "T_MaxString", "F_ToLCase", "Input string to convert to lowercase."),
            ),
        ),
        builtinFn(
            name = "F_ToUCase",
            returnType = "T_MaxString",
            documentation = "Converts all lowercase ASCII characters in the input string to uppercase (Tc2_Utilities).",
            params = listOf(
                inputVar("in", "T_MaxString", "F_ToUCase", "Input string to convert to uppercase."),
            ),
        ),
        // IEC 61131-3 standard string functions (Tc2_Standard)
        builtinFn(
            name = "CONCAT",
            returnType = "STRING",
            documentation = "Concatenates two strings (Tc2_Standard).",
            params = listOf(
                inputVar("STR1", "STRING", "CONCAT", "First string."),
                inputVar("STR2", "STRING", "CONCAT", "Second string appended to STR1."),
            ),
        ),
        builtinFn(
            name = "LEN",
            returnType = "INT",
            documentation = "Returns the current character length of STR (Tc2_Standard).",
            params = listOf(
                inputVar("STR", "STRING", "LEN", "Input string."),
            ),
        ),
        builtinFn(
            name = "LEFT",
            returnType = "STRING",
            documentation = "Returns the leftmost SIZE characters of STR (Tc2_Standard).",
            params = listOf(
                inputVar("STR", "STRING", "LEFT", "Input string."),
                inputVar("SIZE", "INT", "LEFT", "Number of characters to extract from the left."),
            ),
        ),
        builtinFn(
            name = "RIGHT",
            returnType = "STRING",
            documentation = "Returns the rightmost SIZE characters of STR (Tc2_Standard).",
            params = listOf(
                inputVar("STR", "STRING", "RIGHT", "Input string."),
                inputVar("SIZE", "INT", "RIGHT", "Number of characters to extract from the right."),
            ),
        ),
        builtinFn(
            name = "MID",
            returnType = "STRING",
            documentation = "Extracts a substring of LEN characters from STR starting at 1-based position POS (Tc2_Standard).",
            params = listOf(
                inputVar("STR", "STRING", "MID", "Input string."),
                inputVar("LEN", "INT", "MID", "Number of characters to extract."),
                inputVar("POS", "INT", "MID", "1-based start character position."),
            ),
        ),
        builtinFn(
            name = "FIND",
            returnType = "INT",
            documentation = "Returns the 1-based position of the first occurrence of STR2 inside STR1, or 0 if not found (Tc2_Standard).",
            params = listOf(
                inputVar("STR1", "STRING", "FIND", "String to search in."),
                inputVar("STR2", "STRING", "FIND", "Substring to search for."),
            ),
        ),
        builtinFn(
            name = "DELETE",
            returnType = "STRING",
            documentation = "Deletes LEN characters from STR starting at 1-based position POS (Tc2_Standard).",
            params = listOf(
                inputVar("STR", "STRING", "DELETE", "Input string."),
                inputVar("LEN", "INT", "DELETE", "Number of characters to delete."),
                inputVar("POS", "INT", "DELETE", "1-based start character position."),
            ),
        ),
        builtinFn(
            name = "INSERT",
            returnType = "STRING",
            documentation = "Inserts STR2 into STR1 after character position POS (Tc2_Standard).",
            params = listOf(
                inputVar("STR1", "STRING", "INSERT", "Target string."),
                inputVar("STR2", "STRING", "INSERT", "String to insert."),
                inputVar("POS", "INT", "INSERT", "Character position after which STR2 is inserted (0 inserts at start)."),
            ),
        ),
        builtinFn(
            name = "REPLACE",
            returnType = "STRING",
            documentation = "Replaces L characters of STR1 starting at 1-based position P with STR2 (Tc2_Standard).",
            params = listOf(
                inputVar("STR1", "STRING", "REPLACE", "Original string."),
                inputVar("STR2", "STRING", "REPLACE", "Replacement string."),
                inputVar("L", "INT", "REPLACE", "Number of characters to replace."),
                inputVar("P", "INT", "REPLACE", "1-based start position in STR1."),
            ),
        ),
        // IEC 61131-3 standard math functions
        builtinFn(
            name = "ABS",
            returnType = "ANY_NUM",
            documentation = "Returns the absolute value of IN.",
            params = listOf(inputVar("IN", "ANY_NUM", "ABS", "Numeric input value.")),
        ),
        builtinFn(
            name = "SQRT",
            returnType = "ANY_REAL",
            documentation = "Returns the square root of IN.",
            params = listOf(inputVar("IN", "ANY_REAL", "SQRT", "Non-negative floating-point value.")),
        ),
        builtinFn(
            name = "LN",
            returnType = "ANY_REAL",
            documentation = "Returns the natural logarithm (base e) of IN.",
            params = listOf(inputVar("IN", "ANY_REAL", "LN", "Positive floating-point value.")),
        ),
        builtinFn(
            name = "LOG",
            returnType = "ANY_REAL",
            documentation = "Returns the base-10 logarithm of IN.",
            params = listOf(inputVar("IN", "ANY_REAL", "LOG", "Positive floating-point value.")),
        ),
        builtinFn(
            name = "EXP",
            returnType = "ANY_REAL",
            documentation = "Returns the exponential value e^IN.",
            params = listOf(inputVar("IN", "ANY_REAL", "EXP", "Exponent value.")),
        ),
        builtinFn(
            name = "SIN",
            returnType = "ANY_REAL",
            documentation = "Returns the sine of angle IN (in radians).",
            params = listOf(inputVar("IN", "ANY_REAL", "SIN", "Angle in radians.")),
        ),
        builtinFn(
            name = "COS",
            returnType = "ANY_REAL",
            documentation = "Returns the cosine of angle IN (in radians).",
            params = listOf(inputVar("IN", "ANY_REAL", "COS", "Angle in radians.")),
        ),
        builtinFn(
            name = "TAN",
            returnType = "ANY_REAL",
            documentation = "Returns the tangent of angle IN (in radians).",
            params = listOf(inputVar("IN", "ANY_REAL", "TAN", "Angle in radians.")),
        ),
        // IEC 61131-3 standard selection & comparison functions
        builtinFn(
            name = "MIN",
            returnType = "ANY",
            documentation = "Returns the minimum of IN1 and IN2.",
            params = listOf(
                inputVar("IN1", "ANY", "MIN", "First input value."),
                inputVar("IN2", "ANY", "MIN", "Second input value."),
            ),
        ),
        builtinFn(
            name = "MAX",
            returnType = "ANY",
            documentation = "Returns the maximum of IN1 and IN2.",
            params = listOf(
                inputVar("IN1", "ANY", "MAX", "First input value."),
                inputVar("IN2", "ANY", "MAX", "Second input value."),
            ),
        ),
        builtinFn(
            name = "LIMIT",
            returnType = "ANY",
            documentation = "Clamps IN to the inclusive range [MN, MX].",
            params = listOf(
                inputVar("MN", "ANY", "LIMIT", "Lower bound."),
                inputVar("IN", "ANY", "LIMIT", "Input value to clamp."),
                inputVar("MX", "ANY", "LIMIT", "Upper bound."),
            ),
        ),
        builtinFn(
            name = "SEL",
            returnType = "ANY",
            documentation = "Binary selection: returns IN0 when G is FALSE, or IN1 when G is TRUE.",
            params = listOf(
                inputVar("G", "BOOL", "SEL", "Selector input (FALSE -> IN0, TRUE -> IN1)."),
                inputVar("IN0", "ANY", "SEL", "Value returned when G is FALSE."),
                inputVar("IN1", "ANY", "SEL", "Value returned when G is TRUE."),
            ),
        ),
        builtinFn(
            name = "MUX",
            returnType = "ANY",
            documentation = "Multiplexer: selects the K-th input value (0-based) from IN0, IN1, ....",
            params = listOf(
                inputVar("K", "ANY_INT", "MUX", "0-based selector index."),
                inputVar("IN0", "ANY", "MUX", "Value selected when K = 0."),
                inputVar("IN1", "ANY", "MUX", "Value selected when K = 1."),
            ),
        ),
        // IEC 61131-3 standard bit-shift & bit-rotate functions
        builtinFn(
            name = "SHL",
            returnType = "ANY_BIT",
            documentation = "Shifts bit string IN left by N bits, filling vacated lower bits with 0.",
            params = listOf(
                inputVar("IN", "ANY_BIT", "SHL", "Bit string value to shift."),
                inputVar("N", "ANY_INT", "SHL", "Number of bit positions to shift left."),
            ),
        ),
        builtinFn(
            name = "SHR",
            returnType = "ANY_BIT",
            documentation = "Shifts bit string IN right by N bits, filling vacated upper bits with 0.",
            params = listOf(
                inputVar("IN", "ANY_BIT", "SHR", "Bit string value to shift."),
                inputVar("N", "ANY_INT", "SHR", "Number of bit positions to shift right."),
            ),
        ),
        builtinFn(
            name = "ROL",
            returnType = "ANY_BIT",
            documentation = "Rotates bit string IN left by N bits.",
            params = listOf(
                inputVar("IN", "ANY_BIT", "ROL", "Bit string value to rotate."),
                inputVar("N", "ANY_INT", "ROL", "Number of bit positions to rotate left."),
            ),
        ),
        builtinFn(
            name = "ROR",
            returnType = "ANY_BIT",
            documentation = "Rotates bit string IN right by N bits.",
            params = listOf(
                inputVar("IN", "ANY_BIT", "ROR", "Bit string value to rotate."),
                inputVar("N", "ANY_INT", "ROR", "Number of bit positions to rotate right."),
            ),
        ),
    )

    private val elementaryTypeList: List<TcTypeSymbol> = listOf(
        builtinType("BOOL", "Boolean value (TRUE or FALSE, 1 byte)."),
        builtinType("BYTE", "8-bit unsigned bit string (0..255)."),
        builtinType("WORD", "16-bit unsigned bit string (0..65535)."),
        builtinType("DWORD", "32-bit unsigned bit string."),
        builtinType("LWORD", "64-bit unsigned bit string."),
        builtinType("SINT", "8-bit signed integer (-128..127)."),
        builtinType("USINT", "8-bit unsigned integer (0..255)."),
        builtinType("INT", "16-bit signed integer (-32768..32767)."),
        builtinType("UINT", "16-bit unsigned integer (0..65535)."),
        builtinType("DINT", "32-bit signed integer (-2147483648..2147483647)."),
        builtinType("UDINT", "32-bit unsigned integer (0..4294967295)."),
        builtinType("LINT", "64-bit signed integer."),
        builtinType("ULINT", "64-bit unsigned integer."),
        builtinType("REAL", "32-bit IEEE 754 single-precision floating-point number."),
        builtinType("LREAL", "64-bit IEEE 754 double-precision floating-point number."),
        builtinType("STRING", "Single-byte ASCII string (default length 80 characters)."),
        builtinType("WSTRING", "UTF-16 wide-character string (default length 80 characters)."),
        builtinType("TIME", "32-bit duration with 1 ms resolution (e.g. T#1s500ms)."),
        builtinType("LTIME", "64-bit duration with 1 ns resolution (e.g. LTIME#500ns)."),
        builtinType("DATE", "32-bit calendar date (e.g. D#2026-11-30)."),
        builtinType("LDATE", "64-bit calendar date."),
        builtinType("TOD", "32-bit time of day (alias for TIME_OF_DAY, e.g. TOD#12:30:00)."),
        builtinType("TIME_OF_DAY", "32-bit time of day with 1 ms resolution."),
        builtinType("DT", "32-bit date and time (alias for DATE_AND_TIME, e.g. DT#2026-11-30-12:00:00)."),
        builtinType("DATE_AND_TIME", "32-bit combined date and time."),
        builtinType("PVOID", "Platform-dependent untyped memory pointer (32-bit on x86, 64-bit on x64)."),
        builtinType("UXINT", "Platform-dependent unsigned pointer-sized integer (32-bit on x86, 64-bit on x64)."),
        builtinType("XINT", "Platform-dependent signed pointer-sized integer (32-bit on x86, 64-bit on x64)."),
        builtinType("XWORD", "Platform-dependent pointer-sized bit string (32-bit on x86, 64-bit on x64)."),
        builtinType("BIT", "Single-bit field type allowed inside STRUCT and FUNCTION_BLOCK declarations."),
    )

    private val systemSupportTypes: List<TcTypeSymbol> = listOf(
        TcTypeSymbol(
            name = "T_MaxString",
            kind = TcSymbolKind.ALIAS,
            filePath = BUILTIN_FILE_PATH,
            aliasTarget = "STRING(255)",
            documentation = "TwinCAT system string type alias for STRING(255) (Tc2_System).",
        ),
        TcTypeSymbol(
            name = "T_AmsNetId",
            kind = TcSymbolKind.ALIAS,
            filePath = BUILTIN_FILE_PATH,
            aliasTarget = "STRING(23)",
            documentation = "TwinCAT AMS NetId string alias (e.g. '192.168.0.1.1.1', Tc2_System).",
        ),
        TcTypeSymbol(
            name = "T_AmsPort",
            kind = TcSymbolKind.ALIAS,
            filePath = BUILTIN_FILE_PATH,
            aliasTarget = "UINT",
            documentation = "TwinCAT AMS port number alias (UINT, e.g. 851 for PLC runtime 1, Tc2_System).",
        ),
        TcTypeSymbol(
            name = "TIMESTRUCT",
            kind = TcSymbolKind.STRUCT,
            filePath = BUILTIN_FILE_PATH,
            variables = listOf(
                fieldVar("wYear", "WORD", "TIMESTRUCT", "Year (1970..2106)."),
                fieldVar("wMonth", "WORD", "TIMESTRUCT", "Month (1..12)."),
                fieldVar("wDayOfWeek", "WORD", "TIMESTRUCT", "Day of week (0 = Sunday .. 6 = Saturday)."),
                fieldVar("wDay", "WORD", "TIMESTRUCT", "Day of month (1..31)."),
                fieldVar("wHour", "WORD", "TIMESTRUCT", "Hour (0..23)."),
                fieldVar("wMinute", "WORD", "TIMESTRUCT", "Minute (0..59)."),
                fieldVar("wSecond", "WORD", "TIMESTRUCT", "Second (0..59)."),
                fieldVar("wMilliseconds", "WORD", "TIMESTRUCT", "Milliseconds (0..999)."),
            ),
            documentation = "Windows / TwinCAT broken-down system timestamp structure (Tc2_Utilities).",
        ),
    )

    private val constantList: List<TcVariableSymbol> = listOf(
        builtinConst(
            name = "ADSLOG_MSGTYPE_HINT",
            typeName = "DWORD",
            initialValue = "16#0001",
            documentation = "ADS log message type flag: informational hint message (Tc2_System).",
        ),
        builtinConst(
            name = "ADSLOG_MSGTYPE_WARN",
            typeName = "DWORD",
            initialValue = "16#0002",
            documentation = "ADS log message type flag: warning message (Tc2_System).",
        ),
        builtinConst(
            name = "ADSLOG_MSGTYPE_ERROR",
            typeName = "DWORD",
            initialValue = "16#0004",
            documentation = "ADS log message type flag: error message (Tc2_System).",
        ),
        builtinConst(
            name = "ADSLOG_MSGTYPE_LOG",
            typeName = "DWORD",
            initialValue = "16#0010",
            documentation = "ADS log message type flag: write message to TwinCAT system/event logger (Tc2_System).",
        ),
        builtinConst(
            name = "ADSLOG_MSGTYPE_MSGBOX",
            typeName = "DWORD",
            initialValue = "16#0020",
            documentation = "ADS log message type flag: display Windows message box (Tc2_System).",
        ),
        builtinConst(
            name = "ADSLOG_MSGTYPE_RESOURCE",
            typeName = "DWORD",
            initialValue = "16#0040",
            documentation = "ADS log message type flag: load message string from resource DLL (Tc2_System).",
        ),
        builtinConst(
            name = "ADSLOG_MSGTYPE_STRING",
            typeName = "DWORD",
            initialValue = "16#0080",
            documentation = "ADS log message type flag: string-formatted log entry (Tc2_System).",
        ),
        builtinConst(
            name = "DEFAULT_ADS_TIMEOUT",
            typeName = "TIME",
            initialValue = "T#5s",
            documentation = "Default timeout duration for TwinCAT ADS function blocks (Tc2_System).",
        ),
    )

    private val convertibleTypeNames: Set<String> = (
        elementaryTypeList.map { it.name.uppercase(Locale.ROOT) } +
            listOf("LTOD", "LTIME_OF_DAY", "LDT", "LDATE_AND_TIME", "BCD")
        ).toSet()

    private val fbByLowerName: Map<String, TcTypeSymbol> =
        functionBlockList.associateBy { it.name.lowercase(Locale.ROOT) }

    private val fnByLowerName: Map<String, TcTypeSymbol> =
        functionList.associateBy { it.name.lowercase(Locale.ROOT) }

    private val elementaryByLowerName: Map<String, TcTypeSymbol> =
        elementaryTypeList.associateBy { it.name.lowercase(Locale.ROOT) }

    private val allStaticTypesList: List<TcTypeSymbol> =
        functionBlockList + functionList + elementaryTypeList + systemSupportTypes

    private val allStaticByLowerName: Map<String, TcTypeSymbol> =
        allStaticTypesList.associateBy { it.name.lowercase(Locale.ROOT) }

    private val constantsByLowerName: Map<String, TcVariableSymbol> =
        constantList.associateBy { it.name.lowercase(Locale.ROOT) }

    /**
     * Resolves any built-in FB, function, elementary type, TwinCAT system type, or dynamic
     * IEC `*_TO_*` / `TO_*` conversion function by [name] (case-insensitive).
     * Library prefixes such as `Tc2_Standard.TON` are transparently stripped on fallback.
     */
    fun findType(name: String): TcTypeSymbol? {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return null
        val lower = trimmed.lowercase(Locale.ROOT)
        allStaticByLowerName[lower]?.let { return it }
        resolveConversionFunction(trimmed)?.let { return it }

        if ('.' in trimmed) {
            val simpleName = trimmed.substringAfterLast('.')
            val simpleLower = simpleName.lowercase(Locale.ROOT)
            allStaticByLowerName[simpleLower]?.let { return it }
            resolveConversionFunction(simpleName)?.let { return it }
        }
        return null
    }

    /** Looks up a built-in function block (e.g. `TON`, `TOF`, `R_TRIG`, `ADSREAD`), case-insensitively. */
    fun findFunctionBlock(name: String): TcTypeSymbol? {
        val simple = normalizeSimpleLookup(name) ?: return null
        return fbByLowerName[simple]
    }

    /** Looks up a built-in or dynamic conversion function (e.g. `ADSLOGSTR`, `ADR`, `INT_TO_LREAL`), case-insensitively. */
    fun findFunction(name: String): TcTypeSymbol? {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return null
        val simple = normalizeSimpleLookup(trimmed) ?: return null
        fnByLowerName[simple]?.let { return it }
        return resolveConversionFunction(trimmed.substringAfterLast('.'))
    }

    /** Looks up an IEC 61131-3 / TwinCAT elementary data type (e.g. `LREAL`, `BOOL`, `STRING`), case-insensitively. */
    fun findElementaryType(name: String): TcTypeSymbol? {
        val lower = name.trim().lowercase(Locale.ROOT)
        if (lower.isEmpty()) return null
        return elementaryByLowerName[lower]
    }

    /** Returns `true` if [name] is one of the built-in elementary IEC / TwinCAT data types. */
    fun isElementaryType(name: String): Boolean = findElementaryType(name) != null

    /**
     * Dynamically recognizes IEC 61131-3 & TwinCAT type conversion functions such as
     * `INT_TO_LREAL`, `DINT_TO_STRING`, `BOOL_TO_INT`, `REAL_TO_DINT`, `UDINT_TO_TIME`,
     * or IEC v3 overloaded `TO_LREAL` / `TO_INT` / `TO_STRING`.
     */
    fun resolveConversionFunction(name: String): TcTypeSymbol? {
        val upper = name.trim().uppercase(Locale.ROOT)
        if (upper.isEmpty()) return null

        val sepIndex = upper.indexOf("_TO_")
        if (sepIndex > 0 && upper.indexOf("_TO_", sepIndex + 4) == -1) {
            val sourceType = upper.substring(0, sepIndex)
            val targetType = upper.substring(sepIndex + 4)
            if (sourceType in convertibleTypeNames && targetType in convertibleTypeNames && sourceType != targetType) {
                val canonicalName = "${sourceType}_TO_${targetType}"
                return TcTypeSymbol(
                    name = canonicalName,
                    kind = TcSymbolKind.BUILTIN_FUNCTION,
                    filePath = BUILTIN_FILE_PATH,
                    returnType = targetType,
                    variables = listOf(
                        inputVar(
                            name = "in",
                            typeName = sourceType,
                            ownerName = canonicalName,
                            doc = "Input value of type $sourceType converted to $targetType.",
                        ),
                    ),
                    documentation = "IEC 61131-3 type conversion function converting `$sourceType` to `$targetType`.",
                )
            }
        }

        if (upper.startsWith("TO_") && upper.length > 3) {
            val targetType = upper.substring(3)
            if (targetType in convertibleTypeNames) {
                val canonicalName = "TO_$targetType"
                return TcTypeSymbol(
                    name = canonicalName,
                    kind = TcSymbolKind.BUILTIN_FUNCTION,
                    filePath = BUILTIN_FILE_PATH,
                    returnType = targetType,
                    variables = listOf(
                        inputVar(
                            name = "in",
                            typeName = "ANY",
                            ownerName = canonicalName,
                            doc = "Input value converted to $targetType.",
                        ),
                    ),
                    documentation = "IEC 61131-3 overloaded conversion operator converting any compatible value to `$targetType`.",
                )
            }
        }

        return null
    }

    /** Looks up a built-in global constant such as `ADSLOG_MSGTYPE_WARN` or `DEFAULT_ADS_TIMEOUT`, case-insensitively. */
    fun findConstant(name: String): TcVariableSymbol? {
        val simple = normalizeSimpleLookup(name) ?: return null
        return constantsByLowerName[simple]
    }

    /** Resolves a single member/parameter of a built-in FB or system struct (e.g. `TON.Q`, `ADSREAD.BUSY`, `TIMESTRUCT.wYear`). */
    fun findMember(ownerTypeName: String, memberName: String): TcResolvedMember? {
        val owner = findType(ownerTypeName) ?: return null
        val targetLower = memberName.trim().lowercase(Locale.ROOT)
        if (targetLower.isEmpty()) return null
        val variable = owner.variables.firstOrNull { it.name.lowercase(Locale.ROOT) == targetLower }
        if (variable != null) {
            return TcResolvedMember.Variable(
                variable = variable,
                declaringTypeName = owner.name,
                inherited = false,
            )
        }
        val member = owner.members.firstOrNull { it.name.lowercase(Locale.ROOT) == targetLower }
        if (member != null) {
            return TcResolvedMember.Member(
                member = member,
                declaringTypeName = owner.name,
                inherited = false,
            )
        }
        return null
    }

    /** Returns all members/parameters of a built-in FB, function, or system struct. */
    fun getMembersOf(ownerTypeName: String): List<TcResolvedMember> {
        val owner = findType(ownerTypeName) ?: return emptyList()
        val result = ArrayList<TcResolvedMember>(owner.variables.size + owner.members.size)
        for (variable in owner.variables) {
            result.add(TcResolvedMember.Variable(variable = variable, declaringTypeName = owner.name, inherited = false))
        }
        for (member in owner.members) {
            result.add(TcResolvedMember.Member(member = member, declaringTypeName = owner.name, inherited = false))
        }
        return result
    }

    /** Case-insensitive prefix search across all statically catalogued built-in FBs, functions, and types. */
    fun findByPrefix(prefix: String): List<TcTypeSymbol> {
        val trimmed = prefix.trim()
        if (trimmed.isEmpty()) return allStaticTypesList
        return allStaticTypesList.filter { it.name.startsWith(trimmed, ignoreCase = true) }
    }

    /** Case-insensitive prefix search across built-in global constants (e.g. `ADSLOG_MSGTYPE_`). */
    fun findConstantsByPrefix(prefix: String): List<TcVariableSymbol> {
        val trimmed = prefix.trim()
        if (trimmed.isEmpty()) return constantList
        return constantList.filter { it.name.startsWith(trimmed, ignoreCase = true) }
    }

    fun allFunctionBlocks(): List<TcTypeSymbol> = functionBlockList

    fun allFunctions(): List<TcTypeSymbol> = functionList

    fun allElementaryTypes(): List<TcTypeSymbol> = elementaryTypeList

    fun allConstants(): List<TcVariableSymbol> = constantList

    fun allTypes(): List<TcTypeSymbol> = allStaticTypesList

    private fun normalizeSimpleLookup(name: String): String? {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return null
        val simple = if ('.' in trimmed) trimmed.substringAfterLast('.') else trimmed
        return simple.lowercase(Locale.ROOT).takeIf { it.isNotEmpty() }
    }

    private fun builtinFb(
        name: String,
        documentation: String,
        variables: List<TcVariableSymbol>,
    ): TcTypeSymbol = TcTypeSymbol(
        name = name,
        kind = TcSymbolKind.BUILTIN_FB,
        filePath = BUILTIN_FILE_PATH,
        variables = variables,
        documentation = documentation,
    )

    private fun builtinFn(
        name: String,
        returnType: String,
        documentation: String,
        params: List<TcVariableSymbol>,
    ): TcTypeSymbol = TcTypeSymbol(
        name = name,
        kind = TcSymbolKind.BUILTIN_FUNCTION,
        filePath = BUILTIN_FILE_PATH,
        returnType = returnType,
        variables = params,
        documentation = documentation,
    )

    private fun builtinType(name: String, documentation: String): TcTypeSymbol = TcTypeSymbol(
        name = name,
        kind = TcSymbolKind.BUILTIN_TYPE,
        filePath = BUILTIN_FILE_PATH,
        documentation = documentation,
    )

    private fun inputVar(
        name: String,
        typeName: String,
        ownerName: String,
        doc: String,
        initialValue: String? = null,
    ): TcVariableSymbol = TcVariableSymbol(
        name = name,
        typeName = typeName,
        scope = TcVarScope.VAR_INPUT,
        initialValue = initialValue,
        documentation = doc,
        ownerName = ownerName,
    )

    private fun outputVar(
        name: String,
        typeName: String,
        ownerName: String,
        doc: String,
    ): TcVariableSymbol = TcVariableSymbol(
        name = name,
        typeName = typeName,
        scope = TcVarScope.VAR_OUTPUT,
        documentation = doc,
        ownerName = ownerName,
    )

    private fun fieldVar(
        name: String,
        typeName: String,
        ownerName: String,
        doc: String,
    ): TcVariableSymbol = TcVariableSymbol(
        name = name,
        typeName = typeName,
        scope = TcVarScope.FIELD,
        documentation = doc,
        ownerName = ownerName,
    )

    private fun builtinConst(
        name: String,
        typeName: String,
        initialValue: String,
        documentation: String,
    ): TcVariableSymbol = TcVariableSymbol(
        name = name,
        typeName = typeName,
        scope = TcVarScope.VAR_GLOBAL,
        initialValue = initialValue,
        isConstant = true,
        documentation = documentation,
        ownerName = "Tc2_System",
    )
}
