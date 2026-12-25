package com.termux.shadereditor.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.util.List;

/** v158 home-screen widget: declaration lines, readout picking, button text / next value (SHELF_STATE.md "Widget"). */
public class WidgetDeclTest {
	private static final File HOME = new File("/h");
	private static final File FEEDS = new File("/h/.shader/feeds");

	@Test
	public void nothingDeclared() {
		WidgetDecl d = WidgetDecl.parse("void main(){}", HOME, FEEDS);
		assertTrue(d.readouts.isEmpty());
		assertTrue(d.controls.isEmpty());
		assertTrue(WidgetDecl.parse(null, HOME, FEEDS).readouts.isEmpty());
	}

	@Test
	public void readoutsAndControls() {
		String src = "#define WIDGET_READOUT Score: orrery.status score\n"
				+ "#define WIDGET_READOUT Pilot_state: ~/orrery-brain/state.txt   // first line\n"
				+ "#define WIDGET_READOUT Abs: /data/local/tmp/x.txt\n"
				+ "#define WIDGET_READOUT A4: a\n#define WIDGET_READOUT A5: b\n"
				+ "#define WIDGET_CONTROL colour\n#define WIDGET_CONTROL go // comment\n#define WIDGET_CONTROL colour\n"
				+ "#define WIDGET_CONTROL c3\n#define WIDGET_CONTROL c4\n";
		WidgetDecl d = WidgetDecl.parse(src, HOME, FEEDS);
		assertEquals(4, d.readouts.size());   // max 4
		assertEquals("Score", d.readouts.get(0).label);
		assertEquals(new File(FEEDS, "orrery.status"), d.readouts.get(0).file);
		assertEquals("score", d.readouts.get(0).key);
		assertEquals("Pilot state", d.readouts.get(1).label);
		assertEquals(new File(HOME, "orrery-brain/state.txt"), d.readouts.get(1).file);
		assertNull(d.readouts.get(1).key);
		assertEquals(new File("/data/local/tmp/x.txt"), d.readouts.get(2).file);
		assertEquals(List.of("colour", "go", "c3"), d.controls);   // no duplicates, max 3
	}

	@Test
	public void pick() {
		String status = "\n  orrery: auto\nscore: 42\nscore 7\nfuel=3\n";
		assertEquals("orrery: auto", WidgetDecl.pick(status, null));
		assertEquals("42", WidgetDecl.pick(status, "score"));
		assertEquals("3", WidgetDecl.pick(status, "fuel"));
		assertEquals("–", WidgetDecl.pick(status, "missing"));
		assertEquals("–", WidgetDecl.pick(null, null));
		assertEquals(60, WidgetDecl.pick("x".repeat(100), null).length());
	}

	@Test
	public void buttons() {
		ShelfControls.Control c = ShelfControls.parseLine("CHOICE", "col", "Colour: teal | red | gold");
		assertEquals("Colour: red", WallpaperWidget.buttonText(c, 1));
		assertEquals(2f, WallpaperWidget.next(c, 1), 0f);
		assertEquals(0f, WallpaperWidget.next(c, 2), 0f);   // wraps
		ShelfControls.Control t = ShelfControls.parseLine("TOGGLE", "st", "Stripes");
		assertEquals("Stripes: off", WallpaperWidget.buttonText(t, 0));
		assertEquals(1f, WallpaperWidget.next(t, 0), 0f);
		ShelfControls.Control b = ShelfControls.parseLine("BUTTON", "go", "Reset_grid");
		assertEquals("Reset grid", WallpaperWidget.buttonText(b, 5));
		assertEquals(6f, WallpaperWidget.next(b, 5), 0f);
	}
}
