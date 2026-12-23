"""Temporary: matching speed. bench.py <work folder with db.db, pairs.txt> <mode>"""
import os, sys
mode = sys.argv[2]
if mode.startswith("numpy"):
    os.environ["OPENBLAS_NUM_THREADS"] = "1"
import shutil, sqlite3, time
from concurrent.futures import ThreadPoolExecutor
import cv2, numpy as np, pycolmap

W = sys.argv[1]; db = W + "/m_%s.db" % mode; shutil.copy(W + "/db.db", db)
c = sqlite3.connect(db); c.execute("delete from matches"); c.execute("delete from two_view_geometries"); c.commit(); c.close()
P = [l.split() for l in open(W + "/pairs.txt").read().splitlines()][::8]
pl = W + "/p_%s.txt" % mode; open(pl, "w").write("\n".join(" ".join(p) for p in P))
n = os.cpu_count(); t = time.time()

def np_match(a, b):
    s = a @ b.T
    j = s.argmax(1); r = np.arange(len(a)); best = s[r, j]
    # Column maxima a block of rows at a time: argmax(0) strides through memory.
    top = s.max(0)
    k = r[best >= top[j]]
    s[k, j[k]] = -1
    second = s[k].max(1)
    return keep(k, j[k], best[k], second)

def keep(k, j, best, second):
    d1 = np.arccos(np.clip(best, -1, 1)); d2 = np.arccos(np.clip(second, -1, 1))
    ok = (d1 < .7) & (d1 < .8 * d2)
    return np.stack([k[ok], j[ok]], 1).astype(np.uint32)

if mode.startswith("colmap"):
    o = pycolmap.ImportedPairingOptions(); o.match_list_path = pl; o.block_size = 50
    m = pycolmap.FeatureMatchingOptions()
    if mode[6:]: m.num_threads = int(mode[6:])
    pycolmap.match_image_pairs(db, pairing_options=o, matching_options=m)
else:
    d = pycolmap.Database.open(db); im = {i.name: i.image_id for i in d.read_all_images()}; D = {}
    for k, i in im.items():
        x = d.read_descriptors(i); x = np.asarray(getattr(x, "data", x)).astype(np.float32)
        D[k] = x / np.linalg.norm(x, axis=1, keepdims=True)
    if mode == "flann":
        def ix(x):
            f = cv2.flann_Index(); f.build(x, dict(algorithm=1, trees=4)); return f
        with ThreadPoolExecutor(n) as ex: I = dict(zip(D, ex.map(ix, D.values())))
        def f(p):
            a, b = p
            j, d2 = I[b].knnSearch(D[a], 2, params=dict(checks=48)); i, _ = I[a].knnSearch(D[b], 1, params=dict(checks=48))
            r = np.arange(len(j)); ok = i[j[:, 0], 0] == r
            return keep(r[ok], j[ok, 0], 1 - d2[ok, 0] / 2, 1 - d2[ok, 1] / 2)
    else:
        f = lambda p: np_match(D[p[0]], D[p[1]])
    with ThreadPoolExecutor(n) as ex:
        for (a, b), m in zip(P, ex.map(f, P)):
            if len(m) >= 15: d.write_matches(im[a], im[b], m)
    d.close(); print("matched %.1f" % (time.time() - t), len(D[P[0][0]]), "features")
    pycolmap.verify_matches(db, pl)
c = sqlite3.connect(db)
print("BENCH", mode, "%.1f s" % (time.time() - t), len(P), "pairs, inliers", c.execute("select sum(rows),count(*) from two_view_geometries where rows>0").fetchone(), flush=True)
