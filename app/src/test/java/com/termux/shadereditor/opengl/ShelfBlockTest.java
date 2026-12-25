package com.termux.shadereditor.opengl;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/** v157 SHELF block of the .in.bin return file: the layout a program reads (SHELF_STATE.md). */
public class ShelfBlockTest {
	private static ByteBuffer buf(int lead) {
		ByteBuffer b = ByteBuffer.allocate(lead + ShelfBlock.SIZE).order(ByteOrder.LITTLE_ENDIAN);
		for (int i = 0; i < b.capacity(); ++i) {
			b.put(i, (byte) 0x5A);   // garbage: every byte of the block must be written
		}
		return b;
	}

	@Test
	public void sizeAndOffsets() {
		assertEquals(16, ShelfBlock.ENTRIES_OFF);
		assertEquals(528, ShelfBlock.TEXTS_OFF);
		assertEquals(4624, ShelfBlock.SIZE);
	}

	@Test
	public void entriesAndTexts() {
		int off = 300;
		ByteBuffer b = buf(off);
		ShelfBlock.write(b, off, 3, new int[]{0, 3, 5}, new String[]{"colour", "question", "averyveryverylongid"},
				new float[]{2f, 0f, 7f}, new String[]{"", "what is this?", ""}, 42);
		assertEquals(0x31534252, b.getInt(off));
		assertEquals(3, b.getInt(off + 4));
		assertEquals(42, b.getInt(off + 8));
		assertEquals(0, b.getInt(off + 12));
		// entry 0
		assertEquals("colour", id(b, off, 0));
		assertEquals(0, b.getInt(off + 16 + 16));
		assertEquals(2f, b.getFloat(off + 16 + 20), 0f);
		assertEquals(0, b.getInt(off + 16 + 24));
		// entry 1: text
		assertEquals(3, b.getInt(off + 16 + 32 + 16));
		assertEquals(13, b.getInt(off + 16 + 32 + 24));
		byte[] t = new byte[13];
		for (int k = 0; k < 13; ++k) {
			t[k] = b.get(off + 528 + 256 + k);
		}
		assertEquals("what is this?", new String(t, StandardCharsets.UTF_8));
		assertEquals(0, b.get(off + 528 + 256 + 13));
		// entry 2: id cut at 15 bytes + zero
		assertEquals("averyveryverylo", id(b, off, 2));
		assertEquals(5, b.getInt(off + 16 + 64 + 16));
		assertEquals(7f, b.getFloat(off + 16 + 64 + 20), 0f);
		// unused entries and texts are zero, the lead is untouched
		for (int i = 3; i < 16; ++i) {
			for (int k = 0; k < 32; ++k) {
				assertEquals(0, b.get(off + 16 + 32 * i + k));
			}
		}
		for (int k = 528 + 512; k < ShelfBlock.SIZE; ++k) {
			assertEquals(0, b.get(off + k));
		}
		assertEquals(0x5A, b.get(off - 1));
	}

	@Test
	public void moreThanSixteenIsCut() {
		ByteBuffer b = buf(0);
		int[] k = new int[20];
		String[] ids = new String[20];
		float[] v = new float[20];
		String[] t = new String[20];
		for (int i = 0; i < 20; ++i) {
			ids[i] = "c" + i;
			t[i] = "";
		}
		ShelfBlock.write(b, 0, 20, k, ids, v, t, 1);
		assertEquals(16, b.getInt(4));
	}

	@Test
	public void utf8CutNeverSplitsACharacter() {
		String s = "a" + "ä".repeat(200);   // 1 + 400 bytes
		byte[] c = ShelfBlock.utf8Cut(s, 256);
		assertEquals(255, c.length);        // 256 would end inside an "ä"
		assertEquals("a" + "ä".repeat(127), new String(c, StandardCharsets.UTF_8));
		assertArrayEquals(new byte[0], ShelfBlock.utf8Cut(null, 256));
		assertEquals(256, ShelfBlock.utf8Cut("x".repeat(300), 256).length);
	}

	private static String id(ByteBuffer b, int off, int i) {
		StringBuilder s = new StringBuilder();
		for (int k = 0; k < 16; ++k) {
			byte c = b.get(off + 16 + 32 * i + k);
			if (c == 0) {
				break;
			}
			s.append((char) c);
		}
		return s.toString();
	}
}
