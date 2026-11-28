package com.termux.shadereditor.opengl;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.List;

final class RendererProgramManager {
	record ReloadResult(
			@NonNull List<ShaderError> textureErrors,
			@NonNull List<ShaderError> programErrors,
			boolean succeeded) {
		@NonNull
		static ReloadResult success(@NonNull List<ShaderError> textureErrors) {
			return new ReloadResult(List.copyOf(textureErrors), List.of(), true);
		}

		@NonNull
		static ReloadResult failure(
				@NonNull List<ShaderError> textureErrors,
				@NonNull List<ShaderError> programErrors) {
			return new ReloadResult(
					List.copyOf(textureErrors),
					List.copyOf(programErrors),
					false);
		}
	}

	record PassProgram(
			@NonNull String name,
			boolean isImage,
			float scale,
			int fixedWidth,
			int fixedHeight,
			int updateRate,
			@NonNull GlProgram program,
			@NonNull ProgramBindings bindings,
			boolean isCompute,
			@NonNull int[] threads,
			@Nullable String sizeImage,
			int repeat) {
	}

	private static final String FULL_SCREEN_VERTEX_SHADER = """
			attribute vec2 position;
			void main() {
				gl_Position = vec4(position, 0., 1.);
			}
			""";
	private static final String FULL_SCREEN_VERTEX_SHADER_3 = """
			in vec2 position;
			void main() {
				gl_Position = vec4(position, 0., 1.);
			}
			""";
	private static final String SURFACE_FRAGMENT_SHADER = """
			#ifdef GL_FRAGMENT_PRECISION_HIGH
			precision highp float;
			#else
			precision mediump float;
			#endif
			
			uniform vec2 resolution;
			uniform sampler2D frame;
			void main(void) {
				gl_FragColor = texture2D(frame,gl_FragCoord.xy / resolution.xy).rgba;
			}
			""";

	private final int maxTextures;

	@Nullable
	private String sourceText;
	@NonNull
	private PreparedShaderSource preparedShaderSource = PreparedShaderSource.empty();
	@NonNull
	private final List<ShaderTextureResources> staleTextureResources = new ArrayList<>();
	private ShaderTextureResources textureResources =
			ShaderTextureResources.empty();
	private int version = 2;
	@Nullable
	private GlProgram surfaceProgram;
	@Nullable
	private GlProgram mainProgram;
	@Nullable
	private ProgramBindings surfaceBindings;
	@NonNull
	private List<PassProgram> passPrograms = List.of();

	RendererProgramManager(int maxTextures) {
		this.maxTextures = maxTextures;
	}

	void setVersion(int version) {
		this.version = version;
		prepareShaderSource(sourceText);
	}

	void setFragmentShader(@Nullable String source) {
		sourceText = source;
		prepareShaderSource(source);
	}

	boolean hasPreparedShader() {
		if (preparedShaderSource.isMultipass()) {
			return !preparedShaderSource.getSections().isEmpty();
		}
		var fragmentShader = preparedShaderSource.getFragmentShader();
		return fragmentShader != null && !fragmentShader.getSource().isEmpty();
	}

	boolean isMultipass() {
		return preparedShaderSource.isMultipass();
	}

	boolean isGles3() {
		return version == 3;
	}

	/** The whole shader text (the `// READ` header lines are parsed from it). */
	@androidx.annotation.Nullable
	String sourceText() {
		return sourceText;
	}

	/** v136: the source mentions the song_ family at all (else the song layer is never looked at). */
	boolean usesSongInputs() {
		return sourceText != null && sourceText.contains("song_") && SONG_WORD.matcher(sourceText).find();
	}

	// a WORD that starts with song_ / SONG_ ("u_ms_song_pos" is not one)
	private static final java.util.regex.Pattern SONG_WORD =
			java.util.regex.Pattern.compile("\\b(?:song|SONG)_\\w");

	// v136 song inputs (SONG_INPUT_SPEC.md B.2): unknown names, stale helper constants, wrong types, missing
	// highp -> load errors with the names file's exact messages, for single-pass AND multipass sources.
	@NonNull
	private List<ShaderError> songInputErrors(@NonNull Context context) {
		String src = sourceText;
		if (src == null || !(src.contains("song_") || src.contains("SONG_")) || !SONG_WORD.matcher(src).find()) {
			return List.of();
		}
		var names = com.termux.shadereditor.beat.SongRuntime.names(context);
		if (names == null) {
			return List.of();
		}
		var spec = new com.termux.shadereditor.beat.SongInputSpec(names);
		List<String> messages = new ArrayList<>();
		for (String unit : ShaderSourcePreparer.compilationUnits(src)) {
			for (String m : spec.validate(unit)) {
				if (!messages.contains(m)) {
					messages.add(m);
				}
			}
		}
		List<ShaderError> out = new ArrayList<>(messages.size());
		for (String m : messages) {
			out.add(ShaderError.createGeneral(m));
			com.termux.shadereditor.beat.SongRuntime.log("SongInput error " + m);
		}
		return out;
	}

	@NonNull
	ReloadResult reload(@NonNull Context context, @NonNull GlDevice device) {
		clearPrograms();

		var textureErrors = textureResources.load(context, device);
		var songErrors = songInputErrors(context);
		if (!songErrors.isEmpty()) {
			return ReloadResult.failure(textureErrors, songErrors);
		}

		if (preparedShaderSource.isMultipass()) {
			return reloadMultiPass(textureErrors, device);
		}

		var surfaceResult = device.createProgram(
				FULL_SCREEN_VERTEX_SHADER,
				SURFACE_FRAGMENT_SHADER,
				ShaderLineMapping.identity());
		if (!surfaceResult.succeeded() || surfaceResult.getProgram() == null) {
			return ReloadResult.failure(textureErrors, surfaceResult.getInfoLog());
		}

		var fragmentShader = preparedShaderSource.getFragmentShader();
		if (fragmentShader == null) {
			device.deleteProgram(surfaceResult.getProgram());
			return ReloadResult.failure(textureErrors, List.of());
		}

		var mainResult = device.createProgram(
				preparedShaderSource.getVertexShader(
						FULL_SCREEN_VERTEX_SHADER,
						FULL_SCREEN_VERTEX_SHADER_3,
						version),
				fragmentShader.getSource(),
				fragmentShader.getLineMapping());
		if (!mainResult.succeeded() || mainResult.getProgram() == null) {
			device.deleteProgram(surfaceResult.getProgram());
			return ReloadResult.failure(textureErrors, mainResult.getInfoLog());
		}

		surfaceProgram = surfaceResult.getProgram();
		mainProgram = mainResult.getProgram();
		surfaceBindings = new ProgramBindings(surfaceProgram);
		return ReloadResult.success(textureErrors);
	}

	@NonNull
	private ReloadResult reloadMultiPass(
			@NonNull List<ShaderError> textureErrors,
			@NonNull GlDevice device) {
		String vertexShader = preparedShaderSource.getVertexShader(
				FULL_SCREEN_VERTEX_SHADER,
				FULL_SCREEN_VERTEX_SHADER_3,
				version);

		List<PassProgram> passes = new ArrayList<>();
		List<ShaderError> programErrors = new ArrayList<>(
				preparedShaderSource.getErrors());
		var images = preparedShaderSource.getComputeImages();
		if (!images.isEmpty()) {
			int units = ShaderSourcePreparer.countImageUnits(images);
			int maxUnits = device.supportsCompute()
					? device.getMaxImageUnits()
					: 0;
			if (units > maxUnits) {
				programErrors.add(ShaderError.createGeneral(
						units + " image units declared (swap images count " +
								"twice), this GPU has " + maxUnits));
			}
		}
		for (var section : preparedShaderSource.getSections()) {
			if (section.sizeImage() != null && images.stream().noneMatch(
					image -> image.name().equals(section.sizeImage()))) {
				programErrors.add(ShaderError.createGeneral(
						"compute section '" + section.name() +
								"': no IMAGE_" + section.sizeImage() +
								" declared to size it"));
			}
		}
		if (!programErrors.isEmpty()) {
			return ReloadResult.failure(textureErrors, programErrors);
		}
		for (var section : preparedShaderSource.getSections()) {
			var result = section.isCompute()
					? device.createComputeProgram(
							section.fragmentShader().getSource(),
							section.fragmentShader().getLineMapping())
					: device.createProgram(
							vertexShader,
							section.fragmentShader().getSource(),
							section.fragmentShader().getLineMapping());
			if (!result.succeeded() || result.getProgram() == null) {
				programErrors.addAll(result.getInfoLog());
				for (var pass : passes) {
					device.deleteProgram(pass.program());
				}
				return ReloadResult.failure(textureErrors, programErrors);
			}
			passes.add(new PassProgram(
					section.name(),
					section.isImage(),
					section.scale(),
					section.fixedWidth(),
					section.fixedHeight(),
					section.updateRate(),
					result.getProgram(),
					new ProgramBindings(result.getProgram()),
					section.isCompute(),
					section.threads(),
					section.sizeImage(),
					section.repeat()));
		}

		passPrograms = List.copyOf(passes);
		return ReloadResult.success(textureErrors);
	}

	void discardContextResources() {
		clearPrograms();
		synchronized (staleTextureResources) {
			for (ShaderTextureResources r : staleTextureResources) {
				r.discard();
			}
			staleTextureResources.clear();
		}
		textureResources.discard();
	}

	@Nullable
	GlProgram getSurfaceProgram() {
		return surfaceProgram;
	}

	@Nullable
	GlProgram getMainProgram() {
		return mainProgram;
	}

	@Nullable
	ProgramBindings getSurfaceBindings() {
		return surfaceBindings;
	}

	@NonNull
	List<PassProgram> getPassPrograms() {
		return passPrograms;
	}

	@NonNull
	BackBufferParameters getBackBufferParameters() {
		return preparedShaderSource.getBackBufferParameters();
	}

	float getFTimeMax() {
		return preparedShaderSource.getFTimeMax();
	}

	@NonNull
	ShaderTextureResources getTextureResources() {
		return textureResources;
	}

	@NonNull
	List<ComputeImageSpec> getComputeImages() {
		return preparedShaderSource.getComputeImages();
	}

	@NonNull
	List<ExternalTextureSpec> getExternalTextures() {
		return preparedShaderSource.getExternalTextures();
	}

	private void prepareShaderSource(@Nullable String source) {
		preparedShaderSource = ShaderSourcePreparer.prepare(
				source,
				version,
				maxTextures);
		synchronized (staleTextureResources) {
			staleTextureResources.add(textureResources);   // freed on the GL thread (releaseContextResources)
		}
		textureResources = ShaderTextureResources.create(
				preparedShaderSource.getSamplers());
	}

	// In-place reload in a LIVE context (KEEP_STATE / source change, v112): delete what the old
	// shader owns before reload() builds the new one. Must run on the GL thread.
	void releaseContextResources(@NonNull GlDevice device) {
		device.deleteProgram(surfaceProgram);
		device.deleteProgram(mainProgram);
		for (PassProgram pass : passPrograms) {
			device.deleteProgram(pass.program());
		}
		clearPrograms();
		synchronized (staleTextureResources) {
			for (ShaderTextureResources r : staleTextureResources) {
				r.release(device);
			}
			staleTextureResources.clear();
		}
		textureResources.release(device);
	}

	private void clearPrograms() {
		surfaceProgram = null;
		mainProgram = null;
		surfaceBindings = null;
		passPrograms = List.of();
	}
}
