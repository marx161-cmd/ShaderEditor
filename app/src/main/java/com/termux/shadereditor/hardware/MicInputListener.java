package com.termux.shadereditor.hardware;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

import androidx.core.content.ContextCompat;

public class MicInputListener extends AbstractListener {
	private static final int SAMPLE_RATE = 44100; // Hz
	private static final int CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO;
	private static final int AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT;
	private static final int BUFFER_SIZE = AudioRecord.getMinBufferSize(
			SAMPLE_RATE,
			CHANNEL_CONFIG,
			AUDIO_FORMAT);

	private AudioRecord audioRecord;
	private Thread recordingThread;
	private volatile boolean isRecording = false;
	private float currentAmplitude = 0f;

	// ---- mic_bands (2026-12-15): the mic's spectrum as 108 semitone bands, band b = MIDI 21 + b, in the
	// same scale as bands_db (norm_db: 0..1 over -60..0 dB), so a shader can treat a voice like a song.
	// Constant-Q: band b is a Hann-windowed single-frequency DFT over the last Q periods of its own pitch
	// (Q = 17 = one semitone wide), longest window RING samples. Bands outside BAND_LO..BAND_HI stay 0
	// (below: windows too long; above: nothing a voice or a room instrument puts there usefully).
	public static final int BANDS = 108;
	private static final int RING = 8192;
	private static final int BAND_LO = 12;       // MIDI 33, 55 Hz
	private static final int BAND_HI = 87;       // MIDI 108, 4186 Hz
	private static final double Q = 17.0;
	private static final float MIC_GAIN_DB = 20f;   // a voice at arm's length reads ~20 dB under played music
	private static final float GATE_DB = -58f;      // raw band level under this = room noise, shown as 0
	private static final int CHUNK = 1470;          // 30 analyses per second
	private final float[] ring = new float[RING];
	private int ringPos = 0;
	private final int[] winLen = new int[BANDS];
	private final double[] cosW = new double[BANDS];
	private final double[] sinW = new double[BANDS];
	private volatile float[] bands = new float[BANDS];
	private float[] bandsSpare = new float[BANDS];
	private volatile boolean wantBands = false;

	private final Context context;

	public MicInputListener(Context context) {
		super(context);
		this.context = context;
		for (int b = BAND_LO; b <= BAND_HI; b++) {
			double f = 440.0 * Math.pow(2.0, (21 + b - 69) / 12.0);
			int n = (int) Math.min(RING, Math.round(Q * SAMPLE_RATE / f));
			// a whole number of periods in the window: the Hann side terms below sit exactly on bins
			int periods = Math.max(2, (int) Math.round(n * f / SAMPLE_RATE));
			n = (int) Math.min(RING, Math.round(periods * SAMPLE_RATE / f));
			winLen[b] = n;
			double w = 2.0 * Math.PI * f / SAMPLE_RATE;
			cosW[b] = Math.cos(w);
			sinW[b] = Math.sin(w);
		}
	}

	/** Ask for the spectrum (mic_bands). Off by default: micAmplitude alone costs nothing extra. */
	public void setWantBands(boolean want) {
		wantBands = want;
	}

	/** Latest 108 bands (norm_db 0..1, as bands_db). Do not modify. */
	public float[] getBands() {
		return bands;
	}

	private void analyse() {
		float[] out = bandsSpare;
		for (int b = BAND_LO; b <= BAND_HI; b++) {
			int n = winLen[b];
			double c = cosW[b], s = sinW[b];
			// one pass: rotate a phasor by the band's frequency, with the Hann window from a second phasor
			double wr = 1.0, wi = 0.0;                       // e^{-j w k}
			double hc = Math.cos(2.0 * Math.PI / n), hs = Math.sin(2.0 * Math.PI / n);
			double hr = 1.0, hi = 0.0;                       // e^{j 2 pi k / n}
			double re = 0.0, im = 0.0;
			int idx = ringPos - n;
			if (idx < 0) {
				idx += RING;
			}
			for (int k = 0; k < n; k++) {
				double x = ring[idx] * (0.5 - 0.5 * hr);
				re += x * wr;
				im -= x * wi;
				double t = wr * c - wi * s;
				wi = wr * s + wi * c;
				wr = t;
				t = hr * hc - hi * hs;
				hi = hr * hs + hi * hc;
				hr = t;
				if (++idx == RING) {
					idx = 0;
				}
			}
			double amp = Math.sqrt(re * re + im * im) / (0.25 * n);   // sine of amplitude 1 -> 1
			double db = 20.0 * Math.log10(Math.max(amp, 1e-9));
			out[b] = db < GATE_DB ? 0f : (float) Math.max(0.0, Math.min(1.0, 1.0 + (db + MIC_GAIN_DB) / 60.0));
		}
		bandsSpare = bands;
		bands = out;
	}

	@Override
	public void unregister() {
		if (!isRecording) {
			return;
		}

		isRecording = false;
		if (recordingThread != null) {
			try {
				recordingThread.join();
			} catch (InterruptedException e) {
				// Ignore.
			}
			recordingThread = null;
		}

		if (audioRecord != null) {
			audioRecord.stop();
			audioRecord.release();
			audioRecord = null;
		}
		currentAmplitude = 0f;
		bands = new float[BANDS];
	}

	public boolean register() {


		if (isRecording) {
			return true;
		}

		if (ContextCompat.checkSelfPermission(this.context, Manifest.permission.RECORD_AUDIO)
				!= PackageManager.PERMISSION_GRANTED) {
			return false;
		}

		if (BUFFER_SIZE == AudioRecord.ERROR_BAD_VALUE || BUFFER_SIZE == AudioRecord.ERROR) {
			return false;
		}

		audioRecord = new AudioRecord(
				MediaRecorder.AudioSource.MIC,
				SAMPLE_RATE,
				CHANNEL_CONFIG,
				AUDIO_FORMAT,
				BUFFER_SIZE);

		if (audioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
			audioRecord.release();
			audioRecord = null;
			return false;
		}

		isRecording = true;
		recordingThread = new Thread(new Runnable() {
			@Override
			public void run() {
				processAudioData();
			}
		});
		recordingThread.start();

		return true;
	}

	private void processAudioData() {
		short[] buffer = new short[Math.min(BUFFER_SIZE / 2, CHUNK)]; // 16-bit PCM, so 2 bytes per sample
		int sinceAnalysis = 0;
		audioRecord.startRecording();

		while (isRecording) {
			int read = audioRecord.read(buffer, 0, buffer.length);
			if (read > 0) {
				long sum = 0;
				for (int i = 0; i < read; i++) {
					sum += Math.abs(buffer[i]);
				}
				currentAmplitude = ((float) sum / read) / (float) Short.MAX_VALUE;
				if (wantBands) {
					for (int i = 0; i < read; i++) {
						ring[ringPos] = buffer[i] / 32768f;
						if (++ringPos == RING) {
							ringPos = 0;
						}
					}
					sinceAnalysis += read;
					if (sinceAnalysis >= CHUNK) {
						sinceAnalysis = 0;
						analyse();
					}
				}
			}
		}
	}

	public float getAmplitude() {
		return currentAmplitude;
	}
}
