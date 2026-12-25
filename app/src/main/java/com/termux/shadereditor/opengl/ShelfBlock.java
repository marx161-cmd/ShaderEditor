package com.termux.shadereditor.opengl;

import androidx.annotation.NonNull;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * SHELF BLOCK of the return file ~/.shader/feeds/&lt;feed&gt;.in.bin (input version 5, v157, SHELF_STATE.md): the
 * wallpaper shelf's control values for the wallpaper's program, written by SimFeed inside the same seqlock as the
 * touches. It is the LAST {@link #SIZE} bytes of the file (after the FEED_EXPORT blobs), so readers of versions 1..4
 * are unaffected and a reader finds it at file size - SIZE when the version is 5 or higher.
 * <pre>
 *   +0   u32 magic "RBS1" (0x31534252)
 *   +4   u32 number of controls (0..16, source order)
 *   +8   u32 change counter (bumps on every value change and every wallpaper load)
 *   +12  u32 0
 *   +16  16 entries x 32 bytes:  char id[16] (ASCII, zero padded, cut at 15), u32 kind, f32 value, u32 text bytes, u32 0
 *   +528 16 text slots x 256 bytes: UTF-8, not zero terminated (length in the entry), cut at 256 on a character edge
 * </pre>
 * kind: 0 choice (value = option index), 1 slider, 2 toggle (0 / 1), 3 text (text = the text), 4 image (value 1 = a photo
 * is set, text = absolute path of ShaderEditor's JPEG copy), 5 button (value = presses so far: act on a change).
 * Pure layout code, no Android: unit-tested on the host (ShelfBlockTest).
 */
public final class ShelfBlock {
	public static final int MAGIC = 0x31534252;   // "RBS1" little endian
	public static final int MAX = 16;
	public static final int ID_LEN = 16;
	public static final int ENTRY = 32;
	public static final int TEXT_LEN = 256;
	public static final int ENTRIES_OFF = 16;
	public static final int TEXTS_OFF = ENTRIES_OFF + MAX * ENTRY;
	public static final int SIZE = TEXTS_OFF + MAX * TEXT_LEN;   // 4624

	private ShelfBlock() {
	}

	/** Writes the whole block at {@code off} (the buffer must be little endian). Arrays may be longer than n. */
	public static void write(@NonNull ByteBuffer b, int off, int n, @NonNull int[] kinds, @NonNull String[] ids,
			@NonNull float[] values, @NonNull String[] texts, int changes) {
		n = Math.max(0, Math.min(MAX, n));
		b.putInt(off, MAGIC);
		b.putInt(off + 4, n);
		b.putInt(off + 8, changes);
		b.putInt(off + 12, 0);
		for (int i = 0; i < MAX; ++i) {
			int e = off + ENTRIES_OFF + i * ENTRY;
			int t = off + TEXTS_OFF + i * TEXT_LEN;
			byte[] id = i < n && ids[i] != null ? ids[i].getBytes(StandardCharsets.US_ASCII) : new byte[0];
			for (int k = 0; k < ID_LEN; ++k) {
				b.put(e + k, k < id.length && k < ID_LEN - 1 ? id[k] : 0);
			}
			b.putInt(e + 16, i < n ? kinds[i] : 0);
			b.putFloat(e + 20, i < n ? values[i] : 0f);
			byte[] tx = i < n ? utf8Cut(texts[i], TEXT_LEN) : new byte[0];
			b.putInt(e + 24, tx.length);
			b.putInt(e + 28, 0);
			for (int k = 0; k < TEXT_LEN; ++k) {
				b.put(t + k, k < tx.length ? tx[k] : 0);
			}
		}
	}

	/** UTF-8 bytes of s, at most max bytes, never ending inside a character. */
	@NonNull
	static byte[] utf8Cut(String s, int max) {
		if (s == null || s.isEmpty()) {
			return new byte[0];
		}
		byte[] all = s.getBytes(StandardCharsets.UTF_8);
		if (all.length <= max) {
			return all;
		}
		int n = max;
		while (n > 0 && (all[n] & 0xC0) == 0x80) {   // all[n] is a continuation byte: back off to its lead byte
			--n;
		}
		byte[] out = new byte[n];
		System.arraycopy(all, 0, out, 0, n);
		return out;
	}
}
