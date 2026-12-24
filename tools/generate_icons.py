#!/usr/bin/env python3
"""生成应用图标到 res/mipmap-*/ic_launcher.png（需要 Pillow）"""
import os

from PIL import Image, ImageDraw

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SIZES = {
    "mipmap-mdpi": 48,
    "mipmap-hdpi": 72,
    "mipmap-xhdpi": 96,
    "mipmap-xxhdpi": 144,
    "mipmap-xxxhdpi": 192,
}

for name, size in SIZES.items():
    s = size * 4
    im = Image.new("RGBA", (s, s), (0, 0, 0, 255))
    d = ImageDraw.Draw(im)
    d.rounded_rectangle(
        [0, 0, s - 1, s - 1], radius=s // 5,
        fill=(15, 20, 25, 255), outline=(29, 155, 240, 255), width=s // 24,
    )
    m, w = s * 0.28, s // 9
    d.line([m, m, s - m, s - m], fill=(255, 255, 255, 255), width=w)
    d.line([s - m, m, m, s - m], fill=(255, 255, 255, 255), width=w)
    im = im.resize((size, size), Image.LANCZOS)
    out_dir = os.path.join(ROOT, "res", name)
    os.makedirs(out_dir, exist_ok=True)
    im.save(os.path.join(out_dir, "ic_launcher.png"))

print("icons ok")
