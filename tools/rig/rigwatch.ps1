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
#   src "do"     what a command from the rig did: {what, id, result}
# Every 30 s the whole state goes again, for a collector started since.
#
# Commands come from GET /cmd?dev=<dev> (held up to 20 s until there is one), and only these are done:
#   tone {hz, secs}  a soft note through the default output, played by this process (0.6 s of it
#                    then 0.4 s of quiet each second, a tenth of full scale; hz 100-2000, secs 1-300);
#                    a new one replaces the old
#   stop             ends the note and the call
#   touch            counts as using the PC: a mouse move of nothing
#   call {secs}      a made-up call: the default communications microphone and output both running
#                    for secs (silence out; what the microphone hears is thrown away at once)
#   play, pause      the current media session's play or pause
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
        /** Of two endpoint states, the livelier: active, then unplugged, disabled, notpresent (0: none yet). */
        static int Livelier(int a, int b) {
            int[] order = { 1, 8, 2, 4 };
            int ia = Array.IndexOf(order, a), ib = Array.IndexOf(order, b);
            if (ia < 0) return b;
            if (ib < 0) return a;
            return ia <= ib ? a : b;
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
            // Windows makes a new endpoint for them when it connects and leaves the old one "notpresent",
            // so of all their stereo (or hands-free) endpoints, the liveliest one says how they are.
            int a2dp = 0, hfp = 0;
            foreach (var d in All(Render, AllStates)) {
                IPropertyStore store; d.OpenPropertyStore(0, out store);
                if (Earbuds == System.Guid.Empty || GuidOf(store, Container) != Earbuds) continue;
                int state; d.GetState(out state);
                if (Number(store, FormFactor) == 3) a2dp = Livelier(a2dp, state); else hfp = Livelier(hfp, state);
            }
            now["a2dp"] = StateName(a2dp); now["hfp"] = StateName(hfp);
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

    [ComImport, Guid("1CB9AD4C-DBFA-4c32-B178-C2F568A703B2"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IAudioClient {
        [PreserveSig] int Initialize(int shareMode, int flags, long buffer, long period, IntPtr format, IntPtr session);
        int GetBufferSize(out uint frames);
        int GetStreamLatency(out long latency);
        int GetCurrentPadding(out uint frames);
        int IsFormatSupported(int shareMode, IntPtr format, out IntPtr closest);
        int GetMixFormat(out IntPtr format);
        int GetDevicePeriod(out long period, out long minimum);
        int Start();
        int Stop();
        int Reset();
        int SetEventHandle(IntPtr handle);
        int GetService(ref Guid iid, [MarshalAs(UnmanagedType.IUnknown)] out object service);
    }
    [ComImport, Guid("F294ACFC-3146-4483-A7BF-ADDCA7C260E2"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IAudioRenderClient { int GetBuffer(uint frames, out IntPtr data); int ReleaseBuffer(uint frames, int flags); }
    [ComImport, Guid("C8ADBD64-E71E-48a0-A4DE-185C395CD317"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IAudioCaptureClient {
        int GetBuffer(out IntPtr data, out uint frames, out int flags, out ulong position, out ulong counter);
        int ReleaseBuffer(uint frames);
        int GetNextPacketSize(out uint frames);
    }

    /** The rig's commands: what the collector hands out for this device, read by a thread of its own. */
    public static class Commands {
        public static System.Collections.Concurrent.ConcurrentQueue<string> Got = new System.Collections.Concurrent.ConcurrentQueue<string>();
        public static void Start(string url, string token) {
            var t = new System.Threading.Thread(() => {
                while (true) {
                    try {
                        var request = (System.Net.HttpWebRequest)System.Net.WebRequest.Create(url);
                        request.Headers["X-Rig"] = token;
                        request.Timeout = 30000;
                        using (var response = request.GetResponse())
                        using (var reader = new System.IO.StreamReader(response.GetResponseStream())) {
                            string body = reader.ReadToEnd();
                            if (body.Trim().Length > 2) Got.Enqueue(body);
                        }
                    } catch { System.Threading.Thread.Sleep(5000); }
                }
            });
            t.IsBackground = true;
            t.Start();
        }
    }

    /** The rig's test note: 0.6 s of it, then 0.4 s of quiet, each second, a tenth of full scale. */
    public static class Tone {
        static System.Media.SoundPlayer player;
        static System.Threading.Timer timer;
        static readonly object gate = new object();
        public static string Play(double hz, double secs) {
            hz = Math.Max(100, Math.Min(2000, hz));
            secs = Math.Max(1, Math.Min(300, secs));
            const int rate = 48000;
            var samples = new short[rate];
            int on = (int)(0.6 * rate), fadeIn = (int)(0.02 * rate), fadeOut = (int)(0.05 * rate);
            for (int i = 0; i < on; i++) {
                double gain = Math.Min(1.0, Math.Min(i / (double)fadeIn, (on - i) / (double)fadeOut));
                samples[i] = (short)(0.1 * 32767 * gain * Math.Sin(2 * Math.PI * hz * i / rate));
            }
            var wav = new System.IO.MemoryStream();
            var w = new System.IO.BinaryWriter(wav);
            w.Write(System.Text.Encoding.ASCII.GetBytes("RIFF")); w.Write(36 + samples.Length * 2); w.Write(System.Text.Encoding.ASCII.GetBytes("WAVEfmt "));
            w.Write(16); w.Write((short)1); w.Write((short)1); w.Write(rate); w.Write(rate * 2); w.Write((short)2); w.Write((short)16);
            w.Write(System.Text.Encoding.ASCII.GetBytes("data")); w.Write(samples.Length * 2);
            foreach (var s in samples) w.Write(s);
            wav.Position = 0;
            lock (gate) {
                Stop();
                player = new System.Media.SoundPlayer(wav);
                player.Load();
                player.PlayLooping();
                timer = new System.Threading.Timer(_ => Stop(), null, (int)(secs * 1000), System.Threading.Timeout.Infinite);
            }
            return string.Format("tone {0:0} Hz for {1:0} s", hz, secs);
        }
        public static void Stop() {
            lock (gate) {
                if (timer != null) { timer.Dispose(); timer = null; }
                if (player != null) { player.Stop(); player.Dispose(); player = null; }
            }
        }
    }

    /**
     * A made-up call: the default communications microphone and output both running, as a call keeps
     * them, for a while. The output plays silence; what the microphone hears is thrown away at once
     * (never kept or sent).
     */
    public static class Call {
        static volatile bool stop;
        static System.Threading.Thread thread;
        static string Open(IMMDeviceEnumerator devices, int flow, out IAudioClient client) {
            client = null;
            IMMDevice device;
            if (devices.GetDefaultAudioEndpoint(flow, 2, out device) != 0 || device == null) return flow == 0 ? "no communications output" : "no communications microphone";
            object made; Guid iid = typeof(IAudioClient).GUID;
            device.Activate(ref iid, 23, IntPtr.Zero, out made);
            client = (IAudioClient)made;
            IntPtr format; client.GetMixFormat(out format);
            int hr = client.Initialize(0, 0, 10000000, 0, format, IntPtr.Zero);
            Marshal.FreeCoTaskMem(format);
            if (hr != 0) { client = null; return string.Format("{0} wouldn't open (0x{1:x8})", flow == 0 ? "output" : "microphone", hr); }
            return null;
        }
        public static string Start(double secs) {
            secs = Math.Max(1, Math.Min(300, secs));
            End();
            stop = false;
            string result = "call running";
            var ready = new System.Threading.ManualResetEvent(false);
            thread = new System.Threading.Thread(() => {
                IAudioClient output = null, input = null;
                try {
                    var devices = (IMMDeviceEnumerator)new MMDeviceEnumerator();
                    string why = Open(devices, 0, out output) ?? Open(devices, 1, out input);
                    if (why != null) { result = why; ready.Set(); return; }
                    object o; Guid renderId = typeof(IAudioRenderClient).GUID, captureId = typeof(IAudioCaptureClient).GUID;
                    output.GetService(ref renderId, out o); var render = (IAudioRenderClient)o;
                    input.GetService(ref captureId, out o); var capture = (IAudioCaptureClient)o;
                    uint size; output.GetBufferSize(out size);
                    output.Start(); input.Start();
                    result = string.Format("call running for {0:0} s", secs);
                    ready.Set();
                    var until = DateTime.UtcNow.AddSeconds(secs);
                    while (!stop && DateTime.UtcNow < until) {
                        uint padding; output.GetCurrentPadding(out padding);
                        uint room = size - padding;
                        if (room > 0) { IntPtr data; if (render.GetBuffer(room, out data) == 0) render.ReleaseBuffer(room, 2); }
                        uint packet; capture.GetNextPacketSize(out packet);
                        while (packet > 0) {
                            IntPtr data; uint frames; int flags; ulong a, b;
                            capture.GetBuffer(out data, out frames, out flags, out a, out b);
                            capture.ReleaseBuffer(frames);
                            capture.GetNextPacketSize(out packet);
                        }
                        System.Threading.Thread.Sleep(50);
                    }
                } catch (Exception e) { result = "call failed: " + e.Message; ready.Set(); }
                finally {
                    try { if (output != null) output.Stop(); } catch { }
                    try { if (input != null) input.Stop(); } catch { }
                }
            });
            thread.IsBackground = true;
            thread.SetApartmentState(System.Threading.ApartmentState.MTA);
            thread.Start();
            ready.WaitOne(5000);
            return result;
        }
        public static void End() {
            stop = true;
            if (thread != null) { thread.Join(2000); thread = null; }
        }
    }

    /** "In use": a mouse move of nothing, which Windows counts as input. */
    public static class Touch {
        [StructLayout(LayoutKind.Sequential)] struct MouseInput { public int dx, dy, data, flags, time; public IntPtr extra; }
        [StructLayout(LayoutKind.Sequential)] struct Input { public int type; public MouseInput mouse; } // the mouse is the union's largest member
        [DllImport("user32.dll", SetLastError = true)] static extern uint SendInput(uint count, Input[] inputs, int size);
        public static string Now() {
            var input = new Input[1];
            input[0].type = 0;
            input[0].mouse.flags = 0x0001; // a move, by nothing
            uint sent = SendInput(1, input, Marshal.SizeOf(typeof(Input)));
            return sent == 1 ? "touched" : "SendInput failed (" + Marshal.GetLastWin32Error() + ")";
        }
    }
}
"@
Add-Type -AssemblyName System.Runtime.WindowsRuntime
$null = [Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager, Windows.Media.Control, ContentType = WindowsRuntime]
$asTask = [System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object { $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1' } | Select-Object -First 1
function Await($operation, [Type]$type) {
    $task = $asTask.MakeGenericMethod($type).Invoke($null, @($operation))
    if (-not $task.Wait(5000)) { throw "no answer in 5 s" }
    $task.Result
}
# The current media session's play or pause (not the play/pause key, which toggles).
function Media([string]$what) {
    $manager = Await ([Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager]::RequestAsync()) ([Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager])
    $session = $manager.GetCurrentSession()
    if (-not $session) { return "no media session" }
    $ok = if ($what -eq "play") { Await ($session.TryPlayAsync()) ([bool]) } else { Await ($session.TryPauseAsync()) ([bool]) }
    if ($ok) { "$what sent to $($session.SourceAppUserModelId -replace '^.*[\\!]', '')" } else { "$what refused" }
}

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

# The rig's commands (see the top); anything else is left alone.
function Run($item) {
    $what = [string]$item.do
    $result = switch ($what) {
        "tone" { [Rig.Tone]::Play($(if ($item.hz) { [double]$item.hz } else { 1047 }), $(if ($item.secs) { [double]$item.secs } else { 2 })) }
        "stop" { [Rig.Tone]::Stop(); [Rig.Call]::End(); "stopped" }
        "touch" { [Rig.Touch]::Now() }
        "call" { [Rig.Call]::Start($(if ($item.secs) { [double]$item.secs } else { 30 })) }
        "play" { Media "play" }
        "pause" { Media "pause" }
        default { $null }
    }
    if ($null -ne $result) { Emit @{ src = "do"; what = $what; id = $item.id; result = [string]$result } }
}
function RunCommands {
    $body = $null
    while ([Rig.Commands]::Got.TryDequeue([ref]$body)) {
        try {
            foreach ($item in @($body | ConvertFrom-Json)) {
                try { Run $item } catch { Emit @{ src = "do"; what = [string]$item.do; id = $item.id; result = "failed: $($_.Exception.Message)" } }
            }
        } catch { }
    }
}
if (-not $DryRun) { [Rig.Commands]::Start("$Url/cmd?dev=$Dev", $Token) }

$lastState = @{}
$lastAir = ""
$lastAirEvent = $null
$fullAt = [DateTime]::MinValue
Write-Host "rigwatch: posting to $Url as $Dev (Ctrl+C stops)"
try {
    while ($true) {
        RunCommands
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
                if ($key -ne $lastAir) { $lastAir = $key; $lastAirEvent = $air.Clone(); Emit $air }
            }
        }
        # Every 30 s the whole state again, for a collector started since.
        $full = ((Get-Date) - $fullAt).TotalSeconds -ge 30
        if ($full) { $fullAt = Get-Date }
        $changed = @{ src = "state" }
        foreach ($k in $now.Keys) {
            if ($full -or $lastState[$k] -ne $now[$k]) {
                $changed[$k] = if ($now[$k] -eq "true") { $true } elseif ($now[$k] -eq "false") { $false } else { $now[$k] }
                $lastState[$k] = $now[$k]
            }
        }
        if ($changed.Count -gt 1) { Emit $changed }
        if ($full -and $lastAirEvent) { Emit $lastAirEvent.Clone() }
        Flush
        Start-Sleep -Milliseconds 500
    }
} finally {
    try { [Rig.Tone]::Stop(); [Rig.Call]::End() } catch { }
    Unregister-Event -SourceIdentifier $reader.Name -ErrorAction SilentlyContinue
    try { $watcher.StandardInput.Close(); if (-not $watcher.WaitForExit(3000)) { $watcher.Kill() } } catch { }
}
