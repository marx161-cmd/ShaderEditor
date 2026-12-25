package com.termux.shadereditor.service;

import android.annotation.SuppressLint;
import android.app.ActivityManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Log;
import android.util.TypedValue;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shadereditor.app.ShaderEditorApp;
import com.termux.shadereditor.database.DataRecords;
import com.termux.shadereditor.database.Database;
import com.termux.shadereditor.receiver.WallpaperControlReceiver;

import java.io.File;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * v156 WALLPAPER SHELF (2026-12-25, design: ~/builds/android/powder-spike/STATE.md "controls shelf"; state:
 * ShaderEditor SHELF_STATE.md). A pull-out panel from the right edge, a real overlay window (TYPE_APPLICATION_OVERLAY)
 * with real views, owned by the wallpaper's own process. Opened / closed by the TOGGLE_SHELF broadcast
 * (WallpaperControlReceiver), which the Lawnchair edge dock's shader tile sends.
 * Top to bottom: the owner's picked wallpapers (ShelfList; tap = switch through SET_WALLPAPER's path, hold = pick which
 * shader goes in that row / remove / move, last row "+ add"), the running wallpaper's own controls (ShelfControls),
 * what it reports (a status text file), and the live row (ShelfStats, read once a second ONLY while open).
 * Closes itself when the wallpaper stops being visible (app opened, screen off), on a tap outside it, or with its x.
 * Opened while the wallpaper was hidden (dock over an app): closes when the app on top changes. Main thread only.
 */
public final class WallpaperShelf {
	private static final String TAG = "WallpaperShelf";
	static final int TEAL = 0xFF66FFE8, RED = 0xFFFF0062, DIM = 0x9966FFE8, GLASS = 0xD9060A0C;
	private static final int WIDTH_DP = 288;
	private static final long SLIDE_MS = 180, TICK_MS = 1000;

	private static WallpaperShelf current;

	public static void toggle(@NonNull Context context) {
		if (current != null) {
			current.close();
		} else {
			show(context);
		}
	}

	public static void setOpen(@NonNull Context context, boolean open) {
		if (open && current == null) {
			show(context);
		} else if (!open && current != null) {
			current.close();
		}
	}

	/** From the wallpaper engine (main thread). */
	public static void wallpaperVisible(boolean visible) {
		if (!visible && current != null) {
			Log.i(TAG, "wallpaper hidden -> close");
			current.close();
		}
	}

	/** The live wallpaper's source changed (switch / reload): new controls, new active row. */
	public static void sourceChanged() {
		if (current != null) {
			current.rebuild();
		}
	}

	/** The picked list changed outside the shelf (SHELF_ADD). */
	public static void listChanged() {
		if (current != null) {
			current.loadList();
		}
	}

	private static void show(@NonNull Context any) {
		Context app = any.getApplicationContext();
		if (!Settings.canDrawOverlays(app)) {
			Log.w(TAG, "no overlay permission: appops set " + app.getPackageName() + " SYSTEM_ALERT_WINDOW allow");
			return;
		}
		WallpaperShelf s = new WallpaperShelf(new ContextThemeWrapper(app, android.R.style.Theme_DeviceDefault));
		if (s.attach()) {
			current = s;
		}
	}

	// ---- instance ---------------------------------------------------------------------------------------------------

	private final Context c;
	private final WindowManager wm;
	private final Handler main = new Handler(Looper.getMainLooper());
	private final HandlerThread worker = new HandlerThread("shelf");
	private final Handler work;
	private final ShelfStats stats;
	private final Root root;
	private final LinearLayout panel;
	private final LinearLayout content;
	private final TextView live;
	private final WindowManager.LayoutParams lp;
	private final boolean openedHidden;
	private String openedTop;
	private TextView report;
	private String reportText = "";
	private List<DataRecords.ShaderInfo> all = new ArrayList<>();
	private List<ShelfList.Entry> entries = new ArrayList<>();
	private int pickRow = Integer.MIN_VALUE;   // MIN_VALUE = main view, -1 = picking a new row, >= 0 = that row
	private String filter = "";
	// v161 (owner 2026-12-25): the picked list is a DROPDOWN under the title; closed = the room goes to the running
	// wallpaper's controls and report. Closed on every open of the shelf and after a pick.
	private boolean listOpen;
	private Flow buttonFlow;   // the wrapping group the current run of BUTTON controls goes into (rebuild only)
	private final TextView title;
	private boolean closing;
	private final Runnable tick = this::tick;
	private final BroadcastReceiver screenOff = new BroadcastReceiver() {
		@Override
		public void onReceive(Context context, Intent intent) {
			close();
		}
	};

	private WallpaperShelf(@NonNull Context c) {
		this.c = c;
		wm = c.getSystemService(WindowManager.class);
		worker.start();
		work = new Handler(worker.getLooper());
		stats = new ShelfStats(c);
		openedHidden = !ShaderWallpaperService.isShown();

		root = new Root(c);
		panel = new LinearLayout(c);
		panel.setOrientation(LinearLayout.VERTICAL);
		panel.setBackground(new Panel(density()));
		panel.setPadding(dp(14), dp(10), dp(12), dp(10));

		LinearLayout head = new LinearLayout(c);
		head.setOrientation(LinearLayout.HORIZONTAL);
		head.setGravity(Gravity.CENTER_VERTICAL);
		title = text("wallpapers  ▾", RED, 15);
		title.setTypeface(Typeface.DEFAULT_BOLD);
		title.setSingleLine(true);
		title.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
		title.setPadding(0, dp(4), dp(4), dp(4));
		title.setOnClickListener(v -> {
			v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
			if (pickRow != Integer.MIN_VALUE) {
				leavePicker();
				return;
			}
			listOpen = !listOpen;
			rebuild();
		});
		head.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
		// v157: RESTART the running wallpaper (fixed part, every wallpaper): reload its source + restart its program
		TextView restart = text("⟳", TEAL, 18);
		restart.setPadding(dp(12), dp(2), dp(4), dp(2));
		restart.setOnClickListener(v -> {
			v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
			Log.i(TAG, "restart the running wallpaper");
			ProgramHost.restart();
			WallpaperControlReceiver.switchTo(c, ShaderEditorApp.preferences.getWallpaperShader());
		});
		head.addView(restart);
		TextView x = text("✕", TEAL, 18);
		x.setPadding(dp(12), dp(2), dp(4), dp(2));
		x.setOnClickListener(v -> {
			v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
			close();
		});
		head.addView(x);
		panel.addView(head);

		ScrollView body = new MaxScroll(c, (int) (c.getResources().getDisplayMetrics().heightPixels * 0.78f) - dp(110));
		body.setVerticalScrollBarEnabled(false);
		content = new LinearLayout(c);
		content.setOrientation(LinearLayout.VERTICAL);
		body.addView(content);
		panel.addView(body, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
				ViewGroup.LayoutParams.WRAP_CONTENT));

		View rule = new View(c);
		rule.setBackgroundColor(0x4466FFE8);
		LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
				Math.max(1, dp(1) / 2));
		rl.topMargin = dp(6);
		rl.bottomMargin = dp(6);
		panel.addView(rule, rl);
		live = text("…", DIM, 11);
		panel.addView(live);

		root.addView(panel, new FrameLayout.LayoutParams(dp(WIDTH_DP), ViewGroup.LayoutParams.WRAP_CONTENT));

		lp = new WindowManager.LayoutParams(
				ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
				WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
				WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
						| WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
						| WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
						| WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
						| WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
				PixelFormat.TRANSLUCENT);
		lp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
		lp.setTitle("WallpaperShelf");
		lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
				| WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN;
	}

	private boolean attach() {
		try {
			wm.addView(root, lp);
		} catch (RuntimeException e) {
			Log.e(TAG, "addView failed", e);
			worker.quitSafely();
			return false;
		}
		if (android.os.Build.VERSION.SDK_INT >= 33) {
			c.registerReceiver(screenOff, new IntentFilter(Intent.ACTION_SCREEN_OFF), Context.RECEIVER_NOT_EXPORTED);
		} else {
			c.registerReceiver(screenOff, new IntentFilter(Intent.ACTION_SCREEN_OFF));
		}
		Log.i(TAG, "open" + (openedHidden ? " (wallpaper hidden: closes when the top app changes)" : ""));
		panel.setTranslationX(dp(WIDTH_DP));
		panel.animate().translationX(0).setDuration(SLIDE_MS).start();
		rebuild();
		loadList();
		work.post(() -> {
			ShaderWallpaperService.takeFrameStats();   // start the fps window now, not at the last open
			openedTop = topTask();
			stats.read(null);                          // first GPU / NPU sample: the next tick has a delta
		});
		work.postDelayed(tick, TICK_MS);
		return true;
	}

	private void close() {
		if (closing) {
			return;
		}
		closing = true;
		if (current == this) {
			current = null;
		}
		work.removeCallbacksAndMessages(null);
		worker.quitSafely();
		try {
			c.unregisterReceiver(screenOff);
		} catch (RuntimeException ignored) {
			// not registered
		}
		hideKeyboard();
		Log.i(TAG, "close");
		panel.animate().cancel();
		panel.animate().translationX(panel.getWidth() > 0 ? panel.getWidth() : dp(WIDTH_DP))
				.setDuration(SLIDE_MS)
				.withEndAction(() -> {
					try {
						wm.removeView(root);
					} catch (RuntimeException ignored) {
						// already gone
					}
				}).start();
	}

	// ---- data -------------------------------------------------------------------------------------------------------

	private void loadList() {
		work.post(() -> {
			List<DataRecords.ShaderInfo> names = Database.getInstance(c).getDataSource().shader.getShaderNames();
			List<ShelfList.Entry> rows = ShelfList.resolve(c, names);
			main.post(() -> {
				if (closing) {
					return;
				}
				all = names;
				entries = rows;
				rebuild();
			});
		});
	}

	private void tick() {
		if (closing) {
			return;
		}
		String line = stats.read(ShaderWallpaperService.takeFrameStats());
		File f = ShelfControls.statusFile();
		String text = f == null ? null : ShelfStats.readText(f, 8 * 1024);
		boolean leave = openedHidden && openedTop != null && !openedTop.equals(topTask());
		main.post(() -> {
			if (closing) {
				return;
			}
			if (leave) {
				Log.i(TAG, "top app changed -> close");
				close();
				return;
			}
			live.setText(line);
			String t = text == null ? "" : text.trim();
			if (report != null && !t.equals(reportText)) {
				reportText = t;
				report.setText(t.isEmpty() ? "(empty)" : t);
			}
		});
		work.postDelayed(tick, TICK_MS);
	}

	@Nullable
	private String topTask() {
		try {
			List<ActivityManager.RunningTaskInfo> t = c.getSystemService(ActivityManager.class).getRunningTasks(1);
			return t == null || t.isEmpty() || t.get(0).topActivity == null
					? null : t.get(0).topActivity.getPackageName();
		} catch (RuntimeException e) {
			return null;
		}
	}

	// ---- views ------------------------------------------------------------------------------------------------------

	private void rebuild() {
		if (closing) {
			return;
		}
		if (pickRow != Integer.MIN_VALUE) {
			buildPicker();
			return;
		}
		setFocusable(false);
		content.removeAllViews();
		report = null;
		long active = ShaderEditorApp.preferences.getWallpaperShader();
		String running = null;
		for (ShelfList.Entry e : entries) {
			if (!e.missing && e.id == active) {
				running = e.name;
			}
		}
		// nothing of the list is running (or the list is empty): the list is the only useful thing, show it
		boolean open = listOpen || running == null;
		title.setText((running == null ? "wallpapers" : running) + (open ? "  ▴" : "  ▾"));
		if (open) {
			for (int i = 0; i < entries.size(); ++i) {
				final int row = i;
				ShelfList.Entry e = entries.get(i);
				boolean on = !e.missing && e.id == active;
				String label = e.missing ? "✕  " + e.name + "  (missing)" : (on ? "▶  " : "·  ") + e.name;
				content.addView(row(label, e.missing ? DIM : TEAL, on, () -> {
					if (e.missing) {
						openPicker(row);
					} else {
						listOpen = false;
						WallpaperControlReceiver.switchTo(c, e.id);
						Log.i(TAG, "switch -> " + e.name + " (id " + e.id + ")");
						rebuild();
					}
				}, () -> openPicker(row)));
			}
			content.addView(row(entries.isEmpty() ? "+  add a wallpaper (hold a row later to change it)" : "+  add",
					DIM, false, () -> openPicker(-1), null));
		}

		ShelfControls.Control[] cs = ShelfControls.controls();
		buttonFlow = null;
		if (cs.length > 0) {
			if (open) {
				content.addView(section("controls"));
			}
			for (int i = 0; i < cs.length; ++i) {
				addControl(i, cs[i]);
			}
		}
		if (ShelfControls.statusFile() != null) {
			content.addView(section("report"));
			report = text(reportText.isEmpty() ? "…" : reportText, TEAL, 11);
			report.setTypeface(Typeface.MONOSPACE);
			report.setPadding(dp(4), dp(2), dp(4), dp(4));
			content.addView(report);
		}
	}

	private void openPicker(int row) {
		pickRow = row;
		filter = "";
		buildPicker();
	}

	private void leavePicker() {
		pickRow = Integer.MIN_VALUE;
		hideKeyboard();
		rebuild();
	}

	private void buildPicker() {
		content.removeAllViews();
		report = null;
		final int row = pickRow;
		content.addView(row(row >= 0 && row < entries.size() ? "←  row " + (row + 1) + ": " + entries.get(row).name
				: "←  add a wallpaper", RED, true, this::leavePicker, null));
		if (row >= 0 && row < entries.size()) {
			content.addView(row("remove this row", DIM, false, () -> {
				ShelfList.remove(c, row);
				leavePicker();
				loadList();
			}, null));
			if (row > 0) {
				content.addView(row("move up", DIM, false, () -> {
					ShelfList.move(c, row, -1);
					leavePicker();
					loadList();
				}, null));
			}
			if (row < entries.size() - 1) {
				content.addView(row("move down", DIM, false, () -> {
					ShelfList.move(c, row, 1);
					leavePicker();
					loadList();
				}, null));
			}
		}
		EditText field = new EditText(c);
		field.setHint("filter (all shaders, newest first)");
		field.setHintTextColor(DIM);
		field.setTextColor(TEAL);
		field.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
		field.setSingleLine(true);
		field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
		field.setImeOptions(EditorInfo.IME_ACTION_DONE);
		field.setBackgroundTintList(ColorStateList.valueOf(DIM));
		field.setText(filter);
		field.setOnTouchListener((v, ev) -> {
			if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
				setFocusable(true);   // the window takes focus only for typing
			}
			return false;
		});
		LinearLayout names = new LinearLayout(c);
		names.setOrientation(LinearLayout.VERTICAL);
		field.addTextChangedListener(new TextWatcher() {
			@Override
			public void beforeTextChanged(CharSequence s, int a, int b, int d) {
			}

			@Override
			public void onTextChanged(CharSequence s, int a, int b, int d) {
			}

			@Override
			public void afterTextChanged(Editable s) {
				filter = s.toString();
				fillNames(names, row);
			}
		});
		content.addView(field);
		content.addView(names);
		fillNames(names, row);
	}

	private void fillNames(@NonNull LinearLayout into, int row) {
		into.removeAllViews();
		String q = filter.trim().toLowerCase(Locale.ROOT);
		long now = System.currentTimeMillis();
		for (DataRecords.ShaderInfo s : all) {
			String n = s.name();
			if (n == null || (!q.isEmpty() && !n.toLowerCase(Locale.ROOT).contains(q))) {
				continue;
			}
			String age = age(s.modified(), now);
			into.addView(row(age.isEmpty() ? n : age + "  ·  " + n, TEAL, false, () -> {
				ShelfList.put(c, row, s.id(), n);
				Log.i(TAG, (row < 0 ? "added " : "row " + (row + 1) + " = ") + n + " (id " + s.id() + ")");
				leavePicker();
				loadList();
			}, null));
		}
		if (into.getChildCount() == 0) {
			into.addView(row(all.isEmpty() ? "loading…" : "no shader matches", DIM, false, () -> {
			}, null));
		}
	}

	private void addControl(int i, @NonNull ShelfControls.Control ctl) {
		float v = ShelfControls.value(i);
		if (ctl.kind != ShelfControls.BUTTON) {
			buttonFlow = null;   // a run of buttons ends at any other control
		}
		switch (ctl.kind) {
			case ShelfControls.CHOICE: {
				content.addView(label(ctl.label));
				// v162 (owner: no sideways scrolling): the options WRAP onto as many lines as they need
				Flow chips = new Flow(c);
				for (int k = 0; k < ctl.options.length; ++k) {
					final int pick = k;
					chips.addView(chip(ctl.options[k], Math.round(v) == k, () -> {
						ShelfControls.set(c, i, pick);
						rebuild();
					}));
				}
				content.addView(chips);
				break;
			}
			case ShelfControls.SLIDER: {
				LinearLayout head = new LinearLayout(c);
				head.setOrientation(LinearLayout.HORIZONTAL);
				TextView name = label(ctl.label);
				head.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
				TextView val = label(number(v));
				val.setTextColor(RED);
				head.addView(val);
				content.addView(head);
				SeekBar bar = new SeekBar(c);
				bar.setMax(1000);
				bar.setProgress(Math.round((v - ctl.min) / (ctl.max - ctl.min) * 1000f));
				bar.setProgressTintList(ColorStateList.valueOf(TEAL));
				bar.setThumbTintList(ColorStateList.valueOf(RED));
				bar.setProgressBackgroundTintList(ColorStateList.valueOf(0x5566FFE8));
				bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
					@Override
					public void onProgressChanged(SeekBar s, int p, boolean user) {
						if (user) {
							float x = ctl.min + (ctl.max - ctl.min) * p / 1000f;
							ShelfControls.set(c, i, x);
							val.setText(number(x));
						}
					}

					@Override
					public void onStartTrackingTouch(SeekBar s) {
					}

					@Override
					public void onStopTrackingTouch(SeekBar s) {
					}
				});
				content.addView(bar);
				break;
			}
			case ShelfControls.BUTTON: {   // v157: momentary; the value counts presses (kept), the shader / program acts on a change
				// v162: the button itself carries its name; buttons declared one after another share wrapping lines
				// (before: one row per button, "name [press]")
				if (buttonFlow == null) {
					buttonFlow = new Flow(c);
					content.addView(buttonFlow);
				}
				buttonFlow.addView(chip(ctl.label, false, () -> ShelfControls.press(c, i)));
				return;
			}
			case ShelfControls.TEXT: {     // v157: text field + "send" (the value changes only on send, never per key)
				content.addView(label(ctl.label));
				LinearLayout r = new LinearLayout(c);
				r.setOrientation(LinearLayout.HORIZONTAL);
				r.setGravity(Gravity.CENTER_VERTICAL);
				EditText field = new EditText(c);
				if (ctl.hint != null && !ctl.hint.isEmpty()) {
					field.setHint(ctl.hint);
				}
				field.setHintTextColor(DIM);
				field.setTextColor(TEAL);
				field.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
				field.setSingleLine(true);
				field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
				field.setImeOptions(EditorInfo.IME_ACTION_SEND);
				field.setBackgroundTintList(ColorStateList.valueOf(DIM));
				field.setText(ShelfControls.text(i));
				field.setOnTouchListener((tv, ev) -> {
					if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
						setFocusable(true);   // the window takes focus only for typing
					}
					return false;
				});
				Runnable send = () -> {
					ShelfControls.setText(c, i, field.getText().toString().trim());
					Log.i(TAG, "text " + ctl.id + " sent (" + field.getText().length() + " chars)");
					hideKeyboard();
					setFocusable(false);
				};
				field.setOnEditorActionListener((tv, action, ev) -> {
					if (action == EditorInfo.IME_ACTION_SEND || action == EditorInfo.IME_ACTION_DONE) {
						send.run();
						return true;
					}
					return false;
				});
				r.addView(field, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
				r.addView(chip("send", false, send));
				content.addView(r);
				break;
			}
			case ShelfControls.IMAGE: {    // v157: photo picker (ShelfPhotoActivity copies it) + clear
				LinearLayout r = new LinearLayout(c);
				r.setOrientation(LinearLayout.HORIZONTAL);
				r.setGravity(Gravity.CENTER_VERTICAL);
				String path = ShelfControls.text(i);
				r.addView(label(ctl.label + (path.isEmpty() ? "  (none)" : "  ✓")),
						new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
				r.addView(chip("pick", false, () -> {
					Log.i(TAG, "photo picker for " + ctl.id);
					ShelfPhotoActivity.start(c, ShelfControls.shaderId(), ctl.id);
					close();   // the picker hides the wallpaper anyway; reopen the shelf after picking
				}));
				if (!path.isEmpty()) {
					r.addView(chip("clear", false, () -> {
						ShelfControls.setText(c, i, "");
						rebuild();
					}));
				}
				content.addView(r);
				break;
			}
			default: {
				LinearLayout r = new LinearLayout(c);
				r.setOrientation(LinearLayout.HORIZONTAL);
				r.setGravity(Gravity.CENTER_VERTICAL);
				r.addView(label(ctl.label), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
				boolean on = Math.round(v) != 0;
				r.addView(chip(on ? "on" : "off", on, () -> {
					ShelfControls.set(c, i, on ? 0 : 1);
					rebuild();
				}));
				content.addView(r);
				break;
			}
		}
	}

	@NonNull
	private static String number(float v) {
		float a = Math.abs(v);
		return String.format(Locale.US, a >= 100 ? "%.0f" : a >= 10 ? "%.1f" : "%.2f", v);
	}

	@NonNull
	private static String age(@Nullable String modified, long now) {
		if (modified == null) {
			return "";
		}
		try {
			Date d = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).parse(modified);
			if (d == null) {
				return "";
			}
			long s = (now - d.getTime()) / 1000;
			if (s < 86_400) {
				return "today";
			} else if (s < 14 * 86_400) {
				return s / 86_400 + "d";
			} else if (s < 60 * 86_400) {
				return s / (7 * 86_400) + "w";
			}
			return s / (30 * 86_400) + "mo";
		} catch (ParseException e) {
			return "";
		}
	}

	@NonNull
	private TextView text(@NonNull String s, int color, float sp) {
		TextView t = new TextView(c);
		t.setText(s);
		t.setTextColor(color);
		t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
		return t;
	}

	@NonNull
	private TextView label(@NonNull String s) {
		TextView t = text(s, DIM, 12);
		t.setPadding(dp(4), dp(8), dp(4), dp(2));
		return t;
	}

	@NonNull
	private TextView section(@NonNull String s) {
		TextView t = text(s, RED, 12);
		t.setTypeface(Typeface.DEFAULT_BOLD);
		t.setPadding(dp(4), dp(14), dp(4), dp(2));
		return t;
	}

	@NonNull
	private View row(@NonNull String s, int color, boolean bar, @NonNull Runnable tap, @Nullable Runnable hold) {
		TextView t = text(s, color, 15);
		t.setSingleLine(true);
		t.setEllipsize(TextUtils.TruncateAt.END);
		t.setPadding(dp(10), dp(9), dp(6), dp(9));
		if (bar) {
			t.setBackground(new RedBar(dp(3)));
		}
		t.setOnClickListener(v -> {
			v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
			tap.run();
		});
		if (hold != null) {
			t.setOnLongClickListener(v -> {
				v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
				hold.run();
				return true;
			});
		}
		return t;
	}

	@NonNull
	private View chip(@NonNull String s, boolean on, @NonNull Runnable tap) {
		TextView t = text(s, on ? 0xFF000000 : TEAL, 13);
		t.setPadding(dp(12), dp(6), dp(12), dp(6));
		GradientDrawable bg = new GradientDrawable();
		bg.setCornerRadius(dp(3));
		bg.setColor(on ? TEAL : 0x00000000);
		bg.setStroke(Math.max(1, dp(1)), on ? TEAL : DIM);
		t.setBackground(bg);
		LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
				ViewGroup.LayoutParams.WRAP_CONTENT);
		l.setMargins(dp(3), dp(3), dp(3), dp(3));
		t.setLayoutParams(l);
		t.setOnClickListener(v -> {
			v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
			tap.run();
		});
		return t;
	}

	private void setFocusable(boolean focusable) {
		int flags = focusable
				? lp.flags & ~WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
				: lp.flags | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
		if (flags == lp.flags || closing) {
			return;
		}
		lp.flags = flags;
		try {
			wm.updateViewLayout(root, lp);
		} catch (RuntimeException ignored) {
			// window gone
		}
	}

	private void hideKeyboard() {
		InputMethodManager imm = c.getSystemService(InputMethodManager.class);
		if (imm != null) {
			imm.hideSoftInputFromWindow(root.getWindowToken(), 0);
		}
	}

	private float density() {
		return c.getResources().getDisplayMetrics().density;
	}

	private int dp(int v) {
		return Math.round(v * density());
	}

	/** Window content: a tap outside the panel closes the shelf; Back leaves the picker, then closes. */
	@SuppressLint("ViewConstructor")
	private final class Root extends FrameLayout {
		Root(Context context) {
			super(context);
		}

		@Override
		public boolean dispatchTouchEvent(MotionEvent ev) {
			if (ev.getActionMasked() == MotionEvent.ACTION_OUTSIDE) {
				close();
				return true;
			}
			return super.dispatchTouchEvent(ev);
		}

		@Override
		public boolean dispatchKeyEvent(KeyEvent ev) {
			if (ev.getKeyCode() == KeyEvent.KEYCODE_BACK) {
				if (ev.getAction() == KeyEvent.ACTION_UP) {
					if (pickRow != Integer.MIN_VALUE) {
						leavePicker();
					} else {
						close();
					}
				}
				return true;
			}
			return super.dispatchKeyEvent(ev);
		}
	}

	/** Children left to right, wrapping onto a new line when the width is used up (chips; margins respected). */
	private static final class Flow extends ViewGroup {
		Flow(Context context) {
			super(context);
		}

		@Override
		protected LayoutParams generateDefaultLayoutParams() {
			return new MarginLayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
		}

		@Override
		protected boolean checkLayoutParams(LayoutParams p) {
			return p instanceof MarginLayoutParams;
		}

		@Override
		protected LayoutParams generateLayoutParams(LayoutParams p) {
			return new MarginLayoutParams(p);
		}

		private int place(int width, boolean layout) {
			int x = 0, y = 0, line = 0;
			for (int i = 0; i < getChildCount(); ++i) {
				View ch = getChildAt(i);
				if (ch.getVisibility() == GONE) {
					continue;
				}
				MarginLayoutParams m = (MarginLayoutParams) ch.getLayoutParams();
				int w = ch.getMeasuredWidth() + m.leftMargin + m.rightMargin;
				int h = ch.getMeasuredHeight() + m.topMargin + m.bottomMargin;
				if (x > 0 && x + w > width) {
					x = 0;
					y += line;
					line = 0;
				}
				if (layout) {
					ch.layout(x + m.leftMargin, y + m.topMargin, x + m.leftMargin + ch.getMeasuredWidth(),
							y + m.topMargin + ch.getMeasuredHeight());
				}
				x += w;
				line = Math.max(line, h);
			}
			return y + line;
		}

		@Override
		protected void onMeasure(int wSpec, int hSpec) {
			int width = MeasureSpec.getSize(wSpec);
			for (int i = 0; i < getChildCount(); ++i) {
				View ch = getChildAt(i);
				MarginLayoutParams m = (MarginLayoutParams) ch.getLayoutParams();
				int room = Math.max(1, width - m.leftMargin - m.rightMargin);
				ch.measure(MeasureSpec.makeMeasureSpec(room, MeasureSpec.AT_MOST),
						MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
			}
			setMeasuredDimension(width, place(width, false));
		}

		@Override
		protected void onLayout(boolean changed, int l, int t, int r, int b) {
			place(r - l, true);
		}
	}

	/** ScrollView that never grows past [max] px. */
	@SuppressLint("ViewConstructor")
	private static final class MaxScroll extends ScrollView {
		private final int max;

		MaxScroll(Context context, int max) {
			super(context);
			this.max = Math.max(max, 1);
		}

		@Override
		protected void onMeasure(int w, int h) {
			super.onMeasure(w, MeasureSpec.makeMeasureSpec(max, MeasureSpec.AT_MOST));
		}
	}

	/** The music player shelf's panel (termux-float skin/CutPanel): dark glass, two cut corners, thin red border. */
	private static final class Panel extends Drawable {
		private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
		private final Path path = new Path();
		private final float cut;

		Panel(float density) {
			cut = 14 * density;
			fill.setColor(GLASS);
			stroke.setColor(RED);
			stroke.setStyle(Paint.Style.STROKE);
			stroke.setStrokeWidth(Math.max(1f, density));
		}

		@Override
		protected void onBoundsChange(@NonNull Rect b) {
			float h = stroke.getStrokeWidth() / 2;
			float l = b.left + h, t = b.top + h, r = b.right - h, bt = b.bottom - h;
			path.reset();
			path.moveTo(l + cut, t);
			path.lineTo(r, t);
			path.lineTo(r, bt - cut);
			path.lineTo(r - cut, bt);
			path.lineTo(l, bt);
			path.lineTo(l, t + cut);
			path.close();
		}

		@Override
		public void draw(@NonNull Canvas canvas) {
			canvas.drawPath(path, fill);
			canvas.drawPath(path, stroke);
		}

		@Override
		public void setAlpha(int a) {
			fill.setAlpha(a);
			stroke.setAlpha(a);
		}

		@Override
		public void setColorFilter(@Nullable ColorFilter cf) {
			fill.setColorFilter(cf);
			stroke.setColorFilter(cf);
		}

		@Override
		public int getOpacity() {
			return PixelFormat.TRANSLUCENT;
		}
	}

	/** Red bar on the left of the active / back row (the dock's look). */
	private static final class RedBar extends Drawable {
		private final Paint p = new Paint();
		private final int w;

		RedBar(int w) {
			this.w = w;
			p.setColor(RED);
		}

		@Override
		public void draw(@NonNull Canvas canvas) {
			Rect b = getBounds();
			canvas.drawRect(b.left, b.top + b.height() * 0.2f, b.left + w, b.bottom - b.height() * 0.2f, p);
		}

		@Override
		public void setAlpha(int a) {
			p.setAlpha(a);
		}

		@Override
		public void setColorFilter(@Nullable ColorFilter cf) {
			p.setColorFilter(cf);
		}

		@Override
		public int getOpacity() {
			return PixelFormat.TRANSLUCENT;
		}
	}
}
