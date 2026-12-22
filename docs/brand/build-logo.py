#!/usr/bin/env python3
"""Regenerates every Pigeon logo file in this folder from source/pigeon.svg.

Needs: python3, rsvg-convert (librsvg) and ImageMagick (`magick`) for the PNGs and the .ico.
Run from anywhere:  python3 docs/brand/build-logo.py
"""
import os, re, subprocess

HERE = os.path.dirname(os.path.abspath(__file__))
STOPS = [(0, "#4D5F94"), (0.3, "#3B8FB5"), (0.5, "#2FB3A3"), (0.82, "#B0449C")]  # tail -> head
MONO = "#FFFFFF"

# --- read the hand-drawn source (absolute M/L/C/Z, y down) and bake it into pixel coordinates ----
src = open(f"{HERE}/source/pigeon.svg").read()
W, H = map(float, re.search(r'viewBox="0 0 ([\d.]+) ([\d.]+)"', src).groups())
raw = re.search(r'<path[^>]* d="([^"]+)"', src, re.S)[1]
tok = re.findall(r"[MLCZ]|-?\d+(?:\.\d+)?", raw)

def bake(scale, ox, oy):
    out, i, cmd = [], 0, None
    def pt(x, y): return f"{ox + x*scale:.2f},{oy + y*scale:.2f}"
    while i < len(tok):
        if tok[i] in "MLCZ": cmd = tok[i]; i += 1
        if cmd == "Z": out.append("Z"); continue
        n = {"M": 2, "L": 2, "C": 6}[cmd]
        v = list(map(float, tok[i:i+n])); i += n
        out.append(cmd + (" " if cmd != "C" else "") .strip() + " ".join(pt(v[k], v[k+1]) for k in range(0, n, 2)))
        if cmd == "M": cmd = "L"
    return "".join(out)

def stops_svg(): return "".join(f'<stop offset="{o}" stop-color="{c}"/>' for o, c in STOPS)
def stops_xml(): return "".join(f'<item android:offset="{o}" android:color="{c.replace("#", "#FF")}"/>' for o, c in STOPS)

def svg(vb, body): return f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {vb} {vb}" width="{vb}" height="{vb}">{body}</svg>\n'

def bird_svg(vb, width_frac, fill, bg=None, gid="g"):
    """Bird centred in a vb x vb square, its width = width_frac * vb. Gradient follows the bird's box."""
    s = vb * width_frac / W; bw, bh = W * s, H * s; ox, oy = (vb - bw) / 2, (vb - bh) / 2
    d = bake(s, ox, oy)
    grad = ""
    if fill == "gradient":
        grad = (f'<defs><linearGradient id="{gid}" gradientUnits="userSpaceOnUse" x1="{ox:.2f}" y1="{oy+bh:.2f}" '
                f'x2="{ox+bw:.2f}" y2="{oy:.2f}">{stops_svg()}</linearGradient></defs>')
        fill = f"url(#{gid})"
    rect = f'<rect width="{vb}" height="{vb}" fill="{bg}"/>' if bg else ""
    return svg(vb, f'{grad}{rect}<path fill="{fill}" fill-rule="evenodd" d="{d}"/>')

def vector(fill, width_dp, name):
    """Android VectorDrawable, 108dp adaptive layer (or 24dp small icon) with the bird centred."""
    vp = 24 if name == "stat" else 108
    s = vp * (0.86 if name == "stat" else width_dp / 108) / W
    bw, bh = W * s, H * s; ox, oy = (vp - bw) / 2, (vp - bh) / 2
    d = bake(s, ox, oy)
    if fill == "gradient":
        paint = (f'<aapt:attr name="android:fillColor"><gradient android:type="linear" android:startX="{ox:.2f}" '
                 f'android:startY="{oy+bh:.2f}" android:endX="{ox+bw:.2f}" android:endY="{oy:.2f}">{stops_xml()}</gradient></aapt:attr>')
        return (f'<?xml version="1.0" encoding="utf-8"?>\n<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
                f'    xmlns:aapt="http://schemas.android.com/aapt" android:width="{vp}dp" android:height="{vp}dp"\n'
                f'    android:viewportWidth="{vp}" android:viewportHeight="{vp}">\n    <path android:fillType="evenOdd" android:pathData="{d}">{paint}</path>\n</vector>\n')
    return (f'<?xml version="1.0" encoding="utf-8"?>\n<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
            f'    android:width="{vp}dp" android:height="{vp}dp" android:viewportWidth="{vp}" android:viewportHeight="{vp}">\n'
            f'    <path android:fillColor="#FFFFFFFF" android:fillType="evenOdd" android:pathData="{d}" />\n</vector>\n')

def write(path, text):
    os.makedirs(os.path.dirname(f"{HERE}/{path}"), exist_ok=True)
    open(f"{HERE}/{path}", "w").write(text)

def png(svg_path, out, size):
    os.makedirs(os.path.dirname(f"{HERE}/{out}"), exist_ok=True)
    subprocess.run(["rsvg-convert", "-w", str(size), "-h", str(size), f"{HERE}/{svg_path}", "-o", f"{HERE}/{out}"], check=True)

# --- vector masters --------------------------------------------------------------------------
write("svg/pigeon.svg", bird_svg(1024, 0.84, "gradient"))                    # the logo, transparent background
write("svg/pigeon-white.svg", bird_svg(1024, 0.84, MONO))                    # single colour, white
write("svg/pigeon-black.svg", bird_svg(1024, 0.84, "#000000"))               # single colour, black
write("svg/app-icon-light.svg", bird_svg(1024, 0.66, "gradient", bg="#FFFFFF"))
write("svg/app-icon-dark.svg", bird_svg(1024, 0.66, "gradient", bg="#14161C"))
write("android/ic_pigeon_foreground.xml", vector("gradient", 50, "fg"))      # adaptive foreground, gradient
write("android/ic_pigeon_monochrome.xml", vector(MONO, 50, "mono"))          # adaptive foreground / themed icon, white
write("android/ic_stat_pigeon.xml", vector(MONO, 0, "stat"))                 # 24dp notification small icon, white

# --- rasters ---------------------------------------------------------------------------------
for n in (1024, 512, 256, 128, 64, 48, 32, 16):
    png("svg/pigeon.svg", f"png/pigeon-{n}.png", n)
for n in (1024, 512):
    png("svg/app-icon-light.svg", f"png/app-icon-light-{n}.png", n)   # 512 = Play Store icon
    png("svg/app-icon-dark.svg", f"png/app-icon-dark-{n}.png", n)
png("svg/pigeon-white.svg", "png/pigeon-white-512.png", 512)
png("svg/pigeon-black.svg", "png/pigeon-black-512.png", 512)
subprocess.run(["magick", f"{HERE}/png/pigeon-16.png", f"{HERE}/png/pigeon-32.png", f"{HERE}/png/pigeon-48.png",
                f"{HERE}/favicon.ico"], check=True)
print("done")
