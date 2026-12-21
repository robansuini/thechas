#!/usr/bin/env python3
"""
Builds a fake phone storage tree for store screenshots: camera photos, WhatsApp media,
memes, stickers, duplicates, downloads and a bit of system trash. Everything is generated
(no real photos or personal data). Usage: mock_storage.py OUT_DIR
"""
import math
import os
import random
import shutil
import subprocess
import sys
import time

from PIL import Image, ImageDraw, ImageFilter, ImageFont

R = random.Random(2026)
OUT = sys.argv[1]
NOW = time.time()
DAY = 86400
FONT = "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"

WA = "Android/media/com.whatsapp/WhatsApp/Media"
P = {
    "camera": "DCIM/Camera",
    "shots": "Pictures/Screenshots",
    "pics": "Pictures",
    "down": "Download",
    "wa_img": f"{WA}/WhatsApp Images",
    "wa_img_sent": f"{WA}/WhatsApp Images/Sent",
    "wa_vid": f"{WA}/WhatsApp Video",
    "wa_vid_sent": f"{WA}/WhatsApp Video/Sent",
    "wa_voice": f"{WA}/WhatsApp Voice Notes",
    "wa_docs": f"{WA}/WhatsApp Documents",
    "wa_stk": f"{WA}/WhatsApp Stickers",
    "wa_gif": f"{WA}/WhatsApp Animated Gifs",
    "wa_status": f"{WA}/.Statuses",
}


def path(key, name):
    d = os.path.join(OUT, P[key])
    os.makedirs(d, exist_ok=True)
    return os.path.join(d, name)


def stamp(f, days_ago):
    t = NOW - days_ago * DAY - R.randint(0, DAY)
    os.utime(f, (t, t))
    return t


def date_name(days_ago):
    return time.strftime("%Y%m%d", time.localtime(NOW - days_ago * DAY))


# ---------- pictures ----------

PALETTES = [
    [(255, 183, 107), (255, 120, 90), (90, 60, 120)],     # sunset
    [(140, 200, 255), (200, 235, 255), (70, 120, 80)],    # clear day
    [(30, 40, 80), (90, 70, 140), (20, 20, 40)],          # dusk
    [(170, 215, 235), (240, 240, 230), (60, 90, 130)],    # sea
    [(250, 220, 170), (230, 160, 120), (110, 80, 60)],    # desert
    [(200, 225, 200), (150, 190, 150), (50, 90, 60)],     # forest
]


def lerp(a, b, t):
    return tuple(int(a[i] + (b[i] - a[i]) * t) for i in range(3))


def landscape(w, h, seed):
    r = random.Random(seed)
    sky_top, sky_low, ground = r.choice(PALETTES)
    img = Image.new("RGB", (w, h))
    d = ImageDraw.Draw(img)
    for y in range(h):
        d.line([(0, y), (w, y)], fill=lerp(sky_top, sky_low, y / h))
    # sun or moon
    sx, sy, sr = r.randint(w // 5, 4 * w // 5), r.randint(h // 8, h // 3), r.randint(w // 18, w // 9)
    d.ellipse([sx - sr, sy - sr, sx + sr, sy + sr], fill=lerp(sky_low, (255, 250, 230), 0.8))
    # hill layers
    base = h * r.uniform(0.5, 0.65)
    for layer in range(r.randint(3, 5)):
        col = lerp(lerp(sky_low, ground, 0.35 + layer * 0.17), (0, 0, 0), layer * 0.06)
        amp, freq, ph = h * r.uniform(0.03, 0.1), r.uniform(1.5, 4), r.uniform(0, 6)
        pts = [(0, h)]
        for x in range(0, w + 20, 20):
            y = base + layer * h * 0.07 + amp * math.sin(x / w * freq * math.pi + ph) + amp * 0.4 * math.sin(x / w * 9 + ph)
            pts.append((x, y))
        pts.append((w, h))
        d.polygon(pts, fill=col)
    img = img.filter(ImageFilter.GaussianBlur(max(1, w // 900)))
    # sensor-like grain so JPEGs get camera-like sizes
    noise = Image.effect_noise((w, h), 40).convert("RGB")
    return Image.blend(img, noise, r.uniform(0.14, 0.18))


def font(px):
    return ImageFont.truetype(FONT, px)


def wrap(d, text, f, maxw):
    lines, cur = [], ""
    for word in text.split():
        t = (cur + " " + word).strip()
        if d.textlength(t, font=f) <= maxw:
            cur = t
        else:
            lines.append(cur)
            cur = word
    lines.append(cur)
    return lines


MEME_TEXT = [
    "me after freeing 3 GB of memes",
    "nobody: the family group at 7 am:",
    "when the build passes on the first try",
    "monday energy",
    "good morning!!!",
    "storage almost full. again.",
    "this could have been an email",
    "me pretending to read the group chat",
    "the cat when you open the fridge",
    "weekend plans vs weekend reality",
    "i will sort my photos tomorrow",
    "send this to someone who needs coffee",
    "when someone says 'quick question'",
    "my phone after 4 years of group chats",
]


def critter(d, box, seed):
    """A friendly round character drawn from simple shapes."""
    r = random.Random(seed)
    x0, y0, x1, y1 = box
    cx, cy = (x0 + x1) / 2, (y0 + y1) / 2
    rad = min(x1 - x0, y1 - y0) * 0.36
    body = r.choice([(255, 196, 60), (120, 200, 255), (255, 140, 170), (150, 220, 140), (200, 160, 255)])
    d.ellipse([cx - rad, cy - rad, cx + rad, cy + rad], fill=body, outline=(40, 30, 30), width=max(3, int(rad / 25)))
    e = rad * 0.13
    for sx in (-1, 1):
        ex, ey = cx + sx * rad * 0.35, cy - rad * 0.15
        d.ellipse([ex - e, ey - e * 1.3, ex + e, ey + e * 1.3], fill=(30, 25, 25))
        d.ellipse([ex - e * 0.4 + e * 0.3, ey - e * 0.9, ex + e * 0.1 + e * 0.3, ey - e * 0.4], fill=(255, 255, 255))
    mood = r.choice(["smile", "o", "flat"])
    if mood == "smile":
        d.arc([cx - rad * 0.35, cy - rad * 0.05, cx + rad * 0.35, cy + rad * 0.45], 20, 160, fill=(30, 25, 25), width=max(3, int(rad / 20)))
    elif mood == "o":
        d.ellipse([cx - rad * 0.12, cy + rad * 0.15, cx + rad * 0.12, cy + rad * 0.45], fill=(30, 25, 25))
    else:
        d.line([cx - rad * 0.25, cy + rad * 0.3, cx + rad * 0.25, cy + rad * 0.3], fill=(30, 25, 25), width=max(3, int(rad / 20)))


def meme(w, h, seed, text):
    r = random.Random(seed)
    bg = r.choice([(250, 250, 250), (255, 236, 179), (200, 230, 255), (235, 235, 235), (40, 40, 48)])
    img = Image.new("RGB", (w, h), bg)
    d = ImageDraw.Draw(img)
    band = int(h * 0.26)
    d.rectangle([0, 0, w, band], fill=(255, 255, 255))
    f = font(int(w * 0.06))
    lines = wrap(d, text, f, w * 0.9)
    lh = int(w * 0.075)
    y = (band - lh * len(lines)) // 2
    for ln in lines:
        d.text(((w - d.textlength(ln, font=f)) / 2, y), ln, font=f, fill=(15, 15, 15))
        y += lh
    critter(d, (0, band, w, h), seed)
    return img


def screenshot_img(w, h, seed):
    r = random.Random(seed)
    img = Image.new("RGB", (w, h), (246, 246, 248))
    d = ImageDraw.Draw(img)
    d.rectangle([0, 0, w, int(h * 0.09)], fill=r.choice([(33, 150, 243), (0, 137, 123), (94, 53, 177)]))
    y = int(h * 0.12)
    while y < h * 0.95:
        bw = r.randint(int(w * 0.35), int(w * 0.8))
        left = r.random() < 0.5
        bh = r.randint(int(h * 0.04), int(h * 0.09))
        x = int(w * 0.04) if left else w - bw - int(w * 0.04)
        d.rounded_rectangle([x, y, x + bw, y + bh], radius=28, fill=(255, 255, 255) if left else (220, 248, 198))
        for k in range(bh // 40):
            d.rectangle([x + 24, y + 22 + k * 40, x + bw - r.randint(40, 160), y + 40 + k * 40], fill=(200, 200, 205))
        y += bh + r.randint(20, 50)
    return img


def sticker(seed):
    img = Image.new("RGBA", (512, 512), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    d.ellipse([40, 40, 472, 472], fill=(255, 255, 255, 255))
    critter(d, (40, 40, 472, 472), seed)
    return img


def save_jpeg(img, f, q):
    img.save(f, "JPEG", quality=q)


# ---------- other media ----------

def video(f, seconds, size, seed):
    """A still landscape with moving film grain, so thumbnails look like real clips."""
    w, h = (int(v) for v in size.split("x"))
    still = f + ".png"
    landscape(w, h, 9000 + seed).save(still)
    subprocess.run([
        "ffmpeg", "-loglevel", "error", "-y", "-loop", "1", "-i", still,
        "-vf", "noise=alls=18:allf=t+u,format=yuv420p", "-r", "30", "-t", str(seconds),
        "-c:v", "libx264", "-preset", "ultrafast", "-b:v", "9M", f,
    ], check=True)
    os.remove(still)


def blob(f, size):
    with open(f, "wb") as o:
        left = size
        while left > 0:
            n = min(left, 1 << 20)
            o.write(R.randbytes(n))
            left -= n


def gif(f, seed):
    frames = []
    for k in range(6):
        im = Image.new("RGB", (320, 320), (255, 250, 240))
        d = ImageDraw.Draw(im)
        critter(d, (20, 20 + (k % 3) * 8, 300, 300 + (k % 3) * 8), seed)
        frames.append(im)
    frames[0].save(f, save_all=True, append_images=frames[1:], duration=120, loop=0)


def main():
    shutil.rmtree(OUT, ignore_errors=True)
    n = 0

    # Camera photos, some later shared on WhatsApp (duplicates across folders)
    camera = []
    for i in range(36):
        ago = R.randint(3, 400)
        name = f"IMG_{date_name(ago)}_{R.randint(70000, 235959):06d}.jpg"
        f = path("camera", name)
        save_jpeg(landscape(4000, 3000, 1000 + i), f, 92)
        stamp(f, ago)
        camera.append((f, ago))
        n += 1
    for k, (f, ago) in enumerate(R.sample(camera, 10)):
        dst = path("wa_img_sent", f"IMG-{date_name(ago)}-WA{k:04d}.jpg")
        shutil.copyfile(f, dst)
        stamp(dst, max(ago - 1, 1))
        n += 1
    for k, (f, ago) in enumerate(R.sample(camera, 4)):
        dst = path("down", f"photo_{k + 1}.jpg")
        shutil.copyfile(f, dst)
        stamp(dst, max(ago - 2, 1))
        n += 1

    # Received WhatsApp photos (camera-shaped, recompressed)
    for i in range(40):
        ago = R.randint(1, 500)
        f = path("wa_img", f"IMG-{date_name(ago)}-WA{100 + i:04d}.jpg")
        w, h = R.choice([(1600, 1200), (1200, 1600)])
        save_jpeg(landscape(w, h, 2000 + i), f, 72)
        stamp(f, ago)
        n += 1

    # Memes: square and portrait, several received more than once
    for i, text in enumerate(MEME_TEXT):
        w, h = R.choice([(720, 720), (1080, 1080), (720, 900)])
        img = meme(w, h, 3000 + i, text)
        copies = 1 + (i % 3 == 0) + (i % 5 == 0)
        for c in range(copies):
            ago = R.randint(1, 200)
            f = path("wa_img", f"IMG-{date_name(ago)}-WA{500 + i * 3 + c:04d}.jpg")
            save_jpeg(img, f, 70)
            stamp(f, ago)
            n += 1

    # Screenshots
    for i in range(14):
        ago = R.randint(1, 300)
        f = path("shots", f"Screenshot_{date_name(ago)}-{R.randint(80000, 235959):06d}.png")
        screenshot_img(1080, 2400, 4000 + i).save(f)
        stamp(f, ago)
        n += 1

    # Stickers and GIFs
    for i in range(30):
        ago = R.randint(1, 365)
        f = path("wa_stk", f"STK-{date_name(ago)}-WA{i:04d}.webp")
        sticker(5000 + i).save(f, "WEBP", quality=80)
        stamp(f, ago)
        n += 1
    for i in range(8):
        ago = R.randint(1, 365)
        f = path("wa_gif", f"VID-{date_name(ago)}-WA{i:04d}.gif")
        gif(f, 6000 + i)
        stamp(f, ago)
        n += 1

    # Videos
    for i in range(10):
        ago = R.randint(2, 400)
        f = path("wa_vid", f"VID-{date_name(ago)}-WA{i:04d}.mp4")
        video(f, R.randint(12, 40), R.choice(["848x480", "1280x720", "720x1280"]), i)
        stamp(f, ago)
        n += 1
        if i % 3 == 0:  # the same video forwarded again in another chat
            again = R.randint(1, ago)
            g = path("wa_vid", f"VID-{date_name(again)}-WA{40 + i:04d}.mp4")
            shutil.copyfile(f, g)
            stamp(g, again)
            n += 1
    for i in range(3):
        ago = R.randint(2, 400)
        f = path("wa_vid_sent", f"VID-{date_name(ago)}-WA{20 + i:04d}.mp4")
        video(f, R.randint(8, 15), "1280x720", 20 + i)
        stamp(f, ago)
        n += 1

    # Voice notes, documents, statuses
    for i in range(25):
        ago = R.randint(1, 600)
        week = time.strftime("%Y%W", time.localtime(NOW - ago * DAY))
        os.makedirs(os.path.join(OUT, P["wa_voice"], week), exist_ok=True)
        f = os.path.join(OUT, P["wa_voice"], week, f"PTT-{date_name(ago)}-WA{i:04d}.opus")
        blob(f, R.randint(20_000, 600_000))
        stamp(f, ago)
        n += 1
    for i, name in enumerate(["Invoice_March.pdf", "Menu.pdf", "Tickets.pdf", "Holiday_plan.docx",
                              "Budget_2026.xlsx", "Slides_final_v3.pptx", "Recipe.pdf", "Guide.pdf"]):
        ago = R.randint(5, 500)
        f = path("wa_docs", name)
        blob(f, R.randint(200_000, 6_000_000))
        stamp(f, ago)
        n += 1
    for i in range(6):
        ago = R.randint(1, 20)
        f = path("wa_status", f"{R.getrandbits(64):016X}.jpg")
        save_jpeg(landscape(1080, 2340, 7000 + i), f, 70)
        stamp(f, ago)
        n += 1

    # Downloads: installers, archives and one big video
    for name, size in [("game_installer.apk", 160_000_000), ("Photos_backup.zip", 420_000_000),
                       ("old_app.apk", 38_000_000), ("Movie_trailer.mp4", 0), ("Manual.pdf", 3_400_000)]:
        ago = R.randint(20, 700)
        f = path("down", name)
        if name.endswith(".mp4"):
            video(f, 60, "1920x1080", 99)
        else:
            blob(f, size)
        stamp(f, ago)
        n += 1

    # System trash left by a gallery app
    for i in range(5):
        ago = R.randint(1, 25)
        expiry = int(NOW + (30 - ago) * DAY)
        f = path("pics", f".trashed-{expiry}-IMG_{date_name(ago + 40)}_{i:04d}.jpg")
        save_jpeg(landscape(4000, 3000, 8000 + i), f, 90)
        stamp(f, ago)
        n += 1

    total = sum(os.path.getsize(os.path.join(dp, fn)) for dp, _, fs in os.walk(OUT) for fn in fs)
    print(f"{n} files, {total / 1e6:.0f} MB in {OUT}")


if __name__ == "__main__":
    main()
