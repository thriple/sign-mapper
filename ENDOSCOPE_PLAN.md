# Endoscope mapping: plan

_2026-12-28. Built: recording on the phone (step 0), glare in matching (part of step 2) and the light in training (step 4);
the desktop part tried on two real clips (DECISIONS.md "Endoscope videos"), the phone part not yet. Scope of the work (user): record over USB-C, save to Movies, then process like any other
video. No ARCore, no joining to scans. For the user's new endoscope (own light control). Targets: car engines, under a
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

**Going into tight spaces, between things, is the purpose (user, 2026-12-28).** So the test that counts is a path from
outside, through a gap, to the inside and back, not one object filmed all round (that clip is only a comparison). The
first dark clip broke exactly at the way in (DECISIONS.md "Endoscope videos"): holding the path together there comes first.

## Steps

**0. Record the endoscope in Memap on the phone (user, 2026-12-28). Built, untested on the phone.** "Endoscope video (USB-C)" in the Scans tab: plug into
USB-C, allow the camera, see the live picture, Record / Stop. Saves an MP4 at the scope's largest size and a high
bitrate, no sound, to Movies/Memap, with Share; the desktop opens it with Open video…, so no new file format.
The scope has no microphone. Also: a clock, a clear message when the scope is unplugged (the clip so far is kept), and the screen stays on.
- Library: UVCAndroid 1.0.13 (`com.herohan:UVCAndroid`, Maven Central, Apache-2.0; bundles libusb/libuvc under their
  own licences). Checked: its arm64 libraries are built for 16 KB pages and it has a video recorder. No root needed.
  Its manifest asks for all-files access, storage and microphone: strip those (`tools:node="remove"`). minSdk 21, ours is 29.
- Not used: Camera2's external cameras. Found nothing that confirms Pixels offer USB cameras to other apps that way.
- Only standard camera requests: open, choose size, stream. No vendor controls or register writes (the old scope died
  after those).
- The scope fills the USB port: it runs on the phone's battery and the phone can't charge by cable meanwhile.
- Can only be compiled on GitHub and tested on the user's phone. *Check: a 60 s clip plays, has the scope's full size, no
  long gaps between frames, and opens in Memap Desktop; unplugging mid-recording keeps the clip.*

**1. Test clip first (no code).** Clips of 30-60 s, recorded with step 0, or whatever app shows the picture now, opened with
Open video…: an engine bay part, under the stove, a pipe, and a printed page (for the lens). The engine part twice:
scope light off with a lamp standing still, then scope light on low. This tells us which of
the problems above are real. *Check: share of frames placed, and does the point cloud look like the thing?*
Go on if at least one clip places over 70% of its frames. If none does, steps 2 and 3 come before anything else.

**2. Matching. Built: glare is left out of matching, and lens clearance shrinks in tight places; both for every video,
no choice to make.** Only if the test clips need it: mask a black border; even out brightness for
matching only; learned matching (ALIKED + LightGlue); denser frames; the lens
solved once from the printed page clip and reused. *Check: more frames placed than in step 1 on the same clips.*

**3. Depth maps, for a solid point cloud.** COLMAP gives only scattered points. Run a one-picture depth model on each
frame (Depth Anything V2 Small: Apache-2.0, and ONNX Runtime is already shipped), scale each map to the frame's
COLMAP points, drop what neighbouring frames disagree with, and fuse with the code that fuses ARCore depth
today. The result feeds the point cloud, the splats' start, and the depth loss. *Check: hide a fifth of the COLMAP points and
measure the depth error at them; keep it only if splats score better on held-out frames.*

**4. The light in the trainer. Built for every video (DECISIONS.md "Endoscope videos").** Each splat's colour is multiplied by a brightness for that view: a steady part (lamps,
daylight) plus the scope's part, whose strength is learned for each frame, so off, on, mixed and turning the dimmer
mid-video all fit. The scope's part falls with distance
squared from the camera, times a fixed fall-off toward the picture's edges, times the per-photo exposure
the trainer already learns. Viewing then uses even light. *Check: held-out frames with
and without it, same steps and seed, on the light-on and light-off clips of the same part; the light-off one must not
get worse.*

**5. Size and direction.** Real size from one known length with Measure (built): pipe diameter, a bolt head, or a small
printed scale left in view. Add "turn upright" by picking a floor or an axis.

**6. Pipes, only if wanted after step 1.** Moving straight down a repetitive tube is the hardest case: size and
direction drift. Knowing the inner diameter lets the solver hold the wall to a cylinder. Extra: an unrolled flat picture
of the wall with distance along it, which may be more useful than splats.

**7. Extras on the phone, last.** "Too fast / too dark / glare" hints while recording. ARCore can't track the tip, so no
live map.

## Expected results

- **Engine bay, under a stove**: the best bets. Plenty of edges and room to move sideways.
- **Pipes**: a short stretch with rust or joints should work; clean plastic probably won't.
- **Pond**: only in clear water, and filmed under water throughout. Water bends light at the lens; one lens fit made
  from under-water footage absorbs much of it at a steady distance. Murk and moving plants can't be fixed.
- **Accuracy**: shape should be good, size only as good as the length given. To be measured, not promised.

## How to film

Going in: slow down at the opening, and sway a little side to side on the way through, so the outside and the inside are
seen together for a few seconds. Sideways movement is what gives depth; straight forward gives little. Slow, about a hand's width in five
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
