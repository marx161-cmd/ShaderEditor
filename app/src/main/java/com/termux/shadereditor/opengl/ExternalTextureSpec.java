package com.termux.shadereditor.opengl;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * A shader-declared external texture: an arbitrary {@code sampler2D <name>}
 * whose pixel data is read from a raw file in the external texture directory.
 *
 * <p>Declared in the shader source (shared preamble or anywhere) as:
 *
 * <pre>#define EXT_TEXTURE_&lt;name&gt; &lt;format&gt; &lt;width&gt; &lt;height&gt; [linear]</pre>
 *
 * Formats: r32f, rgba8, rgba16f, and (v152) r16 = one 16-bit normalised channel (0..65535 reads as
 * 0..1; GL_EXT_texture_norm16), made for big height maps. {@code linear} (v152) = bilinear filtering
 * instead of nearest (not for r32f: this GPU cannot filter 32-bit floats). The file is memory-mapped
 * for the upload (v152), so its size is not bound by the Java heap.
 *
 * <p>The {@code #define} is a legal, unused object-like GLSL macro so it survives
 * compilation unchanged and has no effect on line mapping.
 *
 * <p>BACKDROPS (v105): an image file (PNG / JPEG / WebP) from {@code ~/shaders/backdrops/}, decoded
 * to RGBA8 at its own size, declared as
 *
 * <pre>#define BACKDROP_&lt;name&gt; &lt;file name&gt;</pre>
 *
 * plus {@code uniform sampler2D <name>;} (and optionally {@code uniform vec2 <name>Res;} = its size
 * in pixels). Rows are uploaded top-to-bottom, like the .bin bridge: sample with
 * {@code vec2(u, 1.0 - v)}. {@code file} is null for the raw .bin textures; width/height are 0
 * for backdrops (they come from the file).
 */
record ExternalTextureSpec(
		@NonNull String name,
		@NonNull Format format,
		int width,
		int height,
		@Nullable String file,
		boolean linear) {

	enum Format {
		R32F(true, 4),
		RGBA8(false, 4),
		RGBA16F(true, 8),
		R16(true, 2),
		BITMAP(false, 4);

		final boolean requiresEs3;
		final int bytesPerPixel;

		Format(boolean requiresEs3, int bytesPerPixel) {
			this.requiresEs3 = requiresEs3;
			this.bytesPerPixel = bytesPerPixel;
		}
	}
}
