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

The collector stamps each event with "rx" (its own clock, ms) so clock differences between
devices can be measured; GET /ping answers with its clock for the watchers to compare. GET /files/<name> hands out what
is in share/ (the watcher, test builds) to the other machines, with the same token.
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
        if not self.authorised():
            return
        if url.path.startswith("/files/"):
            name = os.path.basename(url.path[len("/files/"):])
            path = os.path.join(SHARE, name)
            if not name or not os.path.isfile(path):
                return self.reply(404, '{"error":"file"}')
            with open(path, "rb") as f:
                return self.reply(200, f.read(), "application/octet-stream")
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
