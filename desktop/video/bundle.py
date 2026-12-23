"""Packs video.py with its own Python into one zip for the app (Video.kt unpacks it).

python bundle.py <python folder with the requirements installed> <video-tools.zip>
Links are followed and what a finished app never uses is left out.
"""

import os
import sys
import zipfile

SKIP = {"__pycache__", "test", "tests", "idlelib", "tkinter", "turtledemo", "ensurepip", "pip", "include", "share", "tcl", "libs", "pkgconfig"}

src, out = sys.argv[1:3]
here = os.path.dirname(os.path.abspath(__file__))
with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
    z.write(os.path.join(here, "video.py"), "video.py")
    for folder, dirs, files in os.walk(src):
        dirs[:] = [d for d in dirs if d not in SKIP and not d.startswith(("tcl8", "tk8", "itcl", "thread2", "tcl9", "tk9"))]
        for f in files:
            p = os.path.join(folder, f)
            # Links to the Python program (python, python3) would each be a full copy.
            if os.path.islink(p) and os.path.basename(folder) == "bin":
                continue
            z.write(p, "python/" + os.path.relpath(p, src).replace(os.sep, "/"))
print(out, os.path.getsize(out) // 1_000_000, "MB")
