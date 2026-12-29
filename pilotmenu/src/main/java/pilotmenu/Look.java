package pilotmenu;

/** The colours of everything, in one place. */
final class Look {
	static final int DIM = 0x66080A0D;
	static final int PANEL = 0xF5181C22;
	static final int BAR = 0xFF12151A;
	static final int CARD = 0xFF222831;
	static final int CARD_OVER = 0xFF2B333E;
	static final int SLOT = 0xFF12151A;
	static final int LINE = 0xFF313A46;
	static final int EDGE = 0xFF0A0C0F;

	static final int TEXT = 0xFFEDF1F5;
	static final int SOFT = 0xFFACB7C3;
	static final int FAINT = 0xFF758290;
	static final int DARK = 0xFF14110A;

	/** One colour for each bot. Orange and blue also differ for people who can't tell red from green. */
	static final int PILOT = 0xFFF4A93C;
	static final int BUILDER = 0xFF55B6F7;
	static final int PLAIN = 0xFFC9D3DD;
	static final int BUTTON = 0xFF414C59;
	static final int OFF = 0xFF2A313A;
	static final int STOP = 0xFFE5564D;
	static final int GOOD = 0xFF63CC80;
	static final int WARN = 0xFFFFC55A;

	private Look() {
	}

	/** Between two colours, their opacity too. */
	static int mix(int a, int b, float t) {
		float u = Math.clamp(t, 0f, 1f);
		int result = 0;
		for (int shift = 0; shift < 32; shift += 8) {
			int from = a >>> shift & 0xFF;
			int to = b >>> shift & 0xFF;
			result |= Math.round(from + (to - from) * u) << shift;
		}
		return result;
	}

	static int lighter(int color, float t) {
		return mix(color, color & 0xFF000000 | 0xFFFFFF, t);
	}

	static int darker(int color, float t) {
		return mix(color, color & 0xFF000000, t);
	}

	static int alpha(int color, float t) {
		return Math.round((color >>> 24) * Math.clamp(t, 0f, 1f)) << 24 | color & 0xFFFFFF;
	}
}
