"""Clipboard watcher for the rig, for a phone over adb: each time the phone's clipboard changes,
posts what the OpenGarden helper's Tool reports (types, length, SHA-256 prefix; never the text)
to the collector. The clipboard test matches made-up markers by hash on the collector's timeline.

    python3 tools/rig/clipwatch_adb.py <dev> <adb serial> <package> [--url URL] [--token TOKEN]
"""
import argparse, json, os, re, subprocess, time, urllib.request

p = argparse.ArgumentParser()
p.add_argument("dev"); p.add_argument("serial"); p.add_argument("package")
p.add_argument("--url", default=os.environ.get("RIG_URL", "http://127.0.0.1:8787"))
p.add_argument("--token", default=os.environ.get("RIG_TOKEN"))
p.add_argument("--every", type=float, default=0.5)
a = p.parse_args()

def adb(*cmd):
    return subprocess.run(["adb", "-s", a.serial, "shell", *cmd], capture_output=True, text=True, timeout=15).stdout

def tool_command():
    # The APK's path changes with every install: look it up again whenever the Tool doesn't answer,
    # or app_process keeps starting (and crashing) on a path that is gone.
    apk = adb("pm", "path", a.package).splitlines()[0].split(":", 1)[1].strip()
    return f"CLASSPATH={apk} app_process / dev.opengarden.helper.daemon.Tool get"

tool = tool_command()

def post(event):
    body = json.dumps({"dev": a.dev, "src": "clip", "t": int(time.time() * 1000), **event}).encode()
    r = urllib.request.Request(a.url + "/event", data=body, method="POST",
                               headers={"X-Rig": a.token, "Content-Type": "application/json"})
    urllib.request.urlopen(r, timeout=3).read()

last = None
while True:
    try:
        out = adb(tool).strip()
        if "empty, or phone locked" in out:
            seen = {"state": "locked or empty"}
        elif "mimes=" not in out:
            # Not the Tool's answer (the app was reinstalled, say): find the APK again, and wait a bit.
            tool = tool_command()
            time.sleep(5)
            continue
        else:
            mimes = re.search(r"mimes=(\S+)", out)
            sha = re.search(r"sha256=([0-9a-f]{16})", out)
            ln = re.search(r"text len=(\d+)", out)
            seen = {"mimes": mimes.group(1) if mimes else None, "sha": sha.group(1) if sha else None,
                    "len": int(ln.group(1)) if ln else None, "uri": "uri=" in out}
        if seen != last:
            post(seen)
            last = seen
    except Exception as e:
        print("clipwatch:", type(e).__name__, e, flush=True)
    time.sleep(a.every)
