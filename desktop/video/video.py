"""Turns a video (or a folder of photos) into a scan folder Memap Desktop can train splats from.

Run by Video.kt: python -I video.py <video file or photo folder> <empty output folder>
Picks the sharpest frame of each stretch of camera movement (OpenCV), finds where each was taken
from and a sparse point cloud (COLMAP), and writes what a phone scan's zip has: scan.json,
keyframes.json, keyframes/*.jpg, points.bin and colors.bin.

Pictures don't say how big things are, so the scan is sized to a nominal 2 m from camera to subject
(scan.json "source": "video"); the window's Measure tool sets the real size (metresPerUnit).

Also run for phone scans: python -I video.py --scan <scan folder> <empty work folder>
Finds where the scan's keyframes were taken from by their pictures alone, fits that to the phone's own
positions (which know the real size) and writes it to keyframes.json. Exit code 4: left as it was.

Prints PROGRESS <0..1>, STEPS and STAT <name> <value> lines; anything else is the log.
"""

import json
import os
import re
import struct
import sys
import threading
import time
from concurrent.futures import ThreadPoolExecutor

# match() runs several pairs at once, so each multiplication stays on one core.
os.environ["OPENBLAS_NUM_THREADS"] = os.environ["VECLIB_MAXIMUM_THREADS"] = "1"

import cv2
import numpy as np
import pycolmap

MAX_FRAMES = 300
MIN_FRAMES = 60
KEEP_WIDTH = 1920  # longest side of the training pictures, as the phone's keyframes
SFM_WIDTH = 1280  # longest side COLMAP sees
NOMINAL_M = 2.0
STEPS = [("Picking frames", 0.25), ("Finding details", 0.45), ("Matching frames", 0.75), ("Placing cameras", 0.97), ("Saving", 1.0)]


def say(line):
    print(line, flush=True)


def progress(step, share):
    start = STEPS[step - 1][1] if step else 0.0
    say("PROGRESS %.4f" % (start + (STEPS[step][1] - start) * min(max(share, 0.0), 1.0)))


SCAN_STEPS = [("Reading", 0.03), ("Photo details", 0.3), ("Photo matching", 0.75), ("Placing cameras", 0.99), ("Saving", 1.0)]


def fail(text):
    say("ERROR " + text)
    os._exit(2)


def shrink(img, longest):
    s = longest / max(img.shape[:2])
    return img if s >= 1 else cv2.resize(img, None, fx=s, fy=s, interpolation=cv2.INTER_AREA)


def sharpness(gray):
    return float(cv2.Laplacian(cv2.GaussianBlur(gray, (3, 3), 0), cv2.CV_32F).var())


def movement(a, b):
    """
    How far the picture moved from a to b, as a share of its width (1 when nothing could be followed).
    The faster-moving quarter counts: circling a subject keeps the middle of the picture still.
    """
    p = cv2.goodFeaturesToTrack(a, 200, 0.01, 8)
    if p is None or len(p) < 8:
        return 0.0
    q, ok, _ = cv2.calcOpticalFlowPyrLK(a, b, p, None, winSize=(21, 21), maxLevel=4)
    d = np.linalg.norm((q - p).reshape(-1, 2), axis=1)[ok.ravel() == 1]
    return 1.0 if len(d) < 8 else float(np.percentile(d, 75)) / a.shape[1]


def groups(moves, n):
    """Splits frames (each with its movement since the one before) into at most n runs of equal movement."""
    at = np.cumsum(moves)
    span = max(at[-1] - at[0], 1e-9)
    g = np.minimum(((at - at[0]) / span * n).astype(int), n - 1)
    return [np.flatnonzero(g == i) for i in np.unique(g)]


def pick_from_video(path, out):
    """Writes the picked frames to out; returns their times in seconds and sharpness."""
    cap = cv2.VideoCapture(path)
    if not cap.isOpened():
        fail("Couldn't open that video.")
    fps = cap.get(cv2.CAP_PROP_FPS)
    fps = fps if 1 <= fps <= 1000 else 30.0
    total = max(int(cap.get(cv2.CAP_PROP_FRAME_COUNT)), 1)
    say("%d x %d, %.0f frames a second, %.0f seconds" % (cap.get(cv2.CAP_PROP_FRAME_WIDTH), cap.get(cv2.CAP_PROP_FRAME_HEIGHT), fps, total / fps))
    # Up to 15 frames a second are looked at. The sharpest of every little movement is kept on disk,
    # so the video is read only once.
    every = max(1, round(fps / 15))
    spots = []  # (file, time, sharpness, movement since the last spot)
    best, moved, last, i = None, 0.0, None, 0

    def keep():
        f = os.path.join(out, "c_%06d.jpg" % len(spots))
        cv2.imwrite(f, best[0], [cv2.IMWRITE_JPEG_QUALITY, 95])
        spots.append((f, best[1], best[2], moved))

    while cap.grab():
        if i % every == 0:
            ok, img = cap.retrieve()
            if ok:
                img = shrink(img, KEEP_WIDTH)
                gray = cv2.cvtColor(shrink(img, 640), cv2.COLOR_BGR2GRAY)
                step = movement(last, gray) if last is not None else 0.0
                last = gray
                if best is not None and moved + step > 0.01:
                    keep()
                    best, moved = None, 0.0
                moved += step
                s = sharpness(gray)
                if best is None or s > best[2]:
                    best = (img, i / fps, s)
            progress(0, i / total)
        i += 1
    cap.release()
    if best is not None:
        keep()
    if len(spots) < 3:
        fail("The camera hardly moves in this video. Walk around the subject while filming.")
    # One keyframe per 8% of the picture's width of movement (the phone's 10 cm / 10 degrees is about that).
    n = int(np.clip(sum(s[3] for s in spots) / 0.08, MIN_FRAMES, MAX_FRAMES))
    chosen = [max(g, key=lambda k: spots[k][2]) for g in groups([s[3] for s in spots], n)]
    # Whole stretches that are blurred: out, when both neighbours are far sharper.
    sharp = np.array([spots[k][2] for k in chosen])
    keepers = [
        k for j, k in enumerate(chosen)
        if sharp[j] >= 0.25 * np.median(sharp[max(0, j - 5):j + 6])
    ]
    say("Looked at %d frames, kept the %d sharpest" % ((i + every - 1) // every, len(keepers)))
    if len(keepers) < len(chosen):
        say("Left out %d blurred stretches" % (len(chosen) - len(keepers)))
    times, scores = [], []
    for j, k in enumerate(keepers):
        os.replace(spots[k][0], os.path.join(out, "kf_%04d.jpg" % j))
        times.append(spots[k][1])
        scores.append(spots[k][2])
    for s in spots:
        if os.path.exists(s[0]):
            os.remove(s[0])
    return times, scores


def take_photos(folder, out):
    files = sorted(f for f in os.listdir(folder) if f.lower().endswith((".jpg", ".jpeg", ".png")) and not f.startswith("."))
    if len(files) < 10:
        fail("That folder has %d photos; at least 10 are needed." % len(files))
    scores = []
    for i, f in enumerate(files):
        # Not cv2.imread: it can't open names outside the system's code page on Windows.
        img = cv2.imdecode(np.fromfile(os.path.join(folder, f), np.uint8), cv2.IMREAD_COLOR)
        if img is None:
            say("Couldn't read %s" % f)
            continue
        img = shrink(img, KEEP_WIDTH)
        cv2.imwrite(os.path.join(out, "kf_%04d.jpg" % len(scores)), img, [cv2.IMWRITE_JPEG_QUALITY, 95])
        scores.append(sharpness(cv2.cvtColor(shrink(img, 640), cv2.COLOR_BGR2GRAY)))
        progress(0, (i + 1) / len(files))
    say("%d photos" % len(scores))
    return [float(i) for i in range(len(scores))], scores


class Watch:
    """Shows how far COLMAP is from the "[23/95]" lines in its log (work/log.txt, where main sends stderr)."""

    def __init__(self, log, step, label):
        self.stop = threading.Event()
        self.t = threading.Thread(target=self.run, args=(log, step, re.compile(label + r".*\[(\d+)/(\d+)")), daemon=True)

    def run(self, log, step, line):
        with open(log, encoding="utf-8", errors="replace") as f:
            f.seek(0, os.SEEK_END)
            while not self.stop.wait(0.5):
                found = line.findall(f.read())
                if found:
                    progress(step, int(found[-1][0]) / int(found[-1][1]))

    def __enter__(self):
        self.t.start()

    def __exit__(self, *_):
        self.stop.set()
        self.t.join()


def pairs(n, ordered):
    """Pairs to match: all of them for few or unordered pictures, else near in time plus a grid for places seen again."""
    if n <= 80 or not ordered and n <= 400:
        return [(i, j) for i in range(n) for j in range(i + 1, n)]
    p = {(i, j) for i in range(n) for j in range(i + 1, min(n, i + 11))}
    grid = max(3, round(n / 60))
    p |= {(i, j) for i in range(0, n, grid) for j in range(i + 1, n) if j % grid == 0}
    return sorted(p)


def match(db, p):
    """Matches the SIFT features of picture pairs, with COLMAP's default limits. COLMAP's own search takes four times as long on Windows."""
    with pycolmap.Database.open(db) as d:
        ids = {i.name: i.image_id for i in d.read_all_images()}
        feats = {}
        for n in {n for q in p for n in q}:
            x = d.read_descriptors(ids[n]).data.astype(np.float32)
            feats[n] = x / np.maximum(np.linalg.norm(x, axis=1, keepdims=True), 1e-9)

        def one(q):
            a, b = feats[q[0]], feats[q[1]]
            if len(a) < 2 or len(b) < 2:
                return np.zeros((0, 2), np.uint32)
            s = a @ b.T
            j = s.argmax(1)
            best = s[np.arange(len(a)), j]
            k = np.flatnonzero(best >= s.max(0)[j])  # each other's best
            s[k, j[k]] = -1
            near, second = (np.arccos(np.clip(v, -1, 1)) for v in (best[k], s[k].max(1)))
            k = k[(near < 0.7) & (near < 0.8 * second)]
            return np.stack([k, j[k]], 1).astype(np.uint32)

        with ThreadPoolExecutor(min(8, os.cpu_count() or 4)) as pool:
            for n, (q, m) in enumerate(zip(p, pool.map(one, p))):
                if len(m) >= 15:
                    d.write_matches(ids[q[0]], ids[q[1]], m)
                if n % 20 == 0:
                    progress(2, n / len(p))


def mask_glare(work, names):
    """
    Masks for COLMAP where a picture has glare: small burnt-out spots, which slide over shiny things as
    a light on the camera moves (an endoscope's), so the detail round their edges is false. Larger
    burnt-out parts (a window) stay, with their edges.
    """
    out = os.path.join(work, "mask")
    masks = {}
    for n in names:
        img = cv2.imread(os.path.join(work, "img", n))
        h, w = img.shape[:2]
        count, label, info, _ = cv2.connectedComponentsWithStats((img.min(2) >= 250).astype(np.uint8))
        area = info[:, cv2.CC_STAT_AREA]
        spots = [i for i in range(1, count) if 0.0001 * w * h <= area[i] <= 0.05 * w * h]
        if spots:
            r = max(2, round(0.015 * w))
            masks[n] = cv2.dilate(np.isin(label, spots).astype(np.uint8), cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (2 * r + 1, 2 * r + 1)))
    if not masks:
        return ""
    os.makedirs(out)
    for n in names:
        shape = cv2.imread(os.path.join(work, "img", n), cv2.IMREAD_GRAYSCALE).shape
        cv2.imwrite(os.path.join(out, n + ".png"), 255 * (1 - masks[n]) if n in masks else np.full(shape, 255, np.uint8))
    say("Left out glare in %d frames" % len(masks))
    return out


def place(work, names, ordered, model="RADIAL", params="", refocused=False, masks=""):
    """COLMAP on work/img: the biggest reconstruction. params: the lens, when it is roughly known; refocused: it differs a little each time."""
    img = os.path.join(work, "img")
    db = os.path.join(work, "db.db")
    log = os.path.join(work, "log.txt")
    pycolmap.set_random_seed(0)
    reader = pycolmap.ImageReaderOptions()
    # Two radial terms, so GoPro lenses other than Linear also fit; the pictures are straightened after.
    reader.camera_model = model
    reader.camera_params = params
    reader.mask_path = masks
    ex = pycolmap.FeatureExtractionOptions()
    ex.sift.max_num_features = 4096
    shapes = {cv2.imread(os.path.join(img, n), cv2.IMREAD_GRAYSCALE).shape for n in names}
    mode = pycolmap.CameraMode.PER_IMAGE if refocused else pycolmap.CameraMode.SINGLE if len(shapes) == 1 else pycolmap.CameraMode.AUTO
    with Watch(log, 1, "Processed file"):
        pycolmap.extract_features(db, img, camera_mode=mode, reader_options=reader, extraction_options=ex)
    p = pairs(len(names), ordered)
    lst = os.path.join(work, "pairs.txt")
    with open(lst, "w") as f:
        f.write("\n".join("%s %s" % (names[i], names[j]) for i, j in p))
    say("Matching %d pairs of frames" % len(p))
    match(db, [(names[i], names[j]) for i, j in p])
    pycolmap.verify_matches(db, lst)
    say("Working out where each frame was taken from")
    progress(3, 0)
    best = None
    # Pairs with few matches can be false ones, and a handful turned the whole result inside out: used only if needed.
    for least in (50, 15):
        o = pycolmap.GlobalPipelineOptions()
        o.min_num_matches = least
        out = os.path.join(work, "sparse%d" % least)
        os.makedirs(out)
        for m in pycolmap.global_mapping(db, img, out, options=o).values():
            if best is None or m.num_reg_images() > best.num_reg_images():
                best = m
        if best and best.num_reg_images() >= 0.8 * len(names):
            break
    return best


def upright(rots):
    """Up in COLMAP's space: square to the cameras' sideways axes (nobody rolls the camera), leaning to their mean up."""
    right = np.array([r[:, 0] for r in rots])
    up = -np.array([r[:, 1] for r in rots]).mean(0)
    up /= max(np.linalg.norm(up), 1e-9)
    v = np.linalg.eigh(right.T @ right / len(right) - 0.05 * np.outer(up, up))[1][:, 0]
    return v if v @ up >= 0 else -v


def quat(m):
    """Unit quaternion x, y, z, w of a rotation matrix."""
    q = pycolmap.Rotation3d(m).quat
    return [float(v) for v in q]


def main(src, out):
    say("STEPS " + ";".join("%s=%.4f" % s for s in STEPS))
    frames = os.path.join(out, "keyframes")
    work = os.path.join(out, "colmap")
    os.makedirs(frames)
    os.makedirs(os.path.join(work, "img"))
    photos = os.path.isdir(src)
    redirect_log(work)
    times, scores = (take_photos if photos else pick_from_video)(src, frames)
    names = ["kf_%04d.jpg" % i for i in range(len(times))]
    if len(names) < 10:
        fail("Only %d usable pictures; at least 10 are needed." % len(names))
    for n in names:
        cv2.imwrite(os.path.join(work, "img", n), shrink(cv2.imread(os.path.join(frames, n)), SFM_WIDTH), [cv2.IMWRITE_JPEG_QUALITY, 95])
    say("Finding details in %d frames" % len(names))
    rec = place(work, names, not photos, masks=mask_glare(work, names))
    placed = sorted((im for im in rec.images.values() if im.has_pose), key=lambda im: im.name) if rec else []
    say("Placed %d of %d frames" % (len(placed), len(names)))
    if len(placed) < 10:
        fail("Couldn't work out where the camera was. Film slowly around something with visible detail, keeping most of it in view.")
    if len(placed) < 0.7 * len(names):
        say("Many frames couldn't be placed: parts of the video may be missing")
    progress(4, 0)

    pts = good_points(rec)
    if len(pts) < 100:
        fail("Found too few points. Film something with more visible detail, in better light.")
    xyz = np.array([p.xyz for p in pts])
    rgb = np.array([p.color for p in pts])
    rots = [im.cam_from_world().rotation.matrix().T for im in placed]
    eyes = np.array([-r @ im.cam_from_world().translation for r, im in zip(rots, placed)])
    # Distance from camera to subject: the median over the points each camera sees.
    depth = np.median([np.median(np.linalg.norm(np.array([rec.points3D[p.point3D_id].xyz for p in im.points2D if p.has_point3D()] or [e]) - e, axis=1)) for im, e in zip(placed, eyes)])
    s = NOMINAL_M / max(depth, 1e-9)
    up = upright(rots)
    side = np.cross(up, rots[0][:, 2] * -1)
    side = side if np.linalg.norm(side) > 0.05 else np.cross(up, rots[0][:, 1])
    side /= np.linalg.norm(side)
    turn = np.array([side, up, np.cross(side, up)])  # rows: the new x, y (up), z
    mid = np.median(eyes, 0)

    kf, sizes = [], {}
    index = {n: i for i, n in enumerate(names)}
    for k, (im, r, e) in enumerate(zip(placed, rots, eyes)):
        cam = rec.cameras[im.camera_id]
        path = os.path.join(frames, im.name)
        img = cv2.imread(path)
        h, w = img.shape[:2]
        q = w / cam.width
        f, cx, cy, k1, k2 = cam.params
        K = np.array([[f * q, 0, cx * q], [0, f * q, cy * q], [0, 0, 1]])
        # Straightened to a plain pinhole picture with no black corners.
        if (w, h, im.camera_id) not in sizes:
            dist = np.array([k1, k2, 0, 0], float)
            new, _ = cv2.getOptimalNewCameraMatrix(K, dist, (w, h), 0)
            sizes[w, h, im.camera_id] = new, cv2.initUndistortRectifyMap(K, dist, None, new, (w, h), cv2.CV_32FC1)
        new, maps = sizes[w, h, im.camera_id]
        cv2.imwrite(path, cv2.remap(img, *maps, cv2.INTER_CUBIC), [cv2.IMWRITE_JPEG_QUALITY, 95])
        i = index[im.name]
        # OpenGL camera axes (y up, looking down -z), as the phone's poses.
        pose = [float(v) for v in turn @ (e - mid) * s] + quat(turn @ r @ np.diag([1.0, -1.0, -1.0]))
        kf.append({
            "file": "keyframes/" + im.name, "pose": pose,
            "intrinsics": [float(new[0, 0]), float(new[1, 1]), float(new[0, 2]), float(new[1, 2])],
            "width": w, "height": h, "timestampNs": int(times[i] * 1e9), "sharpness": scores[i],
        })
        progress(4, (k + 1) / len(placed))
    used = {im.name for im in placed}
    for n in names:
        if n not in used:
            os.remove(os.path.join(frames, n))
    write_points(out, "", (xyz - mid) @ turn.T * s, rgb)
    with open(os.path.join(out, "keyframes.json"), "w") as f:
        json.dump(kf, f)
    name = os.path.basename(os.path.normpath(src)) if photos else os.path.splitext(os.path.basename(src))[0]
    with open(os.path.join(out, "scan.json"), "w", encoding="utf-8") as f:
        json.dump({"name": name, "source": "video", "created": int(time.time() * 1000), "pins": [], "photos": [], "markers": [], "sky": False, "farFill": False}, f)
    say("STAT picked %d" % len(names))
    if not photos:
        say("STAT seconds %.1f" % (times[-1] - times[0]))
    say("STAT matchPx %.3f" % rec.compute_mean_reprojection_error())
    progress(4, 1)


def fit(a, b):
    """Scale, rotation and shift taking points a to b, ignoring the worst fifth."""
    use = np.ones(len(a), bool)
    for _ in range(8):
        p, q = a[use], b[use]
        cp, cq = p.mean(0), q.mean(0)
        u, d, v = np.linalg.svd((q - cq).T @ (p - cp))
        f = np.diag([1, 1, np.sign(np.linalg.det(u @ v))])
        r = u @ f @ v
        s = np.trace(np.diag(d) @ f) / ((p - cp) ** 2).sum()
        t = cq - s * r @ cp
        off = np.linalg.norm(s * a @ r.T + t - b, axis=1)
        use = off <= np.quantile(off, 0.8)
    return s, r, t, off


def good_points(rec):
    return [p for p in rec.points3D.values() if p.error < 2 and p.track.length() >= 3]


def write_points(folder, kind, xyz, rgb):
    """points<kind>.bin and colors<kind>.bin, as the phone writes them."""
    with open(os.path.join(folder, "points%s.bin" % kind), "wb") as f:
        f.write(struct.pack(">i", len(xyz)) + xyz.astype(">f4").tobytes())
    c = rgb.astype(np.int64)
    with open(os.path.join(folder, "colors%s.bin" % kind), "wb") as f:
        f.write(struct.pack(">i", len(c)) + ((0xFF << 24) | (c[:, 0] << 16) | (c[:, 1] << 8) | c[:, 2]).astype(">u4").tobytes())


def scan(folder, work):
    STEPS[:] = SCAN_STEPS
    path = os.path.join(folder, "keyframes.json")
    with open(path) as f:
        kf = json.load(f)
    kf.sort(key=lambda k: k["timestampNs"])
    img = os.path.join(work, "img")
    os.makedirs(img)
    redirect_log(work)
    names, sizes = [], set()
    for i, k in enumerate(kf):
        p = cv2.imread(os.path.join(folder, k["file"]))
        sizes.add((k["width"], k["height"]))
        names.append("kf_%04d.jpg" % i)
        if p is not None:
            p = shrink(p, SFM_WIDTH)
            cv2.imwrite(os.path.join(img, names[-1]), p, [cv2.IMWRITE_JPEG_QUALITY, 95])
        progress(0, (i + 1) / len(kf))
    there = [n for n in names if os.path.exists(os.path.join(img, n))]
    if len(there) < 10 or len(sizes) != 1:
        say("Too few keyframes to place by their photos")
        os._exit(4)
    lens = np.median([k["intrinsics"][:4] for k in kf], 0) * p.shape[1] / kf[0]["width"]
    with open(os.path.join(folder, "scan.json"), encoding="utf-8") as f:
        close = json.load(f).get("closeUp", False)  # autofocus on the phone: every picture its own lens
    rec = place(work, there, True, "SIMPLE_RADIAL", "%f,%f,%f,0" % ((lens[0] + lens[1]) / 2, lens[2], lens[3]), refocused=close)
    placed = [im for im in rec.images.values() if im.has_pose] if rec else []
    say("Placed %d of %d keyframes by their photos" % (len(placed), len(kf)))
    if len(placed) < max(10, 0.8 * len(kf)):
        os._exit(4)
    at = [names.index(im.name) for im in placed]
    old = [pycolmap.Rigid3d(pycolmap.Rotation3d(np.array(k["pose"][3:])), np.array(k["pose"][:3])) for k in kf]
    rots = [im.cam_from_world().rotation.matrix().T for im in placed]
    eyes = np.array([-r @ im.cam_from_world().translation for r, im in zip(rots, placed)])
    s, turn, shift, off = fit(eyes, np.array([old[i].translation for i in at]))
    new = {}
    angles = []
    for i, r, e in zip(at, rots, eyes):
        m = turn @ r @ np.diag([1.0, -1.0, -1.0])
        new[i] = pycolmap.Rigid3d(pycolmap.Rotation3d(m), s * turn @ e + shift)
        angles.append(np.degrees(np.arccos(np.clip((np.trace(m.T @ old[i].rotation.matrix()) - 1) / 2, -1, 1))))
    say("Against the phone's positions: typically %.1f cm and %.1f degrees apart" % (100 * np.median(off), np.median(angles)))
    # Far from what the phone saw: more likely the photos fooled it (repeated patterns) than the phone's tracking.
    if np.median(off) > 0.5 or np.median(angles) > 10:
        os._exit(4)
    lenses = {i: rec.cameras[im.camera_id].params for i, im in zip(at, placed)}
    q = kf[0]["width"] / rec.cameras[placed[0].camera_id].width
    for i, k in enumerate(kf):
        # A keyframe it couldn't place moves as the nearest placed one did.
        j = min(new, key=lambda j: abs(j - i))
        p = new[i] if i in new else new[j] * old[j].inverse() * old[i]
        k["pose"] = [float(v) for v in p.translation] + quat(p.rotation.matrix())
        f, cx, cy, k1 = lenses[j]
        k["intrinsics"] = [f * q, f * q, cx * q, cy * q, k1]
    with open(path + ".tmp", "w") as out:
        json.dump(kf, out)
    os.replace(path + ".tmp", path)
    if close:
        # The photos' own points are far finer than the phone's depth at this size.
        pts = good_points(rec)
        if len(pts) >= 1000:
            write_points(folder, ".photo", s * np.array([p.xyz for p in pts]) @ turn.T + shift, np.array([p.color for p in pts]))
            say("%d points from the photos" % len(pts))
    say("STAT matchPx %.3f" % rec.compute_mean_reprojection_error())
    progress(4, 1)


def redirect_log(work):
    """COLMAP's own (long) log goes to a file; Python's errors still go to the real stderr."""
    sys.stderr = os.fdopen(os.dup(2), "w", encoding="utf-8")
    log = os.open(os.path.join(work, "log.txt"), os.O_CREAT | os.O_WRONLY | os.O_APPEND)
    os.dup2(log, 2)


def watch_parent():
    """Ends this program when Memap does (its end of our input closes), however it ended."""
    try:
        while os.read(0, 4096):
            pass
    finally:
        os._exit(3)


if __name__ == "__main__":
    if len(sys.argv) < 3:
        sys.exit(__doc__)
    sys.stdout.reconfigure(encoding="utf-8")
    if os.environ.get("MEMAP_PARENT"):
        threading.Thread(target=watch_parent, daemon=True).start()
    if sys.argv[1] == "--scan":
        scan(sys.argv[2], sys.argv[3])
    else:
        main(sys.argv[1], sys.argv[2])
    sys.stdout.flush()
    os._exit(0)  # not waiting for the thread above
