"""Makes a test video for video.py, and checks what came of it (the desktop build runs both).

python selftest.py make <video.mp4>             a made-up room corner filmed through a wide lens, two of three frames blurred
python selftest.py check <video.mp4> <project>  the scan must have sharp frames, the cameras in the right places, and up as up
"""

import json
import os
import sys

import cv2
import numpy as np

W, H, F = 1280, 720, 660.0  # about 88 degrees across, as a GoPro's Linear lens
N = 60


def camera(i):
    """Position (y up) and world-from-camera rotation (camera x right, y down, z ahead) of keyframe i."""
    a = np.radians(-40 + 80 * i / (N - 1))
    eye = np.array([2.6 * np.sin(a), 1.4 + 0.3 * np.sin(3 * a), 2.6 * np.cos(a) - 0.6])
    z = np.array([0, 0.8, -1.0]) - eye
    z /= np.linalg.norm(z)
    x = np.cross(z, [0, 1, 0])
    x /= np.linalg.norm(x)
    return eye, np.array([x, np.cross(z, x), z]).T


def texture(rng, tint):
    t = np.zeros((900, 900, 3), np.float32)
    for n, amp in ((8, 60), (30, 50), (110, 45), (400, 35)):
        t += cv2.resize(rng.uniform(-amp, amp, (n, n, 3)).astype(np.float32), (900, 900), interpolation=cv2.INTER_CUBIC)
    return np.clip(t + np.array(tint, np.float32), 0, 255).astype(np.uint8)


def make(path):
    rng = np.random.default_rng(1)
    v = np.array
    # Corner, then the two sides: back wall, side walls, floor, and a box's front, top and sides.
    quads = [
        (v([-3, 0, -2.0]), v([6, 0, 0]), v([0, 3, 0])), (v([-3, 0, -2.0]), v([0, 0, 5]), v([0, 3, 0])),
        (v([3, 0, -2.0]), v([0, 0, 5]), v([0, 3, 0])), (v([-3, 0, -2.0]), v([6, 0, 0]), v([0, 0, 5])),
        (v([-0.5, 0, -1.4]), v([0, 0, 0.8]), v([0, 0.8, 0])), (v([0.5, 0, -1.4]), v([0, 0, 0.8]), v([0, 0.8, 0])),
        (v([-0.5, 0.8, -1.4]), v([1.0, 0, 0]), v([0, 0, 0.8])), (v([-0.5, 0, -0.6]), v([1.0, 0, 0]), v([0, 0.8, 0])),
    ]
    looks = [texture(rng, c) for c in ((120, 130, 140), (90, 140, 130), (140, 120, 100), (100, 110, 120), (80, 90, 160), (150, 100, 80), (90, 150, 90), (120, 90, 140))]
    out = cv2.VideoWriter(path, cv2.VideoWriter_fourcc(*"mp4v"), 15, (W, H))
    u, w = np.meshgrid((np.arange(W) - W / 2 + 0.5) / F, (np.arange(H) - H / 2 + 0.5) / F)
    rays = np.stack([u, w, np.ones_like(u)], -1)
    for i in range(N):
        eye, r = camera(i)
        d = rays @ r.T
        near = np.full((H, W), np.inf)
        img = np.zeros((H, W, 3), np.uint8)
        for (c, a, b), t in zip(quads, looks):
            n = np.cross(a, b)
            with np.errstate(all="ignore"):
                k = ((c - eye) @ n) / (d @ n)
                p = d * k[..., None] + eye - c
                s, q = p @ a / (a @ a), p @ b / (b @ b)
                hit = (k > 0.01) & (k < near) & (s >= 0) & (s <= 1) & (q >= 0) & (q <= 1)
            pic = cv2.remap(t, (np.nan_to_num(s) * 899).astype(np.float32), (np.nan_to_num(q) * 899).astype(np.float32), cv2.INTER_LINEAR)
            img[hit] = pic[hit]
            near[hit] = k[hit]
        for j in range(3):
            out.write(img if j == i % 3 else cv2.blur(img, (15, 3)))
    out.release()


def check(project):
    with open(os.path.join(project, "keyframes.json")) as f:
        kf = json.load(f)
    at = np.array([round(k["timestampNs"] / 1e9 * 15) for k in kf])
    sharp = np.mean(at % 3 == at // 3 % 3)
    got = np.array([k["pose"][:3] for k in kf])
    true = np.array([camera(i)[0] for i in at // 3])
    a, b = got - got.mean(0), true - true.mean(0)
    u, d, v = np.linalg.svd(b.T @ a)
    f = np.diag([1, 1, np.sign(np.linalg.det(u @ v))])
    r = u @ f @ v
    s = np.trace(np.diag(d) @ f) / (a**2).sum()
    off = np.linalg.norm(s * a @ r.T - b, axis=1)
    tilt = np.degrees(np.arccos(min(r[1, 1], 1)))
    focal = np.median([k["intrinsics"][0] for k in kf])
    print("%d of %d frames, %.0f%% sharp, cameras off by %.1f cm (median), %.1f cm (most), up off by %.1f degrees, focal %.0f (true %.0f)" % (len(kf), N, 100 * sharp, 100 * np.median(off), 100 * off.max(), tilt, focal, F))
    assert len(kf) >= 0.9 * N and sharp > 0.95 and np.median(off) < 0.03 and off.max() < 0.15 and tilt < 5 and abs(focal / F - 1) < 0.05


if sys.argv[1] == "make":
    make(sys.argv[2])
else:
    check(sys.argv[3])
