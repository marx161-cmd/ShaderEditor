package com.termux.shadereditor.beat;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import androidx.annotation.NonNull;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;

/**
 * The Rust live-analysis block (comrade: shader-rust crates audio-core + shader-audio,
 * plan shader-backdrop/AUDIO_RUST_HANDOFF.md). The process `~/shader-audio/shader-audio`
 * reads JDSP's bands.bin and publishes ONE fixed-size block under a seqlock (the u32
 * `seq` field, odd = mid-write) in `~/.shader/analysis.bin`, with the block's layout as
 * JSON next to it. This reader takes its field offsets FROM that layout file, so there is
 * no hand-copied struct to keep in sync. Events go back as text datagrams.
 * Not thread-safe; used from BeatClock's thread only.
 */
final class RustAudio {
	private static final String HOME = "/data/data/com.termux/files/home";
	static final File BLOCK = new File(HOME, ".shader/analysis.bin");
	private static final File LAYOUT = new File(HOME, ".shader/analysis.bin.layout.json");
	private static final String SOCK = "/data/data/com.termux/files/usr/tmp/shader-audio.sock";
	/** The switch: this file present = BeatClock uses the Rust block (delete it = the Java clock). */
	static final File SWITCH = new File(HOME, ".shader/audio_rust");

	private final HashMap<String, int[]> fields = new HashMap<>(); // name -> {offset, count}
	private final MappedByteBuffer map;
	private final byte[] copy;
	private final ByteBuffer bulk;
	private final ByteBuffer buf;
	private final int seqOff;
	private int lastSeq = -1;
	private LocalSocket sock;
	private OutputStream out;

	RustAudio() throws Exception {
		JSONObject lay = new JSONObject(new String(Files.readAllBytes(LAYOUT.toPath()), StandardCharsets.UTF_8));
		int size = lay.getInt("size");
		seqOff = lay.getInt("seq_offset");
		JSONArray fs = lay.getJSONArray("fields");
		for (int i = 0; i < fs.length(); i++) {
			JSONObject f = fs.getJSONObject(i);
			fields.put(f.getString("name"), new int[]{f.getInt("offset"), f.getInt("count")});
		}
		if (BLOCK.length() < size) {
			throw new IOException("analysis.bin shorter than its layout");
		}
		try (FileChannel ch = FileChannel.open(BLOCK.toPath(), StandardOpenOption.READ)) {
			map = ch.map(FileChannel.MapMode.READ_ONLY, 0, size);
		}
		map.order(ByteOrder.LITTLE_ENDIAN);
		copy = new byte[size];
		bulk = map.duplicate();
		buf = ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN);
	}

	/** Copies one consistent block; true when it is a NEW one (the writer wrote since the last call). */
	boolean read() {
		for (int tries = 0; tries < 8; tries++) {
			int g = map.getInt(seqOff);
			if ((g & 1) != 0) {
				continue;
			}
			bulk.position(0);
			bulk.get(copy, 0, copy.length);          // one bulk copy (a get() per byte cost as much as the old analysis)
			if (map.getInt(seqOff) == g) {
				boolean fresh = g != lastSeq;
				lastSeq = g;
				return fresh;
			}
		}
		return false;
	}

	boolean has(@NonNull String name) {
		return fields.containsKey(name);
	}

	float f32(@NonNull String name) {
		int[] f = fields.get(name);
		return f == null ? 0f : buf.getFloat(f[0]);
	}

	float[] f32s(@NonNull String name, int n) {
		float[] v = new float[n];
		int[] f = fields.get(name);
		if (f != null) {
			for (int i = 0; i < Math.min(n, f[1]); i++) {
				v[i] = buf.getFloat(f[0] + 4 * i);
			}
		}
		return v;
	}

	double f64(@NonNull String name) {
		int[] f = fields.get(name);
		return f == null ? 0.0 : buf.getDouble(f[0]);
	}

	long i64(@NonNull String name) {
		int[] f = fields.get(name);
		return f == null ? 0L : buf.getLong(f[0]);
	}

	/** One event line to the process (shader-audio's src/main.rs header lists them); dropped if it is not there. */
	void send(@NonNull String line) {
		try {
			if (sock == null) {
				sock = new LocalSocket(LocalSocket.SOCKET_DGRAM);
				sock.connect(new LocalSocketAddress(SOCK, LocalSocketAddress.Namespace.FILESYSTEM));
				out = sock.getOutputStream();
			}
			out.write(line.getBytes(StandardCharsets.UTF_8));
		} catch (IOException e) {
			close();
		}
	}

	void close() {
		try {
			if (sock != null) {
				sock.close();
			}
		} catch (IOException ignored) {
		}
		sock = null;
		out = null;
	}
}
