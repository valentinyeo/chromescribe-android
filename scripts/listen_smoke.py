#!/usr/bin/env python3
"""Drive Listen on a running Android emulator against a local fake dashboard.

Needs adb, ffmpeg and a debug APK built with cs.base=http://10.0.2.2:8765.
"""
import json
import re
import subprocess
import sys
import tempfile
import threading
import time
import xml.etree.ElementTree as ET
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

PORT = 8765
PACKAGE = "org.crolab.chromescribe"
APK = "app/build/outputs/apk/debug/app-debug.apk"
OUT = Path("smoke-artifacts")
PAUSED, PLAYING = 2, 3

ITEMS = [
    (101, "Alpha summary", False, 60),
    (102, "Short clip", True, None),
    (103, "Bravo without summary", False, None),
    (104, "Charlie summary", False, 120),
    (105, "Delta summary", False, 30),
    (106, "Echo summary", False, 30),
]
REQUESTS = []
AUDIO = {}


class FakeDashboard(BaseHTTPRequestHandler):
    def do_GET(self):
        speak = re.fullmatch(r"/api/speak/(\d+)", self.path)
        if self.path == "/api/transcripts?limit=60":
            rows = [
                {"id": i, "title": t, "channel": "Smoke channel", "is_short": short,
                 "created_at": f"2026-01-{30 - n:02d}T10:00:00Z", "duration_formatted": "1:00"}
                for n, (i, t, short, _) in enumerate(ITEMS)
            ]
            self.reply(200, "application/json", json.dumps(
                {"success": True, "data": rows, "total": len(rows), "shorts": 1}).encode())
        elif speak and int(speak[1]) in AUDIO:
            self.reply(200, "audio/mpeg", AUDIO[int(speak[1])])
        elif speak:
            self.reply(422, "application/json", b'{"success":false,"error":"no summary"}')
        elif re.fullmatch(r"/api/transcript/\d+/content", self.path):
            self.reply(200, "text/markdown", b"# Smoke\n\nBody.\n")
        elif self.path == "/":
            self.reply(200, "text/html", b"<html><body>Fake dashboard</body></html>")
        else:
            self.reply(404, "application/json", b'{"success":false}')

    def reply(self, code, content_type, body):
        REQUESTS.append((round(time.time(), 1), self.path, code))
        self.send_response(code)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass


def adb(*args, check=True):
    done = subprocess.run(["adb", *args], capture_output=True, timeout=180)
    if check and done.returncode != 0:
        raise RuntimeError(f"adb {' '.join(args)}: {done.stderr.decode(errors='replace')}")
    return done.stdout


def shell(command, check=True):
    return adb("shell", command, check=check).decode(errors="replace")


def screenshot(name):
    (OUT / f"{name}.png").write_bytes(adb("exec-out", "screencap", "-p"))


def nodes():
    for _ in range(5):
        shell("rm -f /sdcard/ui.xml; uiautomator dump /sdcard/ui.xml", check=False)
        raw = adb("exec-out", "cat", "/sdcard/ui.xml", check=False)
        if raw.startswith(b"<?xml"):
            (OUT / "ui.xml").write_bytes(raw)
            found = list(ET.fromstring(raw).iter("node"))
            if any("isn't responding" in n.get("text", "") for n in found):
                tap_node(next(n for n in found if n.get("text") == "Wait"))
                continue
            return found
        time.sleep(1)
    raise AssertionError("uiautomator could not read the screen")


def labels():
    return {value for n in nodes() for value in (n.get("text"), n.get("content-desc")) if value}


def tap_node(node):
    tap_bounds(node.get("bounds"))


def tap_bounds(bounds):
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", bounds))
    shell(f"input tap {(x1 + x2) // 2} {(y1 + y2) // 2}")


def wait(what, probe, timeout=40):
    end = time.time() + timeout
    seen = None
    while time.time() < end:
        seen = probe()
        if seen:
            return seen
        time.sleep(1)
    raise AssertionError(f"timed out waiting for {what}; media={media()} requests={REQUESTS}")


def bounds_of(label, timeout=40):
    def find():
        return next((n.get("bounds") for n in nodes() if label in (n.get("text"), n.get("content-desc"))), None)
    return wait(f"'{label}' on screen", find, timeout)


def tap(label, timeout=40):
    tap_bounds(bounds_of(label, timeout))


def media():
    dump = shell("dumpsys media_session")
    (OUT / "media_session.txt").write_text(dump, encoding="utf-8")
    marker = f"package={PACKAGE}"
    if marker not in dump:
        return None
    block = dump.split(marker, 1)[1].split("package=", 1)[0]
    state = re.search(r"state=PlaybackState \{state=(?:[A-Z_]+\()?(\d+)", block)
    title = re.search(r"description=([^,\n]*)", block)
    return (int(state[1]) if state else None, title[1] if title else None)


def wait_media(state, title, timeout=40):
    wait(f"media {state} {title}", lambda: media() == (state, title), timeout)


def spoken():
    return [int(path.rsplit("/", 1)[1]) for _, path, _ in REQUESTS if path.startswith("/api/speak/")]


def awake():
    return "mWakefulness=Awake" in shell("dumpsys power")


def holds_wake_lock():
    return "'chromescribe:listen'" in shell("dumpsys power")


def key(code):
    shell(f"input keyevent {code}")


def media_button(name):
    # `input keyevent` goes to the focused window, which a dark screen has none of.
    # Headset buttons reach the session through this service instead.
    shell(f"cmd media_session dispatch {name}")


def passed(text):
    print(f"PASS: {text}", flush=True)


def check(condition, text):
    if not condition:
        raise AssertionError(f"{text}; media={media()} requests={REQUESTS}")
    passed(text)


def scenario():
    shell("wm size 1080x2160; wm density 480")
    # A slow emulator freezes its own launcher, whose dialog then swallows taps.
    # check_logcat still fails the run when this app is the one that hangs.
    shell("settings put global hide_error_dialogs 1")
    adb("install", "-r", "-g", APK)
    wait("the emulator network", lambda: "1 received" in shell("ping -c 1 -W 1 10.0.2.2", check=False), 120)
    adb("logcat", "-c")
    shell(f"am start -W -n {PACKAGE}/.MainActivity")
    wait("the main screen", lambda: "Listen" in labels(), 90)

    def website_loaded():
        if any(path == "/" for _, path, _ in REQUESTS):
            return True
        tap("Website")
        time.sleep(4)
        return False

    wait("the WebView to reach the fake server", website_loaded, 90)
    screenshot("01-main")

    def listen_opened():
        if "Delta summary" in labels():
            return True
        if "Website" in labels():
            tap("Listen")
        return False

    wait("the list", listen_opened)
    seen = labels()
    check("Alpha summary" in seen and "Short clip" not in seen, "the list shows the summaries and not the Short")
    time.sleep(3)
    check(spoken() == [], "opening Listen requested no audio")
    screenshot("02-listen-ready")

    tap("Play")
    wait_media(PLAYING, "Alpha summary")
    passed("media_session reports PLAYING for Alpha summary")
    wait("the prefetch past the 422 item", lambda: 104 in spoken())
    time.sleep(3)
    check(spoken() == [101, 103, 104], f"while Alpha plays only current and next were requested: {spoken()}")
    check(holds_wake_lock(), "the wake lock is held while playing")
    services = shell(f"dumpsys activity services {PACKAGE}")
    check("isForeground=true" in services, "ListenService is a foreground service")
    screenshot("03-playing")

    for before, after in (("1x", "1.25x"), ("1.25x", "1.5x"), ("1.5x", "2x"), ("2x", "1x")):
        tap(f"Playback speed {before}")
        wait(f"speed {after}", lambda: f"Playback speed {after}" in labels())
    passed("the speed button cycles 1x, 1.25x, 1.5x, 2x, 1x")

    key(223)
    wait("the screen to turn off", lambda: not awake())
    time.sleep(3)
    check(media() == (PLAYING, "Alpha summary") and not awake(), "still PLAYING with the screen off")
    wait_media(PLAYING, "Charlie summary", 90)
    check(not awake(), "advanced to the next item by itself with the screen off")
    check(any(p == "/api/speak/103" and c == 422 for _, p, c in REQUESTS), "the 422 item was skipped")
    wait("the next prefetch", lambda: 105 in spoken())
    time.sleep(3)
    check(spoken() == [101, 103, 104, 105], f"never more than current+1 requested: {spoken()}")

    media_button("pause")
    wait_media(PAUSED, "Charlie summary")
    wait("the wake lock release", lambda: not holds_wake_lock())
    passed("media key pause works and releases the wake lock")
    media_button("play")
    wait_media(PLAYING, "Charlie summary")
    passed("media key play works")
    media_button("play-pause")
    wait_media(PAUSED, "Charlie summary")
    media_button("play-pause")
    wait_media(PLAYING, "Charlie summary")
    passed("the headset play/pause key toggles")
    media_button("previous")
    wait_media(PLAYING, "Alpha summary")
    media_button("next")
    wait_media(PLAYING, "Charlie summary")
    check(spoken() == [101, 103, 104, 105], "previous and next keys reuse cached audio")

    key(224)
    time.sleep(2)
    screenshot("04-lock-screen")
    shell("wm dismiss-keyguard")
    wait("the screen showing Charlie", lambda: {"Charlie summary", "Playing", "Pause"} <= labels())
    screenshot("05-playing-after-wake")

    shell("cmd statusbar expand-notifications")
    time.sleep(3)
    screenshot("06-notification")
    # The progress wave animates while playing and uiautomator needs a still screen.
    media_button("pause")
    wait_media(PAUSED, "Charlie summary")
    close = bounds_of("Close")
    media_button("play")
    wait_media(PLAYING, "Charlie summary")
    tap_bounds(close)
    wait("the session to end", lambda: media() is None or media()[0] not in (PLAYING, PAUSED))
    wait("the wake lock release", lambda: not holds_wake_lock())
    wait("the foreground service to stop",
         lambda: "isForeground=true" not in shell(f"dumpsys activity services {PACKAGE}"))
    passed("Close on the notification stops playback and the service")
    shell("cmd statusbar collapse")

    wait("the Listen screen", lambda: "Up next" in labels())
    key(4)
    tap("Listen")
    wait("the reloaded list", lambda: "Delta summary" in labels())
    check("Alpha summary" not in labels(), "a summary heard to the end left the queue")
    screenshot("07-reopened-without-heard")

    key(4)
    tap("⋮")
    tap("Sync latest 20")
    wait("the sync result", lambda: "Synced 6 of the latest 6" in labels())
    passed("Sync asks for limit=60 and reports 6 of the latest 6")
    screenshot("08-synced")


def check_logcat():
    log = adb("logcat", "-d").decode(errors="replace")
    crashed = re.search(rf"FATAL EXCEPTION.*\n.*Process: {re.escape(PACKAGE)}\b", log)
    check(not crashed and f"ANR in {PACKAGE}" not in log, "no crash or ANR in logcat")


def main():
    OUT.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory() as tmp:
        for item_id, _, _, seconds in ITEMS:
            if seconds is None:
                continue
            path = Path(tmp) / f"{item_id}.mp3"
            subprocess.run(
                ["ffmpeg", "-v", "error", "-f", "lavfi", "-i", f"sine=frequency=440:duration={seconds}",
                 "-ac", "1", "-b:a", "48k", str(path)],
                check=True,
            )
            AUDIO[item_id] = path.read_bytes()
    server = ThreadingHTTPServer(("127.0.0.1", PORT), FakeDashboard)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    try:
        scenario()
        check_logcat()
    except Exception:
        screenshot("failure")
        raise
    finally:
        (OUT / "logcat.txt").write_bytes(adb("logcat", "-d", check=False))
        (OUT / "requests.log").write_text(
            "".join(f"{t} {code} {path}\n" for t, path, code in REQUESTS), encoding="utf-8")
        server.shutdown()


if __name__ == "__main__":
    sys.exit(main())
