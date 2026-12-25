# Wallpaper shelf -- state (ShaderEditor v156 / 2.36.30 installed; v157 / 2.36.31 BUILT on branch `shelf-inputs-host`, NOT installed)

> **v157 (2026-12-25 13:33, branch `shelf-inputs-host`, not on master, not on the phone):** the shelf's remaining input
> kinds (text / photo / button), a restart button, control values in the `.in.bin` input block, and the PROGRAM HOST.
> Section "v157" at the end of this file; everything above it describes v156 as installed.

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
- **SUPERSEDED 2026-12-25 ~13:55 by the owner (section "Colour buttons for worms + ember box" at the end): no tap
  binding, ShaderEditor does not listen to the tap; the shelf only triggers what the tap triggers.** Old text:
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

## v157 / 2.36.31 (branch `shelf-inputs-host`, built 2026-12-25 13:33 by a Claude agent; NOT installed, NOT on master)

APK: `app/build/outputs/apk/release/app-release.apk` (signed with the usual release key; still needs
`blazer-repack-privapp ... --privileged` + `blazer-sysapp-update install` like every build). Plan it follows:
`~/builds/android/powder-spike/STATE.md` "2026-12-25 ~03:40-03:50", points 1, 2, 3.

### 1. Shelf inputs (finished from branch `ask-mode-parked` c053127)

New declaration lines (same rules as above: id letters / digits, no `__`, no quotes, ASCII):

    #define SHELF_TEXT_<id>   <Label>[: <hint>]   text field + "send"; no uniform (GLSL has no strings)
    #define SHELF_IMAGE_<id>  <Label>             "pick" opens the system photo picker, "clear" drops it
                                                   -> uniform int u_ctl_<id>  (1 = a photo is set)
    #define SHELF_BUTTON_<id> <Label>             "press" -> uniform int u_ctl_<id> = presses so far (kept per shader);
                                                   a shader / program acts when the count changes

- TEXT: the value changes only on "send" (or the keyboard's send key), never per keystroke.
- IMAGE: `ShelfPhotoActivity` (invisible) opens the picker; the shelf closes first (the picker hides the wallpaper
  anyway: reopen it after picking). The photo is copied as JPEG, long side at most 1024 px, EXIF rotation applied, to
  `~/.shader/feeds/<feed>.<id>.jpg` (`shader<n>.<id>.jpg` without a FEED); a photo picked after the wallpaper changed
  is dropped. Only the PATH travels (plan point 3).
- RESTART: a `⟳` in the shelf's head (every wallpaper): restarts the wallpaper's program (if it has one) and reloads its
  source (same path as RELOAD_WALLPAPER).
- Values for the PROGRAM: the parked `feeds/<feed>.ctl` file is REMOVED (code gone, no switch). Instead the existing
  return file `~/.shader/feeds/<feed>.in.bin` is now input version **5** with a SHELF block (only a FEED shader has a
  return file). The block is the LAST 4624 bytes of the file (after the FEED_EXPORT blobs), so readers of version 1..4
  (ringbox / orrery brains walk to the blob table) are unaffected. Written inside the same seqlock as the touches,
  rewritten only when a value changed. Layout (little endian; code `opengl/ShelfBlock.java`):

      +0    u32 magic "RBS1" (0x31534252)
      +4    u32 number of controls (0..16, source order)
      +8    u32 change counter (bumps on every value change and every source load)
      +12   u32 0
      +16   16 entries x 32 bytes: char id[16] (ASCII, zero padded, cut at 15) | u32 kind | f32 value | u32 text bytes | u32 0
      +528  16 text slots x 256 bytes, UTF-8, length in the entry, cut at 256 on a character edge
      kind: 0 choice (index), 1 slider, 2 toggle, 3 text (text = the text), 4 image (value 1 = set, text = JPEG path),
            5 button (value = presses so far)

  Reader: `if version >= 5: block = file[len(file) - 4624:]`, check the magic.

### 2. Program host (plan points 1 + 2; code `service/ProgramHost.java`)

Declaration, one line in the shader:

    #define HOST_PROGRAM <command line>      e.g.  #define HOST_PROGRAM ~/bin/orrery-brain --auto

- Run by Termux's `sh -c` (fallback `/system/bin/sh`) with Termux's HOME / PREFIX / PATH / TMPDIR (+ LD_PRELOAD
  libtermux-exec when present), working dir = Termux home, as ShaderEditor's UID 1000. Output (stdout + stderr) goes to
  `~/.shader/programs/<key>.log`, replaced at every start; `<key>` = the FEED name, else `shader<id>`.
- START when the live (non-preview) wallpaper's source declaring it is loaded (pick, SET_WALLPAPER, RELOAD, boot).
  STOP when a wallpaper without it (or with a different command line) is loaded, or when ShaderEditor stops being the
  wallpaper (engine destroyed). The next wallpaper with the SAME command line keeps the running program. Hidden
  wallpaper (app on top, screen off) = the program keeps running (brains already pause on the visible flag).
- The GUARANTEED END: the program runs under a tiny `/system/bin/sh` wrapper (`ProgramHost.WRAPPER`) whose stdin is a
  pipe from ShaderEditor. The wrapper starts the program in its own session / process group (`/system/bin/setsid`)
  and blocks reading stdin. Stop = ShaderEditor closes the pipe; ShaderEditor dying in ANY way (crash, force-stop,
  SIGKILL, low-memory kill) = the kernel closes it. Either way the wrapper sends SIGTERM to the whole program group,
  waits up to 2 s, then SIGKILL, and removes the pid file. Second net: `~/.shader/programs/<key>.pid` ("wrapperpid
  groupid"); a new start first ends a leftover group whose wrapper is still alive (checked: its /proc cmdline holds
  the marker `shadereditor-program`). (Android also kills an app's child processes in its cgroup when the app dies.)
- A program that ENDS BY ITSELF is started again by the feed's stale wake-up (visible, no feed step for 3 s, at most
  every 15 s): for a wallpaper with HOST_PROGRAM the Cybersyn trigger `feed_<name>` is NOT sent any more. Without a
  FEED there is no wake-up: the shelf's `⟳` restarts it.

### Design choices made where the plan was open (Claude agent, 2026-12-25)

1. Shelf block placed at the END of `.in.bin` (not before the blobs) so the version 4 brains keep working unchanged.
2. Declaration name `HOST_PROGRAM` (not `PROGRAM`, to avoid clashing with shader macros); free command line, run by sh.
3. Same command line on the next wallpaper = keep running (orrery variants share one brain); otherwise stop + start.
4. Program runs on while the wallpaper is hidden; only a wallpaper change or ShaderEditor's end stops it.
5. Auto-restart only through the existing stale wake-up (15 s pace); no crash counter.
6. End guarantee = stdin pipe + wrapper (no native code / no prctl): tested on comrade, see below.
7. No duplicate check against programs started the OLD way (Termux:Boot, Cybersyn, scripts): moving a wallpaper to
   HOST_PROGRAM means removing its old start triggers at the same time, or there will be two brains.
8. Shelf-to-program values only for FEED shaders (they are the ones with a return file).

### Verified on comrade (2026-12-25 13:33)

- `./gradlew :app:testDebugUnitTest` for the new tests: ShelfBlockTest 4/4 (layout, offsets, id cut, UTF-8 cut, more
  than 16), ProgramHostTest 4/4 (HOST_PROGRAM parse, key, wrapper argument list, pid file), ShelfControlsParseTest 2/2
  (TEXT / IMAGE / BUTTON / old kinds).
- `python3 -I app/src/test/scripts/program_host_wrapper_test.py <empty dir>`: the real wrapper string under bash and
  busybox sh, program = 2 processes in its group: end by stdin close, by SIGTERM, and by SIGKILL of the process holding
  the pipe -> group gone, wrapper gone, pid file gone (0.02-0.14 s); a program ignoring SIGTERM is SIGKILLed after ~2 s.
- `./gradlew :app:assembleRelease` BUILD SUCCESSFUL, versionCode 157 / 2.36.31, release signer.

### NOT verified (needs the phone)

- Anything on the device: the new shelf rows (text field + keyboard in the overlay, photo picker round trip, press
  chip, ⟳), the photo copy, the SHELF block seen by a real brain, `u_ctl_` values of IMAGE / BUTTON in a shader.
- The program host on Android: mksh + toybox setsid behaviour (tested with bash / busybox only), exec of Termux
  binaries from ShaderEditor's process (same UID 1000 / system_app; SELinux permissive today), the end on a real
  force-stop / crash, the libtermux-exec preload. No wallpaper declares HOST_PROGRAM yet, so installing v157 changes
  nothing for the existing wallpapers except: their `.in.bin` grows by 4624 bytes and says version 5.
- Not built: the tap binding for worms / ember colour (NEXT ROUND: needs the per-wallpaper gesture list and the
  owner's strikes first), moving any brain to HOST_PROGRAM, the home-screen widget (plan point 6).

### Way back

- Not installed. If installed and bad: `blazer-sysapp-update install com.termux.shadereditor
  /home/comrade/tmp_flash/way-back/ShaderEditor-v156-2.36.30.apk` (the installed v156), then RELOAD_WALLPAPER; never
  `rollback`.
- Code: master is untouched; the branch can simply be dropped.

## 2026-12-25 ~13:45 OWNER DECISION: programs are ShaderEditor SIDECARS, not Termux programs
His words: the programs "need to be accessible from ShaderEditor and run as ShaderEditor sidecar"; "they weren't
mandatory inside Termux"; "ShaderEditor is also Termux" (package com.termux.shadereditor, same UID 1000 and same
SELinux label system_app as Termux: access to Termux files from the app is NOT an open point).
- Consequence (built, commit "program host: sidecar paths"): HOST_PROGRAM takes ANY path ShaderEditor can reach:
  `~/...` (Termux home), an absolute path (`/data/local/tmp/...` for the model brains,
  `/data/data/com.termux/files/home/.shader/programs/...` = a ShaderEditor folder), or a name on Termux's PATH. The
  host passes the command line through untouched; nothing in it assumes the Termux home (only its own log / pid files
  live in `~/.shader/programs/`). Termux's shell + environment stay (they are ShaderEditor's family).
- Tested on comrade: ProgramHostTest (absolute paths outside the Termux home parse and pass through unchanged) and the
  wrapper test with an absolute program outside any home (`PROG=<scratch>/outside/fakebrain`): ended by stdin close
  and by SIGKILL of the pipe holder, group gone, bash + busybox sh.
- What the existing brains need at run time (read on comrade only, nothing moved or rebuilt):
  - Rust brains are NDK builds (aarch64-linux-android26, `.cargo/config.toml` in shader-rust-inproc). The one phone
    build on comrade, `shader-rust-threebody/target/aarch64-linux-android/release/threebody-brain`, needs only
    bionic's libc / libm / libdl: runs as a sidecar as it is, from wherever it lies.
  - orrery brain (Rust, `~/orrery-brain/rust/orrery-brain --log`): started today by `ensure_brain.sh`, which sources
    `~/orrery-brain/pilot.env` (planner mode, live block, NPU dispatch dir). As a sidecar: HOST_PROGRAM must run it
    with that env (e.g. a two-line start script that sources pilot.env and execs the binary), and its in-process NPU
    planner needs the dispatch libs + linker namespace rule (`/data/local/tmp` = unrestricted namespace,
    docs-consolidated/90-ai-projects.md); the old Cybersyn autostart must go at the same time (or two brains).
  - Python brains (ringbox `brain.py`, older orrery): need Termux's python + numpy: fine as a sidecar (Termux route
    stays), via `~/../usr/bin/python3 ~/.../brain.py` or a start script.
  - Model brains in `/data/local/tmp` (mind-brain etc.): absolute path works; they need their own libs next to them
    as today (not checked in detail here).

## v158 / 2.36.32: HOME-SCREEN WIDGET (plan point 6; owner: "the widget should get UI if declared"), built 2026-12-25 13:55, NOT installed

Code: `service/WallpaperWidget.java` (AppWidgetProvider), `service/WidgetDecl.java` (declarations, pure),
`res/layout/widget_wallpaper.xml`, `res/xml/widget_wallpaper.xml`, `res/drawable/widget_glass.xml` + `widget_chip.xml`.
Add it once from the launcher's widget list ("ShaderEditor" -> "Wallpaper").

Declaration lines (shader source, one each, source order, same style as the shelf's):

    #define WIDGET_READOUT <Label>: <file> [<key>]   pinned readout, max 4. Shows the file's first non-empty line, or with
                                                    <key> the rest of the first line starting with <key> (a ":" or "="
                                                    after the key is dropped). File: bare name = ~/.shader/feeds/<file>,
                                                    "~/..." = Termux home, "/..." absolute. Text cut at 60 characters.
    #define WIDGET_CONTROL <id>                     a shelf control of this shader (SHELF_CHOICE / TOGGLE / BUTTON with that
                                                    id) as a widget button, max 3. Tap = next option (wraps) / flip / one
                                                    press: the SAME value the shelf sets (shelf and widget always agree).

Example: `#define WIDGET_READOUT Score: orrery.status score` + `#define WIDGET_CONTROL autopilot`.

- Look: the shelf's (dark glass #D9060A0C, 1 dp red border, red bold title, teal monospace readouts, teal outlined chips).
- Nothing declared = only the live wallpaper's name. Tap the name = open / close the shelf (same as the dock tile).
- UPDATES (choice: no periodic framework update, `updatePeriodMillis` 0, no service): the live wallpaper drives it.
  While the wallpaper is VISIBLE (= the home screen, where the widget is, can be seen) a 1 s tick on one background
  thread re-reads the readout files and pushes the views; it stops by itself when no widget exists, and does not run
  while the wallpaper is hidden. Also pushed at every wallpaper load and every control change (shelf or widget).
  Limit: on the lock screen or behind a see-through app the wallpaper also counts as visible (harmless: one small push
  a second). Widget kept by the launcher across ShaderEditor restarts (last pushed text) until the next push.
- Tested on comrade: WidgetDeclTest 4/4 (no declarations, limits 4 / 3, path forms, duplicate control, picking by key,
  60-character cut, button text + next value for choice / toggle / button). NOT tested: everything on the phone (adding
  it in Lawnchair, the look, the 1 s tick, taps on the buttons and the name, RemoteViews inflation).
- No shader declares WIDGET_ lines yet.

## Way back (v158)
Same as v157: `blazer-sysapp-update install com.termux.shadereditor /home/comrade/tmp_flash/way-back/ShaderEditor-v156-2.36.30.apk`
(installed version), then RELOAD_WALLPAPER; a placed widget then shows "can't load widget" until removed.

## Colour buttons for worms + ember box (owner decision 2026-12-25 ~13:55; shader variants BUILT, not on the phone)
His words: "The app currently has tap recognition on the screen in the shader as it should be. The only thing that the
worm and ember box pop out things need to do is to trigger the same thing that the taps trigger. They don't need to
agree." -> The TAP BINDING design (ShaderEditor advancing a value on the tap, shelf showing the truth) is DROPPED: it was
written by a Claude agent, never committed, and is deleted (no code in the app).
Built (plain SHELF_BUTTON controls, no new control kind, needs ShaderEditor v157+ for BUTTON):
- `~/builds/amd/shader-backdrop/shaders/mobile/worms_fable_v16_shelf.glsl` (from `worms_fable_v16_splat.glsl`): four
  buttons, one per colour pair of the 4-finger cycle: green + violet, red + green, red + magenta, violet + red. A press
  sets that pair + the cycle step (the next 4-finger tap goes on from there) + the switch blink, i.e. what the tap
  does; the pair already shown (either worm order) = nothing.
- `~/builds/amd/shader-backdrop/phone-import/emberbox_split_v14_shelf.glsl` (from `emberbox_split_v14_stems.glsl`):
  four buttons teal / red / split / fire = C_NEONSEL 0..3 (the tap's own state; the 1-beat crossfade runs as after a
  tap); the mode already shown = nothing.
- Both: taps, the hold + two-finger pick and the colour state are byte-for-byte unchanged (diff against the source has
  only added lines); a press is seen through the button's press count (`shelfPress`, state slots worms 211..214,
  ember 212..215, free before; the first sight only syncs, so a restart never replays a press). The shelf does not
  show which colour is current.
- Checked on comrade: `tools/se_split.py` + `glslangValidator` on every unit, 23 / 23 (worms) and 17 / 17 (ember) pass,
  same as the sources. NOT checked: PowerVR compile time (< 5 s rule; the change is ~20 lines of scalar code), the look.
- To push (main session): the two files above, as e.g. `~/shaders/worms-fable-v16-shelf.glsl` and
  `~/shaders/emberbox-split-v14-shelf.glsl`; they were made from comrade's sources: diff against the phone's current
  `worms-fable-v16-splat.glsl` / `emberbox-split-v14-stems.glsl` before pushing. Then put them in his picked list.

## v159 / 2.36.33: FRAME FILE slot (toybox port), built 2026-12-25 ~14:40 by a Claude agent, NOT installed
Code: `opengl/FrameFile.java` (new), wired in `opengl/ShaderRenderer.java` (`setFrameFile`, `applyFrameFile` in BOTH the
single-pass and the multipass frame, released with the context / on in-place reload) and `widget/ShaderView.setFeed`
(parses the line next to FEED). Test: `app/src/test/.../opengl/FrameFileTest.java`.

Declaration, one line in the shader (same style as FEED / WIDGET_READOUT paths) + the sampler:

    #define FRAME_FILE <sampler> <file>        e.g.  #define FRAME_FILE u_toybox toybox.frame
    uniform sampler2D <sampler>;
    <file>: bare name = ~/.shader/feeds/<file>, "~/..." = Termux home, "/..." absolute

- File layout = the toybox core's `powder-spike/lean/src/simulation/LeanFrame.h` ("TBX1", version 1): 64-byte header
  (magic, version, width cells, height, bytesPerCell, seq, step, rowsChanged), u32 rowSeq[height], then the rows.
- Texture: RGBA8, (width * bytesPerCell / 4) x height (toybox: 114 x 508, 2 cells per texel), NEAREST, clamp; texture
  row 0 = file row 0 (= the TOP of the sim box: the shader flips, see toybox.glsl).
- Per frame (GL thread): seq odd or equal to the last uploaded = NOTHING (no copy, no GL call). Else the rows whose
  rowSeq > last uploaded seq are copied as runs into a staging buffer, seq is checked again (moved = torn, dropped,
  next frame), then one glTexSubImage2D per run. Size change in the header = new texture + full upload. Missing /
  short / foreign file = unmapped, retried once a second; the sampler then stays unbound (reads black).
- Choice: FRAME_FILE works with or without FEED and in single-pass shaders too (FEED itself is multipass only, so the
  toybox shader uses `==image==` to get its `.in.bin` touches + SHELF block).
- One FRAME_FILE per shader (first line wins). Same sampler + path on the next wallpaper = the texture is kept.

Tested on comrade: `FrameFileTest` 4/4 (parse + path forms, header checks incl. short file, changed-row runs, and the
REAL file written by the toybox host build: `TOYBOX_FRAME_FIXTURE=<file> ./gradlew :app:testDebugUnitTest --tests
'*FrameFileTest'`, fixture 228x508, seq 180, 265 rows in the last write, nothing to upload after it).
`./gradlew :app:assembleRelease` BUILD SUCCESSFUL, versionCode 159 / 2.36.33,
`app/build/outputs/apk/release/app-release.apk`. NOT tested (phone): the GL upload itself, the texture on PowerVR,
sampler binding next to other textures, cost per frame.

Toybox on the phone (main session deploys; files on comrade):
- ShaderEditor v159 APK (above; usual `blazer-repack-privapp ... --privileged` + `blazer-sysapp-update install`).
- `/home/comrade/builds/android/powder-spike/lean/toybox` (aarch64, needs only libc / libm / libdl) ->
  phone `/data/data/com.termux/files/home/toybox/toybox` (chmod 755; the path is in the shader's HOST_PROGRAM line).
- `/home/comrade/builds/amd/shader-backdrop/phone-import/toybox/toybox.glsl` -> phone `~/shaders/toybox.glsl`.
- Then pick it; expected: `~/.shader/programs/toybox.log` says "toybox: grid 228x508 ...", `~/.shader/feeds/toybox.frame`
  (233,744 bytes) appears, a brick floor + sand heap shows; one finger paints; the shelf shows Element / Brush / Clear.

Threebody / REBOUND sidecar prep (Job B, NOT deployed, nothing removed): see the agent report in the session; threebody
variant `~/builds/amd/shader-backdrop/phone-import/threebody/threebody_host.glsl` (threebody v1, the FEED one; threebody2
has no brain). Old triggers to remove in the SAME step as installing the variant: Cybersyn profile
`ThreebodyBrainAutostart` (external_trigger `feed_threebody`, task "threebody: ensure brain"; source
`~/builds/crossplatform/Cybersyn/examples/threebody-brain-autostart.yaml`), phone `~/.termux/tasker/threebody_ensure_brain.sh`,
phone `~/threebody-brain/ensure_brain.sh` (manual starter; `stop_brain.sh` may stay). Phone `~/.termux/boot/` not checked.

## Way back (v159)
Same as v157: `blazer-sysapp-update install com.termux.shadereditor /home/comrade/tmp_flash/way-back/ShaderEditor-v156-2.36.30.apk`.

## 14:41 (2026-12-25) v158 on the phone: owner confirmed
- v158 installed 14:33 via blazer-repack-privapp --privileged + blazer-sysapp-update (was v156). Shader variants pushed as
  `~/shaders/worms-fable-v16-shelf.glsl` and `~/shaders/emberbox-split-v14-shelf.glsl` and added to the shelf list.
- OWNER about 14:40: "shader shelf steering works": the colour buttons steer the wallpaper on the phone.
- Still untried by him on the phone: text field, photo pick, restart button, the home-screen widget.

## 14:42 (2026-12-25) v159 on the phone: TOYBOX RUNS (owner's screenshot 14:41)
- v159 installed 14:41; `~/toybox/toybox` + `~/shaders/toybox.glsl` pushed, added to the shelf list. He picked it:
  brick floor + sand heap drawn on the phone, heap already reshaped. So on the real phone: ShaderEditor STARTS a
  sidecar program (HOST_PROGRAM), the program writes the frame file, the FRAME_FILE slot shows it.
- Not yet reported by him: the element choice / brush / clear in the shelf, the program ending when another wallpaper
  is picked, step time and budget on the phone.

## 15:27 (2026-12-25) v160 / 2.36.34: a program that ends by itself is started again (installed 15:26)
- BUG found on the phone: the toybox program was ended from outside (SIGTERM by me, 14:55); the wrapper kept waiting
  on its pipe, so `ProgramHost.alive()` stayed true and neither `want()` (same wallpaper picked again) nor `wake()`
  started the program again. The owner saw stripes where the toybox readout strip should be (shader read rows the
  old frame file did not have).
- FIX: the wrapper now WAITS FOR THE PROGRAM; a helper subshell watches the pipe (fd 3) and ends the program group when
  it closes. Program ends by itself -> wrapper ends at once -> ShaderEditor starts it again on the next `want()` /
  stale `wake()`. A zombie-proof design: an earlier attempt with `kill -0` polling failed under busybox sh (the dead
  program stayed a zombie of the wrapper).
- Tested on comrade (bash + busybox sh): pipe closed, SIGTERM to the wrapper, SIGKILL of the pipe holder
  (`program_host_wrapper_test.py`: 6 of 6 OK) and the program ending by itself (wrapper gone in under 0.01 s, pid file
  removed, nothing left over). NOT yet seen on the phone: the automatic restart there (Android's sh is mksh).
- Also since v159: the toybox frame file has 64 extra rows for the readout strip (see powder-spike/STATE.md);
  FrameFile needed no change.

## 15:58 (2026-12-25) v161 / 2.36.35: the wallpaper list is a DROPDOWN (owner: "can we have the shader picker be a dropdown and use more space for info and controls")
- The title now shows the RUNNING wallpaper's name + ▾. Tap the title = the picked list drops down under it (rows,
  hold a row = picker, "+ add" as before); tap a wallpaper = switch and the list closes; tap the title again = close.
- Closed (the state on every open of the shelf): the whole body is the running wallpaper's controls + report, with no
  "controls" heading. If no wallpaper of the list is running, the list shows by itself.
- Installed 15:58. His verdict: open.

## 16:10 (2026-12-25) v162 / 2.36.36: no sideways scrolling (owner: "all buttons still are scrollable to the left")
- CHOICE options WRAP onto as many lines as they need (new `Flow` layout in WallpaperShelf.java; before: one line in a
  HorizontalScrollView).
- BUTTON controls: the button carries its own name, and buttons declared one after another share wrapping lines
  (before: one row per button, "name [press]"). Worms / ember box: the four colour buttons are one group now.
- Installed 16:10. His verdict on v161 (dropdown): "the popout is great". v162: open.
