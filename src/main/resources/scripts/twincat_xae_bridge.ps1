#Requires -Version 5.1
<#
.SYNOPSIS
    Persistent TwinCAT 3.1.4026 XAE Automation Bridge Worker (JSON-Lines over UTF-8 stdin/stdout).

.DESCRIPTION
    Communicates with the IntelliJ Structured Text plugin via single-line JSON requests on stdin
    and single-line JSON events/responses on stdout:
      - Progress logs:  {"type":"log","message":"..."}
      - Final response: {"type":"response","ok":true,"command":"...","message":"...","exitCode":0,"errors":[],"data":{}}

    Supports attaching to a running TwinCAT XAE / Visual Studio 2022 instance via the Windows
    Running Object Table (ROT) or maintaining a persistent headless TcXaeShell.DTE.17.0 instance
    for fast incremental builds, native build output capture, deployment, and project reload.
#>

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

# Configure strict UTF-8 (no BOM) stdin/stdout streams directly so redirected pipes from JVM/ProcessBuilder
# never fall back to OEM/CP850 or emit/choke on UTF-8 BOMs.
$script:Utf8NoBom = New-Object System.Text.UTF8Encoding($false)
try {
    [Console]::InputEncoding = $script:Utf8NoBom
    [Console]::OutputEncoding = $script:Utf8NoBom
} catch {
    # Ignore console handle errors when stdio is redirected.
}
$OutputEncoding = $script:Utf8NoBom
$script:StdinReader = New-Object System.IO.StreamReader([Console]::OpenStandardInput(), $script:Utf8NoBom, $true)
$script:StdoutWriter = New-Object System.IO.StreamWriter([Console]::OpenStandardOutput(), $script:Utf8NoBom)
$script:StdoutWriter.AutoFlush = $true

# Native Windows COM / ROT / Elevation / IOleMessageFilter interop (C# 5 compatible for PS 5.1 and PS 7+).
$script:InteropSource = @'
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Runtime.InteropServices.ComTypes;
using System.Security.Principal;
using System.Threading;

namespace TwinCatXaeBridge
{
    [ComImport]
    [Guid("00000016-0000-0000-C000-000000000046")]
    [InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface IOleMessageFilter
    {
        [PreserveSig]
        int HandleInComingCall(
            int dwCallType,
            IntPtr hTaskCaller,
            int dwTickCount,
            IntPtr lpInterfaceInfo);

        [PreserveSig]
        int RetryRejectedCall(
            IntPtr hTaskCallee,
            int dwTickCount,
            int dwRejectType);

        [PreserveSig]
        int MessagePending(
            IntPtr hTaskCallee,
            int dwTickCount,
            int dwPendingType);
    }

    public sealed class ComMessageFilter : IOleMessageFilter
    {
        private const int SERVERCALL_ISHANDLED = 0;
        private const int SERVERCALL_REJECTED = 1;
        private const int SERVERCALL_RETRYLATER = 2;
        private const int PENDINGMSG_WAITDEFPROCESS = 2;
        private const int MAX_RETRY_DURATION_MS = 30000;

        private static IOleMessageFilter _oldFilter;
        private static bool _registered;

        [DllImport("ole32.dll")]
        private static extern int CoRegisterMessageFilter(
            IOleMessageFilter newFilter,
            out IOleMessageFilter oldFilter);

        public static bool Register()
        {
            if (_registered)
            {
                return true;
            }
            if (Thread.CurrentThread.GetApartmentState() != ApartmentState.STA)
            {
                return false;
            }
            IOleMessageFilter newFilter = new ComMessageFilter();
            IOleMessageFilter oldFilter = null;
            int hr = CoRegisterMessageFilter(newFilter, out oldFilter);
            if (hr == 0)
            {
                _oldFilter = oldFilter;
                _registered = true;
                return true;
            }
            return false;
        }

        public static void Revoke()
        {
            if (!_registered)
            {
                return;
            }
            try
            {
                IOleMessageFilter discarded;
                CoRegisterMessageFilter(_oldFilter, out discarded);
            }
            catch
            {
                // Ignore teardown failures on process exit.
            }
            finally
            {
                _oldFilter = null;
                _registered = false;
            }
        }

        public int HandleInComingCall(
            int dwCallType,
            IntPtr hTaskCaller,
            int dwTickCount,
            IntPtr lpInterfaceInfo)
        {
            return SERVERCALL_ISHANDLED;
        }

        public int RetryRejectedCall(
            IntPtr hTaskCallee,
            int dwTickCount,
            int dwRejectType)
        {
            if (dwTickCount >= MAX_RETRY_DURATION_MS)
            {
                return -1;
            }
            if (dwRejectType == SERVERCALL_RETRYLATER)
            {
                int backoff = 120 + (dwTickCount / 25);
                return backoff > 500 ? 500 : backoff;
            }
            if (dwRejectType == SERVERCALL_REJECTED)
            {
                int backoff = 200 + (dwTickCount / 20);
                return backoff > 600 ? 600 : backoff;
            }
            return -1;
        }

        public int MessagePending(
            IntPtr hTaskCallee,
            int dwTickCount,
            int dwPendingType)
        {
            return PENDINGMSG_WAITDEFPROCESS;
        }
    }

    public sealed class RotEntry
    {
        public string MonikerName { get; set; }
        public string ProgId { get; set; }
        public int ProcessId { get; set; }
        public object ComObject { get; set; }
    }

    public static class RotHelper
    {
        [DllImport("ole32.dll")]
        private static extern int GetRunningObjectTable(
            int reserved,
            out IRunningObjectTable prot);

        [DllImport("ole32.dll")]
        private static extern int CreateBindCtx(
            int reserved,
            out IBindCtx ppbc);

        [DllImport("ole32.dll", CharSet = CharSet.Unicode)]
        private static extern int CLSIDFromProgID(
            string lpszProgID,
            out Guid pclsid);

        [DllImport("oleaut32.dll", PreserveSig = true)]
        private static extern int GetActiveObject(
            ref Guid rclsid,
            IntPtr pvReserved,
            [MarshalAs(UnmanagedType.IUnknown)] out object ppunk);

        public static object GetActiveObjectByProgId(string progId)
        {
            if (string.IsNullOrEmpty(progId))
            {
                return null;
            }
            Guid clsid;
            int hrClsid = CLSIDFromProgID(progId, out clsid);
            if (hrClsid != 0)
            {
                return null;
            }
            object obj = null;
            int hrActive = GetActiveObject(ref clsid, IntPtr.Zero, out obj);
            if (hrActive != 0)
            {
                return null;
            }
            return obj;
        }

        public static List<RotEntry> EnumerateDteObjects(string[] progIdPrefixes)
        {
            List<RotEntry> results = new List<RotEntry>();
            IRunningObjectTable rot = null;
            IBindCtx bindCtx = null;
            IEnumMoniker enumMoniker = null;

            try
            {
                if (GetRunningObjectTable(0, out rot) != 0 || rot == null)
                {
                    return results;
                }
                if (CreateBindCtx(0, out bindCtx) != 0 || bindCtx == null)
                {
                    return results;
                }

                rot.EnumRunning(out enumMoniker);
                if (enumMoniker == null)
                {
                    return results;
                }

                IMoniker[] monikers = new IMoniker[1];
                IntPtr fetched = Marshal.AllocCoTaskMem(sizeof(int));
                try
                {
                    while (true)
                    {
                        Marshal.WriteInt32(fetched, 0);
                        int hrNext = enumMoniker.Next(1, monikers, fetched);
                        if (hrNext != 0 || Marshal.ReadInt32(fetched) == 0)
                        {
                            break;
                        }

                        IMoniker moniker = monikers[0];
                        if (moniker == null)
                        {
                            continue;
                        }

                        try
                        {
                            string displayName = null;
                            moniker.GetDisplayName(bindCtx, null, out displayName);
                            if (string.IsNullOrEmpty(displayName))
                            {
                                continue;
                            }

                            string matchedProgId = MatchProgId(displayName, progIdPrefixes);
                            if (matchedProgId == null)
                            {
                                continue;
                            }

                            object comObj = null;
                            int hrObj = rot.GetObject(moniker, out comObj);
                            if (hrObj != 0 || comObj == null)
                            {
                                continue;
                            }

                            RotEntry entry = new RotEntry();
                            entry.MonikerName = displayName;
                            entry.ProgId = matchedProgId;
                            entry.ProcessId = ParseProcessId(displayName);
                            entry.ComObject = comObj;
                            results.Add(entry);
                        }
                        catch
                        {
                            // Skip inaccessible or stale ROT monikers.
                        }
                        finally
                        {
                            Marshal.ReleaseComObject(moniker);
                            monikers[0] = null;
                        }
                    }
                }
                finally
                {
                    Marshal.FreeCoTaskMem(fetched);
                }
            }
            finally
            {
                if (enumMoniker != null)
                {
                    Marshal.ReleaseComObject(enumMoniker);
                }
                if (bindCtx != null)
                {
                    Marshal.ReleaseComObject(bindCtx);
                }
                if (rot != null)
                {
                    Marshal.ReleaseComObject(rot);
                }
            }

            return results;
        }

        private static string MatchProgId(string displayName, string[] progIdPrefixes)
        {
            if (progIdPrefixes == null || progIdPrefixes.Length == 0)
            {
                return null;
            }
            for (int i = 0; i < progIdPrefixes.Length; i++)
            {
                string prefix = progIdPrefixes[i];
                if (string.IsNullOrEmpty(prefix))
                {
                    continue;
                }
                string expected = "!" + prefix;
                if (displayName.StartsWith(expected, StringComparison.OrdinalIgnoreCase))
                {
                    if (displayName.Length == expected.Length || displayName[expected.Length] == ':')
                    {
                        return prefix;
                    }
                }
            }
            return null;
        }

        private static int ParseProcessId(string displayName)
        {
            int colonIndex = displayName.LastIndexOf(':');
            if (colonIndex < 0 || colonIndex + 1 >= displayName.Length)
            {
                return 0;
            }
            int pid;
            if (int.TryParse(displayName.Substring(colonIndex + 1), out pid))
            {
                return pid;
            }
            return 0;
        }
    }

    public static class ElevationHelper
    {
        private const uint PROCESS_QUERY_LIMITED_INFORMATION = 0x1000;
        private const uint TOKEN_QUERY = 0x0008;
        private const int TokenElevation = 20;
        private const int ERROR_ACCESS_DENIED = 5;

        [StructLayout(LayoutKind.Sequential)]
        private struct TOKEN_ELEVATION
        {
            public int TokenIsElevated;
        }

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern IntPtr OpenProcess(
            uint processAccess,
            bool bInheritHandle,
            int processId);

        [DllImport("advapi32.dll", SetLastError = true)]
        private static extern bool OpenProcessToken(
            IntPtr processHandle,
            uint desiredAccess,
            out IntPtr tokenHandle);

        [DllImport("advapi32.dll", SetLastError = true)]
        private static extern bool GetTokenInformation(
            IntPtr tokenHandle,
            int tokenInformationClass,
            IntPtr tokenInformation,
            int tokenInformationLength,
            out int returnLength);

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern bool CloseHandle(IntPtr hObject);

        public static bool IsCurrentProcessElevated()
        {
            try
            {
                using (WindowsIdentity identity = WindowsIdentity.GetCurrent())
                {
                    if (identity == null)
                    {
                        return false;
                    }
                    WindowsPrincipal principal = new WindowsPrincipal(identity);
                    return principal.IsInRole(WindowsBuiltInRole.Administrator);
                }
            }
            catch
            {
                return false;
            }
        }

        // Returns true if elevated, false if standard user, null if indeterminate.
        public static bool? TryIsProcessElevated(int processId, bool currentIsElevated)
        {
            IntPtr hProcess = IntPtr.Zero;
            IntPtr hToken = IntPtr.Zero;
            IntPtr buffer = IntPtr.Zero;

            try
            {
                hProcess = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, processId);
                if (hProcess == IntPtr.Zero)
                {
                    int err = Marshal.GetLastWin32Error();
                    if (err == ERROR_ACCESS_DENIED && !currentIsElevated)
                    {
                        return true;
                    }
                    return null;
                }

                if (!OpenProcessToken(hProcess, TOKEN_QUERY, out hToken))
                {
                    int err = Marshal.GetLastWin32Error();
                    if (err == ERROR_ACCESS_DENIED && !currentIsElevated)
                    {
                        return true;
                    }
                    return null;
                }

                int size = Marshal.SizeOf(typeof(TOKEN_ELEVATION));
                buffer = Marshal.AllocHGlobal(size);
                int returnLength = 0;
                if (!GetTokenInformation(hToken, TokenElevation, buffer, size, out returnLength))
                {
                    return null;
                }

                TOKEN_ELEVATION elevation = (TOKEN_ELEVATION)Marshal.PtrToStructure(buffer, typeof(TOKEN_ELEVATION));
                return elevation.TokenIsElevated != 0;
            }
            catch
            {
                return null;
            }
            finally
            {
                if (buffer != IntPtr.Zero)
                {
                    Marshal.FreeHGlobal(buffer);
                }
                if (hToken != IntPtr.Zero)
                {
                    CloseHandle(hToken);
                }
                if (hProcess != IntPtr.Zero)
                {
                    CloseHandle(hProcess);
                }
            }
        }

        public static string GetElevationWarning()
        {
            bool currentElevated = IsCurrentProcessElevated();
            string[] targetNames = new string[] { "TcXaeShell", "devenv" };
            List<string> mismatched = new List<string>();

            for (int i = 0; i < targetNames.Length; i++)
            {
                Process[] processes;
                try
                {
                    processes = Process.GetProcessesByName(targetNames[i]);
                }
                catch
                {
                    continue;
                }

                for (int j = 0; j < processes.Length; j++)
                {
                    Process proc = processes[j];
                    try
                    {
                        bool? targetElevated = TryIsProcessElevated(proc.Id, currentElevated);
                        if (targetElevated.HasValue && targetElevated.Value != currentElevated)
                        {
                            mismatched.Add(string.Format("{0} (PID {1})", proc.ProcessName, proc.Id));
                        }
                    }
                    catch
                    {
                        // Ignore processes that exited concurrently.
                    }
                    finally
                    {
                        proc.Dispose();
                    }
                }
            }

            if (mismatched.Count == 0)
            {
                return null;
            }

            string procList = string.Join(", ", mismatched.ToArray());
            if (!currentElevated)
            {
                return string.Format(
                    "Elevation mismatch: {0} appears to be running as Administrator while IntelliJ/XAE Bridge is running non-elevated. Windows ROT cannot attach across privilege levels. Start both with matching privileges.",
                    procList);
            }
            return string.Format(
                "Elevation mismatch: IntelliJ/XAE Bridge is running as Administrator while {0} is running non-elevated. Windows ROT cannot attach across privilege levels. Start both with matching privileges.",
                procList);
        }
    }
}
'@

if (-not ('TwinCatXaeBridge.RotHelper' -as [type])) {
    Add-Type -TypeDefinition $script:InteropSource -Language CSharp
}

# Persistent bridge worker state
$script:Dte = $null
$script:Mode = 'DISCONNECTED'
$script:OwnedDte = $false
$script:DteProgId = $null
$script:DtePid = $null
$script:SolutionOpen = $null
$script:LastError = $null
$script:DefaultProgIds = @('TcXaeShell.DTE.17.0', 'VisualStudio.DTE.17.0', 'TcXaeShell.DTE.15.0')

function Write-JsonLine {
    param(
        [Parameter(Mandatory = $true)]
        [object]$Payload
    )
    $json = ConvertTo-Json -InputObject $Payload -Compress -Depth 10
    $script:StdoutWriter.WriteLine($json)
    $script:StdoutWriter.Flush()
}

function Send-Log {
    param(
        [Parameter(Mandatory = $true)]
        [string]$Message
    )
    if ([string]::IsNullOrEmpty($Message)) {
        return
    }
    $payload = [ordered]@{
        type    = 'log'
        message = $Message
    }
    Write-JsonLine -Payload $payload
}

function Send-Response {
    param(
        [Parameter(Mandatory = $true)]
        [bool]$Ok,
        [Parameter(Mandatory = $true)]
        [string]$Command,
        [Parameter(Mandatory = $true)]
        [string]$Message,
        [int]$ExitCode = 0,
        [object[]]$Errors = @(),
        [hashtable]$Data = @{}
    )

    $normalizedData = [ordered]@{}
    if ($null -ne $Data) {
        foreach ($key in $Data.Keys) {
            $val = $Data[$key]
            if ($null -ne $val) {
                $strVal = [string]$val
                if ($strVal.Length -gt 0) {
                    $normalizedData[[string]$key] = $strVal
                }
            }
        }
    }

    $normalizedErrors = New-Object 'System.Collections.Generic.List[object]'
    if ($null -ne $Errors) {
        foreach ($item in $Errors) {
            if ($null -ne $item) {
                $normalizedErrors.Add($item)
            }
        }
    }

    $payload = [ordered]@{
        type     = 'response'
        ok       = $Ok
        command  = $Command
        message  = $Message
        exitCode = $ExitCode
        errors   = $normalizedErrors.ToArray()
        data     = $normalizedData
    }
    Write-JsonLine -Payload $payload
}

function Invoke-WithComRetry {
    param(
        [Parameter(Mandatory = $true)]
        [scriptblock]$Action,
        [int]$MaxAttempts = 20,
        [int]$InitialDelayMs = 150
    )

    $attempt = 0
    $delayMs = $InitialDelayMs
    while ($true) {
        $attempt++
        try {
            return (& $Action)
        } catch {
            $exception = $_.Exception.GetBaseException()
            if ($exception -isnot [System.Runtime.InteropServices.COMException]) { throw }
            $hr = $exception.ErrorCode
            # RPC_E_SERVERCALL_RETRYLATER (0x8001010A = -2147417846) or RPC_E_CALL_REJECTED (0x80010001 = -2147418111)
            $isRetryable = ($hr -eq -2147417846) -or ($hr -eq -2147418111)
            if (-not $isRetryable -or $attempt -ge $MaxAttempts) {
                throw
            }
            Start-Sleep -Milliseconds $delayMs
            $delayMs = [Math]::Min(600, [int]($delayMs * 1.4))
        }
    }
}

function Get-NormalizedPath {
    param(
        [string]$PathValue
    )
    if ([string]::IsNullOrWhiteSpace($PathValue)) {
        return $null
    }
    $cleaned = $PathValue.Trim().Trim('"').Trim()
    if ([string]::IsNullOrWhiteSpace($cleaned)) {
        return $null
    }
    try {
        return [System.IO.Path]::GetFullPath($cleaned)
    } catch {
        return $cleaned
    }
}

function Test-PathsEqual {
    param(
        [string]$Left,
        [string]$Right
    )
    $normLeft = Get-NormalizedPath -PathValue $Left
    $normRight = Get-NormalizedPath -PathValue $Right
    if ([string]::IsNullOrEmpty($normLeft) -or [string]::IsNullOrEmpty($normRight)) {
        return $false
    }
    return [string]::Equals($normLeft, $normRight, [System.StringComparison]::OrdinalIgnoreCase)
}

function Get-RequestParam {
    param(
        [object]$Request,
        [string]$Name,
        $Default = $null
    )
    if ($null -eq $Request) {
        return $Default
    }
    $paramsProp = $Request.PSObject.Properties['params']
    if ($null -ne $paramsProp -and $null -ne $paramsProp.Value) {
        $nestedProp = $paramsProp.Value.PSObject.Properties[$Name]
        if ($null -ne $nestedProp -and $null -ne $nestedProp.Value) {
            return $nestedProp.Value
        }
    }
    $topProp = $Request.PSObject.Properties[$Name]
    if ($null -ne $topProp -and $null -ne $topProp.Value) {
        return $topProp.Value
    }
    return $Default
}

function Get-CandidateProgIds {
    param(
        [string]$PreferredProgId
    )
    $result = New-Object 'System.Collections.Generic.List[string]'
    if (-not [string]::IsNullOrWhiteSpace($PreferredProgId)) {
        $result.Add($PreferredProgId.Trim())
    }
    foreach ($candidate in $script:DefaultProgIds) {
        $exists = $false
        foreach ($existing in $result) {
            if ([string]::Equals($existing, $candidate, [System.StringComparison]::OrdinalIgnoreCase)) {
                $exists = $true
                break
            }
        }
        if (-not $exists) {
            $result.Add($candidate)
        }
    }
    return ,$result.ToArray()
}

function Test-DteAlive {
    if ($null -eq $script:Dte) {
        return $false
    }
    try {
        $null = Invoke-WithComRetry -MaxAttempts 5 -Action { $script:Dte.Name }
        try {
            $slnFull = Invoke-WithComRetry -MaxAttempts 5 -Action { [string]$script:Dte.Solution.FullName }
            if (-not [string]::IsNullOrWhiteSpace($slnFull)) {
                $script:SolutionOpen = Get-NormalizedPath -PathValue $slnFull
            } else {
                $script:SolutionOpen = $null
            }
        } catch {
            # Solution property may transiently reject during reload; DTE itself is alive.
        }
        return $true
    } catch {
        $script:Dte = $null
        $script:Mode = 'DISCONNECTED'
        $script:OwnedDte = $false
        $script:DteProgId = $null
        $script:DtePid = $null
        $script:SolutionOpen = $null
        return $false
    }
}

function Release-CurrentDteReference {
    param(
        [bool]$QuitIfOwned = $false
    )
    if ($null -eq $script:Dte) {
        $script:Mode = 'DISCONNECTED'
        $script:OwnedDte = $false
        $script:DteProgId = $null
        $script:DtePid = $null
        $script:SolutionOpen = $null
        return
    }

    $dteRef = $script:Dte
    $wasOwned = $script:OwnedDte

    $script:Dte = $null
    $script:Mode = 'DISCONNECTED'
    $script:OwnedDte = $false
    $script:DteProgId = $null
    $script:DtePid = $null
    $script:SolutionOpen = $null

    if ($QuitIfOwned -and $wasOwned) {
        try {
            if ($null -ne $dteRef.Solution -and $dteRef.Solution.IsOpen) {
                $null = Invoke-WithComRetry -MaxAttempts 5 -Action { $dteRef.Solution.Close($false) }
            }
        } catch {
            # Ignore solution close errors during shutdown.
        }
        try {
            $null = Invoke-WithComRetry -MaxAttempts 5 -Action { $dteRef.Quit() }
        } catch {
            # Ignore quit errors if process already exited.
        }
    }

    try {
        if ([System.Runtime.InteropServices.Marshal]::IsComObject($dteRef)) {
            $null = [System.Runtime.InteropServices.Marshal]::ReleaseComObject($dteRef)
        }
    } catch {
        # Ignore COM release errors.
    }
}

function Get-StatusDataMap {
    $alive = Test-DteAlive
    $elevationWarning = [TwinCatXaeBridge.ElevationHelper]::GetElevationWarning()
    $isElevated = [TwinCatXaeBridge.ElevationHelper]::IsCurrentProcessElevated()

    $map = @{
        connected        = if ($alive) { 'true' } else { 'false' }
        mode             = $script:Mode
        dteProgId        = $script:DteProgId
        solutionOpen     = $script:SolutionOpen
        elevationWarning = $elevationWarning
        lastError        = $script:LastError
        isElevated       = if ($isElevated) { 'true' } else { 'false' }
    }
    if ($null -ne $script:DtePid -and $script:DtePid -gt 0) {
        $map['dtePid'] = [string]$script:DtePid
    }
    return $map
}

function Find-RotDteInstance {
    param(
        [string]$SolutionPath,
        [string[]]$CandidateProgIds
    )

    $entries = [TwinCatXaeBridge.RotHelper]::EnumerateDteObjects($CandidateProgIds)
    $bestMatch = $null
    $fallbackMatch = $null

    if ($null -ne $entries -and $entries.Count -gt 0) {
        foreach ($entry in $entries) {
            $candidateDte = $entry.ComObject
            if ($null -eq $candidateDte) {
                continue
            }

            $openSln = $null
            try {
                $openSln = Invoke-WithComRetry -MaxAttempts 4 -Action { [string]$candidateDte.Solution.FullName }
            } catch {
                $openSln = $null
            }

            if (-not [string]::IsNullOrWhiteSpace($SolutionPath) -and (Test-PathsEqual -Left $openSln -Right $SolutionPath)) {
                $bestMatch = @{
                    dte          = $candidateDte
                    progId       = $entry.ProgId
                    pid          = $entry.ProcessId
                    solutionOpen = Get-NormalizedPath -PathValue $openSln
                    exactMatch   = $true
                }
                break
            }

            if ($null -eq $fallbackMatch) {
                $fallbackMatch = @{
                    dte          = $candidateDte
                    progId       = $entry.ProgId
                    pid          = $entry.ProcessId
                    solutionOpen = Get-NormalizedPath -PathValue $openSln
                    exactMatch   = $false
                }
            }
        }

        # Release unselected ROT COM references so we do not leak proxies.
        $chosenDte = if ($null -ne $bestMatch) { $bestMatch.dte } elseif ($null -ne $fallbackMatch) { $fallbackMatch.dte } else { $null }
        foreach ($entry in $entries) {
            if ($null -ne $entry.ComObject -and -not [object]::ReferenceEquals($entry.ComObject, $chosenDte)) {
                try {
                    if ([System.Runtime.InteropServices.Marshal]::IsComObject($entry.ComObject)) {
                        $null = [System.Runtime.InteropServices.Marshal]::ReleaseComObject($entry.ComObject)
                    }
                } catch {
                    # Ignore cleanup errors.
                }
            }
        }
    }

    if ($null -ne $bestMatch) {
        return $bestMatch
    }
    if ($null -ne $fallbackMatch) {
        return $fallbackMatch
    }

    # Direct GetActiveObject fallback if ROT enumeration returned no exact moniker match.
    foreach ($progId in $CandidateProgIds) {
        $activeObj = [TwinCatXaeBridge.RotHelper]::GetActiveObjectByProgId($progId)
        if ($null -ne $activeObj) {
            $openSln = $null
            try {
                $openSln = Invoke-WithComRetry -MaxAttempts 4 -Action { [string]$activeObj.Solution.FullName }
            } catch {
                $openSln = $null
            }
            return @{
                dte          = $activeObj
                progId       = $progId
                pid          = 0
                solutionOpen = Get-NormalizedPath -PathValue $openSln
                exactMatch   = (Test-PathsEqual -Left $openSln -Right $SolutionPath)
            }
        }
    }

    return $null
}

function Start-HeadlessDteInstance {
    param(
        [string[]]$CandidateProgIds
    )

    $lastException = $null
    foreach ($progId in $CandidateProgIds) {
        try {
            $dteType = [System.Type]::GetTypeFromProgID($progId, $false)
            if ($null -eq $dteType) {
                continue
            }
            Send-Log "Launching persistent headless TwinCAT XAE COM instance ($progId)..."
            $dte = [System.Activator]::CreateInstance($dteType)
            if ($null -eq $dte) {
                continue
            }

            try {
                Invoke-WithComRetry -MaxAttempts 10 -Action { $dte.SuppressUI = $true }
            } catch {
                # Some shells disallow SuppressUI updates before full initialization.
            }
            try {
                Invoke-WithComRetry -MaxAttempts 10 -Action { $dte.UserControl = $false }
            } catch {
                # Ignore if read-only on this DTE implementation.
            }
            try {
                Invoke-WithComRetry -MaxAttempts 10 -Action {
                    if ($null -ne $dte.MainWindow) {
                        $dte.MainWindow.Visible = $false
                    }
                }
            } catch {
                # Ignore MainWindow visibility errors in headless startup.
            }

            return @{
                dte    = $dte
                progId = $progId
            }
        } catch {
            $lastException = $_.Exception
        }
    }

    $progList = ($CandidateProgIds -join ', ')
    if ($null -ne $lastException) {
        throw "Failed to create headless DTE instance for ProgIDs [$progList]: $($lastException.Message)"
    }
    throw "No registered TwinCAT XAE / Visual Studio DTE ProgID found among [$progList]."
}

function Ensure-SolutionLoaded {
    param(
        [string]$SolutionPath,
        [bool]$PreferRot = $true,
        [string]$PreferredProgId = 'TcXaeShell.DTE.17.0'
    )

    $normSolution = Get-NormalizedPath -PathValue $SolutionPath
    if (-not [string]::IsNullOrWhiteSpace($normSolution) -and -not (Test-Path -LiteralPath $normSolution)) {
        throw "TwinCAT solution file does not exist: $normSolution"
    }

    $candidateProgIds = Get-CandidateProgIds -PreferredProgId $PreferredProgId
    $alreadyAlive = Test-DteAlive

    # Fast path: reuse existing connection when compatible with requested mode & solution.
    if ($alreadyAlive) {
        $modeCompatible = (-not $PreferRot -and $script:Mode -eq 'HEADLESS') -or ($PreferRot -and $script:Mode -eq 'ROT')
        if ($modeCompatible) {
            if ([string]::IsNullOrWhiteSpace($normSolution) -or (Test-PathsEqual -Left $script:SolutionOpen -Right $normSolution)) {
                Send-Log "Reusing active $($script:Mode) XAE session ($($script:DteProgId))."
                return
            }
        }
    }

    # Try attaching via Windows Running Object Table when preferred.
    if ($PreferRot) {
        Send-Log 'Scanning Windows ROT for running TwinCAT XAE / Visual Studio DTE instances...'
        $rotHit = Find-RotDteInstance -SolutionPath $normSolution -CandidateProgIds $candidateProgIds
        if ($null -ne $rotHit) {
            if ($alreadyAlive -and -not [object]::ReferenceEquals($script:Dte, $rotHit.dte)) {
                Release-CurrentDteReference -QuitIfOwned $script:OwnedDte
            }
            $script:Dte = $rotHit.dte
            $script:Mode = 'ROT'
            $script:OwnedDte = $false
            $script:DteProgId = $rotHit.progId
            $script:DtePid = $rotHit.pid
            $script:SolutionOpen = $rotHit.solutionOpen
            Send-Log "Attached to running XAE via ROT ($($script:DteProgId), PID=$($script:DtePid))."
        } else {
            $elevWarn = [TwinCatXaeBridge.ElevationHelper]::GetElevationWarning()
            if (-not [string]::IsNullOrWhiteSpace($elevWarn)) {
                Send-Log $elevWarn
            }
            Send-Log 'No matching running XAE found in Windows ROT; falling back to persistent headless DTE.'
        }
    }

    # If still disconnected (or switching from ROT to HEADLESS when preferRot=false), launch or reuse headless DTE.
    if (-not (Test-DteAlive) -or (-not $PreferRot -and $script:Mode -ne 'HEADLESS')) {
        if (Test-DteAlive) {
            Release-CurrentDteReference -QuitIfOwned $false
        }
        $started = Start-HeadlessDteInstance -CandidateProgIds $candidateProgIds
        $script:Dte = $started.dte
        $script:Mode = 'HEADLESS'
        $script:OwnedDte = $true
        $script:DteProgId = $started.progId
        $script:DtePid = 0
        $script:SolutionOpen = $null
    }

    # Open the requested solution if not already open.
    if (-not [string]::IsNullOrWhiteSpace($normSolution)) {
        $currentOpen = $null
        try {
            $currentOpen = Invoke-WithComRetry -MaxAttempts 10 -Action { [string]$script:Dte.Solution.FullName }
        } catch {
            $currentOpen = $null
        }

        if (-not (Test-PathsEqual -Left $currentOpen -Right $normSolution)) {
            Send-Log "Opening TwinCAT solution: $normSolution"
            $null = Invoke-WithComRetry -MaxAttempts 20 -Action { $script:Dte.Solution.Open($normSolution) }
            $script:SolutionOpen = $normSolution
        } else {
            $script:SolutionOpen = Get-NormalizedPath -PathValue $currentOpen
        }
    }
}

function Get-AllSolutionProjects {
    param(
        [object]$DteInstance
    )

    $projects = New-Object 'System.Collections.Generic.List[object]'
    if ($null -eq $DteInstance -or $null -eq $DteInstance.Solution) {
        return ,$projects
    }

    $queue = New-Object 'System.Collections.Generic.Queue[object]'
    try {
        $topProjects = Invoke-WithComRetry -MaxAttempts 10 -Action { $DteInstance.Solution.Projects }
        if ($null -ne $topProjects) {
            foreach ($p in $topProjects) {
                if ($null -ne $p) {
                    $queue.Enqueue($p)
                }
            }
        }
    } catch {
        return ,$projects
    }

    while ($queue.Count -gt 0) {
        $proj = $queue.Dequeue()
        $projects.Add($proj)
        try {
            $items = Invoke-WithComRetry -MaxAttempts 5 -Action { $proj.ProjectItems }
            if ($null -ne $items) {
                foreach ($pi in $items) {
                    try {
                        $sub = $pi.SubProject
                        if ($null -ne $sub) {
                            $queue.Enqueue($sub)
                        }
                    } catch {
                        # Non-project items do not have SubProject.
                    }
                }
            }
        } catch {
            # Ignore unloaded or virtual project items.
        }
    }

    return ,$projects
}

function Find-TcSysManager {
    param(
        [object]$DteInstance
    )

    $projects = Get-AllSolutionProjects -DteInstance $DteInstance
    foreach ($proj in $projects) {
        try {
            $fullName = [string]$proj.FullName
            if ($fullName.EndsWith('.tsproj', [System.StringComparison]::OrdinalIgnoreCase) -or
                $fullName.EndsWith('.tspproj', [System.StringComparison]::OrdinalIgnoreCase)) {
                $obj = Invoke-WithComRetry -MaxAttempts 10 -Action { $proj.Object }
                if ($null -ne $obj) {
                    return $obj
                }
            }
        } catch {
            # Continue searching other projects.
        }
    }

    foreach ($proj in $projects) {
        try {
            $obj = Invoke-WithComRetry -MaxAttempts 5 -Action { $proj.Object }
            if ($null -ne $obj) {
                $hasMethod = ($null -ne $obj.PSObject.Methods['ActivateConfiguration']) -or
                             ($null -ne $obj.PSObject.Methods['LookupTreeItem'])
                if ($hasMethod) {
                    return $obj
                }
            }
        } catch {
            # Continue searching.
        }
    }

    return $null
}

function Initialize-BuildInterop {
    param([object]$DteInstance)

    if ('TwinCatXaeBridge.BuildInterop' -as [type]) {
        return
    }

    $idePath = Invoke-WithComRetry -MaxAttempts 10 -Action { [string]$DteInstance.FullName }
    $assemblies = Join-Path (Split-Path -Parent $idePath) 'PublicAssemblies'
    $interop = Join-Path $assemblies 'Microsoft.VisualStudio.Interop.dll'
    $references = if (Test-Path -LiteralPath $interop) {
        @($interop)
    } else {
        @((Join-Path $assemblies 'envdte.dll'), (Join-Path $assemblies 'envdte80.dll'))
    }
    foreach ($assembly in $references) {
        $null = [Reflection.Assembly]::LoadFrom($assembly)
    }

    # Use the extended interfaces explicitly: the default COM dispatch omits these members.
    Add-Type -ReferencedAssemblies $references -TypeDefinition @"
using EnvDTE;
using EnvDTE80;

namespace TwinCatXaeBridge
{
    public static class BuildInterop
    {
        public static string[] ActivateConfiguration(object dte, string name, string platform)
        {
            SolutionBuild build = ((DTE)dte).Solution.SolutionBuild;
            SolutionConfiguration2 active = (SolutionConfiguration2)build.ActiveConfiguration;
            if (!Matches(active, name, platform))
            {
                bool found = false;
                foreach (SolutionConfiguration2 candidate in build.SolutionConfigurations)
                {
                    if (Matches(candidate, name, platform))
                    {
                        candidate.Activate();
                        found = true;
                        break;
                    }
                }
                if (!found)
                    throw new System.InvalidOperationException("Solution configuration '" + name + "|" + platform + "' was not found.");

                active = (SolutionConfiguration2)build.ActiveConfiguration;
                if (!Matches(active, name, platform))
                    throw new System.InvalidOperationException("XAE activated '" + active.Name + "|" + active.PlatformName
                        + "' instead of '" + name + "|" + platform + "'.");
            }
            return new[] { active.Name, active.PlatformName };
        }

        private static bool Matches(SolutionConfiguration2 configuration, string name, string platform)
        {
            return (name.Length == 0 || string.Equals(name, configuration.Name, System.StringComparison.OrdinalIgnoreCase))
                && (platform.Length == 0 || string.Equals(platform, configuration.PlatformName, System.StringComparison.OrdinalIgnoreCase));
        }

        public static string BuildOutput(object dte)
        {
            // The Build pane contains compiler output. The Error List also contains live PLC messages
            // and its row indices can change while XAE is updating the list.
            var output = (OutputWindow)((DTE)dte).Windows.Item(Constants.vsWindowKindOutput).Object;
            var document = output.OutputWindowPanes.Item("{1BD8A850-02D1-11D1-BEE7-00A0C913D1F8}").TextDocument;
            return document.StartPoint.CreateEditPoint().GetText(document.EndPoint);
        }
    }
}
"@
}

function Set-BuildConfigurationAndPlatform {
    param(
        [object]$DteInstance,
        [string]$Configuration,
        [string]$Platform
    )

    $activeName, $activePlatform = Invoke-WithComRetry -MaxAttempts 10 -Action {
        [TwinCatXaeBridge.BuildInterop]::ActivateConfiguration($DteInstance, $Configuration, $Platform)
    }
    Send-Log "Confirmed active solution configuration '$activeName|$activePlatform'."
    return @{ configuration = $activeName; platform = $activePlatform }
}

function Invoke-DteCommandChecked {
    param(
        [object]$DteInstance,
        [string]$CommandName,
        [string]$CommandArgs = ''
    )

    $cmdObj = $null
    try {
        $cmdObj = Invoke-WithComRetry -MaxAttempts 8 -Action { $DteInstance.Commands.Item($CommandName) }
    } catch {
        $cmdObj = $null
    }

    if ($null -eq $cmdObj) {
        throw "TwinCAT XAE command '$CommandName' is not registered in this DTE instance."
    }

    $isAvailable = $false
    try {
        $isAvailable = Invoke-WithComRetry -MaxAttempts 8 -Action { [bool]$cmdObj.IsAvailable }
    } catch {
        $isAvailable = $true
    }

    if (-not $isAvailable) {
        throw "TwinCAT XAE command '$CommandName' is currently unavailable (ensure solution is loaded and PLC state allows it)."
    }

    Send-Log "Executing XAE DTE command: $CommandName"
    $null = Invoke-WithComRetry -MaxAttempts 15 -Action {
        $DteInstance.ExecuteCommand($CommandName, $CommandArgs)
    }
}

function Handle-Ping {
    Send-Response -Ok $true -Command 'ping' -Message 'pong' -ExitCode 0 -Data @{
        mode = $script:Mode
    }
}

function Handle-Status {
    $data = Get-StatusDataMap
    $msg = if ($data['connected'] -eq 'true') {
        "Connected ($($data['mode']), $($data['dteProgId']))"
    } else {
        'Disconnected'
    }
    Send-Response -Ok $true -Command 'status' -Message $msg -ExitCode 0 -Data $data
}

function Handle-AttachOrOpen {
    param(
        [object]$Request
    )

    $solutionPath = [string](Get-RequestParam -Request $Request -Name 'solutionPath' -Default '')
    $preferRot = [bool](Get-RequestParam -Request $Request -Name 'preferRot' -Default $true)
    $dteProgId = [string](Get-RequestParam -Request $Request -Name 'dteProgId' -Default 'TcXaeShell.DTE.17.0')

    Ensure-SolutionLoaded -SolutionPath $solutionPath -PreferRot $preferRot -PreferredProgId $dteProgId
    $script:LastError = $null
    $data = Get-StatusDataMap
    Send-Response -Ok $true -Command 'attach_or_open' -Message "Attached to TwinCAT XAE ($($script:Mode))." -ExitCode 0 -Data $data
}

function Handle-Build {
    param(
        [object]$Request
    )

    $stopwatch = [System.Diagnostics.Stopwatch]::StartNew()
    $solutionPath = [string](Get-RequestParam -Request $Request -Name 'solutionPath' -Default '')
    $plcProjPath = [string](Get-RequestParam -Request $Request -Name 'plcProjPath' -Default '')
    $rebuild = [bool](Get-RequestParam -Request $Request -Name 'rebuild' -Default $false)
    $configuration = [string](Get-RequestParam -Request $Request -Name 'configuration' -Default 'Debug')
    $platform = [string](Get-RequestParam -Request $Request -Name 'platform' -Default 'TwinCAT RT (x64)')
    $preferRot = [bool](Get-RequestParam -Request $Request -Name 'preferRot' -Default $true)
    $dteProgId = [string](Get-RequestParam -Request $Request -Name 'dteProgId' -Default 'TcXaeShell.DTE.17.0')

    Ensure-SolutionLoaded -SolutionPath $solutionPath -PreferRot $preferRot -PreferredProgId $dteProgId
    Initialize-BuildInterop -DteInstance $script:Dte
    $activeConfig = Set-BuildConfigurationAndPlatform -DteInstance $script:Dte -Configuration $configuration.Trim() -Platform $platform.Trim()
    $configuration = $activeConfig.configuration
    $platform = $activeConfig.platform
    $activeConfigName = "$configuration|$platform"

    $solutionBuild = Invoke-WithComRetry -MaxAttempts 10 -Action { $script:Dte.Solution.SolutionBuild }
    $targetProject = $null
    if (-not [string]::IsNullOrWhiteSpace($plcProjPath)) {
        $normPlcProj = Get-NormalizedPath -PathValue $plcProjPath
        $allProjects = Get-AllSolutionProjects -DteInstance $script:Dte
        foreach ($proj in $allProjects) {
            try {
                if (Test-PathsEqual -Left ([string]$proj.FullName) -Right $normPlcProj) {
                    $targetProject = $proj
                    break
                }
            } catch {
                # Ignore inaccessible project metadata.
            }
        }
    }

    if ($rebuild) {
        Send-Log 'Cleaning TwinCAT solution before rebuild...'
        $null = Invoke-WithComRetry -MaxAttempts 20 -Action { $solutionBuild.Clean($true) }
    }

    if ($null -ne $targetProject) {
        $uniqueName = Invoke-WithComRetry -MaxAttempts 10 -Action { [string]$targetProject.UniqueName }
        Send-Log "Building project '$uniqueName' ($activeConfigName)..."
        $null = Invoke-WithComRetry -MaxAttempts 20 -Action {
            $solutionBuild.BuildProject($activeConfigName, $uniqueName, $true)
        }
    } else {
        $actionLabel = if ($rebuild) { 'Rebuilding' } else { 'Building' }
        Send-Log "$actionLabel TwinCAT solution ($configuration|$platform)..."
        $null = Invoke-WithComRetry -MaxAttempts 20 -Action { $solutionBuild.Build($true) }
    }

    $lastBuildInfo = Invoke-WithComRetry -MaxAttempts 10 -Action { [int]$solutionBuild.LastBuildInfo }
    $buildOutput = Invoke-WithComRetry -MaxAttempts 10 -Action {
        [TwinCatXaeBridge.BuildInterop]::BuildOutput($script:Dte)
    }

    $stopwatch.Stop()
    $ok = $lastBuildInfo -eq 0
    $exitCode = if ($ok) { 0 } else { [Math]::Max(1, $lastBuildInfo) }
    $summary = if ($ok) {
        "Build succeeded in $($stopwatch.ElapsedMilliseconds) ms."
    } else {
        "Build failed in $($stopwatch.ElapsedMilliseconds) ms (LastBuildInfo=$lastBuildInfo)."
    }

    if ($ok) {
        $script:LastError = $null
    } else {
        $script:LastError = $summary
    }

    $data = Get-StatusDataMap
    $data['lastBuildInfo'] = [string]$lastBuildInfo
    $data['buildOutput'] = $buildOutput
    $data['durationMs'] = [string]$stopwatch.ElapsedMilliseconds
    $data['configuration'] = $configuration
    $data['platform'] = $platform

    Send-Response -Ok $ok -Command 'build' -Message $summary -ExitCode $exitCode -Data $data
}

function Handle-Deploy {
    param(
        [object]$Request
    )

    $solutionPath = [string](Get-RequestParam -Request $Request -Name 'solutionPath' -Default '')
    $action = ([string](Get-RequestParam -Request $Request -Name 'action' -Default '')).Trim().ToUpperInvariant()
    $preferRot = [bool](Get-RequestParam -Request $Request -Name 'preferRot' -Default $true)
    $dteProgId = [string](Get-RequestParam -Request $Request -Name 'dteProgId' -Default 'TcXaeShell.DTE.17.0')

    if ([string]::IsNullOrWhiteSpace($action)) {
        Send-Response -Ok $false -Command 'deploy' -Message 'Missing required parameter: action' -ExitCode 2 -Data (Get-StatusDataMap)
        return
    }

    Ensure-SolutionLoaded -SolutionPath $solutionPath -PreferRot $preferRot -PreferredProgId $dteProgId

    switch ($action) {
        'ACTIVATE_CONFIGURATION' {
            $sysManager = Find-TcSysManager -DteInstance $script:Dte
            if ($null -eq $sysManager) {
                throw 'Could not locate TwinCAT ITcSysManager (.tsproj) in the open solution.'
            }
            Send-Log 'Activating TwinCAT target configuration...'
            $null = Invoke-WithComRetry -MaxAttempts 15 -Action { $sysManager.ActivateConfiguration() }
            $msg = 'TwinCAT configuration activated.'
        }
        'RESTART_TWINCAT' {
            $sysManager = Find-TcSysManager -DteInstance $script:Dte
            if ($null -eq $sysManager) {
                throw 'Could not locate TwinCAT ITcSysManager (.tsproj) in the open solution.'
            }
            Send-Log 'Starting/Restarting TwinCAT runtime in Run Mode...'
            $null = Invoke-WithComRetry -MaxAttempts 15 -Action { $sysManager.StartRestartTwinCAT() }
            $msg = 'TwinCAT runtime restart triggered.'
        }
        'GENERATE_BOOT_PROJECT' {
            $sysManager = Find-TcSysManager -DteInstance $script:Dte
            $generatedCount = 0
            if ($null -ne $sysManager) {
                try {
                    $plcRoot = Invoke-WithComRetry -MaxAttempts 10 -Action { $sysManager.LookupTreeItem('TIPC') }
                    if ($null -ne $plcRoot) {
                        $childCount = Invoke-WithComRetry -MaxAttempts 10 -Action { [int]$plcRoot.ChildCount }
                        for ($i = 1; $i -le $childCount; $i++) {
                            $plcItem = Invoke-WithComRetry -MaxAttempts 10 -Action { $plcRoot.Child($i) }
                            if ($null -eq $plcItem) {
                                continue
                            }
                            $nested = $null
                            try {
                                $nested = Invoke-WithComRetry -MaxAttempts 5 -Action { $plcItem.NestedProject }
                            } catch {
                                $nested = $null
                            }
                            $target = if ($null -ne $nested) { $nested } else { $plcItem }
                            Send-Log "Generating boot project for PLC item '$($plcItem.Name)'..."
                            try {
                                $null = Invoke-WithComRetry -MaxAttempts 10 -Action { $target.BootProjectAutostart = $true }
                            } catch {
                                # BootProjectAutostart may not be writable on all object wrappers.
                            }
                            $null = Invoke-WithComRetry -MaxAttempts 15 -Action { $target.GenerateBootProject($true) }
                            $generatedCount++
                        }
                    }
                } catch {
                    Send-Log "SysManager boot project generation failed ($($_.Exception.Message)); trying DTE command fallback..."
                }
            }
            if ($generatedCount -eq 0) {
                Invoke-DteCommandChecked -DteInstance $script:Dte -CommandName 'TwinCAT.PlcControl.GenerateBootProject'
            }
            $msg = if ($generatedCount -gt 0) {
                "Generated boot project for $generatedCount PLC project(s)."
            } else {
                'Triggered TwinCAT boot project generation via DTE command.'
            }
        }
        'PLC_DOWNLOAD_START' {
            Invoke-DteCommandChecked -DteInstance $script:Dte -CommandName 'TwinCAT.PlcControl.Login'
            try {
                Invoke-DteCommandChecked -DteInstance $script:Dte -CommandName 'TwinCAT.PlcControl.Start'
            } catch {
                Send-Log "Note: PLC Login completed; Start command reported: $($_.Exception.Message)"
            }
            $msg = 'Triggered PLC Login / Download and Start.'
        }
        'PLC_ONLINE_CHANGE' {
            Invoke-DteCommandChecked -DteInstance $script:Dte -CommandName 'TwinCAT.PlcControl.OnlineChange'
            $msg = 'Triggered PLC Online Change.'
        }
        default {
            Send-Response -Ok $false -Command 'deploy' -Message "Unsupported deploy action: $action" -ExitCode 2 -Data (Get-StatusDataMap)
            return
        }
    }

    $script:LastError = $null
    $data = Get-StatusDataMap
    $data['action'] = $action
    Send-Response -Ok $true -Command 'deploy' -Message $msg -ExitCode 0 -Data $data
}

function Handle-ReloadProject {
    param(
        [object]$Request
    )

    $plcProjPath = [string](Get-RequestParam -Request $Request -Name 'plcProjPath' -Default '')
    $solutionPath = [string](Get-RequestParam -Request $Request -Name 'solutionPath' -Default '')
    $preferRot = [bool](Get-RequestParam -Request $Request -Name 'preferRot' -Default $true)
    $dteProgId = [string](Get-RequestParam -Request $Request -Name 'dteProgId' -Default 'TcXaeShell.DTE.17.0')

    if (-not (Test-DteAlive)) {
        if (-not [string]::IsNullOrWhiteSpace($solutionPath)) {
            Ensure-SolutionLoaded -SolutionPath $solutionPath -PreferRot $preferRot -PreferredProgId $dteProgId
        } else {
            Send-Response -Ok $false -Command 'reload_project' -Message 'Bridge is not connected to a TwinCAT XAE instance.' -ExitCode 1 -Data (Get-StatusDataMap)
            return
        }
    }

    $normPlcProj = Get-NormalizedPath -PathValue $plcProjPath
    $strategy = 'none'

    # Strategy 1: If matching VS project exists directly in the solution, save/refresh or unload+reload.
    $allProjects = Get-AllSolutionProjects -DteInstance $script:Dte
    $matchedProject = $null
    if (-not [string]::IsNullOrWhiteSpace($normPlcProj)) {
        foreach ($proj in $allProjects) {
            try {
                if (Test-PathsEqual -Left ([string]$proj.FullName) -Right $normPlcProj) {
                    $matchedProject = $proj
                    break
                }
            } catch {
                # Ignore virtual project entries.
            }
        }
    }

    if ($null -ne $matchedProject) {
        try {
            $null = Invoke-WithComRetry -MaxAttempts 8 -Action { $matchedProject.Save('') }
            $strategy = 'project_refresh'
        } catch {
            # Ignore save errors if file was updated externally.
        }
    }

    # Strategy 2: In headless mode, re-opening the open solution guarantees TwinCAT re-parses updated .plcproj items.
    if ($strategy -eq 'none' -and $script:Mode -eq 'HEADLESS' -and -not [string]::IsNullOrWhiteSpace($script:SolutionOpen)) {
        $reopenPath = $script:SolutionOpen
        Send-Log "Reloading headless TwinCAT solution to pick up project changes: $reopenPath"
        $null = Invoke-WithComRetry -MaxAttempts 15 -Action { $script:Dte.Solution.Close($false) }
        $null = Invoke-WithComRetry -MaxAttempts 20 -Action { $script:Dte.Solution.Open($reopenPath) }
        $script:SolutionOpen = $reopenPath
        $strategy = 'headless_solution_reopen'
    }

    # Strategy 3: ROT attached session - request TwinCAT/VS reload command when available.
    if ($strategy -eq 'none') {
        $reloadedViaCommand = $false
        foreach ($cmdName in @('Project.ReloadProject', 'View.Refresh')) {
            try {
                $cmd = Invoke-WithComRetry -MaxAttempts 5 -Action { $script:Dte.Commands.Item($cmdName) }
                if ($null -ne $cmd -and $cmd.IsAvailable) {
                    $null = Invoke-WithComRetry -MaxAttempts 10 -Action { $script:Dte.ExecuteCommand($cmdName, '') }
                    $strategy = "dte_command:$cmdName"
                    $reloadedViaCommand = $true
                    break
                }
            } catch {
                # Try next command.
            }
        }
        if (-not $reloadedViaCommand) {
            $strategy = 'rot_external_change_notify'
        }
    }

    Send-Log "Project reload completed using strategy '$strategy'."
    $data = Get-StatusDataMap
    $data['strategy'] = $strategy
    if (-not [string]::IsNullOrWhiteSpace($normPlcProj)) {
        $data['plcProjPath'] = $normPlcProj
    }
    Send-Response -Ok $true -Command 'reload_project' -Message "Project reload completed ($strategy)." -ExitCode 0 -Data $data
}

function Handle-Quit {
    $wasOwned = $script:OwnedDte
    $prevMode = $script:Mode
    Release-CurrentDteReference -QuitIfOwned $true

    $msg = if ($wasOwned) {
        'Closed owned headless TwinCAT XAE instance and shutting down bridge.'
    } elseif ($prevMode -eq 'ROT') {
        'Detached from running ROT TwinCAT XAE instance (left running) and shutting down bridge.'
    } else {
        'Shutting down TwinCAT XAE bridge.'
    }

    Send-Response -Ok $true -Command 'quit' -Message $msg -ExitCode 0 -Data @{
        mode     = 'DISCONNECTED'
        wasOwned = if ($wasOwned) { 'true' } else { 'false' }
    }
}

# Main persistent JSON-Lines command loop
$filterRegistered = $false
try {
    $filterRegistered = [TwinCatXaeBridge.ComMessageFilter]::Register()

    while ($true) {
        $line = $script:StdinReader.ReadLine()
        if ($null -eq $line) {
            break
        }
        $line = $line.TrimStart([char]0xFEFF)
        if ([string]::IsNullOrWhiteSpace($line)) {
            continue
        }

        $request = $null
        try {
            $request = ConvertFrom-Json -InputObject $line
        } catch {
            $script:LastError = "Invalid JSON request: $($_.Exception.Message)"
            Send-Response -Ok $false -Command 'unknown' -Message $script:LastError -ExitCode 2 -Data (Get-StatusDataMap)
            continue
        }

        $command = ''
        $cmdProp = $request.PSObject.Properties['command']
        if ($null -ne $cmdProp -and $null -ne $cmdProp.Value) {
            $command = ([string]$cmdProp.Value).Trim().ToLowerInvariant()
        }

        try {
            switch ($command) {
                'ping' {
                    Handle-Ping
                }
                'status' {
                    Handle-Status
                }
                'attach_or_open' {
                    Handle-AttachOrOpen -Request $request
                }
                'build' {
                    Handle-Build -Request $request
                }
                'deploy' {
                    Handle-Deploy -Request $request
                }
                'reload_project' {
                    Handle-ReloadProject -Request $request
                }
                'quit' {
                    Handle-Quit
                    return
                }
                default {
                    $script:LastError = "Unsupported command: '$command'"
                    Send-Response -Ok $false -Command $command -Message $script:LastError -ExitCode 2 -Data (Get-StatusDataMap)
                }
            }
        } catch {
            $ex = $_.Exception
            $errMsg = $ex.Message
            if ($ex -is [System.Runtime.InteropServices.COMException]) {
                $errMsg = "$errMsg (HRESULT=0x$($ex.ErrorCode.ToString('X8')))"
            }
            $script:LastError = $errMsg
            Send-Response -Ok $false -Command $command -Message $errMsg -ExitCode 1 -Data (Get-StatusDataMap)
        }
    }
} finally {
    # Always close only owned headless instances; never close a user's ROT-attached XAE!
    Release-CurrentDteReference -QuitIfOwned $true
    if ($filterRegistered) {
        [TwinCatXaeBridge.ComMessageFilter]::Revoke()
    }
}
