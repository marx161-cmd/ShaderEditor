/*
 * ShaderEditor MODULE HOST -- the C ABI between the host (libshadermodhost.so, inside ShaderEditor's process) and one
 * module (libmodule_<name>.so). Version 1, 2026-12-25. Full guide: ShaderEditor/MODULE_HOST.md.
 *
 * Rust modules do not use this file directly: crate `shader-module` (native/sdk) wraps it in a trait. C / C++ modules
 * (the Powder Toy wrapper) include it and export shader_module_entry_v1().
 *
 * THREADS: create, event, step and destroy are always called on the ONE worker thread the host gives this module.
 * Every SmHostApi function is thread-safe and may also be called from threads the module starts itself, EXCEPT that
 * each texture has exactly one producer thread (texture_back / texture_publish). Nothing here can block ShaderEditor's
 * render thread: the render thread only reads what you publish (seqlock / triple buffer), it never waits for you.
 *
 * MEMORY CONTRACT ("the old feed files, in memory"):
 *   feed_out()  = the bytes of ~/.shader/feeds/<name>.bin       (same layout: magic RBF1, seqlock at offset 8, records)
 *   inbox()     = the bytes of ~/.shader/feeds/<name>.in.bin    (same layout: magic RBI1, version 4, seqlock at 8)
 *   set_status  = the text of  ~/.shader/feeds/<name>.status
 *   texture()   = ~/.shader/<texname>.bin for "#define EXT_TEXTURE_<texname> <fmt> <w> <h>" (same bytes, same rows)
 */
#ifndef SHADER_MODULE_H
#define SHADER_MODULE_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define SM_ABI_VERSION 1u

/* sizes of the in-memory feed (identical to SimFeed.java: HDR 64 + MAX_REC 256 x REC 80) */
#define SM_FEED_BYTES (64u + 256u * 80u)

typedef struct SmHost SmHost; /* opaque, one per loaded module */

typedef struct SmParam {
	const char *key;   /* "#define MODULE_PARAM_<key> <value>" in the shader, source order */
	const char *value; /* the rest of the line, trimmed ("" when empty) */
} SmParam;

/* events (always on the module's worker thread, before the next step) */
enum {
	SM_EV_VISIBLE = 1,  /* visible: 1 = the wallpaper is drawn (steps run), 0 = hidden / screen off (no steps) */
	SM_EV_POWER = 2,    /* slow + power_flags changed */
	SM_EV_CONTROLS = 3, /* the shelf's control values changed: read them with controls_count / control / control_text */
	SM_EV_SHADER = 4,   /* the shader was (re)compiled: textures / inbox may be new; look them up again */
};

enum {
	SM_POWER_SAVER = 1u << 0,       /* Android battery saver on */
	SM_POWER_HOT = 1u << 1,         /* thermal status >= MODERATE */
	SM_POWER_LOW_BATTERY = 1u << 2, /* battery low (ShaderEditor's "save battery" rule) */
	/* bits 8..15: PowerManager thermal status 0..6 */
};

typedef struct SmEvent {
	uint32_t kind;
	uint32_t visible;     /* SM_EV_VISIBLE */
	float slow;           /* SM_EV_POWER: 1 = full rate, 0.5, 0.25, 0.1; the host already scales your step rate by it */
	uint32_t power_flags; /* SM_EV_POWER */
} SmEvent;

typedef struct SmStep {
	int64_t now_ns;      /* CLOCK_MONOTONIC (= System.nanoTime, = the feed file's clock) */
	double dt_s;         /* since the previous step (0 on the first) */
	float slow;          /* current slow-down factor */
	uint32_t reserved;
	uint64_t index;      /* 0, 1, 2, ... */
} SmStep;

/* shelf control kinds (same numbers as ShelfControls.java) */
enum {
	SM_CTL_CHOICE = 0, /* value = option index */
	SM_CTL_SLIDER = 1, /* value = float */
	SM_CTL_TOGGLE = 2, /* value = 0 / 1 */
	SM_CTL_TEXT = 3,   /* text = what was typed */
	SM_CTL_IMAGE = 4,  /* text = absolute path of the photo copy (JPEG, upright, long side <= 1024), "" = none; value 0/1 */
	SM_CTL_BUTTON = 5, /* value = presses so far (act when it grows) */
};

typedef struct SmControl {
	char id[32];       /* the <id> of SHELF_<KIND>_<id>, NUL-terminated */
	uint32_t kind;
	float value;
	uint32_t text_len; /* bytes of text (control_text), 0 for most kinds */
} SmControl;

/* texture formats = EXT_TEXTURE formats */
enum {
	SM_TEX_R32F = 1,    /* 4 bytes / texel */
	SM_TEX_RGBA8 = 2,   /* 4 */
	SM_TEX_RGBA16F = 3, /* 8 */
	SM_TEX_R16 = 4,     /* 2 */
	SM_TEX_R8 = 5,      /* 1 (new in v157) */
};

typedef struct SmTextureInfo {
	uint32_t width, height, format, bytes; /* bytes = width * height * bytes per texel, rows top to bottom */
} SmTextureInfo;

typedef struct SmTexture SmTexture; /* opaque */

typedef struct SmHostApi {
	uint32_t abi_version; /* SM_ABI_VERSION */
	uint32_t size;        /* sizeof(SmHostApi) */
	/* logcat, tag "Module.<name>"; level 3 debug, 4 info, 5 warn, 6 error, 7 FATAL = "I am broken": the host
	 * shows msg as the status text and never calls this module again (until the wallpaper is picked again) */
	void (*log)(SmHost *h, int level, const char *msg);
	/* steps per second you want while visible (0 = never step: events only / own threads). Default 0. */
	void (*set_rate)(SmHost *h, float hz);
	/* the shelf's report text (UTF-8); replaces writing <name>.status */
	void (*set_status)(SmHost *h, const char *utf8, size_t len);
	/* the feed the shader reads (uniform records). Always the same pointer for this module, SM_FEED_BYTES long,
	 * zeroed at load. Write it exactly like the mmap of <name>.bin (odd seq at offset 8 while writing). */
	uint8_t *(*feed_out)(SmHost *h, size_t *len);
	/* what the app writes for you every drawn frame (<name>.in.bin). NULL before the first frame. Look it up again
	 * at every step (it is replaced when the shader's FEED_EXPORT sizes change; the old one stays valid until unload). */
	const uint8_t *(*inbox)(SmHost *h, size_t *len);
	/* the texture "#define EXT_TEXTURE_<name> ..." declares; NULL while the shader does not declare it. Look it up
	 * again after SM_EV_SHADER. Once you publish, the shader reads your memory instead of ~/.shader/<name>.bin. */
	SmTexture *(*texture)(SmHost *h, const char *name, SmTextureInfo *info);
	/* the buffer to fill next (info.bytes long); stays yours until texture_publish */
	uint8_t *(*texture_back)(SmHost *h, SmTexture *t);
	/* hand the filled buffer to the render thread (it uploads it at its next frame; never waits for you) */
	void (*texture_publish)(SmHost *h, SmTexture *t);
	/* the shelf's controls for this wallpaper, in memory (a snapshot; seq grows on every change) */
	uint32_t (*controls_count)(SmHost *h);
	uint64_t (*controls_seq)(SmHost *h);
	int (*control)(SmHost *h, uint32_t i, SmControl *out); /* 1 = ok, 0 = no such index */
	size_t (*control_text)(SmHost *h, uint32_t i, char *buf, size_t cap); /* full length; copies min(len, cap) */
	int (*is_visible)(SmHost *h);
	float (*slow)(SmHost *h);
	int64_t (*now_ns)(SmHost *h);
	/* Termux home ("/data/data/com.termux/files/home"): models, caches; ShaderEditor runs as the same UID 1000 */
	const char *(*home_dir)(SmHost *h);
} SmHostApi;

typedef struct SmModuleApi {
	uint32_t abi_version; /* SM_ABI_VERSION */
	uint32_t size;        /* sizeof(SmModuleApi) */
	const char *name;     /* must equal the <name> of libmodule_<name>.so */
	/* NULL = failed (write a reason into err). The host keeps api + host valid until destroy returns. */
	void *(*create)(const SmHostApi *api, SmHost *host, const SmParam *params, uint32_t n_params,
			char *err, size_t err_cap);
	void (*event)(void *self, const SmEvent *ev);
	void (*step)(void *self, const SmStep *step);
	void (*destroy)(void *self); /* stop and join your own threads here */
} SmModuleApi;

/* the one symbol a module exports */
const SmModuleApi *shader_module_entry_v1(void);

#ifdef __cplusplus
}
#endif

#endif
