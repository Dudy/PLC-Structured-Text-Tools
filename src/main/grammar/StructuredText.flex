package de.podolak.tools.twincat.st.lexer;

import com.intellij.lexer.FlexLexer;
import com.intellij.psi.TokenType;
import com.intellij.psi.tree.IElementType;

import static de.podolak.tools.twincat.st.psi.StTokenTypes.*;

%%

%{
  private int commentStart;
  private int commentDepth;

  public StructuredTextLexer() {
    this((java.io.Reader) null);
  }
%}

%public
%class StructuredTextLexer
%implements FlexLexer
%unicode
%caseless
%function advance
%type IElementType

%xstate IN_BLOCK_COMMENT

WHITE_SPACE       = [ \t\f\r\n]+
LINE_COMMENT      = "//" [^\r\n]*
C_BLOCK_COMMENT   = "/*" ([^*] | \*+ [^*/])* (\*+ "/"?)?

STRING_LITERAL    = "'" ([^'$\r\n] | "$" [^\r\n])* ("'" | "$")?
WSTRING_LITERAL   = "\"" ([^\"$\r\n] | "$" [^\r\n])* ("\"" | "$")?

PRAGMA_SSTRING    = "'" ([^'$\r\n] | "$" [^\r\n])* "'"
PRAGMA_WSTRING    = "\"" ([^\"$\r\n] | "$" [^\r\n])* "\""
PRAGMA            = "{" ([^}'\"] | {PRAGMA_SSTRING} | {PRAGMA_WSTRING})* ("}" | "'" ([^'$\r\n] | "$" [^\r\n])* "$"? | "\"" ([^\"$\r\n] | "$" [^\r\n])* "$"? )?

DEC_INT           = [0-9] ("_"? [0-9])*
BIN_INT           = "2#" "_"? [01] ("_"? [01])*
OCT_INT           = "8#" "_"? [0-7] ("_"? [0-7])*
DEC_BASED_INT     = "10#" "_"? [0-9] ("_"? [0-9])*
HEX_INT           = "16#" "_"? [0-9a-fA-F] ("_"? [0-9a-fA-F])*
BASED_INT         = {BIN_INT} | {OCT_INT} | {DEC_BASED_INT} | {HEX_INT}

EXPONENT          = [eE] [+-]? {DEC_INT}
REAL_NUMBER       = {DEC_INT} "." {DEC_INT} ({EXPONENT})? | {DEC_INT} {EXPONENT}

INT_TYPE_PREFIX   = "BOOL" | "BIT" | "BYTE" | "WORD" | "DWORD" | "LWORD" | "XWORD"
                  | "SINT" | "USINT" | "INT" | "UINT" | "DINT" | "UDINT"
                  | "LINT" | "ULINT" | "XINT" | "UXINT" | "PVOID"
REAL_TYPE_PREFIX  = "REAL" | "LREAL"

TYPED_INT_LITERAL  = {INT_TYPE_PREFIX} "#" ({BASED_INT} | [+-]? {DEC_INT})
TYPED_REAL_LITERAL = {REAL_TYPE_PREFIX} "#" [+-]? ({REAL_NUMBER} | {DEC_INT})

DURATION_PREFIX   = "LTIME" | "TIME" | "LT" | "T"
DURATION_PART     = {DEC_INT} ("." {DEC_INT})? ("ns" | "us" | "ms" | "d" | "h" | "m" | "s")
DURATION_LITERAL  = {DURATION_PREFIX} "#" [+-]? {DURATION_PART} ("_"? {DURATION_PART})*

DATE_PREFIX       = "LDATE" | "DATE" | "LD" | "D"
DATE_LITERAL      = {DATE_PREFIX} "#" [0-9]+ "-" [0-9]+ "-" [0-9]+

TOD_PREFIX        = "LTIME_OF_DAY" | "TIME_OF_DAY" | "LTOD" | "TOD"
TOD_LITERAL       = {TOD_PREFIX} "#" [0-9]+ ":" [0-9]+ (":" [0-9]+ ("." [0-9]+)?)?

DT_PREFIX         = "LDATE_AND_TIME" | "DATE_AND_TIME" | "LDT" | "DT"
DT_LITERAL        = {DT_PREFIX} "#" [0-9]+ "-" [0-9]+ "-" [0-9]+ "-" [0-9]+ ":" [0-9]+ (":" [0-9]+ ("." [0-9]+)?)?

TIME_LITERAL      = {DURATION_LITERAL} | {DATE_LITERAL} | {TOD_LITERAL} | {DT_LITERAL}

DIRECT_ADDRESS    = "%" [iIqQmM] [xXbBwWdDlL]? ("*" | [0-9]+ ("." [0-9]+)*)

BUILTIN_TYPE_KW   = "BOOL" | "BYTE" | "WORD" | "DWORD" | "LWORD"
                  | "SINT" | "USINT" | "INT" | "UINT" | "DINT" | "UDINT" | "LINT" | "ULINT"
                  | "REAL" | "LREAL"
                  | "TIME" | "LTIME" | "DATE" | "LDATE" | "TIME_OF_DAY" | "TOD" | "DATE_AND_TIME" | "DT"
                  | "PVOID" | "UXINT" | "XINT" | "XWORD" | "BIT"

IDENTIFIER        = [a-zA-Z_] [a-zA-Z0-9_]*

%%

<YYINITIAL> {
  {WHITE_SPACE}           { return TokenType.WHITE_SPACE; }

  // Comments & pragmas
  {LINE_COMMENT}          { return LINE_COMMENT; }
  {C_BLOCK_COMMENT}       { return BLOCK_COMMENT; }
  "(*"                    {
                            commentStart = zzStartRead;
                            commentDepth = 1;
                            yybegin(IN_BLOCK_COMMENT);
                          }
  {PRAGMA}                { return PRAGMA; }

  // Strings
  {STRING_LITERAL}        { return STRING_LITERAL; }
  {WSTRING_LITERAL}       { return WSTRING_LITERAL; }

  // Direct I/O & memory addresses
  {DIRECT_ADDRESS}        { return DIRECT_ADDRESS; }

  // Time, date, typed, real, and integer literals
  {TIME_LITERAL}          { return TIME_LITERAL; }
  {TYPED_REAL_LITERAL}    { return REAL_LITERAL; }
  {TYPED_INT_LITERAL}     { return INT_LITERAL; }
  {REAL_NUMBER}           { return REAL_LITERAL; }
  {BASED_INT}             { return INT_LITERAL; }
  {DEC_INT}               { return INT_LITERAL; }

  // Multi-character operators (REF= before REF)
  "REF="                  { return REF_ASSIGN; }
  ":="                    { return ASSIGN; }
  "=>"                    { return OUTPUT_ASSIGN; }
  ".."                    { return RANGE; }
  "**"                    { return POWER; }
  "<>"                    { return NEQ; }
  "<="                    { return LE; }
  ">="                    { return GE; }

  // POU / OOP / Declaration keywords
  "PROGRAM"               { return KW_PROGRAM; }
  "END_PROGRAM"           { return KW_END_PROGRAM; }
  "FUNCTION_BLOCK"        { return KW_FUNCTION_BLOCK; }
  "END_FUNCTION_BLOCK"    { return KW_END_FUNCTION_BLOCK; }
  "FUNCTION"              { return KW_FUNCTION; }
  "END_FUNCTION"          { return KW_END_FUNCTION; }
  "METHOD"                { return KW_METHOD; }
  "END_METHOD"            { return KW_END_METHOD; }
  "PROPERTY"              { return KW_PROPERTY; }
  "END_PROPERTY"          { return KW_END_PROPERTY; }
  "GET"                   { return KW_GET; }
  "END_GET"               { return KW_END_GET; }
  "SET"                   { return KW_SET; }
  "END_SET"               { return KW_END_SET; }
  "ACTION"                { return KW_ACTION; }
  "END_ACTION"            { return KW_END_ACTION; }
  "INTERFACE"             { return KW_INTERFACE; }
  "END_INTERFACE"         { return KW_END_INTERFACE; }
  "EXTENDS"               { return KW_EXTENDS; }
  "IMPLEMENTS"            { return KW_IMPLEMENTS; }
  "ABSTRACT"              { return KW_ABSTRACT; }
  "FINAL"                 { return KW_FINAL; }
  "PUBLIC"                { return KW_PUBLIC; }
  "PRIVATE"               { return KW_PRIVATE; }
  "PROTECTED"             { return KW_PROTECTED; }
  "INTERNAL"              { return KW_INTERNAL; }

  // VAR keywords & modifiers
  "VAR"                   { return KW_VAR; }
  "VAR_INPUT"             { return KW_VAR_INPUT; }
  "VAR_OUTPUT"            { return KW_VAR_OUTPUT; }
  "VAR_IN_OUT"            { return KW_VAR_IN_OUT; }
  "VAR_TEMP"              { return KW_VAR_TEMP; }
  "VAR_STAT"              { return KW_VAR_STAT; }
  "VAR_INST"              { return KW_VAR_INST; }
  "VAR_GLOBAL"            { return KW_VAR_GLOBAL; }
  "VAR_EXTERNAL"          { return KW_VAR_EXTERNAL; }
  "VAR_CONSTANT"          { return KW_VAR_CONSTANT; }
  "END_VAR"               { return KW_END_VAR; }
  "CONSTANT"              { return KW_CONSTANT; }
  "RETAIN"                { return KW_RETAIN; }
  "PERSISTENT"            { return KW_PERSISTENT; }
  "AT"                    { return KW_AT; }

  // DUT / Type keywords
  "TYPE"                  { return KW_TYPE; }
  "END_TYPE"              { return KW_END_TYPE; }
  "STRUCT"                { return KW_STRUCT; }
  "END_STRUCT"            { return KW_END_STRUCT; }
  "UNION"                 { return KW_UNION; }
  "END_UNION"             { return KW_END_UNION; }
  "ARRAY"                 { return KW_ARRAY; }
  "OF"                    { return KW_OF; }
  "POINTER"               { return KW_POINTER; }
  "REFERENCE"             { return KW_REFERENCE; }
  "TO"                    { return KW_TO; }
  "STRING"                { return KW_STRING; }
  "WSTRING"               { return KW_WSTRING; }

  // Control-flow keywords
  "IF"                    { return KW_IF; }
  "THEN"                  { return KW_THEN; }
  "ELSIF"                 { return KW_ELSIF; }
  "ELSE"                  { return KW_ELSE; }
  "END_IF"                { return KW_END_IF; }
  "CASE"                  { return KW_CASE; }
  "END_CASE"              { return KW_END_CASE; }
  "FOR"                   { return KW_FOR; }
  "BY"                    { return KW_BY; }
  "DO"                    { return KW_DO; }
  "END_FOR"               { return KW_END_FOR; }
  "WHILE"                 { return KW_WHILE; }
  "END_WHILE"             { return KW_END_WHILE; }
  "REPEAT"                { return KW_REPEAT; }
  "UNTIL"                 { return KW_UNTIL; }
  "END_REPEAT"            { return KW_END_REPEAT; }
  "RETURN"                { return KW_RETURN; }
  "EXIT"                  { return KW_EXIT; }
  "CONTINUE"              { return KW_CONTINUE; }
  "JMP"                   { return KW_JMP; }

  // Logical & other keywords
  "AND"                   { return KW_AND; }
  "OR"                    { return KW_OR; }
  "XOR"                   { return KW_XOR; }
  "NOT"                   { return KW_NOT; }
  "MOD"                   { return KW_MOD; }
  "TRUE"                  { return KW_TRUE; }
  "FALSE"                 { return KW_FALSE; }
  "THIS"                  { return KW_THIS; }
  "SUPER"                 { return KW_SUPER; }
  "NULL"                  { return KW_NULL; }
  "ADR"                   { return KW_ADR; }
  "SIZEOF"                { return KW_SIZEOF; }
  "REF"                   { return KW_REF; }

  // Built-in elementary data types
  {BUILTIN_TYPE_KW}       { return BUILTIN_TYPE; }

  // Single-character operators & delimiters
  "="                     { return EQ; }
  "<"                     { return LT; }
  ">"                     { return GT; }
  "+"                     { return PLUS; }
  "-"                     { return MINUS; }
  "*"                     { return MUL; }
  "/"                     { return DIV; }
  "("                     { return LPAREN; }
  ")"                     { return RPAREN; }
  "["                     { return LBRACKET; }
  "]"                     { return RBRACKET; }
  "."                     { return DOT; }
  ","                     { return COMMA; }
  ":"                     { return COLON; }
  ";"                     { return SEMICOLON; }
  "^"                     { return CARET; }
  "#"                     { return HASH; }
  "&"                     { return AMP; }

  // Identifiers
  {IDENTIFIER}            { return IDENTIFIER; }

  // Fallback
  [^]                     { return TokenType.BAD_CHARACTER; }
}

<IN_BLOCK_COMMENT> {
  "(*"                    { commentDepth++; }
  "*)"                    {
                            commentDepth--;
                            if (commentDepth == 0) {
                              zzStartRead = commentStart;
                              yybegin(YYINITIAL);
                              return BLOCK_COMMENT;
                            }
                          }
  [^(*]+                  { /* consume comment text */ }
  [(*]                    { /* consume lone '(' or '*' */ }
  <<EOF>>                 {
                            zzStartRead = commentStart;
                            commentDepth = 0;
                            yybegin(YYINITIAL);
                            return BLOCK_COMMENT;
                          }
}
