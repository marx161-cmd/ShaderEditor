package com.termux.shadereditor.service;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.View;
import android.widget.RemoteViews;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shadereditor.R;

/**
 * v158 HOME-SCREEN WIDGET (SHELF_STATE.md "Widget"; plan point 6): shows what the live wallpaper DECLARES for it
 * (WidgetDecl: WIDGET_READOUT lines = pinned readouts from its feed files, WIDGET_CONTROL lines = shelf controls as
 * buttons). Nothing declared = just the wallpaper's name. Tap the name = open / close the shelf.
 * <p>
 * Updates: no periodic framework update and no service. The live wallpaper drives it: while the wallpaper is VISIBLE
 * (which is when the home screen, and so the widget, can be seen) a 1 s tick re-reads the readouts and pushes the views,
 * only when at least one widget exists; hidden = no tick. Also pushed on every wallpaper load and every control change.
 */
public class WallpaperWidget extends AppWidgetProvider {
	private static final String TAG = "WallpaperWidget";
	static final String ACTION_CONTROL = "com.termux.shadereditor.action.WIDGET_CONTROL";
	static final String ACTION_SHELF = "com.termux.shadereditor.action.WIDGET_SHELF";
	private static final String EXTRA_ID = "control";
	private static final long TICK_MS = 1000L;
	private static final int[] READOUT_IDS = {R.id.widget_r0, R.id.widget_r1, R.id.widget_r2, R.id.widget_r3};
	private static final int[] CONTROL_IDS = {R.id.widget_c0, R.id.widget_c1, R.id.widget_c2};

	// main thread writes, the widget thread reads
	private static volatile String name = "ShaderEditor";
	private static volatile WidgetDecl decl = WidgetDecl.parse(null, ShelfControls.HOME, ShelfControls.FEED_DIR);
	private static volatile boolean ticking;
	@Nullable
	private static Handler work;
	@Nullable
	private static Context app;

	private static final Runnable TICK = new Runnable() {
		@Override
		public void run() {
			if (!ticking) {
				return;
			}
			if (push()) {
				work().postDelayed(this, TICK_MS);
			} else {
				ticking = false;   // no widget on any screen: stop until the next show / load
			}
		}
	};

	@NonNull
	private static synchronized Handler work() {
		if (work == null) {
			HandlerThread t = new HandlerThread(TAG);
			t.start();
			work = new Handler(t.getLooper());
		}
		return work;
	}

	/** The live wallpaper's source was loaded (main thread). */
	public static void sourceChanged(@NonNull Context context, @Nullable String shaderName, @Nullable String src) {
		app = context.getApplicationContext();
		name = shaderName == null || shaderName.isEmpty() ? "ShaderEditor" : shaderName;
		decl = WidgetDecl.parse(src, ShelfControls.HOME, ShelfControls.FEED_DIR);
		refresh();
	}

	/** The live wallpaper became visible / hidden (main thread): the 1 s tick runs only while visible. */
	public static void wallpaperVisible(@NonNull Context context, boolean visible) {
		app = context.getApplicationContext();
		if (visible && !ticking) {
			ticking = true;
			work().removeCallbacks(TICK);
			work().post(TICK);
		} else if (!visible) {
			ticking = false;
			work().removeCallbacks(TICK);
		}
	}

	/** Push once now (any thread). */
	public static void refresh() {
		work().post(WallpaperWidget::push);
	}

	/** Builds and pushes the views to every widget; false when there is none (widget thread). */
	private static boolean push() {
		Context c = app;
		if (c == null) {
			return false;
		}
		AppWidgetManager m = AppWidgetManager.getInstance(c);
		int[] ids = m.getAppWidgetIds(new ComponentName(c, WallpaperWidget.class));
		if (ids == null || ids.length == 0) {
			return false;
		}
		m.updateAppWidget(ids, views(c));
		return true;
	}

	@NonNull
	private static RemoteViews views(@NonNull Context c) {
		RemoteViews v = new RemoteViews(c.getPackageName(), R.layout.widget_wallpaper);
		v.setTextViewText(R.id.widget_title, name);
		v.setOnClickPendingIntent(R.id.widget_title, PendingIntent.getBroadcast(c, 100,
				new Intent(c, WallpaperWidget.class).setAction(ACTION_SHELF),
				PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
		WidgetDecl d = decl;
		for (int i = 0; i < READOUT_IDS.length; ++i) {
			if (i < d.readouts.size()) {
				WidgetDecl.Readout r = d.readouts.get(i);
				String text = WidgetDecl.pick(ShelfStats.readText(r.file, 4096), r.key);
				v.setTextViewText(READOUT_IDS[i], r.label + "  " + text);
				v.setViewVisibility(READOUT_IDS[i], View.VISIBLE);
			} else {
				v.setViewVisibility(READOUT_IDS[i], View.GONE);
			}
		}
		ShelfControls.Control[] cs = ShelfControls.controls();
		int shown = 0;
		for (int i = 0; i < CONTROL_IDS.length; ++i) {
			int k = i < d.controls.size() ? ShelfControls.indexOf(d.controls.get(i)) : -1;
			ShelfControls.Control ctl = k >= 0 && k < cs.length ? cs[k] : null;
			if (ctl == null || (ctl.kind != ShelfControls.CHOICE && ctl.kind != ShelfControls.TOGGLE
					&& ctl.kind != ShelfControls.BUTTON)) {
				v.setViewVisibility(CONTROL_IDS[i], View.GONE);
				continue;
			}
			v.setTextViewText(CONTROL_IDS[i], buttonText(ctl, ShelfControls.value(k)));
			v.setViewVisibility(CONTROL_IDS[i], View.VISIBLE);
			v.setOnClickPendingIntent(CONTROL_IDS[i], PendingIntent.getBroadcast(c, 200 + i,
					new Intent(c, WallpaperWidget.class).setAction(ACTION_CONTROL).putExtra(EXTRA_ID, ctl.id),
					PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
			++shown;
		}
		v.setViewVisibility(R.id.widget_controls, shown > 0 ? View.VISIBLE : View.GONE);
		return v;
	}

	/** Button text: CHOICE "label: option", TOGGLE "label: on / off", BUTTON "label" (pure). */
	@NonNull
	static String buttonText(@NonNull ShelfControls.Control c, float v) {
		switch (c.kind) {
			case ShelfControls.CHOICE:
				return c.label + ": " + c.options[Math.max(0, Math.min(c.options.length - 1, Math.round(v)))];
			case ShelfControls.TOGGLE:
				return c.label + ": " + (Math.round(v) != 0 ? "on" : "off");
			default:
				return c.label;
		}
	}

	/** The value after one widget tap (pure): CHOICE next option (wrapping), TOGGLE flips, BUTTON one more press. */
	static float next(@NonNull ShelfControls.Control c, float v) {
		switch (c.kind) {
			case ShelfControls.CHOICE:
				return (Math.round(v) + 1) % c.options.length;
			case ShelfControls.TOGGLE:
				return Math.round(v) != 0 ? 0 : 1;
			case ShelfControls.BUTTON:
				return Math.round(v) + 1;
			default:
				return v;
		}
	}

	@Override
	public void onUpdate(Context context, AppWidgetManager manager, int[] ids) {
		app = context.getApplicationContext();
		manager.updateAppWidget(ids, views(context));
		if (ShaderWallpaperService.isShown()) {
			wallpaperVisible(context, true);   // a widget just added over the shown wallpaper: start the tick
		}
	}

	@Override
	public void onReceive(Context context, Intent intent) {
		super.onReceive(context, intent);
		String a = intent.getAction();
		if (ACTION_SHELF.equals(a)) {
			WallpaperShelf.toggle(context);
		} else if (ACTION_CONTROL.equals(a)) {
			String id = intent.getStringExtra(EXTRA_ID);
			int k = id == null ? -1 : ShelfControls.indexOf(id);
			ShelfControls.Control[] cs = ShelfControls.controls();
			if (k < 0 || k >= cs.length) {
				Log.i(TAG, "control " + id + " is not on the live wallpaper");
				return;
			}
			ShelfControls.set(context, k, next(cs[k], ShelfControls.value(k)));
			Log.i(TAG, "control " + id + " -> " + Math.round(ShelfControls.value(k)));
			WallpaperShelf.sourceChanged();   // an open shelf shows the new value
			refresh();
		}
	}
}
