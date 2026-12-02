#!/usr/bin/env python3
# OpenGarden: one garden for your Android phones, Macs and earbuds.
# Copyright (C) 2026 OpenGarden contributors. GPL-3.0-or-later (see LICENSE).
"""
The earbuds test rig's report: reads one run's timeline (runs/<run>/events.jsonl, written by
collector.py) and says what happened, in runs/<run>/report.md:

- each step drive.py checked, and how it went;
- how long takes took, per device that took them;
- what each device's hand-off said it did (takes and how they ended, give-ways, troubles, checks);
- who had the earbuds' sound over time: changes, any time two devices had it at once, and links
  left up without the sound (a device holding them for nothing);
- each device's clock against the collector's.

    python3 tools/rig/report.py [runs/<run> | <run name> | latest]
"""
import json
import os
import re
import statistics
import sys
from collections import Counter, defaultdict

HERE = os.path.dirname(os.path.abspath(__file__))
RUNS = os.path.join(HERE, "runs")


def has_them(seen):
    out = seen.get("out") or ""
    return out.startswith("earbuds") or "airpods" in out.lower()


def handoff_text(event):
    """The hand-off part of a log line, or None: a Mac's or PC's handoff.log, or a phone's PhoneHandoff tag."""
    text = event.get("text") or ""
    if event.get("file") == "handoff.log":
        return re.sub(r"^\d\d-\d\d \d\d:\d\d:\d\d\.\d+ ", "", text)
    if event.get("file") == "logcat" and text.startswith(("PhoneHandoff:", "HandoffHealth:")):
        return text.split(":", 1)[1].strip()
    return None


def seconds(ms):
    return f"{ms / 1000:.1f} s"


def main():
    which = sys.argv[1] if len(sys.argv) > 1 else "latest"
    if which == "latest":
        folder = os.path.join(RUNS, sorted(os.listdir(RUNS))[-1])
    elif os.path.isdir(which):
        folder = which
    else:
        folder = os.path.join(RUNS, which)
    events = []
    with open(os.path.join(folder, "events.jsonl")) as f:
        for line in f:
            try:
                events.append(json.loads(line))
            except ValueError:
                pass
    events.sort(key=lambda e: e.get("rx", 0))
    if not events:
        sys.exit("no events")
    start, end = events[0]["rx"], events[-1]["rx"]
    out = [f"# Run {os.path.basename(folder)}", "", f"{len(events)} events over {seconds(end - start)}.", ""]

    # Who the earbuds themselves say has them: their broadcast names their host by the end of an
    # address, which any watcher that reads it (the PC's) reports as "holder". runs/tails.json maps
    # those ends to devices, kept out of git; the two Macs can only be told apart this way, and it
    # isn't fooled by a device that keeps a stale link or output after they've left.
    try:
        with open(os.path.join(RUNS, "tails.json")) as f:
            tails = json.load(f)
    except (OSError, ValueError):
        tails = {}
    said_by_them, last = [], None
    for e in events:
        if e.get("src") == "air" and "holder" in e:
            now = (e.get("holder"), e.get("host"))
            if now != last:
                said_by_them.append((e["rx"], now))
                last = now

    def earbuds_moved(dev, since, until):
        """When, after [since], the earbuds' broadcast first named [dev] their host (seconds), or None."""
        for rx, (holder, _) in said_by_them:
            if since <= rx <= until and tails.get(holder or "") == dev:
                return (rx - since) / 1000
        return None

    def asked_at(dev, before):
        """When the step's sound (tone, play or call) was asked of [dev], the last time before [before]."""
        at = None
        for e in events:
            if e["rx"] > before:
                break
            if e.get("src") == "cmd" and e.get("dev") == dev and e.get("do") in ("tone", "play", "call"):
                at = e["rx"]
        return at

    # The steps drive.py checked.
    steps = [e for e in events if e.get("src") == "mark" and e.get("result")]
    scenario = [e.get("text") for e in events if e.get("src") == "mark" and e.get("scenario")]
    if scenario:
        out += [f"Scenario: {scenario[0]}", ""]
    if steps:
        counts = Counter(e["result"] for e in steps)
        out += ["## Steps", "", f"{counts['pass']} passed, {counts['slow']} slow, {counts['fail']} failed.",
                "\"Earbuds said\" is when their own broadcast first named that device their host, counted from asking.", "",
                "| at | result | step | earbuds said |", "|---|---|---|---|"]
        for e in steps:
            said = ""
            if e.get("to") and said_by_them:
                since = asked_at(e["to"], e["rx"])
                moved = earbuds_moved(e["to"], since, e["rx"] + 5000) if since else None
                said = "—" if since is None else f"{moved:.1f} s" if moved is not None else "never"
            out.append(f"| +{seconds(e['rx'] - start)} | {e['result']} | {e.get('text', '').replace('|', '/')} | {said} |")
        out.append("")
        took = defaultdict(list)
        for e in steps:
            if e.get("took") is not None:
                took[e["to"]].append(e["took"])
        if took:
            out += ["## How long takes took (from asking to the earbuds being its output, seen by the rig)", "",
                    "| device | takes | median | slowest |", "|---|---|---|---|"]
            for dev, times in sorted(took.items()):
                out.append(f"| {dev} | {len(times)} | {statistics.median(times):.1f} s | {max(times):.1f} s |")
            failed = Counter(e["to"] for e in steps if e["result"] == "fail" and e.get("to"))
            if failed:
                out.append("")
                out.append("Never got them: " + ", ".join(f"{d} ×{n}" for d, n in failed.items()))
            out.append("")

    # What each device's hand-off said it did.
    said = defaultdict(Counter)
    ended = defaultdict(list)
    troubles = defaultdict(list)
    for e in events:
        text = handoff_text(e)
        if not text:
            continue
        dev = e.get("dev", "?")
        if text.startswith("taking them:"):
            said[dev]["take: " + text.split(":", 1)[1].split(";")[0].split(",")[0].strip()] += 1
        elif text.startswith("take ended:"):
            outcome = text.split(":", 1)[1].strip()
            ok = outcome.startswith("Connected")
            said[dev]["take ended: " + ("connected" if ok else "didn't connect")] += 1
            if not ok:
                ended[dev].append(f"+{seconds(e['rx'] - start)} {outcome[:160]}")
            match = re.search(r"\(([\d.]+) s\)", outcome)
            if ok and match:
                said[dev]["_durations"] += 0
                ended[dev + "#ok"].append(float(match.group(1)))
        elif text.startswith("telling the person"):
            said[dev]["told the person"] += 1
            troubles[dev].append(f"+{seconds(e['rx'] - start)} {text[:160]}")
        elif text.startswith("check:"):
            said[dev]["check: " + " ".join(re.sub(r"\(.*", "", text[6:]).split(";")[0].split()[:7])] += 1
        else:
            said[dev][" ".join(text.split(";")[0].split()[:5])] += 1
    if said:
        out += ["## What each device's hand-off did", ""]
        for dev in sorted(said):
            durations = ended.get(dev + "#ok") or []
            extra = f" (connected takes: median {statistics.median(durations):.1f} s, slowest {max(durations):.1f} s)" if durations else ""
            out.append(f"**{dev}**{extra}")
            for what, n in sorted(said[dev].items(), key=lambda kv: -kv[1]):
                if not what.startswith("_"):
                    out.append(f"- {what}: {n}")
            for line in ended.get(dev, []):
                out.append(f"  - didn't connect: {line}")
            for line in troubles.get(dev, []):
                out.append(f"  - {line}")
            out.append("")

    # Who had the earbuds' sound, over time (each device's state as its watcher said, in the collector's order).
    seen = defaultdict(dict)
    have, since, changes = set(), start, []
    two_at_once, linked_idle = 0, defaultdict(int)
    last_rx = start
    for e in events:
        if e.get("src") != "state":
            continue
        dt = e["rx"] - last_rx
        if len(have) > 1 and not have <= {"mbp", "mbp2"}:  # two Macs at once is Apple's own multipoint
            two_at_once += dt
        for dev, s in seen.items():
            if s.get("bt") == "connected" and not has_them(s):
                linked_idle[dev] += dt
        last_rx = e["rx"]
        dev = e["dev"]
        seen[dev].update({k: v for k, v in e.items() if k not in ("t", "rx", "dev", "src")})
        now = {d for d, s in seen.items() if has_them(s)}
        if now != have:
            changes.append((e["rx"], sorted(now)))
            have = now
    out += ["## Who had the earbuds' sound", ""]
    out.append(f"{len(changes)} changes; two devices at once (not counting the two Macs together) for {seconds(two_at_once)} in all.")
    if linked_idle:
        out.append("Linked without being the output (a link held for nothing, or on its way): "
                   + ", ".join(f"{d} {seconds(ms)}" for d, ms in sorted(linked_idle.items()) if ms > 0))
    out.append("")
    for rx, now in changes[:200]:
        out.append(f"- +{seconds(rx - start)}: {', '.join(now) or 'nobody'}")
    out.append("")

    if said_by_them:
        out += ["## Who the earbuds said had them (their own broadcast)", ""]
        out.append("Host byte: 00 nobody, 04/08/0c idle, odd = playing, 06/07/0a = on a call.")
        out.append("")
        for rx, (holder, host) in said_by_them[:300]:
            name = tails.get(holder or "", holder or "nobody")
            out.append(f"- +{seconds(rx - start)}: {name} (host {host})")
        unknown = sorted({h for _, (h, _) in said_by_them if h and h not in tails})
        if unknown:
            out.append("")
            out.append("Ends not in runs/tails.json yet: " + ", ".join(unknown))
        out.append("")

    # Each device's clock against the collector's (rx - t, which includes the trip).
    skew = defaultdict(list)
    for e in events:
        if e.get("dev") and e.get("t") and e.get("src") in ("state", "log", "do"):
            skew[e["dev"]].append(e["rx"] - e["t"])
    if skew:
        out += ["## Clocks (collector minus device, median)", ""]
        out.append(", ".join(f"{d} {statistics.median(v) / 1000:+.2f} s" for d, v in sorted(skew.items())))
        out.append("")

    notes = [e for e in events if e.get("src") == "mark" and e.get("dev") == "person" and e.get("text")]
    if notes:
        out += ["## Notes from the person", ""] + [f"- +{seconds(e['rx'] - start)} {e['text']}" for e in notes] + [""]

    report = "\n".join(out)
    with open(os.path.join(folder, "report.md"), "w") as f:
        f.write(report)
    print(report)


if __name__ == "__main__":
    main()
