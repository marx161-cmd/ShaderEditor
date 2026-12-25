package com.termux.shadereditor.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** v157 shelf control kinds: the declaration lines (SHELF_STATE.md "Declaration format"). */
public class ShelfControlsParseTest {
	@Test
	public void kinds() {
		ShelfControls.Control t = ShelfControls.parseLine("TEXT", "ask", "Ask_the_model: type_a_question");
		assertEquals(ShelfControls.TEXT, t.kind);
		assertEquals("Ask the model", t.label);
		assertEquals("type a question", t.hint);
		assertTrue(!t.hasUniform());
		ShelfControls.Control i = ShelfControls.parseLine("IMAGE", "photo", "Photo");
		assertEquals(ShelfControls.IMAGE, i.kind);
		assertEquals("u_ctl_photo", i.uniform);
		assertTrue(i.hasUniform());
		ShelfControls.Control b = ShelfControls.parseLine("BUTTON", "reset", "Reset_grid // comment");
		assertEquals(ShelfControls.BUTTON, b.kind);
		assertEquals("Reset grid", b.label);
		ShelfControls.Control c = ShelfControls.parseLine("CHOICE", "col", "Colour: teal | red");
		assertEquals(2, c.options.length);
		assertNull(ShelfControls.parseLine("CHOICE", "col", "Colour:"));
		ShelfControls.Control s = ShelfControls.parseLine("SLIDER", "sp", "Speed: 0 3 1");
		assertEquals(3f, s.max, 0f);
		assertNull(ShelfControls.parseLine("SLIDER", "sp", "Speed: 3 0"));
		assertEquals(1f, ShelfControls.parseLine("TOGGLE", "st", "Stripes: on").start, 0f);
	}

	@Test
	public void declarationsInSource() {
		String src = "#define SHELF_TEXT_ask Ask\n#define SHELF_IMAGE_photo Photo\n#define SHELF_BUTTON_go Go\n"
				+ "#define SHELF_TOGGLE_a A\n";
		ShelfControls.Control[] cs = ShelfControls.parseAll(src);
		assertEquals(4, cs.length);
		assertEquals(ShelfControls.TEXT, cs[0].kind);
		assertEquals(ShelfControls.IMAGE, cs[1].kind);
		assertEquals(ShelfControls.BUTTON, cs[2].kind);
		assertEquals(ShelfControls.TOGGLE, cs[3].kind);
	}
}
