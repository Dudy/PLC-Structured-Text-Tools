# PLC Structured Text Tools

IntelliJ IDEA **2026.3+** (`sinceBuild = 263`) language and toolchain plugin for **Beckhoff TwinCAT 3.1 (Build 4026)** Structured Text (`IEC 61131-3`).

Edit TwinCAT `.TcPOU`, `.TcDUT`, and `.TcGVL` XML files directly as clean, plain-text Structured Text while preserving GUIDs, `<LineIds>`, `<Folder>`, `<ObjectProperties>`, and Build 4026 metadata losslessly on every save.

## Support and license

The project is maintained by **Dudy**. See the [project repository on GitHub](https://github.com/Dudy/PLC-Structured-Text-Tools). For support, email [PLC-Structured-Text-Tools@proton.me](mailto:PLC-Structured-Text-Tools@proton.me).

For bug reports, include your IntelliJ IDEA build, the plugin version, and a small example with any confidential project data removed.

The project is distributed under the [MIT License](LICENSE). The [plugin website](vendor/index.html) is available as a standalone static page.

---

## Key Features

### Projected Structured Text Editor & Lossless XML Sync
- **Plain-Text ST Projection (`TcStFileEditor`)**: Opens `.TcPOU`, `.TcDUT`, and `.TcGVL` files as a unified, readable Structured Text document in the primary editor tab (`Structured Text`), with an optional read-only **`Raw XML`** tab alongside it.
- **Lossless TwinCAT 3.1 Build 4026 Roundtrip**: Preserves `ProductVersion="3.1.4026.x"`, GUID `Id` attributes, `<Folder>` hierarchies, `<ObjectProperties>` / `XmlArchive`, `<LineIds>`, and UTF-8 encoding across edits.
- **Bidirectional Sync & Conflict Protection (`TcDocumentSyncService`)**:
  - Automatically splits edited ST back into the XML model on `Ctrl+S` / `Save All` / pre-build flush (`Ctrl+F9`).
  - Validates structure before writing: syntax/structural errors set status `STRUCTURAL_ERROR`, display an editor notification banner with *Jump to Line* / *Re-validate*, and **never overwrite** the backing XML on disk.
  - Detects external modifications from TwinCAT XAE or Git via SHA-256 disk-hash comparison: seamlessly reloads clean buffers and flags dirty buffers as `EXTERNAL_CONFLICT` with *Reload from Disk* / *Overwrite Disk* banner actions.

### Language Support, Navigation & Static Analysis
- **Full TwinCAT 3.1 ST Grammar (`StructuredText.flex` / `StructuredText.bnf`)**: `PROGRAM`, `FUNCTION_BLOCK`, `FUNCTION`, `INTERFACE`, `METHOD`, `PROPERTY` (`GET`/`SET`), `ACTION`, `TYPE` (`STRUCT`, `UNION`, `ENUM`, `ALIAS`), `VAR_GLOBAL`, `VAR_INPUT`/`VAR_OUTPUT`/`VAR_IN_OUT`/`VAR_TEMP`/`VAR_STAT`, `EXTENDS`/`IMPLEMENTS`, `THIS^`/`SUPER^`, `POINTER TO`/`REFERENCE TO`, pragmas (`{attribute ...}`), typed literals (`T#500ms`, `16#FF`), and built-in operators (`ADR`, `REF`, `SIZEOF`).
- **Editor UX**: Custom syntax highlighting & Color Settings page, brace matching, block/line commenter (`//` & `(* ... *)`), region folding, ST formatter & code style settings, Structure View tool window, Breadcrumbs, and Live Templates (`TwinCAT ST` group: `fb`, `prg`, `gvl`, `struct`, `enum`, `if`, `case`, `for`, `adslog`, etc.).
- **Cross-File Resolution & Assistance**:
  - Case-insensitive Go-To-Definition (`Ctrl+B` / `Ctrl+Click`), Find Usages (`Alt+F7`), and Quick Documentation (`Ctrl+Q`) across `.TcPOU`, `.TcDUT`, `.TcGVL`, `.st`, and the built-in Beckhoff/IEC catalog (`TON`, `TOF`, `R_TRIG`, `F_TRIG`, `ADSLOGSTR`, `MEMCPY`, `TIMESTRUCT`, conversions).
  - Context-aware code completion, Parameter Info (`Ctrl+P`), and Declarative Inlay Parameter Hints.
  - Semantic annotator & inspections (`StSemanticAnnotator`, `VarOrderConventionInspection`, `StCommonPitfallsInspection`) with quick-fixes (e.g. qualifying `{attribute 'qualified_only'}` GVL/Enum references, moving misplaced `VAR` blocks, fixing accidental `=` in statements).
- **Atomic Safe Rename (`Shift+F6`)**: Validates IEC 61131-3 identifiers & TwinCAT keywords case-insensitively (`StNamesValidator`) and renames symbols atomically across `.TcPOU`, `.TcDUT`, `.TcGVL`, and `.st` with full rollback if any file fails structural splitting.
- **New TwinCAT File Actions & Project Discovery**: `.sln` -> `.tsproj` -> `.plcproj` MSBuild discovery, icons per object kind, and `New -> TwinCAT POU / DUT / GVL` actions that register files cleanly in `.plcproj`.

### Build Integration (`Ctrl+F9`) & Live ADS Runtime Logging
- **Standard IntelliJ Build (`TcProjectTaskRunner`) & TwinCAT PLC Run Configuration**:
  - Flushes open ST buffers before building and maps compiler diagnostics through `StXmlSourceMap` to exact projected ST line/column positions inside IntelliJ's Build tool window.
- **TwinCAT ADS Log Tool Window & Status Bar Widget**:
  - Displays live `ADSLOGSTR` / `ADSLOGDINT` / `ADSLOGLR` events and runtime state (`RUN` / `STOP` / `CONFIG` / `OFFLINE`) with severity filtering, search, auto-scroll, and clickable hyperlinks (`FB_ConveyorDrive:42`, `GVL_Plant.fMaxConveyorSpeed`) opening directly at the projected ST line.

---

## Requirements & Building from Source

- **IntelliJ IDEA**: `2026.3` or newer (`sinceBuild = "263"`)
- **JDK**: **Java 25** (configured via `kotlin { jvmToolchain(25) }` in `build.gradle.kts`)
- **TwinCAT (optional, for real XAE builds & live PLC logging on Windows)**: Beckhoff TwinCAT 3.1 Build 4026 (`TcXaeShell` / TwinCAT Automation Interface)

### Gradle Commands (Windows PowerShell)

```powershell
# Run the full unit & integration test suite
./gradlew.bat test --console=plain

# Run checks, build plugin distribution ZIP, and verify against IntelliJ 2026.3
./gradlew.bat check buildPlugin verifyPlugin --console=plain
```

The installable plugin archive is generated at:
`build/distributions/PLC Structured Text Tools-1.0.0.zip`

---

## Installation in IntelliJ IDEA 2026.3+

1. Build the plugin ZIP using `./gradlew.bat buildPlugin --console=plain` (or obtain `PLC Structured Text Tools-1.0.0.zip`).
2. Open IntelliJ IDEA **2026.3+**.
3. Navigate to **Settings** (`Ctrl+Alt+S`) -> **Plugins** -> gear icon -> **Install Plugin from Disk...**.
4. Select `build/distributions/PLC Structured Text Tools-1.0.0.zip` and restart the IDE when prompted.

---

## TwinCAT 3.1 (Build 4026) Compiler & Build Setup

Configure the compiler backend under **Settings -> Tools -> TwinCAT 3.1 ST** (`TcSettingsConfigurable`):

| Backend Mode | Description |
| :--- | :--- |
| **`AUTO`** | Prefers an active TcXaeShell/Visual Studio COM ROT session (`XAE_ROT`), falls back to headless TwinCAT Automation Interface (`XAE_HEADLESS`), then `devenv.com` CLI (`DEVENV_CLI`), and finally offline diagnostics if configured. |
| **`XAE_ROT`** | Attaches via the PowerShell XAE bridge (`twincat_xae_bridge.ps1`) to an already-open TcXaeShell/Visual Studio instance registered in the Windows Running Object Table (ROT) matching your `.sln`/`.tsproj`. |
| **`XAE_HEADLESS`** | Instantiates a headless `TcXaeShell.DTE` / Visual Studio Automation Interface DTE session to build `.sln`/`.tsproj` without an interactive XAE window. |
| **`DEVENV_CLI`** | Executes `devenv.com <solution.sln> /Build "<Configuration>|<Platform>"` directly and parses MSBuild/TwinCAT diagnostics. |
| **`MOCK`** | Built-in offline compiler & static-check backend requiring no TwinCAT installation (great for CI, macOS/Linux development, or offline checks). |

### Windows UAC Elevation Note
On Windows, COM Running Object Table (`ROT`) lookups only succeed when **IntelliJ IDEA and TcXaeShell / Visual Studio run at the same UAC integrity level**. If TcXaeShell is started *As Administrator* while IntelliJ runs normally (or vice versa), Windows COM isolation blocks ROT attachment—run both non-elevated or both elevated.

---

## TwinCAT ADS Live Logging Setup

Configure runtime monitoring under **Settings -> Tools -> TwinCAT 3.1 ST**:

- **Transport Mode (`AUTO`)**:
  - On Windows when `TcAdsDll.dll` (resolved automatically or configured path) is present, uses native **JNA IPC** (`TcAdsDllJnaTransport`).
  - Otherwise—and cross-platform on Linux/macOS or against remote TwinCAT targets—uses the pure-JVM **AMS/TCP** client (`AdsTcpTransport`) on TCP port **`48898`** (default TwinCAT ADS router port).
  - Explicit overrides: `TC_ADS_DLL_JNA`, `AMS_TCP`, or `DISABLED`.
- **Ports & Reconnect Behavior**:
  - **Port `100` (`AMSPORT_LOGGER`)**: Subscribes via `ADS_ADD_DEVICE_NOTIFICATION` for live ANSI/UTF-16LE/batched `ADSLOG*` events and automatically re-subscribes after PLC restarts.
  - **Port `851` (default PLC runtime) & Port `10000` (TwinCAT System Service)**: Polled for live ADS state (`RUN`, `STOP`, `CONFIG`, `OFFLINE`).
  - **Auto-Reconnect**: Exponential backoff (`2s -> 4s -> 8s -> 16s -> max 30s`) with manual connect/disconnect toggle in the **TwinCAT ADS Log** tool window and status bar widget.

---

## Reference Sample Project (`sample-twincat-project/`)

A complete TwinCAT 3.1 Build `4026.13` reference project is included in `sample-twincat-project/`:

- `SampleTwinCat4026.sln`
- `SamplePlc/SamplePlc.tsproj` (`TcVersion="3.1.4026.13"`)
- `SamplePlc/PlcApp/PlcApp.plcproj`
  - `DUTs/E_DriveState.TcDUT` (`{attribute 'qualified_only'}` `{attribute 'strict'}` ENUM)
  - `DUTs/ST_DriveStatus.TcDUT` (`STRUCT` with `{attribute 'pack_mode' := '1'}`)
  - `GVLs/GVL_Plant.TcGVL` (`{attribute 'qualified_only'}` constants & process globals)
  - `POUs/FC_ScaleLinear.TcPOU` (`FUNCTION PUBLIC FC_ScaleLinear : LREAL`)
  - `POUs/FB_ConveyorDrive.TcPOU` (`FUNCTION_BLOCK` with `TON`, `R_TRIG`, `ADSLOGSTR`, `Method`, `Property Get/Set`, `Action`, `<Folder>`, `<LineIds>`)
  - `POUs/MAIN.TcPOU` (`PROGRAM MAIN`)

Open `sample-twincat-project` in IntelliJ IDEA 2026.3+ to explore projected ST editing, Go-To-Definition, completion, safe cross-file rename, offline `MockCompilerBackend` diagnostics, and clickable ADS log navigation.
