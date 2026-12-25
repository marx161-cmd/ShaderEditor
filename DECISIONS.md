# ShaderEditor: the owner's CLOSED decisions (shelf, sidecar programs, widget)

Read this BEFORE designing, briefing an agent, or naming a risk. A point listed here is decided: do not re-derive it,
do not raise it as open, do not ask him again. Detail and history: `SHELF_STATE.md` (this folder) and
`/home/comrade/builds/android/powder-spike/STATE.md` (sections of 2026-12-25). New decisions are appended here the
moment he makes them, with his words. Started 2026-12-25 13:48 after he rightly asked why decided things were being
re-derived.

## Shelf
1. The shelf is a real Android overlay window owned by the app (buttons, sliders, pop-out menus), never drawn in GLSL.
2. Trigger: no invisible edge strip. A tile in the Lawnchair edge dock toggles it by an intent.
3. The list in the shelf is his OWN picked list, never the full shader list (no test shaders in it).
4. Under the list: the running wallpaper's own controls, built from what the shader DECLARES. The shelf only sets
   values the shader reads; no switchable code paths in phone GLSL.
5. OUT: colour pickup from `#define NAME vec3(...)` lines, an fps setting.
6. IN: what the wallpaper reports (status files, model text, scores) and the live row (fps, frame time, memory, GPU %
   and clock, temperature, NPU %), computed as our Termux btop does. Readouts update only while the shelf is open.
7. Access is NOT an open point: ShaderEditor (`com.termux.shadereditor`) has the same UID 1000 and the same SELinux
   label (system_app) as Termux; "ShaderEditor is also Termux" (owner 12-25). It may read Termux's files and the
   world-readable GPU / NPU / thermal counters. No root needed.
8. A general "restart this wallpaper" button in the shelf's fixed part; a momentary button control kind.
9. Settings that live on multi-finger taps move into the shelf, per wallpaper:
   - Orrery: colours, modes and the autopilot toggle go into the shelf; their taps are deleted.
   - Worms (latest = the ...-splat version, not a separate wallpaper) and ember box (owner 12-25 13:52, REPLACES the
     "tap binding" design of 03:25): the shader KEEPS its own tap recognition and colour state, untouched. The shelf
     only gets colour buttons that "trigger the same thing that the taps trigger": pressing the colour it already
     shows changes nothing, pressing another switches to it. The shelf does not track or show the current colour;
     "they don't need to agree". ShaderEditor does not listen to the tap. "Way more complicated than it needs to be"
     was his verdict on the shared-value design: do not bring it back.
   - Ink pet: colours / modes into the shelf.
   - Gestures that are PLAY stay on the glass (swipe kick, knock, back tap).
   - Ring box: not now.
10. The shelf becomes the standard for our apps, built PER APP, linked to each app as directly as possible. NO shared
    module. Kept as uniform as possible in look and behaviour. Each app gets the same kind of dock trigger.
    All notifications stay (he blocks one in Android if he does not want it). (12-25 13:24 / 13:34)

## Programs (the phone brains, the toybox core, later REBOUND)
11. Programs stay SEPARATE programs. ShaderEditor starts a wallpaper's program when that wallpaper is picked and ends it
    when another is picked; this replaces start scripts and Cybersyn triggers. "If ShaderEditor calls it, it's still
    part of ShaderEditor ... and ShaderEditor can close it." In-process loading is not the route.
12. They run as ShaderEditor's SIDECAR and must be accessible from ShaderEditor. They were never required to live inside
    Termux's home; Termux's shell and environment may be used because ShaderEditor is a Termux app. (12-25 13:45)
13. Programs must end when ShaderEditor is killed.
14. Data travels as the music input does: mmap'd file + seqlock, every frame. The toybox grid is the same pattern.
15. Shelf controls reach a program as extra entries in the EXISTING `.in.bin` input block next to the touches. No
    separate control file. A picked photo: only its path.
16. No delta / prediction coding of the grid. Kept: send nothing when nothing changed; only changed rows.
17. Heartbeats exist only because of files; what the shaders read stays one to one.
18. Integration of the brains comes BEFORE more shelf-to-brain work.
19. Model brains keep running from /data/local/tmp.

19a. REBOUND moves into ShaderEditor together with the brains, as a sidecar program (owner 12-25 14:35: "rebound was
    also supposed to move into ShaderEditor with the brains"). Not a "later" item.

## Widget
20. Pinned readouts (score, pilot state, values changing about once a second) go into a ShaderEditor home-screen
    WIDGET. "The widget should get UI if declared": it shows what the running wallpaper declares for it. (12-25)

## Process
21. Review of an agent's build before install, and removing a wallpaper's old start triggers in the same step as moving
    it to the program host: already decided, not to be asked again.

## Shelf layout (added 2026-12-25 15:58)
22. The wallpaper list in the shelf is a dropdown under the title (running wallpaper's name); the freed room goes to
    info and controls. (owner 12-25: "can we have the shader picker be a dropdown and use more space for info and controls")
