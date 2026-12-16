#!/usr/bin/env python3
"""Joins the demo recorder's PNG frames (with durations.txt) into a small GIF.

One palette for the whole animation (the frames are mostly white editor), and Pillow writes
only the changed rectangle of each frame, which keeps typing animations small.
"""
import sys
from pathlib import Path

from PIL import Image

frames_dir, out = Path(sys.argv[1]), Path(sys.argv[2])
colors = int(sys.argv[3]) if len(sys.argv) > 3 else 256
files = sorted(frames_dir.glob("frame_*.png"))
durations = [int(x) for x in (frames_dir / "durations.txt").read_text().split()]
assert len(files) == len(durations), (len(files), len(durations))
# Nobody needs to watch a still editor for long: cap pauses, but keep the last frame up.
durations = [min(d, 1500) for d in durations[:-1]] + [min(durations[-1], 4000)]

images = [Image.open(f).convert("RGB") for f in files]
# A palette from a sample of frames, spread over the whole recording.
step = max(1, len(images) // 12)
sample = images[::step]
w, h = images[0].size
strip = Image.new("RGB", (w, h * len(sample)))
for i, im in enumerate(sample):
    strip.paste(im, (0, i * h))
palette = strip.quantize(colors=colors, method=Image.Quantize.MEDIANCUT)
quantized = [im.quantize(palette=palette, dither=Image.Dither.NONE) for im in images]
quantized[0].save(
    out, save_all=True, append_images=quantized[1:], duration=durations, loop=0, optimize=True, disposal=1,
)
print(f"{out}: {len(images)} frames, {sum(durations) / 1000:.1f} s, {out.stat().st_size / 1024:.0f} KB")
