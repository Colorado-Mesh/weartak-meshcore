"""Build the plugin's adaptive launcher icon from the Colorado Mesh logo.

Usage, from the repository root:
    rsvg-convert -w 2508 art/colorado-mesh-logo.svg -o /tmp/logo.png
    python3 art/make_icon.py /tmp/logo.png plugin/src/main/res
Needs Pillow and NumPy. WearTAK shows this icon (the app icon) beside the plugin.
The artwork (mountains, arc, sun) is cut out with its navy ground and scaled so it sits
centred in the round icon; the background layer is the same navy.
"""
import sys, pathlib
import numpy as np
from PIL import Image

NAVY = np.array([4, 34, 80])
EDGE_RADIUS_DP = 34.5  # just inside the 36 dp round mask; only the thin base tips reach it
DENSITIES = {"mdpi": 1, "hdpi": 1.5, "xhdpi": 2, "xxhdpi": 3, "xxxhdpi": 4}

src = Image.open(sys.argv[1]).convert("RGB")
out = pathlib.Path(sys.argv[2])
a = np.array(src).astype(int)
H, W, _ = a.shape
art = np.abs(a - NAVY).sum(2) > 60
art[: int(H * .12)] = 0; art[int(H * .85):] = 0
art[:, : int(W * .06)] = 0; art[:, int(W * .94):] = 0
ys, xs = np.nonzero(art)
ys, xs = ys[::7], xs[::7]

# Centre on the artwork's bounding box, so it sits in the middle of the round icon; the
# farthest points (the mountains' thin base tips) land just inside the round mask.
cx, cy = (xs.min() + xs.max()) / 2, (ys.min() + ys.max()) / 2
r = np.sqrt(((xs - cx) ** 2 + (ys - cy) ** 2).max())
# Crop a square whose side maps to 108 dp, so the art's circle maps to EDGE_RADIUS_DP.
side = r * 108 / EDGE_RADIUS_DP
box = (cx - side / 2, cy - side / 2, cx + side / 2, cy + side / 2)
pad = int(side)
canvas = Image.new("RGB", (W + 2 * pad, H + 2 * pad), tuple(NAVY))
# Only the inner artwork region, so the logo's rounded corners and outside white never show.
inner = src.crop((int(W * .06), int(H * .12), int(W * .94), int(H * .85)))
canvas.paste(inner, (pad + int(W * .06), pad + int(H * .12)))
crop = canvas.crop(tuple(int(v + pad) for v in box))
print(f"art circle r={r:.0f}px centre=({cx},{cy}) crop side={side:.0f}px")
for name, k in DENSITIES.items():
    d = out / f"mipmap-{name}"; d.mkdir(parents=True, exist_ok=True)
    crop.resize((int(108 * k),) * 2, Image.LANCZOS).save(d / "ic_launcher_foreground.png", optimize=True)
