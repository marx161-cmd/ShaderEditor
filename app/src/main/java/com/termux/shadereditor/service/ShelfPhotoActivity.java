package com.termux.shadereditor.service;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

/**
 * v157 WALLPAPER SHELF photo control (SHELF_IMAGE_<id>, SHELF_STATE.md): the shelf is an overlay window and cannot ask
 * for a result, so this invisible activity opens the system photo picker, copies the picked photo as a JPEG (long side
 * at most {@link #LONG_SIDE} px, EXIF orientation applied) to ShelfControls.imageTarget and hands the path to
 * ShelfControls. A photo picked after the wallpaper changed is dropped.
 */
public class ShelfPhotoActivity extends Activity {
	private static final String TAG = "WallpaperShelf";
	private static final String EXTRA_SHADER = "shader";
	private static final String EXTRA_CONTROL = "control";
	private static final int REQ = 1;
	static final int LONG_SIDE = 1024;

	private long shader;
	private String control;

	static void start(@NonNull Context c, long shader, @NonNull String control) {
		c.startActivity(new Intent(c, ShelfPhotoActivity.class)
				.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION)
				.putExtra(EXTRA_SHADER, shader)
				.putExtra(EXTRA_CONTROL, control));
	}

	@Override
	protected void onCreate(@Nullable Bundle state) {
		super.onCreate(state);
		shader = getIntent().getLongExtra(EXTRA_SHADER, -1);
		control = getIntent().getStringExtra(EXTRA_CONTROL);
		if (control == null) {
			finish();
			return;
		}
		if (state == null) {
			try {
				startActivityForResult(new Intent(android.provider.MediaStore.ACTION_PICK_IMAGES), REQ);
			} catch (RuntimeException e) {
				startActivityForResult(new Intent(Intent.ACTION_GET_CONTENT).setType("image/*")
						.addCategory(Intent.CATEGORY_OPENABLE), REQ);
			}
		}
	}

	@Override
	protected void onActivityResult(int req, int result, @Nullable Intent data) {
		super.onActivityResult(req, result, data);
		Uri uri = data == null ? null : data.getData();
		File dst = uri == null || result != RESULT_OK ? null : ShelfControls.imageTarget(shader, control);
		if (dst == null) {
			Log.i(TAG, "photo for " + control + ": nothing picked or the wallpaper changed");
			finish();
			return;
		}
		final Context app = getApplicationContext();
		new Thread(() -> {
			boolean ok = copy(app, uri, dst);
			android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
			main.post(() -> {
				if (ok) {
					ShelfControls.imageSet(app, shader, control, dst);
					Log.i(TAG, "photo for " + control + " -> " + dst);
				}
			});
		}, "ShelfPhoto").start();
		finish();
	}

	private static boolean copy(@NonNull Context c, @NonNull Uri uri, @NonNull File dst) {
		try {
			BitmapFactory.Options o = new BitmapFactory.Options();
			o.inJustDecodeBounds = true;
			try (InputStream in = c.getContentResolver().openInputStream(uri)) {
				BitmapFactory.decodeStream(in, null, o);
			}
			int sample = 1;
			while (Math.max(o.outWidth, o.outHeight) / (sample * 2) >= LONG_SIDE) {
				sample *= 2;
			}
			o = new BitmapFactory.Options();
			o.inSampleSize = sample;
			Bitmap bm;
			try (InputStream in = c.getContentResolver().openInputStream(uri)) {
				bm = BitmapFactory.decodeStream(in, null, o);
			}
			if (bm == null) {
				return false;
			}
			int rot = 0;
			try (InputStream in = c.getContentResolver().openInputStream(uri)) {
				if (in != null) {
					int ori = new ExifInterface(in).getAttributeInt(ExifInterface.TAG_ORIENTATION,
							ExifInterface.ORIENTATION_NORMAL);
					rot = ori == ExifInterface.ORIENTATION_ROTATE_90 ? 90
							: ori == ExifInterface.ORIENTATION_ROTATE_180 ? 180
							: ori == ExifInterface.ORIENTATION_ROTATE_270 ? 270 : 0;
				}
			} catch (Exception ignored) {
				// no EXIF: as decoded
			}
			float scale = Math.min(1f, (float) LONG_SIDE / Math.max(bm.getWidth(), bm.getHeight()));
			if (rot != 0 || scale < 1f) {
				Matrix m = new Matrix();
				m.postScale(scale, scale);
				m.postRotate(rot);
				bm = Bitmap.createBitmap(bm, 0, 0, bm.getWidth(), bm.getHeight(), m, true);
			}
			File dir = dst.getParentFile();
			if (dir != null) {
				dir.mkdirs();
			}
			File tmp = new File(dir, "." + dst.getName() + ".tmp");
			try (FileOutputStream out = new FileOutputStream(tmp)) {
				bm.compress(Bitmap.CompressFormat.JPEG, 90, out);
			}
			return tmp.renameTo(dst);
		} catch (Exception e) {
			Log.w(TAG, "photo copy failed", e);
			return false;
		}
	}
}
