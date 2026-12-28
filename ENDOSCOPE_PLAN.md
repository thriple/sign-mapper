# Endoscope mapping: plan

_2026-12-28. Not started. For the user's new endoscope (own light control). Targets: car engines, under a
stove, pipes, short dips in a pond._

## The idea

An endoscope video is a video: Memap Desktop already picks the sharp frames, works out the camera
positions, and trains splats (`desktop/video/video.py`). No ARCore is involved, so depth has to come from the
pictures. The mode is that pipeline with five things changed, each because an endoscope breaks an assumption:

| What's different | What it breaks | Change |
|---|---|---|
| The light moves with the camera | A surface gets darker as you back off; splats have fixed colours, so they grow haze to explain it | Model the light in training (step 4) |
| Glare on wet or shiny metal | Highlights slide over the surface and get matched as if they were detail | Mask blown-out spots in matching and training (step 2) |
| Low detail, small dim picture | Too few matches, lost cameras | Learned matching, which is already in the app for phone scans (step 2) |
| Walls right beside the lens | Training keeps 0.5 m of the nominal 2 m clear in front of each camera (`lens-clearance`), except near starting points: it could delete the pipe wall | Scale it down for this mode (step 2) |
| The scope rolls | "Up" is guessed from the cameras being level | Let the user turn the result (step 5) |

**The mode must work with the scope's light off, on, or mixed with other light (user, 2026-12-28: "might need the
lights in some situations, so flexibility is key").** The light can be dimmed or switched off, and off with a lamp
standing still is easiest, so that's the filming advice where it fits, not a requirement. No setting to pick: glare
masking only acts where there is glare, and training learns how strong the scope's light is (step 4).

## Steps

**1. Test clip first (no code).** Clips of 30-60 s, recorded with whatever app shows the picture now, opened with
Open video…: an engine bay part, under the stove, a pipe, and a printed page (for the lens). The engine part twice:
scope light off with a lamp standing still, then scope light on low. This tells us which of
the problems above are real. *Check: share of frames placed, and does the point cloud look like the thing?*
Go on if at least one clip places over 70% of its frames. If none does, steps 2 and 3 come before anything else.

**2. "Endoscope" choice when opening a video.** Mask glare and any black border; even out brightness for
matching only; learned matching (ALIKED + LightGlue); denser frames; smaller lens clearance; the lens
solved once from the printed page clip and reused. *Check: more frames placed than in step 1 on the same clips.*

**3. Depth maps, for a solid point cloud.** COLMAP gives only scattered points. Run a one-picture depth model on each
frame (Depth Anything V2 Small: Apache-2.0, and ONNX Runtime is already shipped), scale each map to the frame's
COLMAP points, drop what neighbouring frames disagree with, and fuse with the code that fuses ARCore depth
today. The result feeds the point cloud, the splats' start, and the depth loss. *Check: hide a fifth of the COLMAP points and
measure the depth error at them; keep it only if splats score better on held-out frames.*

**4. The light in the trainer.** Each splat's colour is multiplied by a brightness for that view: a steady part (lamps,
daylight) plus the scope's part, whose strength is learned for each frame, so off, on, mixed and turning the dimmer
mid-video all fit. The scope's part falls with distance
squared from the camera, times a fixed fall-off toward the picture's edges, times the per-photo exposure
the trainer already learns. Viewing then uses even light, or a "headlamp" switch. *Check: held-out frames with
and without it, same steps and seed, on the light-on and light-off clips of the same part; the light-off one must not
get worse.*

**5. Size and direction.** Real size from one known length with Measure (built): pipe diameter, a bolt head, or a small
printed scale left in view. Add "turn upright" by picking a floor or an axis.

**6. Pipes, only if wanted after step 1.** Moving straight down a repetitive tube is the hardest case: size and
direction drift. Knowing the inner diameter lets the solver hold the wall to a cylinder. Extra: an unrolled flat picture
of the wall with distance along it, which may be more useful than splats.

**7. Live on the phone, last.** Recording from the endoscope inside Memap (USB video), with a "too fast / too dark /
glare" hint, then export to the desktop. ARCore can't track the tip, so no live map. Not needed until then: other
apps record.

## Expected results

- **Engine bay, under a stove**: the best bets. Plenty of edges and room to move sideways.
- **Pipes**: a short stretch with rust or joints should work; clean plastic probably won't.
- **Pond**: only in clear water, and filmed under water throughout. Water bends light at the lens; one lens fit made
  from under-water footage absorbs much of it at a steady distance. Murk and moving plants can't be fixed.
- **Accuracy**: shape should be good, size only as good as the length given. To be measured, not promised.

## How to film

Sideways and around, not only forward: depth comes from the sideways movement. Slow, about a hand's width in five
seconds. Overlap everything, end where you began. Scope light off and a lamp or two standing still wherever that
works; otherwise the scope's light low and at one setting. Stay in the scope's focus range. Don't twist the cable on purpose.

## Sources

- Light in splats: PR-ENDO (arxiv.org/abs/2411.12510) models the light at the camera; ColIAGS (arxiv.org/abs/2510.18739)
  argues direction matters as well as distance. Both are about colonoscopy, so untested on metal.
- Pipes: cylinder-constrained structure from motion with an endoscope beat COLMAP on all its test scenes, less scale
  drift (arxiv.org/abs/2006.10383). Unrolled pipe pictures: strathprints.strath.ac.uk/id/eprint/79962.
- Learned features beat SIFT on endoscopy video (arxiv.org/abs/2602.04108).
- Water: the lens fit absorbs refraction to some extent, best at a fixed distance (Pedersen et al., CVPR workshops 2018).
- Depth Anything V2: Small is Apache-2.0, larger ones non-commercial. Read from search summaries, not the full papers.
