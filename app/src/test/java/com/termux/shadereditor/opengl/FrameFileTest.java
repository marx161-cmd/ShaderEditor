package com.termux.shadereditor.opengl;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;

/** v159 FRAME_FILE: declaration, header check and changed-row runs (layout = toybox LeanFrame.h). */
public class FrameFileTest {
	private static ByteBuffer frame(int w, int h, int seq, int[] rowSeq) {
		ByteBuffer b = ByteBuffer.allocate(FrameFile.HDR + 4 * h + w * 2 * h).order(ByteOrder.LITTLE_ENDIAN);
		b.putInt(0, FrameFile.MAGIC).putInt(4, 1).putInt(8, w).putInt(12, h).putInt(16, 2).putInt(20, seq);
		for (int y = 0; y < h; ++y) {
			b.putInt(FrameFile.HDR + 4 * y, rowSeq[y]);
		}
		return b;
	}

	@Test
	public void parse() {
		assertNull(FrameFile.parse("void main(){}"));
		assertArrayEquals(new String[]{"u_toybox", "/data/data/com.termux/files/home/.shader/feeds/toybox.frame"},
				FrameFile.parse("x\n#define FRAME_FILE u_toybox toybox.frame\ny"));
		assertEquals("/data/data/com.termux/files/home/a/b.frame", FrameFile.parse("#define FRAME_FILE s ~/a/b.frame")[1]);
		assertEquals("/data/local/tmp/t.frame", FrameFile.parse("#define FRAME_FILE s /data/local/tmp/t.frame")[1]);
		assertNull(FrameFile.parse("#define FRAME_FILE onlyone"));
	}

	@Test
	public void header() {
		assertNotNull(FrameFile.header(frame(4, 3, 2, new int[]{0, 0, 0})));
		ByteBuffer bad = frame(4, 3, 2, new int[]{0, 0, 0});
		bad.putInt(0, 0);
		assertNull(FrameFile.header(bad));
		ByteBuffer small = ByteBuffer.allocate(80).order(ByteOrder.LITTLE_ENDIAN);
		small.putInt(0, FrameFile.MAGIC).putInt(4, 1).putInt(8, 4).putInt(12, 3).putInt(16, 2);
		assertNull(FrameFile.header(small));   // file shorter than its rows
	}

	@Test
	public void runs() {
		ByteBuffer b = frame(4, 6, 8, new int[]{2, 8, 8, 4, 8, 6});
		int[] r = new int[8];
		assertEquals(1, FrameFile.changedRuns(b, 6, -1, r));
		assertArrayEquals(new int[]{0, 6}, new int[]{r[0], r[1]});
		assertEquals(2, FrameFile.changedRuns(b, 6, 4, r));
		assertArrayEquals(new int[]{1, 2, 4, 2}, new int[]{r[0], r[1], r[2], r[3]});
		assertEquals(0, FrameFile.changedRuns(b, 6, 8, r));
	}

	/** A real file written by the toybox host build (toybox-host --frames N): TOYBOX_FRAME_FIXTURE=<path>. */
	@Test
	public void realFile() throws Exception {
		String p = System.getenv("TOYBOX_FRAME_FIXTURE");
		if (p == null) {
			return;
		}
		try (RandomAccessFile raf = new RandomAccessFile(p, "r"); FileChannel ch = raf.getChannel()) {
			MappedByteBuffer m = ch.map(FileChannel.MapMode.READ_ONLY, 0, raf.length());
			m.order(ByteOrder.LITTLE_ENDIAN);
			int[] h = FrameFile.header(m);
			assertNotNull(h);
			assertEquals(0, h[3] & 1);
			int[] r = new int[h[1] + 2];
			int n = FrameFile.changedRuns(m, h[1], -1, r);
			assertEquals(1, n);
			assertEquals(h[1], r[1]);
			int nz = 0;
			for (int y = 0; y < h[1]; ++y) {
				if ((m.getInt(FrameFile.HDR + 4 * y) & 0xffffffffL) == (h[3] & 0xffffffffL)) {
					++nz;
				}
			}
			assertTrue("some rows stamped with the last seq", nz > 0);
			assertEquals(0, FrameFile.changedRuns(m, h[1], h[3] & 0xffffffffL, r));
			System.out.println("fixture " + h[0] + "x" + h[1] + " seq " + h[3] + " rows in last write " + nz);
		}
	}
}
