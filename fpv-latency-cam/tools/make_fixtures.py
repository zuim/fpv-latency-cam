"""Turns Bardwell's reference library (recorded + synthetic clips) into the gzip
fixtures the Kotlin detector is tested against, together with the flashes his own
Python detector reports for them.

    python3 tools/make_fixtures.py <checkout of joshuabardwell/fpv-latency-tool>

Fixture layout (big endian, gzip):
  int frames, utf id, utf display
  per ROI (source, display): frames*float mean, frames*3 float bgr, frames*192 byte grid, frames byte lost
  int flashes, per flash: byte rising, int source, int display (-1 = no reading)
  int labels, per label: int srcLo, srcHi, dispLo, dispHi (-1,-1 = no response)
"""
import gzip, struct, sys
from pathlib import Path
import numpy as np

root = Path(sys.argv[1]).resolve()
sys.path.insert(0, str(root))
from core import detect_v1 as v1
from scripts.reference_score import clips_to_score, roi_series

out = Path(__file__).resolve().parent.parent / "core/src/test/resources/reference"
out.mkdir(parents=True, exist_ok=True)
names = []


def utf(s):
    b = s.encode()
    return struct.pack(">H", len(b)) + b


for clip in clips_to_score("all"):
    for d in clip.display_names:
        src, dsp = roi_series(clip, "original"), roi_series(clip, f"display_{d}")
        n = len(src.mean)
        body = [struct.pack(">i", n), utf(clip.id), utf(d)]
        for s in (src, dsp):
            body += [np.asarray(s.mean, ">f4").tobytes(), np.asarray(s.bgr, ">f4").tobytes(),
                     np.asarray(s.grid, "u1").tobytes(), np.asarray(s.lost, "u1").tobytes()]
        flashes = v1.detect(src, dsp)
        body.append(struct.pack(">i", len(flashes)))
        for f in flashes:
            body.append(struct.pack(">bii", f.polarity == "rising", f.source, -1 if f.display is None else f.display))
        edges = [e for e in clip.truth if d in e.displays]
        body.append(struct.pack(">i", len(edges)))
        for e in edges:
            t = e.displays[d]
            so = e.accept.get("original", (e.original, e.original))
            do = (None, None) if t is None else e.accept.get(d, (t, t))
            body.append(struct.pack(">iiii", *(x - clip.in_point for x in so),
                                    *(-1 if x is None else x - clip.in_point for x in do)))
        name = f"{clip.id.replace('/', '_')}_{d}.gz"
        (out / name).write_bytes(gzip.compress(b"".join(body), 9, mtime=0))
        names.append(name)
(out / "index.txt").write_text("\n".join(names) + "\n")
