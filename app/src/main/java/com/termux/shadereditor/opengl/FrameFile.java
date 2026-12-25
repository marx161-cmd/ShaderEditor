package com.termux.shadereditor.opengl;

import android.opengl.GLES20;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * FRAME FILE (v159, toybox port, SHELF_STATE.md "v159"): a picture a sidecar program writes as an mmap'd file, shown
 * as a texture. One line in the shader:
 * <pre>#define FRAME_FILE &lt;sampler&gt; &lt;file&gt;      e.g.  #define FRAME_FILE u_toybox toybox.frame</pre>
 * plus "uniform sampler2D &lt;sampler&gt;;". File: bare name = ~/.shader/feeds/&lt;file&gt;, "~/..." = Termux home,
 * "/..." absolute (same forms as WIDGET_READOUT). Layout = the toybox core's LeanFrame.h ("TBX1", little endian):
 * header 64 bytes (magic, version 1, width cells, height, bytesPerCell 2, seq, step, rowsChanged), u32 rowSeq[height],
 * then height rows of width * 2 bytes. Texture: RGBA8, (width * bytesPerCell / 4) x height, NEAREST, never filtered.
 * Seqlock: seq odd = writer inside; upload only rows whose rowSeq is newer than the seq uploaded last (one
 * glTexSubImage2D per run of rows); seq moved during the copy = torn, try again next frame; seq unchanged = nothing
 * at all (no copy, no upload). Missing file = retried once a second, the sampler stays unbound (reads black).
 */
public final class FrameFile {
	private static final String TAG = "FrameFile";
	static final int MAGIC = 0x31584254;   // "TBX1"
	static final int HDR = 64;
	private static final long RETRY_NS = 1_000_000_000L;
	private static final Pattern PATTERN = Pattern.compile(
			"^#define[ \\t]+FRAME_FILE[ \\t]+([A-Za-z_][A-Za-z0-9_]*)[ \\t]+(\\S+)[ \\t]*$", Pattern.MULTILINE);
	private static final String HOME = "/data/data/com.termux/files/home";

	/** {sampler, absolute path} of the first FRAME_FILE line, or null. */
	@Nullable
	public static String[] parse(@Nullable String src) {
		if (src == null) {
			return null;
		}
		Matcher m = PATTERN.matcher(src);
		if (!m.find()) {
			return null;
		}
		return new String[]{m.group(1), resolve(m.group(2))};
	}

	@NonNull
	static String resolve(@NonNull String f) {
		if (f.startsWith("/")) {
			return f;
		}
		if (f.startsWith("~/")) {
			return HOME + f.substring(1);
		}
		return HOME + "/.shader/feeds/" + f;
	}

	/** Pure part (unit-tested): the header of a stable frame, or null when not usable. {width, height, bpc, seq} */
	@Nullable
	static int[] header(@NonNull ByteBuffer b) {
		if (b.capacity() < HDR || b.getInt(0) != MAGIC || b.getInt(4) != 1) {
			return null;
		}
		int w = b.getInt(8), h = b.getInt(12), bpc = b.getInt(16);
		if (w <= 0 || h <= 0 || h > 8192 || (bpc != 2 && bpc != 4) || (w * bpc) % 4 != 0) {
			return null;
		}
		if ((long) HDR + 4L * h + (long) w * bpc * h > b.capacity()) {
			return null;
		}
		return new int[]{w, h, bpc, b.getInt(20)};
	}

	/**
	 * Pure part (unit-tested): runs of rows changed after uploadedSeq, as (first row, row count) pairs in runs;
	 * returns the number of pairs. uploadedSeq &lt; 0 = everything.
	 */
	static int changedRuns(@NonNull ByteBuffer b, int height, long uploadedSeq, @NonNull int[] runs) {
		int n = 0, start = -1;
		for (int y = 0; y <= height; ++y) {
			boolean ch = y < height && (uploadedSeq < 0 || (b.getInt(HDR + 4 * y) & 0xffffffffL) > uploadedSeq);
			if (ch && start < 0) {
				start = y;
			} else if (!ch && start >= 0) {
				runs[2 * n] = start;
				runs[2 * n + 1] = y - start;
				++n;
				start = -1;
			}
		}
		return n;
	}

	@NonNull
	private final String sampler;
	@NonNull
	private final File file;
	@Nullable
	private MappedByteBuffer map;
	private long nextTry;
	private int width;   // cells
	private int height;
	private int bpc;
	private long uploadedSeq = -1;
	@Nullable
	private Tex tex;
	private int[] runs = new int[0];
	@Nullable
	private ByteBuffer staging;

	FrameFile(@NonNull String sampler, @NonNull String path) {
		this.sampler = sampler;
		this.file = new File(path);
	}

	@NonNull
	String getSampler() {
		return sampler;
	}

	@NonNull
	String getPath() {
		return file.getPath();
	}

	/** Per frame, GL thread, before the passes draw. */
	void apply(@NonNull GlDevice device, @NonNull List<ProgramBindings> bindings, long nowNs) {
		upload(device, nowNs);
		Tex t = tex;
		for (ProgramBindings pb : bindings) {
			pb.setTexture(sampler, t);
		}
	}

	private void upload(@NonNull GlDevice device, long nowNs) {
		if (map == null) {
			if (nowNs < nextTry) {
				return;
			}
			nextTry = nowNs + RETRY_NS;
			map = mapFile();
			if (map == null) {
				return;
			}
		}
		MappedByteBuffer m = map;
		int[] h = header(m);
		if (h == null) {
			map = null;   // not written yet, or rewritten with another size (new grid): map it again next second
			return;
		}
		int seq = h[3];
		if ((seq & 1) != 0 || (seq & 0xffffffffL) == uploadedSeq) {
			return;   // writer inside, or nothing changed
		}
		if (h[0] != width || h[1] != height || h[2] != bpc || tex == null || !tex.isValid()) {
			createTexture(device, h[0], h[1], h[2]);
			uploadedSeq = -1;
		}
		if (runs.length < height + 2) {
			runs = new int[height + 2];
		}
		int n = changedRuns(m, height, uploadedSeq, runs);
		int rowBytes = width * bpc;
		int texW = rowBytes / 4;
		int pix = HDR + 4 * height;
		ByteBuffer st = staging;
		if (st == null || st.capacity() < rowBytes * height) {
			st = staging = ByteBuffer.allocateDirect(rowBytes * height).order(ByteOrder.LITTLE_ENDIAN);
		}
		// copy every changed run first, then check the seqlock, then upload (a torn copy never reaches the GPU)
		for (int i = 0; i < n; ++i) {
			int y0 = runs[2 * i], rows = runs[2 * i + 1];
			ByteBuffer src = m.duplicate();
			src.position(pix + y0 * rowBytes).limit(pix + (y0 + rows) * rowBytes);
			ByteBuffer dst = st.duplicate();
			dst.position(y0 * rowBytes);
			dst.put(src);
		}
		if (m.getInt(20) != seq) {
			return;   // torn: the writer moved on, next frame
		}
		device.bindTexture(0, tex);
		GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 4);
		for (int i = 0; i < n; ++i) {
			int y0 = runs[2 * i], rows = runs[2 * i + 1];
			ByteBuffer b = st.duplicate();
			b.position(y0 * rowBytes);
			GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, y0, texW, rows,
					GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, b);
		}
		uploadedSeq = seq & 0xffffffffL;
	}

	private void createTexture(@NonNull GlDevice device, int w, int h, int b) {
		if (tex != null) {
			device.deleteTexture(tex);
		}
		width = w;
		height = h;
		bpc = b;
		int[] ids = new int[1];
		GLES20.glGenTextures(1, ids, 0);
		tex = new Tex(ids[0], w * b / 4, h);
		device.bindTexture(0, tex);
		GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST);
		GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST);
		GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
		GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
		GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w * b / 4, h, 0,
				GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
	}

	@Nullable
	private MappedByteBuffer mapFile() {
		if (!file.exists()) {
			return null;
		}
		try (RandomAccessFile raf = new RandomAccessFile(file, "r"); FileChannel ch = raf.getChannel()) {
			if (raf.length() < HDR) {
				return null;
			}
			MappedByteBuffer m = ch.map(FileChannel.MapMode.READ_ONLY, 0, raf.length());
			m.order(ByteOrder.LITTLE_ENDIAN);
			return m;
		} catch (Exception e) {
			Log.w(TAG, "cannot map " + file, e);
			return null;
		}
	}

	/** GL objects die with the context: forget them (fresh context, device null) or delete them (live context). */
	void releaseGl(@Nullable GlDevice device) {
		if (tex != null && device != null) {
			device.deleteTexture(tex);
		}
		tex = null;
		uploadedSeq = -1;
	}

	private static final class Tex implements GlTexture {
		private int id;
		private final int w;
		private final int h;

		Tex(int id, int w, int h) {
			this.id = id;
			this.w = w;
			this.h = h;
		}

		@Override
		public int getId() {
			return id;
		}

		@Override
		public int getTarget() {
			return GLES20.GL_TEXTURE_2D;
		}

		@Override
		public int getWidth() {
			return w;
		}

		@Override
		public int getHeight() {
			return h;
		}

		@Override
		public boolean isValid() {
			return id != 0;
		}

		@Override
		public void invalidate() {
			id = 0;
		}
	}
}
