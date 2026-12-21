#!/usr/bin/env python3
"""Tiny adb + uiautomator driver for taking store screenshots of The Chas!."""
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

OUT = os.environ.get("SHOTS", "shots")


def screen():
    """Screen size in px and px per dp, so taps land in the same place on any device."""
    size = subprocess.run(["adb", "shell", "wm", "size"], capture_output=True, text=True).stdout
    dens = subprocess.run(["adb", "shell", "wm", "density"], capture_output=True, text=True).stdout
    w, h = (int(v) for v in re.findall(r"(\d+)x(\d+)", size)[-1])
    d = int(re.findall(r"(\d+)", dens)[-1])
    return w, h, d / 160


def adb(*args, check=True):
    return subprocess.run(["adb", *args], check=check, capture_output=True, text=True).stdout


def nodes():
    for _ in range(5):
        adb("shell", "uiautomator", "dump", "/sdcard/ui.xml", check=False)
        xml = adb("exec-out", "cat", "/sdcard/ui.xml", check=False)
        if xml.strip().startswith("<?xml"):
            break
        time.sleep(1)
    out = []
    for n in ET.fromstring(xml).iter("node"):
        b = [int(v) for v in re.findall(r"\d+", n.get("bounds", "[0,0][0,0]"))]
        out.append({"text": n.get("text", ""), "x": (b[0] + b[2]) // 2, "y": (b[1] + b[3]) // 2, "b": b})
    return out


def find(text, exact=False):
    for n in nodes():
        if (n["text"] == text) if exact else (text in n["text"]):
            return n
    return None


def wait(text, timeout=120, gone=False):
    end = time.time() + timeout
    while time.time() < end:
        present = find(text) is not None
        if present != gone:
            return
        time.sleep(2)
    sys.exit(f"timeout waiting for {'no ' if gone else ''}'{text}'")


def tap(text, exact=False):
    n = find(text, exact)
    if not n:
        sys.exit(f"not found: {text}")
    adb("shell", "input", "tap", str(n["x"]), str(n["y"]))
    time.sleep(1.5)


def tap_near(anchor, text):
    """Tap the node with `text` closest vertically to the node with `anchor` (e.g. a card's Review)."""
    ns = nodes()
    a = next((n for n in ns if n["text"] == anchor), None)
    cands = [n for n in ns if n["text"] == text]
    if not a or not cands:
        sys.exit(f"not found: {text} near {anchor}")
    n = min(cands, key=lambda n: abs(n["y"] - a["y"]))
    adb("shell", "input", "tap", str(n["x"]), str(n["y"]))
    time.sleep(2)


def hold(text, ms=2200):
    n = find(text)
    if not n:
        sys.exit(f"not found: {text}")
    adb("shell", "input", "swipe", str(n["x"]), str(n["y"]), str(n["x"]), str(n["y"]), str(ms))


def scroll_to(text, tries=10, exact=False, below=300, above=1500):
    for _ in range(tries):
        n = find(text, exact)
        if n and below < n["y"] < above:
            return
        adb("shell", "input", "swipe", "18", "1300", "18", "1050", "800")  # page edge: no buttons there
        time.sleep(1.2)
    print("texts on screen:", [n["text"] for n in nodes() if n["text"]])
    sys.exit(f"could not scroll to {text}")


def top():
    for _ in range(4):
        adb("shell", "input", "swipe", "18", "500", "18", "1700", "250")
    time.sleep(1)


def shot(name):
    os.makedirs(OUT, exist_ok=True)
    time.sleep(1.5)
    with open(os.path.join(OUT, f"{name}.png"), "wb") as f:
        f.write(subprocess.run(["adb", "exec-out", "screencap", "-p"], check=True, capture_output=True).stdout)
    print("shot", name)


def back():
    adb("shell", "input", "keyevent", "KEYCODE_BACK")
    time.sleep(1.5)


def home():
    """Go back until the home screen shows (a snackbar can swallow one back press)."""
    for _ in range(4):
        if find("Quick snaps"):
            return
        back()


if __name__ == "__main__":
    # Store screenshot tour
    wait("Scan my phone", 60)
    tap("Scan my phone", exact=True)
    wait("scanned in", 180)
    wait("analyzing", 300, gone=True)
    time.sleep(2)
    shot("1_home")

    scroll_to("WhatsApp", exact=True, below=150, above=520, tries=20)
    shot("2_whatsapp")
    top()

    tap_near("Duplicates", "Review")
    wait("Group 1")
    shot("3_duplicates")
    back()

    tap_near("Probable memes", "Review")
    wait("Sort:")
    tap("All", exact=True)
    wait("selected", 10)
    shot("4_memes")
    back()

    tap_near("Duplicates", "Review")
    wait("Group 1")
    # The hold bar draws its own label, so it isn't in the UI dump: press it where it sits.
    # One capture mid-snap for the dust effect, then the result.
    w, h, dp = screen()
    hx, hy = str(w // 2), str(int(h - 68.6 * dp))   # the hold bar sits about 69 dp above the bottom
    press = subprocess.Popen(["adb", "shell", "input", "swipe", hx, hy, hx, hy, "1100"])
    time.sleep(1.25)
    with open(os.path.join(OUT, "5_snap.png"), "wb") as f:
        f.write(subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True).stdout)
    press.wait()
    wait("turned to dust", 120)
    home()

    top()
    scroll_to("in dust", tries=30)
    tap_near("Dust", "Review")
    wait("Snap history", 30)
    shot("6_dust")
