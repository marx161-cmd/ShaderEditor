package com.termux.shadereditor.beat;

/**
 * IEEE 754 half floats, exactly, in plain Java (no android.util.Half: minSdk 23 has none,
 * and the JVM tests must give the same bits). toFloat is exact; fromFloat rounds to nearest
 * even like numpy's float32 -> float16 cast (subnormals, overflow to inf, NaN kept).
 */
public final class Half {
	private Half() {
	}

	public static float toFloat(short h) {
		int x = h & 0xffff;
		int sign = (x & 0x8000) << 16;
		int e = (x >>> 10) & 0x1f;
		int m = x & 0x3ff;
		if (e == 0) {
			float v = m * 0x1p-24f;             // subnormal or zero: exact
			return sign != 0 ? -v : v;
		}
		if (e == 31) {
			return Float.intBitsToFloat(sign | 0x7f800000 | (m << 13));
		}
		return Float.intBitsToFloat(sign | ((e - 15 + 127) << 23) | (m << 13));
	}

	public static short fromFloat(float f) {
		int x = Float.floatToRawIntBits(f);
		int sign = (x >>> 16) & 0x8000;
		int e = (x >>> 23) & 0xff;
		int m = x & 0x7fffff;
		if (e == 0xff) {
			return (short) (sign | 0x7c00 | (m != 0 ? 0x200 | (m >>> 13) : 0));
		}
		int ue = e - 127 + 15;
		if (ue >= 0x1f) {
			return (short) (sign | 0x7c00);
		}
		if (ue <= 0) {
			if (ue < -10) {
				return (short) sign;
			}
			m |= 0x800000;
			int shift = 14 - ue;
			int r = m >>> shift;
			int rem = m & ((1 << shift) - 1);
			int half = 1 << (shift - 1);
			if (rem > half || (rem == half && (r & 1) != 0)) {
				r++;
			}
			return (short) (sign | r);
		}
		int r = (ue << 10) | (m >>> 13);
		int rem = m & 0x1fff;
		if (rem > 0x1000 || (rem == 0x1000 && (r & 1) != 0)) {
			r++;                                    // a carry into the exponent is correct (up to inf)
		}
		return (short) (sign | r);
	}

	/** f64 -> f32 -> f16 (names file "precision": round to nearest even each step). */
	public static short fromDouble(double d) {
		return fromFloat((float) d);
	}
}
