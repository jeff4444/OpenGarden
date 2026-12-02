#!/usr/bin/env python3
# OpenGarden: one garden for your Android phones, Macs and earbuds.
# Copyright (C) 2026 OpenGarden contributors. GPL-3.0-or-later (see LICENSE).
"""
The earbuds test rig's collector: every device's watcher posts what it sees here, and each run
becomes one timeline (runs/<run>/events.jsonl) that report.py reads.

    python3 tools/rig/collector.py [--port 8787] [--token TOKEN]

An event is one JSON object per line, posted to /event with the header "X-Rig: <token>":

    {"t": <epoch ms on the sender's clock>, "dev": "mbp2|mbp|pc|6a|p10", "src": "...", ...}

src "log" carries a line of the device's own logs ("file": which, "text": the line); src "state"
carries what the system says right now (only what changed since the last one is required):
    bt: "connected"|"disconnected"   the earbuds' Bluetooth link to this device
    a2dp, hfp: "connected"|"disconnected"|...   (phones, PC) the sound profiles
    out, in: names of the default output and input   playing: true|false   call: true|false
src "mark" is a step in a scenario (from the driver or a person), "note" anything else.

src "do" is a watcher saying it did what the driver asked (POST /cmd {"dev": ..., "do": "tone", ...};
the watcher fetches it with GET /cmd?dev=..., held up to 20 s until there is something); src
"prompt" is a step the driver asks the person to do, shown on the live page with a Done button.

The collector stamps each event with "rx" (its own clock, ms) so clock differences between
devices can be measured; GET /ping answers with its clock for the watchers to compare. GET /files/<name> hands out what
is in share/ (the watcher, test builds) to the other machines, with the same token. GET /state
is what each device says now (and who has the earbuds); GET /live#k=<token> is a page of it, for
a phone or a computer on the same network, with the person's prompts.
Nothing private belongs in events: no keys, ids from key files, clipboard or message contents.
"""
import argparse
import json
import os
import secrets
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

HERE = os.path.dirname(os.path.abspath(__file__))
RUNS = os.path.join(HERE, "runs")
# Files the other machines fetch (GET /files/<name>): the watcher, test builds.
SHARE = os.path.join(HERE, "share")

lock = threading.Lock()
state = {"run": None, "file": None, "recent": []}
# What each device said last (state fields, its last log line, when it was last heard), the
# driver's prompt for the person, and what waits for each watcher to fetch.
latest = {}
prompt = {"text": None, "step": None, "at": None, "done": False}
queues = {}
asked = threading.Condition(lock)


def has_them(dev, seen):
    """Whether the earbuds are this device's sound output, from what its watcher says."""
    out = seen.get("out") or ""
    # A phone's watcher says "earbuds (stereo)"/"earbuds (hands-free)"; a Mac's or PC's the name of the output.
    return out.startswith("earbuds") or "airpods" in out.lower()


def start_run(name):
    name = "".join(c if c.isalnum() or c in "-_." else "-" for c in name)[:80] or "run"
    stamp = time.strftime("%m%d-%H%M%S")
    folder = os.path.join(RUNS, f"{stamp}-{name}")
    os.makedirs(folder, exist_ok=True)
    with lock:
        if state["file"]:
            state["file"].close()
        state["run"] = os.path.basename(folder)
        state["file"] = open(os.path.join(folder, "events.jsonl"), "a", buffering=1)
        state["recent"] = []
    return state["run"]


def record(event):
    with lock:
        state["file"].write(json.dumps(event, ensure_ascii=False) + "\n")
        state["recent"].append(event)
        del state["recent"][:-500]
        dev = event.get("dev")
        if dev and dev not in ("person", "driver"):
            seen = latest.setdefault(dev, {})
            seen["heard"] = event["rx"]
            seen["skew"] = event["rx"] - event.get("t", event["rx"])
            if event.get("src") in ("state", "air"):
                seen.update({k: v for k, v in event.items() if k not in ("t", "rx", "dev", "src")})
            elif event.get("src") == "log":
                seen["log"] = event.get("text")
            elif event.get("src") == "do":
                seen["did"] = f'{event.get("what")}: {event.get("result")}'
        if event.get("src") == "mark" and event.get("done") is not None and event.get("done") == prompt["step"]:
            prompt["done"] = True
    shown = event.get("text") or {k: v for k, v in event.items() if k not in ("t", "rx", "dev", "src")}
    print(f'{time.strftime("%H:%M:%S", time.localtime(event["rx"] / 1000))} {event.get("dev", "?"):5} {event.get("src", "?"):5} {shown}', flush=True)


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def reply(self, code, body, kind="application/json"):
        data = body.encode() if isinstance(body, str) else body
        self.send_response(code)
        self.send_header("Content-Type", kind)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def authorised(self):
        if self.headers.get("X-Rig") == TOKEN:
            return True
        self.reply(403, '{"error":"token"}')
        return False

    def do_GET(self):
        url = urlparse(self.path)
        if url.path == "/ping":
            return self.reply(200, json.dumps({"now": int(time.time() * 1000), "run": state["run"]}))
        if url.path == "/live":
            # The page carries no secret; it asks for everything else with the token after "#" in its own address.
            with open(os.path.join(HERE, "live.html"), "rb") as f:
                return self.reply(200, f.read(), "text/html; charset=utf-8")
        if not self.authorised():
            return
        if url.path.startswith("/files/"):
            name = os.path.basename(url.path[len("/files/"):])
            path = os.path.join(SHARE, name)
            if not name or not os.path.isfile(path):
                return self.reply(404, '{"error":"file"}')
            with open(path, "rb") as f:
                return self.reply(200, f.read(), "application/octet-stream")
        if url.path == "/cmd":
            dev = parse_qs(url.query).get("dev", [""])[0]
            with asked:
                asked.wait_for(lambda: queues.get(dev), timeout=20)
                waiting, queues[dev] = queues.get(dev, []), []
            return self.reply(200, json.dumps(waiting))
        if url.path == "/state":
            with lock:
                devices = {d: dict(v, has=has_them(d, v)) for d, v in latest.items()}
                body = {"now": int(time.time() * 1000), "run": state["run"], "devices": devices, "prompt": dict(prompt),
                        "recent": [e for e in state["recent"] if e.get("src") in ("mark", "prompt", "do", "note")][-12:]}
            return self.reply(200, json.dumps(body, ensure_ascii=False))
        if url.path == "/tail":
            n = int(parse_qs(url.query).get("n", ["50"])[0])
            with lock:
                lines = state["recent"][-n:]
            return self.reply(200, "\n".join(json.dumps(e, ensure_ascii=False) for e in lines) + "\n", "text/plain")
        self.reply(404, '{"error":"path"}')

    def do_POST(self):
        if not self.authorised():
            return
        url = urlparse(self.path)
        body = self.rfile.read(int(self.headers.get("Content-Length", "0") or 0)).decode("utf-8", "replace")
        now = int(time.time() * 1000)
        if url.path == "/run":
            name = (json.loads(body or "{}").get("name") or "run") if body.strip().startswith("{") else body.strip()
            return self.reply(200, json.dumps({"run": start_run(name)}))
        if url.path == "/cmd":
            asks = json.loads(body or "[]")
            for ask in asks if isinstance(asks, list) else [asks]:
                ask.setdefault("id", secrets.token_hex(4))
                with asked:
                    queues.setdefault(ask.get("dev", ""), []).append(ask)
                    asked.notify_all()
                record({"t": now, "rx": now, "src": "cmd", **ask})
            return self.reply(200, '{"ok":1}')
        if url.path == "/prompt":
            asks = json.loads(body or "{}")
            with lock:
                prompt.update(text=asks.get("text"), step=asks.get("step"), at=now, done=False)
            record({"t": now, "rx": now, "src": "prompt", "text": asks.get("text"), "step": asks.get("step")})
            return self.reply(200, '{"ok":1}')
        if url.path in ("/event", "/mark"):
            count = 0
            for line in body.splitlines():
                line = line.strip()
                if not line:
                    continue
                try:
                    event = json.loads(line)
                except ValueError:
                    event = {"src": "note", "text": line}
                if url.path == "/mark":
                    event["src"] = "mark"
                event.setdefault("t", now)
                event["rx"] = now
                record(event)
                count += 1
            return self.reply(200, json.dumps({"ok": count}))
        self.reply(404, '{"error":"path"}')


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, default=8787)
    parser.add_argument("--token", default=os.environ.get("RIG_TOKEN") or secrets.token_hex(8))
    parser.add_argument("--run", default="idle")
    args = parser.parse_args()
    TOKEN = args.token
    start_run(args.run)
    print(f"collector on :{args.port}, run {state['run']}, token {TOKEN}", flush=True)
    ThreadingHTTPServer(("0.0.0.0", args.port), Handler).serve_forever()
