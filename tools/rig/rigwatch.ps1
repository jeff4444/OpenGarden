# OpenGarden: one garden for your Android phones, Macs and earbuds.
# Copyright (C) 2026 OpenGarden contributors. GPL-3.0-or-later (see LICENSE).
#
# The earbuds test rig's watcher for a PC: sends the collector (tools/rig/collector.py) every new line
# of OpenGarden's logs, and what Windows and the earbuds themselves say, whenever it changes:
#   src "log"    each new line of handoff.log and native.log (the app's folder)
#   src "state"  bt: the earbuds' Bluetooth link ("connected"|"disconnected"); a2dp, hfp: their stereo
#                and hands-free outputs ("active"|"unplugged"|"notpresent"|"disabled"|"none"); out, in:
#                the default (console) output and input; outc, inc: the default communications ones
#                (the earbuds' own endpoints are named "AirPods stereo", "AirPods hands-free" and
#                "AirPods mic"; others by Windows' name, with any "someone's" taken out); playing: an
#                app other than OpenGarden has a running session on the default output; call: one
#                such app has a running session on an input and on an output at once (OpenGarden's rule)
#   src "air"    whenever their broadcast changes: holder (the end of the address of the device that
#                has them), host (their host state byte, hex), worn, flags and lid (the broadcast's
#                status and lid bytes, raw hex)
# The broadcast and the link are read by a copy of OpenGarden's own native layer, started with
# "observe" so it only watches (it never takes them, broadcasts or changes the microphone). The
# earbuds' keys it needs come from the garden's record on this PC and go to it alone: nothing here
# sends keys, names of people, or any content.
#
#   powershell -NoProfile -ExecutionPolicy Bypass -File tools\rig\rigwatch.ps1 -Token TOKEN
#       [-Url http://192.168.1.165:8787] [-Dev pc] [-Earbuds 54:2A:43:22:E8:78] [-Native path\to\opengarden-native.exe]
#
# -DryRun prints the events here instead of posting them. Polls twice a second and posts twice a second; what can't be posted is kept for the next try (at
# most 5000 events).

param(
    [Parameter(Mandatory = $true)][string]$Token,
    [string]$Url = "http://192.168.1.165:8787",
    [string]$Dev = "pc",
    [string]$Earbuds = "54:2A:43:22:E8:78",
    [string]$Native = "",
    [switch]$DryRun
)

$ErrorActionPreference = "Stop"
$folder = Join-Path $env:LOCALAPPDATA "OpenGarden"

Add-Type -TypeDefinition @"
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Text.RegularExpressions;

namespace Rig {
    [StructLayout(LayoutKind.Sequential)] public struct PropKey { public Guid fmtid; public int pid; public PropKey(Guid g, int p) { fmtid = g; pid = p; } }
    [StructLayout(LayoutKind.Explicit, Size = 24)] public struct PropVariant {
        [FieldOffset(0)] public ushort vt;
        [FieldOffset(8)] public IntPtr pointer;
        [FieldOffset(8)] public uint ui4;
    }

    [ComImport, Guid("A95664D2-9614-4F35-A746-DE8DB63617E6"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IMMDeviceEnumerator {
        int EnumAudioEndpoints(int flow, int stateMask, out IMMDeviceCollection devices);
        [PreserveSig] int GetDefaultAudioEndpoint(int flow, int role, out IMMDevice device);
        int GetDevice([MarshalAs(UnmanagedType.LPWStr)] string id, out IMMDevice device);
        int RegisterEndpointNotificationCallback(IntPtr client);
        int UnregisterEndpointNotificationCallback(IntPtr client);
    }
    [ComImport, Guid("0BD7A1BE-7A1A-44DB-8397-CC5392387B5E"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IMMDeviceCollection { int GetCount(out int count); int Item(int index, out IMMDevice device); }
    [ComImport, Guid("D666063F-1587-4E43-81F1-B948E807363F"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IMMDevice {
        int Activate(ref Guid iid, int context, IntPtr parameters, [MarshalAs(UnmanagedType.IUnknown)] out object made);
        int OpenPropertyStore(int access, out IPropertyStore store);
        int GetId([MarshalAs(UnmanagedType.LPWStr)] out string id);
        int GetState(out int state);
    }
    [ComImport, Guid("886d8eeb-8cf2-4446-8d02-cdba1dbdcf99"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IPropertyStore {
        int GetCount(out int count);
        int GetAt(int index, out PropKey key);
        [PreserveSig] int GetValue(ref PropKey key, out PropVariant value);
        int SetValue(ref PropKey key, ref PropVariant value);
        int Commit();
    }
    [ComImport, Guid("77AA99A0-1BD6-484F-8BC7-2C654C9A9B6F"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IAudioSessionManager2 {
        int GetAudioSessionControl(IntPtr group, int flags, out IntPtr control);
        int GetSimpleAudioVolume(IntPtr group, int flags, out IntPtr volume);
        int GetSessionEnumerator(out IAudioSessionEnumerator sessions);
        int RegisterSessionNotification(IntPtr n);
        int UnregisterSessionNotification(IntPtr n);
        int RegisterDuckNotification(IntPtr id, IntPtr n);
        int UnregisterDuckNotification(IntPtr n);
    }
    [ComImport, Guid("E2F5BB11-0570-40CA-ACDD-3AA01277DEE8"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IAudioSessionEnumerator { int GetCount(out int count); int GetSession(int index, [MarshalAs(UnmanagedType.IUnknown)] out object session); }
    [ComImport, Guid("bfb7ff88-7239-4fc9-8fa2-07c950be9c6d"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IAudioSessionControl2 {
        int GetState(out int state);
        int GetDisplayName(out IntPtr name);
        int SetDisplayName(IntPtr name, IntPtr context);
        int GetIconPath(out IntPtr path);
        int SetIconPath(IntPtr path, IntPtr context);
        int GetGroupingParam(out Guid group);
        int SetGroupingParam(ref Guid group, IntPtr context);
        int RegisterAudioSessionNotification(IntPtr n);
        int UnregisterAudioSessionNotification(IntPtr n);
        int GetSessionIdentifier(out IntPtr id);
        int GetSessionInstanceIdentifier(out IntPtr id);
        int GetProcessId(out uint pid);
        [PreserveSig] int IsSystemSoundsSession();
        int SetDuckingPreference(bool optOut);
    }
    [ComImport, Guid("BCDE0395-E52F-467C-8E3D-C4579291692E")] class MMDeviceEnumerator { }

    public static class Audio {
        [DllImport("ole32.dll")] static extern int PropVariantClear(ref PropVariant value);
        static readonly PropKey FriendlyName = new PropKey(new Guid("a45c254e-df1c-4efd-8020-67d146a850e0"), 14);
        static readonly PropKey Container = new PropKey(new Guid("8c7ed206-3f8a-4827-b3ab-ae9e1faefc6c"), 2);
        static readonly PropKey FormFactor = new PropKey(new Guid("1da5d803-d492-4edd-8c23-e0c0ffee7f0e"), 0);
        const int Render = 0, Capture = 1, Console = 0, Communications = 2, AllStates = 0xF, Active = 1;
        static Guid SessionManager = new Guid("77AA99A0-1BD6-484F-8BC7-2C654C9A9B6F");
        static IMMDeviceEnumerator devices = (IMMDeviceEnumerator)new MMDeviceEnumerator();

        /** The earbuds' container (their endpoints share it with the Bluetooth device). */
        public static Guid Earbuds = Guid.Empty;

        static string Text(IPropertyStore store, PropKey key) {
            PropVariant v; if (store.GetValue(ref key, out v) != 0) return "";
            string s = v.vt == 31 && v.pointer != IntPtr.Zero ? Marshal.PtrToStringUni(v.pointer) : "";
            PropVariantClear(ref v); return s;
        }
        static Guid GuidOf(IPropertyStore store, PropKey key) {
            PropVariant v; if (store.GetValue(ref key, out v) != 0) return System.Guid.Empty;
            Guid g = v.vt == 72 && v.pointer != IntPtr.Zero ? (Guid)Marshal.PtrToStructure(v.pointer, typeof(Guid)) : System.Guid.Empty;
            PropVariantClear(ref v); return g;
        }
        static uint Number(IPropertyStore store, PropKey key) {
            PropVariant v; if (store.GetValue(ref key, out v) != 0) return 0;
            uint n = v.vt == 19 ? v.ui4 : 0; PropVariantClear(ref v); return n;
        }
        static string StateName(int state) {
            switch (state) { case 1: return "active"; case 2: return "disabled"; case 4: return "notpresent"; case 8: return "unplugged"; default: return "none"; }
        }
        /** An endpoint's name for the rig: the earbuds' by role, others as Windows names them, without anyone's name. */
        static string Name(IMMDevice device, bool capture) {
            IPropertyStore store; device.OpenPropertyStore(0, out store);
            if (Earbuds != System.Guid.Empty && GuidOf(store, Container) == Earbuds) {
                if (capture) return "AirPods mic";
                return Number(store, FormFactor) == 3 ? "AirPods stereo" : "AirPods hands-free";
            }
            return Regex.Replace(Text(store, FriendlyName), @"[^\s()]+['’]s\s", "someone's ");
        }
        static string Default(int flow, int role) {
            IMMDevice device;
            if (devices.GetDefaultAudioEndpoint(flow, role, out device) != 0 || device == null) return "none";
            return Name(device, flow == Capture);
        }
        static bool Ours(uint pid) {
            try { return Process.GetProcessById((int)pid).ProcessName.ToLowerInvariant().StartsWith("opengarden"); } catch { return false; }
        }
        /** The processes (not OpenGarden's) with a running session on [device], system sounds left out. */
        static HashSet<uint> Running(IMMDevice device) {
            var found = new HashSet<uint>();
            object made; Guid iid = SessionManager;
            if (device.Activate(ref iid, 23, IntPtr.Zero, out made) != 0) return found;
            IAudioSessionEnumerator sessions; ((IAudioSessionManager2)made).GetSessionEnumerator(out sessions);
            int count; sessions.GetCount(out count);
            for (int i = 0; i < count; i++) {
                object found1; sessions.GetSession(i, out found1);
                var session = found1 as IAudioSessionControl2;
                if (session == null) continue;
                int state; session.GetState(out state);
                if (state != 1 || session.IsSystemSoundsSession() == 0) continue;
                uint pid; session.GetProcessId(out pid);
                if (pid != 0 && !Ours(pid)) found.Add(pid);
            }
            return found;
        }
        static List<IMMDevice> All(int flow, int mask) {
            var list = new List<IMMDevice>();
            IMMDeviceCollection all; devices.EnumAudioEndpoints(flow, mask, out all);
            int count; all.GetCount(out count);
            for (int i = 0; i < count; i++) { IMMDevice d; all.Item(i, out d); list.Add(d); }
            return list;
        }

        /** What Windows says now, as the rig's "state" fields (strings; "true"/"false" for flags). */
        public static Dictionary<string, string> State() {
            var now = new Dictionary<string, string>();
            string a2dp = "none", hfp = "none";
            foreach (var d in All(Render, AllStates)) {
                IPropertyStore store; d.OpenPropertyStore(0, out store);
                if (Earbuds == System.Guid.Empty || GuidOf(store, Container) != Earbuds) continue;
                int state; d.GetState(out state);
                if (Number(store, FormFactor) == 3) a2dp = StateName(state); else hfp = StateName(state);
            }
            now["a2dp"] = a2dp; now["hfp"] = hfp;
            now["out"] = Default(Render, Console); now["in"] = Default(Capture, Console);
            now["outc"] = Default(Render, Communications); now["inc"] = Default(Capture, Communications);
            IMMDevice output; bool playing = false;
            if (devices.GetDefaultAudioEndpoint(Render, Console, out output) == 0 && output != null) playing = Running(output).Count > 0;
            now["playing"] = playing ? "true" : "false";
            var listening = new HashSet<uint>();
            foreach (var d in All(Capture, Active)) listening.UnionWith(Running(d));
            bool call = false;
            if (listening.Count > 0) {
                var sounding = new HashSet<uint>();
                foreach (var d in All(Render, Active)) sounding.UnionWith(Running(d));
                listening.IntersectWith(sounding); call = listening.Count > 0;
            }
            now["call"] = call ? "true" : "false";
            return now;
        }
    }
}
"@

function Now { [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() }
$pending = New-Object System.Collections.Generic.List[string]
function Emit([hashtable]$event) {
    $event["t"] = Now
    $event["dev"] = $Dev
    $pending.Add(($event | ConvertTo-Json -Compress -Depth 3))
}
function Flush {
    if ($pending.Count -eq 0) { return }
    if ($DryRun) { foreach ($e in $pending) { Write-Host $e }; $pending.Clear(); return }
    $batch = $pending.ToArray()
    $pending.Clear()
    try {
        $r = Invoke-WebRequest -UseBasicParsing -Method Post -Uri "$Url/event" -Headers @{ "X-Rig" = $Token } -ContentType "application/x-ndjson" -Body ([string]::Join("`n", $batch)) -TimeoutSec 3
        if ($r.StatusCode -ne 200) { throw "status $($r.StatusCode)" }
    } catch {
        $keep = @($batch) + @($pending.ToArray())
        $pending.Clear()
        $pending.AddRange([string[]]($keep | Select-Object -Last 5000))
    }
}

# The earbuds: their Bluetooth device's container ties their sound endpoints to them.
$hex = ($Earbuds -replace '[:-]', '').ToUpper()
$bt = Get-PnpDevice -Class Bluetooth -ErrorAction SilentlyContinue | Where-Object { $_.InstanceId -like "BTHENUM\DEV_$hex*" } | Select-Object -First 1
if ($bt) {
    $container = (Get-PnpDeviceProperty -InstanceId $bt.InstanceId -KeyName DEVPKEY_Device_ContainerId -ErrorAction SilentlyContinue).Data
    if ($container) { [Rig.Audio]::Earbuds = [Guid]$container }
}

# A watching copy of OpenGarden's native layer, for their link and broadcast.
if (-not $Native) { $Native = Join-Path $env:LOCALAPPDATA "OpenGarden App\app\resources\opengarden-native.exe" }
$copyDir = Join-Path $env:TEMP "opengarden-rig"
New-Item -ItemType Directory -Force $copyDir | Out-Null
$copy = Join-Path $copyDir "opengarden-native.exe"
Copy-Item $Native $copy -Force
$start = New-Object System.Diagnostics.ProcessStartInfo $copy
$start.UseShellExecute = $false
$start.RedirectStandardInput = $true
$start.RedirectStandardOutput = $true
$start.RedirectStandardError = $true
$start.CreateNoWindow = $true
$watcher = [System.Diagnostics.Process]::Start($start)
$seen = [hashtable]::Synchronized(@{ line = $null })
$reader = Register-ObjectEvent -InputObject $watcher -EventName OutputDataReceived -MessageData $seen -Action {
    $line = $EventArgs.Data
    if ($line -and $line.Contains('"earbuds.seen"')) { $Event.MessageData.line = $line }
}
$watcher.BeginOutputReadLine()
$watcher.BeginErrorReadLine()
$garden = Get-Content (Join-Path $folder "garden.json") -Raw -Encoding UTF8 | ConvertFrom-Json
$pods = @($garden.records | Where-Object { $_.kind -eq "EARBUDS" -and ($_.bluetoothAddress -replace '[:-]', '').ToUpper() -eq $hex }) | Select-Object -First 1
$watch = @{ id = 1; do = "earbuds.watch"; observe = $true; addresses = @($Earbuds); keys = @(); encs = @() }
if ($pods -and $pods.details) {
    if ($pods.details.irk) { $watch.keys = @($pods.details.irk) }
    if ($pods.details.enc) { $watch.encs = @($pods.details.enc) }
}
$watcher.StandardInput.WriteLine(($watch | ConvertTo-Json -Compress))
$watcher.StandardInput.Flush()
$garden = $null; $pods = $null; $watch = $null

# The logs: every line added since the watcher started (or since a file was started again).
$offsets = @{}
foreach ($name in "handoff.log", "native.log") {
    $path = Join-Path $folder $name
    $offsets[$name] = if (Test-Path $path) { (Get-Item $path).Length } else { 0 }
}
$partial = @{}
function ReadLogs {
    foreach ($name in @($offsets.Keys)) {
        $path = Join-Path $folder $name
        if (-not (Test-Path $path)) { continue }
        $stream = [System.IO.File]::Open($path, "Open", "Read", "ReadWrite, Delete")
        try {
            $size = $stream.Length
            $from = $offsets[$name]
            if ($size -lt $from) { $from = 0; $partial[$name] = "" }
            if ($size -le $from) { continue }
            $stream.Seek($from, "Begin") | Out-Null
            $bytes = New-Object byte[] ($size - $from)
            $read = $stream.Read($bytes, 0, $bytes.Length)
            $offsets[$name] = $from + $read
            $text = [string]$partial[$name] + [System.Text.Encoding]::UTF8.GetString($bytes, 0, $read)
            $lines = $text -split "`n"
            $partial[$name] = $lines[-1]
            foreach ($line in $lines[0..($lines.Length - 2)]) {
                $line = $line.TrimEnd("`r")
                if ($line) { Emit @{ src = "log"; file = $name; text = $line } }
            }
        } finally { $stream.Dispose() }
    }
}

$lastState = @{}
$lastAir = ""
Write-Host "rigwatch: posting to $Url as $Dev (Ctrl+C stops)"
try {
    while ($true) {
        ReadLogs
        $now = @{}
        try { $state = [Rig.Audio]::State(); foreach ($k in $state.Keys) { $now[$k] = $state[$k] } } catch { }
        $line = $seen.line
        if ($line) {
            $e = $line | ConvertFrom-Json
            if ($null -ne $e.link) { $now["bt"] = if ($e.link) { "connected" } else { "disconnected" } }
            if ($null -ne $e.holder -or $null -ne $e.state) {
                $air = @{ src = "air"; holder = [string]$e.holder; host = "{0:x2}" -f [int]$e.state; worn = if ($e.worn) { "yes" } else { "no" }; flags = "{0:x2}" -f [int]$e.flags; lid = "{0:x2}" -f [int]$e.lid }
                $key = "$($air.holder)/$($air.host)/$($air.worn)/$($air.flags)/$($air.lid)"
                if ($key -ne $lastAir) { $lastAir = $key; Emit $air }
            }
        }
        $changed = @{ src = "state" }
        foreach ($k in $now.Keys) {
            if ($lastState[$k] -ne $now[$k]) {
                $changed[$k] = if ($now[$k] -eq "true") { $true } elseif ($now[$k] -eq "false") { $false } else { $now[$k] }
                $lastState[$k] = $now[$k]
            }
        }
        if ($changed.Count -gt 1) { Emit $changed }
        Flush
        Start-Sleep -Milliseconds 500
    }
} finally {
    Unregister-Event -SourceIdentifier $reader.Name -ErrorAction SilentlyContinue
    try { $watcher.StandardInput.Close(); if (-not $watcher.WaitForExit(3000)) { $watcher.Kill() } } catch { }
}
