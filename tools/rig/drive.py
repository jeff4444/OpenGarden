#!/usr/bin/env python3
# OpenGarden: one garden for your Android phones, Macs and earbuds.
# Copyright (C) 2026 OpenGarden contributors. GPL-3.0-or-later (see LICENSE).
"""
The earbuds test rig's driver: runs a scenario across the devices, through the collector
(collector.py), and checks after each step that the earbuds went where hand-off's rules say.

    RIG_TOKEN=... python3 tools/rig/drive.py ring [--only 6a,mbp2,pc] [--repeat 2] [--wait 7200]
    RIG_TOKEN=... python3 tools/rig/drive.py ring,pc,chimes      (one after another, in one run)
    python3 tools/rig/drive.py --list

What a device can be asked (each watcher does it): "tone" (a soft note, each device its own, so
whoever wears the earbuds hears which device has them), "stop", "call" (a made-up call: the 6a
and the PC), "touch" (the PC counts as in use) and "wake" (a phone's screen on). The Pixel 10 Pro
runs the release app, which has no test tone: there "tone" is the play key (its own player) and
"stop" the pause key. A Mac can't be touched from here: steps that need a person say so on the
live page (GET /live#k=<token>), with a Done button, and wait for it.

Each step's result goes into the run as a mark (src "mark", "result": pass|slow|fail), and
report.py reads the run afterwards. Run one scenario at a time, with the earbuds in someone's ears.
"""
import argparse
import json
import os
import sys
import time
import urllib.request

NOTE = {"6a": 523, "p10": 659, "mbp2": 784, "mbp": 880, "pc": 1047}
NAME = {"6a": "the Pixel 6a", "p10": "the Pixel 10 Pro", "mbp2": "MacBook Pro (2)", "mbp": "the other MacBook Pro", "pc": "the PC"}
PHONES = {"6a", "p10"}
# AirPods keep links to every Apple device on the person's account, and each such Mac lists them as
# its output: two Macs "having" them at once is normal, and macOS moves the sound between them.
MACS = {"mbp", "mbp2"}
# How fast a take should be, counted from the note starting: the note isn't touched, so it must
# last 1.5 s first (rung 2), then the take (measured when hand-off worked: a Mac 1.3 s, a phone
# 2.1 s; the PC's own goal 6 s), and the watchers see it up to a second late.
QUICK = {"6a": 4.5, "p10": 4.5, "mbp2": 4.5, "mbp": 4.5, "pc": 8.0}
GIVE_UP = 45.0  # a PC take lands 30–40 s after it starts (AMD offload), and core waits 42 s
SETTLE = 12.0  # between the parts of a run
PC_GIVE_UP = 62.0  # once the earbuds go to the PC late, core waits up to 60 s from the take's start


def give_up(dev):
    """How long [dev] gets to take them: a PC's take can run a minute when the earbuds come late."""
    return max(GIVE_UP, PC_GIVE_UP) if dev == "pc" else GIVE_UP

args = None
results = []


def call(path, body=None, method=None):
    request = urllib.request.Request(args.url + path, method=method or ("POST" if body is not None else "GET"),
                                     data=None if body is None else json.dumps(body).encode(),
                                     headers={"X-Rig": args.token, "Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=10) as answer:
        return json.loads(answer.read() or b"null")


def state():
    return call("/state")


def holders(s=None):
    s = s or state()
    return {d for d, v in s["devices"].items() if v.get("has")}


def got(dev, now):
    """[dev] has them: alone, or (a Mac) beside the other Mac."""
    return dev in now and (now <= MACS if dev in MACS else now == {dev})


def others_than(dev, now):
    return now - {dev} - (MACS if dev in MACS else set())


def fresh_devices():
    s = state()
    return [d for d in NOTE if d in s["devices"] and s["now"] - s["devices"][d].get("heard", 0) < 45_000]


def say(text):
    print(time.strftime("%H:%M:%S"), text, flush=True)


def mark(text, **extra):
    call("/mark", {"src": "mark", "dev": "driver", "t": int(time.time() * 1000), "text": text, **extra})


def ask(dev, what, **more):
    call("/cmd", {"dev": dev, "do": what, **more})


# When each device's last take failed: core holds off its next take for a sound for a minute after
# (RETRY_AFTER; the person can still ask), so the next step waits that out rather than fail for it
# too (the rig, 2 Dec 12:55: one failed PC take made the next PC step fail as well).
failed_at = {}
RETRY_AFTER = 60.0


def play(dev, secs=30):
    wait = failed_at.get(dev, -1e9) + RETRY_AFTER - time.time()
    if wait > 0:
        say(f"waiting {wait:.0f} s first: {NAME[dev]}'s last take failed, and core holds off the next for a minute")
        time.sleep(wait)
    if dev == "p10":
        ask(dev, "play")
    else:
        ask(dev, "tone", hz=NOTE[dev], secs=secs)


def stop(dev):
    ask(dev, "pause" if dev == "p10" else "stop")


class NobodyThere(Exception):
    pass


def person(text, step, wait=900):
    """Asks the person to do something, on the live page, and waits for Done; without it the run stops."""
    say(f"PERSON: {text}")
    call("/prompt", {"text": text, "step": step})
    end = time.time() + wait
    while time.time() < end:
        if state()["prompt"].get("done"):
            call("/prompt", {"text": None, "step": None})
            return True
        time.sleep(0.5)
    call("/prompt", {"text": None, "step": None})
    raise NobodyThere(f"nobody pressed Done for: {text}")


def result(step, outcome, detail, **extra):
    results.append((step, outcome, detail))
    say(f"{outcome.upper():4} {step}: {detail}")
    mark(f"{step}: {detail}", result=outcome, step=step, **extra)


def until_has(dev, since, step):
    """Waits for the earbuds to be [dev]'s output and nobody else's; says how long it took, and who else had them meanwhile."""
    others, seen_at = set(), None
    while time.time() - since < give_up(dev):
        now = holders()
        others |= others_than(dev, now)
        if got(dev, now):
            seen_at = seen_at or time.time()
            if time.time() - seen_at >= 1.0:
                took = seen_at - since
                outcome = "pass" if took <= QUICK[dev] else "slow"
                result(step, outcome, f"{NAME[dev]} had them after {took:.1f} s" + (f" (meanwhile also {', '.join(sorted(others))})" if others else ""),
                       took=round(took, 2), to=dev, others=sorted(others))
                return True
        else:
            seen_at = None
        time.sleep(0.25)
    failed_at[dev] = time.time()
    result(step, "fail", f"{NAME[dev]} didn't get them in {give_up(dev):.0f} s; with: {', '.join(sorted(holders())) or 'nobody'}"
           + (f"; also seen with {', '.join(sorted(others))}" if others else ""), to=dev, others=sorted(others))
    return False


def stays(dev, seconds, step):
    """Checks the earbuds stay with [dev] (or with whoever has them, if None) for [seconds]."""
    start, first = time.time(), holders()
    keep = {dev} if dev else first
    moved = []
    while time.time() - start < seconds:
        now = holders()
        fine = got(dev, now) if dev else (now == keep or (now and now <= MACS and keep <= MACS))
        if not fine and (not moved or moved[-1][1] != now):
            moved.append((round(time.time() - start, 1), now))
        time.sleep(0.25)
    if moved:
        result(step, "fail", f"moved: " + "; ".join(f"{t} s: {', '.join(sorted(h)) or 'nobody'}" for t, h in moved), moved=[[t, sorted(h)] for t, h in moved])
    else:
        result(step, "pass", f"stayed with {', '.join(sorted(keep)) or 'nobody'} for {seconds} s")
    return not moved


def bring(dev, step):
    """Gets the earbuds to [dev] the usual way (it plays), then lets it go quiet."""
    if got(dev, holders()):
        return True
    play(dev)
    ok = until_has(dev, time.time(), step)
    stop(dev)
    time.sleep(6)  # quiet long enough that it says IDLE, and the earbuds' broadcast stops saying it plays
    return ok


worn = False


def wear():
    """Once a run: the person puts the earbuds in (the first time, they may take a while to come)."""
    global worn
    if args.worn:
        worn = True
    if not worn:
        person("Put both AirPods in your ears, stop anything playing on every device, and keep this page open on any device. "
               "Then press Done and leave the devices alone: the rig plays a soft note on each in turn.", "wear", wait=args.wait)
        worn = True


# The scenarios. Each takes the devices it may use.

def ring(devs):
    """Every device takes the earbuds from every other, idle to playing: all ordered pairs, once each."""
    wear()
    # Not Mac to Mac: both Macs list the earbuds as their output at once (Apple's own links), so
    # the rig can't tell which of them has the sound; the macs scenario covers that by ear.
    edges = {a: [b for b in devs if b != a and not {a, b} <= MACS] for a in devs}
    circuit, stack = [], [devs[0]]
    while stack:  # Hierholzer: a walk that uses every ordered pair once
        if edges[stack[-1]]:
            stack.append(edges[stack[-1]].pop(0))
        else:
            circuit.append(stack.pop())
    circuit.reverse()
    bring(circuit[0], f"start with {circuit[0]}")
    for a, b in zip(circuit, circuit[1:]):
        play(b)
        until_has(b, time.time(), f"{a}→{b}")
        time.sleep(2)
        stop(b)
        time.sleep(6)


def pc(devs):
    """The PC against each phone and Mac, both ways, three times: what's been failing most."""
    if "pc" not in devs:
        return say("needs the PC")
    wear()
    others = [d for d in devs if d != "pc"]
    for round_ in range(3):
        for other in others:
            bring(other, f"round {round_ + 1}: start on {other}")
            for a, b in ((other, "pc"), ("pc", other)):
                play(b)
                until_has(b, time.time(), f"round {round_ + 1}: {a}→{b}")
                time.sleep(2)
                stop(b)
                time.sleep(6)


def pctakes(devs):
    """The PC's take alone, for trying its settings: from the quiet 6a, the PC plays and should take
    them; four times, 95 s apart (a failed take lasts up to 25 s and holds off the next for 60 s after it ends;
    with --give-up for longer takes, that much more apart)."""
    if "pc" not in devs or "6a" not in devs:
        return say("needs the PC and the 6a")
    wear()
    apart = GIVE_UP + 70  # 95 s at the usual 25 s
    last = -1e9
    for n in range(4):
        if args.quiet is None:
            time.sleep(max(0.0, last + apart - 14 - time.time()))  # bringing them to the 6a takes about 14 s
            bring("6a", f"take {n + 1}: start on 6a")
            time.sleep(max(0.0, last + apart - time.time()))
        else:
            # --quiet: the PC plays that long after the 6a took them (a failed take still holds off the
            # next for 60 s after it ends), to tell "since the link" from "since the PC lost them".
            free_at = last + GIVE_UP + 65
            time.sleep(max(0.0, free_at - args.quiet - 12 - time.time()))
            bring("6a", f"take {n + 1}: start on 6a, {args.quiet:.0f} s before the PC plays")
            had = time.time() - 6  # bring() waits 6 s after the 6a has them
            time.sleep(max(0.0, max(had + args.quiet, free_at) - time.time()))
        last = time.time()
        play("pc", secs=GIVE_UP + 10)
        until_has("pc", last, f"take {n + 1}: 6a→pc")
        time.sleep(2)
        stop("pc")
        time.sleep(6)


def chimes(devs):
    """A short sound anywhere else never moves them (rung 3)."""
    wear()
    for holder in devs:
        if holder == "p10":
            continue
        bring(holder, f"chimes: start on {holder}")
        for other in devs:
            if other in (holder, "p10"):
                continue
            # A phone's own screen is always on here, so a media tone there counts as the person
            # playing something (rightly): a notification's chime is what this is about.
            ask(other, "chime" if other in PHONES else "tone", hz=NOTE[other], secs=1)
            stays(holder, 8, f"a 1 s sound on {other} while {holder} has them")
            if other in PHONES:
                # A feed's autoplay video while the person scrolls: media its app mutes after a moment
                # (Reddit took them on the 10 Pro, 2 Dec). "using" stands in for the unlocked screen.
                ask(other, "using", secs=15)
                ask(other, "muted", hz=NOTE[other], secs=10)
                stays(holder, 12, f"a muted video on {other} while {holder} has them")


def newest(devs):
    """Newest play wins over a playing device when the person is using it; the overrule holds for two minutes."""
    if not {"6a", "pc"} <= set(devs):
        return say("needs the 6a and the PC")
    wear()
    bring("6a", "start on the 6a")
    play("6a", secs=240)
    time.sleep(4)
    ask("pc", "touch")
    play("pc", secs=60)
    until_has("pc", time.time(), "PC (in use) takes them from the playing 6a")
    time.sleep(3)
    s = state()["devices"].get("6a", {})
    result("6a paused when they left", "pass" if not s.get("playing") else "fail", f"6a playing: {s.get('playing')}")
    # The person goes straight back to the phone: the PC was wrong to take them, and must hold off.
    # "using" stands in for the unlocked screen (the lab 6a stays locked): without it the phone's
    # play isn't the person's, and only took them once the PC's sound ended (the rig, 2 Dec 13:29).
    # Briefly, so the phone isn't still "in use" when the PC tries again.
    ask("6a", "wake")
    ask("6a", "using", secs=6)
    play("6a", secs=240)
    until_has("6a", time.time(), "the 6a takes them straight back")
    time.sleep(5)
    ask("pc", "touch")
    play("pc", secs=20)
    stays("6a", 15, "overruled: the PC doesn't take them again for two minutes")
    stop("pc")
    stop("6a")


def calls(devs):
    """A call takes them; nothing takes them from a call."""
    if not {"6a", "pc"} <= set(devs):
        return say("needs the 6a and the PC")
    wear()
    bring("6a", "start on the 6a")
    play("6a", secs=120)
    time.sleep(4)
    # Long enough to outlast the PC's take (up to a minute) and the checks after it (the rig, 2 Dec
    # 15:22: a 45 s call ended during "media on the 6a doesn't take them", and the 6a rightly took them).
    ask("pc", "call", hz=NOTE["pc"], secs=100)
    until_has("pc", time.time(), "a call on the PC takes them from the playing 6a")
    s = state()["devices"].get("pc", {})
    result("the PC's call uses their mic", "pass" if "airpods" in str(s.get("inc", "")).lower() else "fail", f"communications mic: {s.get('inc')}, mic: {s.get('in')}")
    ask("6a", "wake")
    play("6a", secs=30)
    stays("pc", 15, "media on the 6a doesn't take them from the PC's call")
    stop("6a")
    stop("pc")
    time.sleep(8)
    s = state()["devices"].get("pc", {})
    result("the PC's mic is back after the call", "pass" if "airpods" not in str(s.get("inc", "")).lower() else "fail", f"communications mic: {s.get('inc')}")
    ask("6a", "call", hz=NOTE["6a"], secs=30)
    until_has("6a", time.time(), "a call on the 6a takes them from the PC")
    # The phone's state comes every few seconds, and Android connects their hands-free profile 6 to 8 s
    # after their stereo one: wait for the call on hands-free, not just the call (the rig, 2 Dec: judged
    # 1 s into the call at 13:31, and at 14:55:06 two seconds before hands-free connected).
    s, waited, on_earbuds = {}, time.time(), False
    while time.time() - waited < 15:
        s = state()["devices"].get("6a", {})
        on_earbuds = str(s.get("call")).lower() == "true" and (s.get("out") == "earbuds (hands-free)" or str(s.get("in", "")).lower() == "bt_sco")
        if on_earbuds:
            break
        time.sleep(1)
    result("the 6a's call is on hands-free", "pass" if on_earbuds else "fail",
           f"6a call {s.get('call')}, out: {s.get('out')}, mic: {s.get('in')}, hfp: {s.get('hfp')}, after {time.time() - waited:.1f} s")
    stop("6a")


def free(devs):
    """Worn and nobody has them: exactly one device connects them, the one the rules pick (rung 5)."""
    for playing in [None] + [d for d in ("pc", "6a") if d in devs]:
        person("Put both AirPods in the case and close the lid.", f"case-{playing}")
        time.sleep(10)
        if playing:
            play(playing, secs=90)
        person("Open the case and put both AirPods in your ears." + (f" ({NAME[playing]} is playing.)" if playing else ""), f"out-{playing}")
        start = time.time()
        if playing:
            until_has(playing, start, f"free AirPods go to {playing}, which is playing")
        else:
            got = None
            while time.time() - start < GIVE_UP and not got:
                now = holders()
                got = next(iter(now)) if len(now) == 1 else None
                time.sleep(0.25)
            result("free AirPods, nothing playing: one device connects them", "pass" if got else "fail",
                   f"{got} after {time.time() - start:.1f} s" if got else f"nobody in {GIVE_UP:.0f} s")
        stays(None, 30, "and they stay there")
        if playing:
            stop(playing)


def soak(devs, minutes=10):
    """The PC plays for ten minutes with nobody touching anything: they must not move, nothing false said."""
    if "pc" not in devs:
        return say("needs the PC")
    wear()
    bring("pc", "start on the PC")
    play("pc", secs=minutes * 60)
    stays("pc", minutes * 60, f"{minutes} minutes of the PC playing")
    stop("pc")


def sendaway(devs):
    """'Send them away' mid-song on the PC drops both their stereo and hands-free there."""
    if "pc" not in devs:
        return say("needs the PC")
    wear()
    bring("pc", "start on the PC")
    play("pc", secs=120)
    time.sleep(4)
    person("On the PC: OpenGarden's tray panel, under the AirPods, Let them go.", "sendaway")
    start = time.time()
    # The PC puts its own output back at once and drops their link about 1.5 s later (its b6d2d75), so
    # wait for both: on 2 Dec at 17:26:58 this judged the instant Done came, with the link still up, and
    # called a send-away that worked (link down 1.5 s later, hands-free 1.8 s) a failure.
    while time.time() - start < 15 and ("pc" in holders() or state()["devices"].get("pc", {}).get("bt") == "connected"):
        time.sleep(0.25)
    s = state()["devices"].get("pc", {})
    result("send away from the PC mid-song", "pass" if "pc" not in holders() and s.get("bt") != "connected" else "fail",
           f"after {time.time() - start:.1f} s: PC link {s.get('bt')}, stereo {s.get('a2dp')}, hands-free {s.get('hfp')}, output {s.get('out')}")
    stop("pc")


def quickreturn(devs):
    """The PC gets them back straight after a phone or Mac took them, on the link Windows keeps for a
    while (the PC's 7d4aaae: a one-shot connect at once on a leftover link); three times each."""
    if "pc" not in devs:
        return say("needs the PC")
    wear()
    for n in range(3):
        for other in [d for d in ("mbp2", "6a") if d in devs]:
            bring("pc", f"quick return {n + 1}: start on the PC")
            play(other)
            until_has(other, time.time(), f"quick return {n + 1}: pc→{other}")
            time.sleep(2)
            stop(other)
            play("pc", secs=60)
            until_has("pc", time.time(), f"quick return {n + 1}: {other}→pc straight back")
            time.sleep(2)
            stop("pc")
            time.sleep(6)


TAG = {"pc": "f2a706", "6a": "3ca723", "mbp2": "0cc519", "mbp": "256e84", "p10": "d68f93"}


def until_named(dev, since, step):
    """Waits for the earbuds' own broadcast to name [dev] as their device (both Macs can list them
    as their output at once, so a Mac's output alone doesn't say which Mac they play from)."""
    while time.time() - since < GIVE_UP:
        heard = {d: v.get("holder") for d, v in state()["devices"].items() if v.get("holder")}
        if heard and all(tag == TAG[dev] for tag in heard.values()):
            took = time.time() - since
            result(step, "pass" if took <= QUICK[dev] else "slow", f"their broadcast named {NAME[dev]} after {took:.1f} s", took=round(took, 2), to=dev)
            return True
        time.sleep(0.25)
    failed_at[dev] = time.time()
    heard = {d: v.get("holder") for d, v in state()["devices"].items() if v.get("holder")}
    result(step, "fail", f"their broadcast didn't name {NAME[dev]} in {GIVE_UP:.0f} s; it names {sorted(set(heard.values())) or 'nobody'}", to=dev)
    return False


def macs(devs):
    """Between two Macs, both ways: from an idle Mac, the Mac that plays takes them (core 125e197;
    macOS doesn't). Judged by the earbuds' broadcast, which names the one Mac they play from."""
    if not {"mbp", "mbp2"} <= set(devs):
        return say("needs both Macs")
    wear()
    bring("mbp2", "start on MacBook Pro (2)")
    for round_ in range(3):
        for a, b in (("mbp2", "mbp"), ("mbp", "mbp2")):
            play(b)
            until_named(b, time.time(), f"round {round_ + 1}: {a}→{b}")
            time.sleep(2)
            stop(b)
            time.sleep(6)


SCENARIOS = {f.__name__: f for f in (ring, pc, pctakes, chimes, newest, calls, free, soak, sendaway, macs, quickreturn)}


def main():
    global args, GIVE_UP
    parser = argparse.ArgumentParser()
    parser.add_argument("scenario", nargs="?")
    parser.add_argument("--list", action="store_true")
    parser.add_argument("--only", help="devices to use, comma-separated (default: every device the collector hears)")
    parser.add_argument("--repeat", type=int, default=1)
    parser.add_argument("--worn", action="store_true", help="the person already has them in and said so: don't ask first")
    parser.add_argument("--wait", type=int, default=900, help="how long to wait for the person to start, in seconds")
    parser.add_argument("--give-up", type=float, default=GIVE_UP, help="how long a device gets to take them, in seconds")
    parser.add_argument("--quiet", type=float, help="pctakes: seconds from the 6a having them to the PC playing (default: about 11)")
    parser.add_argument("--url", default=os.environ.get("RIG_URL", "http://127.0.0.1:8787"))
    parser.add_argument("--token", default=os.environ.get("RIG_TOKEN"))
    args = parser.parse_args()
    GIVE_UP = args.give_up
    if args.list or not args.scenario:
        for name, f in SCENARIOS.items():
            print(f"{name:9} {f.__doc__.strip()}")
        return
    chosen = args.scenario.split(",")
    unknown = [c for c in chosen if c not in SCENARIOS]
    if unknown:
        sys.exit(f"no scenario {', '.join(unknown)} (see --list)")
    run = call("/run", {"name": args.scenario})["run"]
    say(f"run {run}")
    devs = []
    try:
        # The devices are the ones on the rig when the person is ready, not when this started.
        if any(n != "free" for n in chosen):
            wear()
        devs = args.only.split(",") if args.only else fresh_devices()
        say(f"devices: {', '.join(devs)}")
        mark(f"scenario {args.scenario} on {', '.join(devs)}", scenario=args.scenario, devices=devs)
        for _ in range(args.repeat):
            for n, name in enumerate(chosen):
                if n:
                    # Let the last part settle first: a sound it stopped may still be taking them, a phone
                    # may still be connecting their hands-free (the rig, 2 Dec 14:54: a 20 s tone from
                    # "newest" took them as "calls" began; at 14:55 "pc" began while the 6a, just off its
                    # call, was still connecting hands-free, and the PC's take never got them).
                    time.sleep(SETTLE)
                mark(f"scenario {name}", part=name)
                SCENARIOS[name](devs)
    except NobodyThere as e:
        say(str(e))
        mark(str(e), stopped=True)
    finally:
        for d in devs:
            stop(d)
        call("/prompt", {"text": None, "step": None})
        counts = {o: sum(1 for r in results if r[1] == o) for o in ("pass", "slow", "fail")}
        mark(f"scenario {args.scenario} ended: {counts}", summary=counts)
        say(f"done: {counts}")


if __name__ == "__main__":
    main()
