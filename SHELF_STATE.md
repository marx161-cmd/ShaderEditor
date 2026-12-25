# Wallpaper shelf -- state (ShaderEditor v156 / 2.36.30)

Design (closed decisions): `~/builds/android/powder-spike/STATE.md`, section "2026-12-25 02:10: controls shelf" and the
02:20 / 02:25 / 02:28 notes under it. Built by a Claude agent on 2026-12-25 after the owner's go (~02:30); APK built 02:31, installed 02:32.

## What it is

A pull-out panel on the RIGHT edge of the phone, owned by ShaderEditor (the live wallpaper). A real Android overlay
window with real views (not drawn in GLSL). Dark glass, thin red border, two cut corners (the music player shelf's
look), teal / red text, system font.

How he opens it: edge dock (Quick tap, or the home-screen bottom-edge zones) -> the red wallpaper tile at the end of
the app strip -> the dock closes and the shelf slides in from the right. Same tile again (or the x, a tap outside the
panel, opening an app, screen off) closes it.

Top to bottom:
1. **wallpapers** = his picked list. Tap a row = switch to that wallpaper (same code path as SET_WALLPAPER, in-place
   swap). `▶` + red bar = the running one. HOLD a row = picker for that row: remove this row / move up / move down,
   a filter field, then ALL shaders newest first with age ("today", "3d", "2w", "4mo"); tap one = it goes in that row.
   Last row "+ add" = the same picker, appends a row. A shader that no longer exists shows as `✕ name (missing)`.
2. **controls** = what the running wallpaper declares (format below). Only shown when it declares some.
3. **report** = a text file the wallpaper declares, re-read every second while open (monospace, several lines).
4. **live row** (two-three small lines, updated once a second ONLY while open): `fps  frame ms  worst ms  ·  GPU MHz` /
   `GPU % (uid 1000 %)  GPU °C  ·  batt °C  ·  mem MB  ·  NPU %` (NPU only when it did any work that second).

## Where things are

- Code: `app/src/main/java/com/termux/shadereditor/service/WallpaperShelf.java` (window + views),
  `ShelfList.java` (picked list), `ShelfControls.java` (declarations + values), `ShelfStats.java` (live row, btop maths),
  `receiver/WallpaperControlReceiver.java` (intents), hooks in `ShaderWallpaperService.java` (visibility, source,
  frame stats) and `opengl/ShaderRenderer.java` (frame counter, `u_ctl_*` uniforms set every frame).
- Picked list: ShaderEditor's own prefs `/data/data/com.termux.shadereditor/shared_prefs/wallpaper_shelf.xml`, key
  `picked`, one `id<TAB>name` line per row. id = ShaderDao's numeric id (`files/shader_meta/index.properties`), kept when
  a shader is renamed in the editor; name = last name seen (shown for a missing row; if the id is gone but a shader with
  that name exists, the row re-binds to it).
- Control values: prefs `wallpaper_shelf_values.xml`, key `<shader id>.<control id>` (kept per shader across restarts).

## Intents (sender needs WRITE_SECURE_SETTINGS: adb shell, UID 1000 / Termux, Lawnchair has it granted)

    am broadcast -n com.termux.shadereditor/.receiver.WallpaperControlReceiver -a com.termux.shadereditor.action.TOGGLE_SHELF [--ez open true|false]
    am broadcast -n com.termux.shadereditor/.receiver.WallpaperControlReceiver -a com.termux.shadereditor.action.SHELF_ADD --es shader <file name>

SHELF_ADD appends a row (scripts; it replaced the dock's `shader-menu-sync slot <n> <name>`). Logcat tags
`WallpaperShelf` (open / close / switch / row changes) and `WallpaperControl`.

## Declaration format (in the shader source, one line each, source order, max 16)

    #define SHELF_CHOICE_<id> <Label>: <option> | <option> | ...   -> uniform int   u_ctl_<id>;   0 = first option
    #define SHELF_SLIDER_<id> <Label>: <min> <max> <start>          -> uniform float u_ctl_<id>;
    #define SHELF_TOGGLE_<id> <Label>[: on]                           -> uniform int   u_ctl_<id>;   0 / 1, ": on" = starts on
    #define SHELF_STATUS <file>      shown as the report; bare name = ~/.shader/feeds/<file>, "~/..." = Termux home

- `<id>`: letters and digits, start with a letter, no double underscore (GLSL reserves `__`).
- Label / option text: letters, digits, spaces and `_ - . , : | / + * % ( )`; `_` is shown as a space. No quotes or
  apostrophes (the GLSL preprocessor rejects them even in an unused #define), no non-ASCII.
- The shelf only sets VALUES (uniforms every frame, never a recompile, never a switched code path). The shader must not
  #ifdef on them (PowerVR rule): pick by index with `mix` / `step`, scale by the toggle.
- Without `SHELF_STATUS`, a `#define FEED <name>` shader shows `~/.shader/feeds/<name>.status` when it exists (the
  control notification's file, v116), so the orrery / ringbox reports appear without touching those shaders.

Test shader: `shelf_test` (source `~/builds/amd/shader-backdrop/phone-import/shelf_test/shelf_test.glsl`, on the phone
`~/shaders/shelf_test.glsl` + report `~/.shader/feeds/shelf_test.status`): one CHOICE (colour: teal / red / white / gold),
one SLIDER (speed 0..3), one TOGGLE (stripes), FPS_CAP 30. Not selected and not in his list: to try it, open the shelf,
"+ add", type `shelf` in the filter, tap `shelf_test`, then tap its row.

## Migration (2026-12-25 02:33)

The 10 dock slots (Lawnchair prefs `shader_menu.xml`, `slot_0..slot_9`) were read once with `adb shell su -c` and seeded
in slot order with SHELF_ADD: binary_orrery_hole_feed_ds3 (350), threebody2 (391), worms-fable-v16-splat (404),
goo_tunnel_squish5 (381), ringbox_phone (273), chladni_box (402), mind_slow (418), ink-pet-o-noswing (420),
emberbox-split-v14-stems (388), binary_orrery_feed (294). Copy of the old prefs file:
`/home/comrade/tmp_flash/way-back/lawnchair-shader_menu-20261225.xml`.

## Verified (2026-12-25, without his screen)

- v156 installed 02:32:33 (`blazer-sysapp-update`); the install reset the wallpaper to the image wallpaper, RELOAD_WALLPAPER
  put ShaderEditor back with the same shader (id 350); orrery brain restarted with stop_brain only, one brain, auto ON.
- TOGGLE_SHELF by intent, twice: 02:33:10 opened and closed itself after 146 ms (no reason logged: almost certainly his
  own tap outside the panel; he was typing in another app, which closes the shelf by design); 02:34:02 opened,
  `dumpsys window`: `WallpaperShelf` window, UID 1000, TYPE_APPLICATION_OVERLAY, gravity END|CENTER, isOnScreen=true,
  isVisible=true, has surface; closed by `--ez open false` at 02:34:04, window gone. The 1 s tick ran (sysfs reads seen).
- Picked list seeded: all 10 names found, ids stored.
- Lawnchair `16.Dev.(8ef4dbf)` installed 02:49:32 (user app, `adb install -r`; same signer as before; grants
  WRITE_SECURE_SETTINGS + DUMP and overlay permission kept; still the home app; wallpaper still ShaderEditor). Dock tile
  = TOGGLE_SHELF (Lawnchair `acc86b2`). The tile tap itself is NOT tested (no taps allowed on his screen).
- Removed on the phone 02:50: `~/bin/shader-menu-sync` (+ 2 .bak copies), `~/.termux/tasker/shader-menu-sync.sh`,
  Lawnchair `shared_prefs/shader_menu.xml`; copies in `/home/comrade/tmp_flash/way-back/shader-menu-sync-20261225/` and
  `/home/comrade/tmp_flash/way-back/lawnchair-shader_menu-20261225.xml`. The Cybersyn task "Shaders: refresh dock list"
  (id 210) still exists: Cybersyn has no delete command; delete it in the Cybersyn app (it has nothing left to run).

## Way back

- ShaderEditor: `blazer-sysapp-update install com.termux.shadereditor /home/comrade/tmp_flash/way-back/ShaderEditor-v155-2.36.29.apk`
  (then RELOAD_WALLPAPER; never `rollback`).
- Lawnchair: `BLAZER_SYSAPP_INSTALL_OK=1 adb -s 100.69.13.12:5555 install -r -d /home/comrade/tmp_flash/way-back/Lawnchair-16.Dev.6bf7100-20261127-installed.apk`
  (the old shader page would be empty: its prefs file was deleted).

## NOT verified (only his hands / eyes)

- The look, the slide, row heights, whether 288 dp is a good width.
- Tap a row switches; hold opens the picker; filter field + keyboard; add / remove / move.
- The controls on `shelf_test` changing the picture live; the report box text; the live row's numbers.
- Opening over the home screen (wallpaper visible) and closing when an app opens / screen goes off.
- The dock tile (Lawnchair) sending the toggle -- see the Lawnchair section in docs-consolidated/60-pixel-blazer.md.

## Open points / known limits

- **SELinux**: the GPU (`uid_time_in_state`) and NPU (`tpu_usage`) reads log `avc: denied ... system_app ... sysfs`
  with `permissive=1` once a second while the shelf is open. They work only because SELinux is permissive on this ROM.
  An enforcing ROM needs a sepolicy allow (system_app -> sysfs / sysfs_edgetpu read) or the GPU / NPU figures vanish
  (the shelf then just leaves them out).
- A tap anywhere outside the panel closes it (so drawing on the wallpaper after picking a chip closes the shelf; the
  touch still reaches the wallpaper). Say if it should stay open instead.
- Opened over an app (wallpaper hidden), it closes when the app on top changes (checked once a second).
- Control values are not sent to FEED brains (only uniforms). Add when a brain-driven wallpaper needs them.
- No existing wallpaper declares controls yet (decided: not in this round). First real user: the falling-sand toybox.

## NEXT ROUND, agreed with the owner 2026-12-25 03:25 (NOT built; starts after the neuron wallpaper's ask mode is installed)
Move settings that live on multi-finger taps into the shelf. Per wallpaper, first write the list of its current
gestures and let the owner strike what should not move.
- Orrery (binary_orrery_hole_feed_*): colours, modes AND the autopilot toggle go into the shelf (owner: "mostly have that
  on forever"); their taps are deleted. The brain reads the taps today -> needs the shelf-to-brain path.
- Worms (latest = the worms-...-splat version; "splat" is NOT a separate wallpaper) and the ember box: the COLOUR toggle
  stays on its tap AND is in the shelf (owner: live toggling mid-song). Claude's design for "both": the control declares a
  tap binding and ShaderEditor itself advances the value on that tap, so the shelf always shows the truth and the shader
  only reads `u_ctl_<id>` (tap detection leaves the GLSL). Other modes of these two: shelf only.
- Ink pet: colours / modes into the shelf.
- A general "restart this wallpaper" button in the shelf's fixed part (asked for the Chladni plate, useful everywhere);
  plus a momentary button control kind for per-shader actions.
- Gestures that are PLAY stay on the glass (swipe kick, knock, back tap).
- Ring box: NOT now. Owner: least important, still broken, runs older code with the "magic lasers" someone put in.
- 2026-12-25 03:33 OWNER: the neuron wallpaper's ask mode and the shelf-to-brain FILE path are STOPPED ("that's wasted
  work, let's first integrate stuff"): the brains move inside ShaderEditor first, then controls reach them in memory.
  Consequence for the round above: everything that needs a BRAIN to read a control (orrery autopilot toggle, orrery taps
  the brain reads, ask mode) waits for the integration. Shader-only parts (worms / ember colour on tap + shelf, ink pet,
  the general restart button) do not depend on it.
- Parked pieces (text / photo / button control kinds, interim .ctl file): branch `ask-mode-parked` c053127; what exists and what is missing: `~/builds/amd/mind-net/STATE.md` "ASK MODE — PARKED 2026-12-25 03:33".

## 2026-12-25 13:24 OWNER DECISION: the shelf becomes a standard for our apps, built PER APP
- He wants the pull-out shelf in more of our apps (named: Plenum = its last window in the shelf; extra menu points and
  the i3 menu for another app, name unclear from dictation: "Diana", to be confirmed).
- NO shared shelf module. Each app gets its own shelf, linked to that app as directly as possible (Claude proposed a
  shared module; he said no). Do not reopen.
- Nothing built for other apps yet; no go for agents yet.
