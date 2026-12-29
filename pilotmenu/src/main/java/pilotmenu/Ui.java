package pilotmenu;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.DoubleConsumer;
import java.util.function.IntConsumer;

import com.mojang.blaze3d.platform.cursor.CursorTypes;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.network.chat.Style;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Util;
import net.minecraft.world.item.ItemStack;

/**
 * The buttons, sliders and so on. Everything is drawn anew in every frame from what is true just then, and says while it is drawn
 * what can be clicked where. So a page is one method that draws from top to bottom, and nothing has to be kept in step with it.
 */
final class Ui {
	interface Drag {
		void at(double x, double y, boolean first);
	}

	/** A place that does something. The last one drawn lies on top. */
	record Hit(String id, int x, int y, int w, int h, String label, String tip, Runnable click, Drag drag, DoubleConsumer wheel) {
		boolean holds(double px, double py) {
			return px >= x && px < x + w && py >= y && py < y + h;
		}

		boolean clickable() {
			return click != null || drag != null;
		}
	}

	private static final class Scroll {
		float at;
		float to;
		int most;
	}

	private record Clip(int x, int y, int w, int h) {
	}

	private static final long TIP_AFTER = 450;
	private static final int TIP_WIDTH = 170;

	final Font font;
	GuiGraphicsExtractor g;
	/** Of the canvas this draws on, which can be bigger than one pixel of the game's own menus. */
	int width;
	int height;
	float zoom = 1;
	double mouseX;
	double mouseY;
	/** For fading in. Everything drawn is this much there. */
	float shown = 1;

	private final MenuScreen screen;
	private List<Hit> hits = new ArrayList<>();
	private List<Hit> fresh = new ArrayList<>();
	private final Map<String, Float> eased = new HashMap<>();
	private final Map<String, Scroll> scrolls = new HashMap<>();
	private final Map<String, EditBox> fields = new HashMap<>();
	private final Set<String> drawn = new HashSet<>();
	private final List<Clip> clips = new ArrayList<>();
	private long last = Util.getMillis();
	private float seconds;
	private Hit over;
	private long overSince;
	private Hit held;
	/** What the keyboard is on, and whether that should be shown, which would only be in the way for somebody with a mouse. */
	private String focus = "";
	private boolean byKeys;
	private String typed = "";

	Ui(MenuScreen screen) {
		this.screen = screen;
		this.font = Minecraft.getInstance().font;
	}

	// ---- A frame ----

	void begin(GuiGraphicsExtractor g, int width, int height, float zoom, double mouseX, double mouseY) {
		this.g = g;
		this.width = width;
		this.height = height;
		this.zoom = zoom;
		this.mouseX = mouseX;
		this.mouseY = mouseY;
		long now = Util.getMillis();
		seconds = Math.min(0.1f, (now - last) / 1000f);
		last = now;
		Hit on = held != null ? find(held.id()) : top(mouseX, mouseY, false);
		if (on == null || over == null || !on.id().equals(over.id())) {
			overSince = now;
		}
		over = on;
		fresh = new ArrayList<>();
		drawn.clear();
		clips.clear();
	}

	void end() {
		hits = fresh;
		for (Map.Entry<String, EditBox> entry : fields.entrySet()) {
			if (screen.getFocused() == entry.getValue() && !drawn.contains(entry.getKey())) {
				screen.setFocused(null);
			}
		}
		if (over != null && over.clickable()) {
			g.requestCursor(over.id().startsWith("field:") ? CursorTypes.IBEAM : CursorTypes.POINTING_HAND);
		}
		if (over != null && over.tip() != null && held == null && Util.getMillis() - overSince > TIP_AFTER) {
			tooltip(over.tip());
		}
	}

	private int pushed;

	/** Each of these is taken back at the end of the frame, also when something went wrong in between. */
	void push(GuiGraphicsExtractor g) {
		this.g = g;
		g.pose().pushMatrix();
		pushed++;
	}

	private void pop() {
		g.pose().popMatrix();
		pushed--;
	}

	void tidy() {
		for (; !clips.isEmpty(); clips.removeLast()) {
			g.disableScissor();
		}
		while (pushed > 0) {
			pop();
		}
	}

	/** What was drawn so far can't be reached any more, because something is in front of it. */
	void cover() {
		fresh.clear();
		g.nextStratum();
	}

	private void tooltip(String text) {
		List<String> lines = wrap(text, TIP_WIDTH);
		int w = lines.stream().mapToInt(font::width).max().orElse(0) + 10;
		int h = lines.size() * 10 + 7;
		int x = Math.clamp((int) mouseX + 9, 2, Math.max(2, width - w - 2));
		int y = (int) mouseY + 12 + h > height ? (int) mouseY - h - 4 : (int) mouseY + 12;
		g.nextStratum();
		round(x - 1, y - 1, w + 2, h + 2, Look.EDGE);
		round(x, y, w, h, 0xFF2C3540);
		for (int i = 0; i < lines.size(); i++) {
			text(lines.get(i), x + 5, y + 4 + i * 10, Look.TEXT);
		}
	}

	// ---- Mouse and keys ----

	private Hit top(double x, double y, boolean wheel) {
		for (int i = hits.size() - 1; i >= 0; i--) {
			Hit hit = hits.get(i);
			if (hit.holds(x, y) && (wheel ? hit.wheel() != null : hit.clickable() || hit.tip() != null)) {
				return hit;
			}
		}
		return null;
	}

	Hit find(String id) {
		return hits.stream().filter(h -> h.id().equals(id)).findFirst().orElse(null);
	}

	List<Hit> hits() {
		return hits;
	}

	boolean press(double x, double y) {
		Hit hit = top(x, y, false);
		byKeys = false;
		if (hit == null || !hit.id().startsWith("field:")) {
			screen.setFocused(null);
		}
		focus = "";
		typed = "";
		if (hit == null || !hit.clickable()) {
			return false;
		}
		focus = hit.id();
		if (hit.drag() != null) {
			held = hit;
			hit.drag().at(x, y, true);
		} else {
			fire(hit);
		}
		return true;
	}

	private void fire(Hit hit) {
		if (!hit.id().startsWith("field:")) {
			AbstractWidget.playButtonClickSound(Minecraft.getInstance().getSoundManager());
		}
		lit = hit.id();
		litAt = Util.getMillis();
		hit.click().run();
	}

	private String lit = "";
	private long litAt;

	boolean drag(double x, double y) {
		if (held == null) {
			return false;
		}
		held.drag().at(x, y, false);
		return true;
	}

	boolean release() {
		boolean was = held != null;
		held = null;
		return was;
	}

	boolean wheel(double x, double y, double amount) {
		Hit hit = top(x, y, true);
		if (hit == null) {
			return false;
		}
		hit.wheel().accept(amount);
		return true;
	}

	/** Tab and the arrows go from one thing to the next, in the order they are drawn. */
	void step(int by) {
		List<Hit> all = hits.stream().filter(Hit::clickable).toList();
		if (all.isEmpty()) {
			return;
		}
		int at = -1;
		for (int i = 0; i < all.size(); i++) {
			at = all.get(i).id().equals(focus) ? i : at;
		}
		Hit next = all.get(at < 0 ? by > 0 ? 0 : all.size() - 1 : Math.floorMod(at + by, all.size()));
		focus = next.id();
		typed = "";
		byKeys = true;
		if (next.id().startsWith("field:")) {
			next.click().run();
		} else {
			screen.setFocused(null);
		}
	}

	boolean enter() {
		Hit hit = find(focus);
		if (!byKeys || hit == null || hit.click() == null || hit.id().startsWith("field:")) {
			return false;
		}
		fire(hit);
		return true;
	}

	/** For reading out loud. */
	Hit current() {
		return byKeys ? find(focus) : over;
	}

	boolean focused(String id) {
		return focus.equals(id);
	}

	boolean over(String id) {
		return over != null && over.id().equals(id);
	}

	boolean holding(String id) {
		return held != null && held.id().equals(id);
	}

	private boolean down(String id) {
		return held != null && held.id().equals(id) || lit.equals(id) && Util.getMillis() - litAt < 110;
	}

	void area(String id, int x, int y, int w, int h, String label, String tip, Runnable click, Drag drag, DoubleConsumer wheel) {
		for (Clip clip : clips) {
			int x2 = Math.min(x + w, clip.x + clip.w);
			int y2 = Math.min(y + h, clip.y + clip.h);
			x = Math.max(x, clip.x);
			y = Math.max(y, clip.y);
			w = x2 - x;
			h = y2 - y;
		}
		if (w > 0 && h > 0) {
			fresh.add(new Hit(id, x, y, w, h, label, tip, click, drag, wheel));
		}
	}

	// ---- Moving smoothly ----

	/** Goes towards the target a little in every frame. */
	float ease(String id, float target, float speed) {
		float now = eased.getOrDefault(id, target);
		now += (target - now) * (1 - (float) Math.exp(-seconds * speed));
		if (Math.abs(target - now) < 0.004f) {
			now = target;
		}
		eased.put(id, now);
		return now;
	}

	float ease(String id, boolean on) {
		return ease(id, on ? 1 : 0, 18);
	}

	/** Starts it from somewhere else than where it is going. */
	void jump(String id, float value) {
		eased.put(id, value);
	}

	// ---- Shapes ----

	private int faded(int color) {
		return shown >= 1 ? color : Look.alpha(color, shown);
	}

	void fill(int x, int y, int w, int h, int color) {
		if (w > 0 && h > 0) {
			g.fill(x, y, x + w, y + h, faded(color));
		}
	}

	/** With the corners cut off by one pixel. */
	void round(int x, int y, int w, int h, int color) {
		fill(x + 1, y, w - 2, 1, color);
		fill(x, y + 1, w, h - 2, color);
		fill(x + 1, y + h - 1, w - 2, 1, color);
	}

	void ring(int x, int y, int w, int h, int color) {
		fill(x + 1, y, w - 2, 1, color);
		fill(x + 1, y + h - 1, w - 2, 1, color);
		fill(x, y + 1, 1, h - 2, color);
		fill(x + w - 1, y + 1, 1, h - 2, color);
	}

	/** Sunk in, like a slot in the inventory. */
	void slot(int x, int y, int w, int h) {
		round(x, y, w, h, Look.LINE);
		fill(x + 1, y + 1, w - 2, h - 2, Look.SLOT);
	}

	/** Raised, like a block seen from slightly above. */
	private int face(int x, int y, int w, int h, int color, boolean down) {
		round(x, y, w, h, Look.EDGE);
		if (down) {
			fill(x + 1, y + 1, w - 2, h - 2, Look.darker(color, 0.18f));
			fill(x + 1, y + 1, w - 2, 1, Look.darker(color, 0.4f));
			return 1;
		}
		fill(x + 1, y + 1, w - 2, h - 2, color);
		fill(x + 1, y + 1, w - 2, 1, Look.lighter(color, 0.28f));
		fill(x + 1, y + h - 3, w - 2, 2, Look.darker(color, 0.32f));
		return 0;
	}

	void item(ItemStack stack, int x, int y, int scale) {
		if (scale == 1) {
			g.item(stack, x, y);
			return;
		}
		push(g);
		g.pose().translate(x, y);
		g.pose().scale(scale, scale);
		g.item(stack, 0, 0);
		pop();
	}

	void picture(Identifier picture, int x, int y, int w, int h) {
		g.blit(picture, x, y, x + w, y + h, 0, 1, 0, 1);
	}

	void bar(int x, int y, int w, int h, float part, int color) {
		fill(x, y, w, h, Look.SLOT);
		int done = Math.round(w * Math.clamp(part, 0f, 1f));
		fill(x, y, done, h, color);
		if (h > 2) {
			fill(x, y, done, 1, Look.lighter(color, 0.35f));
		}
	}

	// ---- Text ----

	void text(String text, int x, int y, int color) {
		g.text(font, text, x, y, faded(color), false);
	}

	void bold(String text, int x, int y, int color) {
		g.text(font, Component.literal(text).withStyle(ChatFormatting.BOLD), x, y, faded(color), false);
	}

	int boldWidth(String text) {
		return font.width(Component.literal(text).withStyle(ChatFormatting.BOLD));
	}

	void centered(String text, int x, int y, int w, int color) {
		String fit = fit(text, w);
		text(fit, x + (w - font.width(fit) + 1) / 2, y, color);
	}

	void right(String text, int x, int y, int color) {
		text(text, x - font.width(text), y, color);
	}

	String fit(String text, int w) {
		if (font.width(text) <= w) {
			return text;
		}
		return font.plainSubstrByWidth(text, Math.max(0, w - font.width("..."))).stripTrailing() + "...";
	}

	private final Map<String, List<String>> wrapped = new HashMap<>();

	List<String> wrap(String text, int w) {
		if (wrapped.size() > 600) {
			wrapped.clear();
		}
		return wrapped.computeIfAbsent(w + " " + text, k -> font.getSplitter().splitLines(text, Math.max(20, w), Style.EMPTY).stream().map(t -> t.getString(FormattedText.DEFAULT_MAX_ITERATION)).toList());
	}

	/** Returns how high it was. */
	int paragraph(String text, int x, int y, int w, int color, int most) {
		List<String> lines = wrap(text, w);
		for (int i = 0; i < Math.min(most, lines.size()); i++) {
			String line = lines.get(i);
			text(i == most - 1 && lines.size() > most ? fit(line + "...", w).replaceAll("\\.{4,}$", "...") : line, x, y + i * 10, color);
		}
		return Math.min(most, lines.size()) * 10;
	}

	// ---- Things to click ----

	void button(String id, int x, int y, int w, int h, String text, int color, boolean on, String tip, Runnable click) {
		button(id, x, y, w, h, null, text, color, on, tip, click);
	}

	void button(String id, int x, int y, int w, int h, ItemStack icon, String text, int color, boolean on, String tip, Runnable click) {
		float glow = ease(id, on && over(id));
		int paint = on ? Look.mix(color, Look.lighter(color, 0.22f), glow) : Look.OFF;
		int sunk = face(x, y, w, h, paint, on && down(id));
		boolean bright = (paint >> 16 & 0xFF) * 3 + (paint >> 8 & 0xFF) * 6 + (paint & 0xFF) > 1500;
		int ink = !on ? Look.FAINT : bright ? Look.DARK : Look.TEXT;
		int room = w - 8 - (icon == null ? 0 : 18);
		String fit = fit(text, room);
		int all = font.width(fit) + (icon == null ? 0 : 18);
		int at = x + (w - all) / 2;
		if (icon != null) {
			item(icon, at - 1, y + (h - 17) / 2 + sunk, 1);
			at += 18;
		}
		text(fit, at, y + (h - 9) / 2 + sunk, ink);
		if (byKeys && focused(id)) {
			ring(x - 1, y - 1, w + 2, h + 2, Look.TEXT);
		}
		area(id, x, y, w, h, text, tip, on ? click : null, null, null);
	}

	/** A big tile with a picture. Returns whether the mouse is on it. */
	boolean tile(String id, int x, int y, int w, int h, ItemStack icon, String text, int color, boolean chosen, boolean on, String tip, Runnable click) {
		boolean hover = on && over(id);
		float glow = ease(id, hover);
		float pick = ease(id + ":chosen", chosen);
		int back = Look.mix(Look.mix(Look.CARD, Look.CARD_OVER, glow), Look.mix(Look.CARD, color, 0.22f), pick);
		int lift = Math.round(glow * (down(id) ? 0 : 1));
		round(x, y + 1, w, h, Look.EDGE);
		round(x, y - lift, w, h, back);
		ring(x, y - lift, w, h, Look.mix(Look.mix(Look.LINE, Look.alpha(color, 0.75f), glow), color, pick));
		boolean tall = h >= 40;
		int scale = tall && h >= 50 ? 2 : 1;
		int size = 16 * scale;
		if (tall) {
			item(icon, x + (w - size) / 2, y + (h - size - 11) / 2 - lift, scale);
			centered(text, x + 3, y + (h - size - 11) / 2 + size + 3 - lift, w - 6, on ? Look.TEXT : Look.FAINT);
		} else {
			item(icon, x + (text.isEmpty() ? (w - 16) / 2 : 4), y + (h - 16) / 2 - lift, 1);
			text(text.isEmpty() ? "" : fit(text, w - 28), x + 24, y + (h - 8) / 2 - lift, on ? Look.TEXT : Look.FAINT);
		}
		if (!on) {
			round(x, y, w, h, 0x99181C22);
		}
		if (byKeys && focused(id)) {
			ring(x - 1, y - 1, w + 2, h + 2, Look.TEXT);
		}
		area(id, x, y, w, h, text, tip, on ? click : null, null, null);
		return hover;
	}

	static final int SWITCH_WIDTH = 24;

	void toggle(String id, int x, int y, boolean on, int color, String label, String tip, Runnable click) {
		float at = ease(id + ":on", on);
		float glow = ease(id, over(id));
		round(x, y, SWITCH_WIDTH, 12, Look.EDGE);
		fill(x + 1, y + 1, SWITCH_WIDTH - 2, 10, Look.lighter(Look.mix(0xFF39424D, color, at), glow * 0.15f));
		int knob = x + 1 + Math.round(at * (SWITCH_WIDTH - 12));
		fill(knob, y + 1, 10, 10, 0xFFF3F6F9);
		fill(knob, y + 9, 10, 2, 0xFFB9C2CC);
		if (byKeys && focused(id)) {
			ring(x - 1, y - 1, SWITCH_WIDTH + 2, 14, Look.TEXT);
		}
		area(id, x, y, SWITCH_WIDTH, 12, label + (on ? ", on" : ", off"), tip, click, null, null);
	}

	/**
	 * Minus, a bar to drag, plus. A number can also be typed after a click on it. With endless there is one more place at the end of
	 * the bar, which stands for no limit and is the value 0.
	 */
	void slider(String id, int x, int y, int w, int value, int[] steps, boolean endless, java.util.function.IntFunction<String> name, int color, IntConsumer set) {
		int h = 16;
		int places = steps.length + (endless ? 1 : 0);
		int at = endless && value == 0 ? places - 1 : place(steps, value);
		button(id + ":less", x, y, 16, h, "-", Look.BUTTON, at > 0 || value > steps[0], null, () -> set.accept(value == 0 ? steps[steps.length - 1] : below(steps, value)));
		int bx = x + 18;
		int bw = w - 36;
		boolean mine = focused(id);
		float glow = ease(id, over(id) || mine);
		slot(bx, y, bw, h);
		float part = places < 2 ? 1 : (float) at / (places - 1);
		int full = Math.round((bw - 2) * ease(id + ":at", part, 26));
		fill(bx + 1, y + 1, full, h - 2, Look.mix(Look.SLOT, color, 0.42f + 0.16f * glow));
		if (full > 1) {
			// The end of the bar is only marked at the bottom, so that no line runs through the number.
			fill(bx + 1, y + h - 3, full, 2, Look.lighter(color, glow * 0.4f));
		}
		String shownText = mine && !typed.isEmpty() ? typed + (Util.getMillis() / 400 % 2 == 0 ? "_" : " ") : name.apply(value);
		String fit = fit(shownText, bw - 6);
		g.text(font, fit, bx + 3 + (bw - 6 - font.width(fit) + 1) / 2, y + 4, faded(Look.TEXT), true);
		if (byKeys && mine) {
			ring(bx - 1, y - 1, bw + 2, h + 2, Look.TEXT);
		}
		area(id, bx, y, bw, h, name.apply(value), null, null, (px, py, first) -> {
			int place = Math.clamp(Math.round((px - bx - 1) / Math.max(1, bw - 2) * (places - 1)), 0, places - 1);
			set.accept(endless && place == places - 1 ? 0 : steps[place]);
		}, null);
		button(id + ":more", x + w - 16, y, 16, h, "+", Look.BUTTON, at < places - 1, null, () -> set.accept(above(steps, value, endless)));
		if (mine) {
			numbers = typedNow -> set.accept(Math.clamp(typedNow, steps[0], steps[steps.length - 1]));
			arrows = by -> set.accept(by < 0 ? value == 0 ? steps[steps.length - 1] : below(steps, value) : above(steps, value, endless));
			numbersFor = id;
		}
	}

	private Consumer<Integer> numbers;
	private IntConsumer arrows;
	private String numbersFor = "";

	/** A digit, or -1 to take the last one away. Returns whether a slider wanted it. */
	boolean digit(int digit) {
		if (!focused(numbersFor) || numbers == null || find(numbersFor) == null) {
			return false;
		}
		typed = digit < 0 ? typed.isEmpty() ? "" : typed.substring(0, typed.length() - 1) : typed.length() < 6 ? typed + digit : typed;
		if (!typed.isEmpty()) {
			numbers.accept(Integer.parseInt(typed));
		}
		return true;
	}

	boolean nudge(int by) {
		if (!focused(numbersFor) || arrows == null || find(numbersFor) == null) {
			return false;
		}
		typed = "";
		arrows.accept(by);
		return true;
	}

	private static int place(int[] steps, int value) {
		int at = 0;
		while (at < steps.length - 1 && steps[at + 1] <= value) {
			at++;
		}
		return at;
	}

	private static int below(int[] steps, int value) {
		int at = place(steps, value);
		return steps[at] < value ? steps[at] : steps[Math.max(0, at - 1)];
	}

	private static int above(int[] steps, int value, boolean endless) {
		int at = place(steps, value);
		return at < steps.length - 1 ? steps[at + 1] : endless ? 0 : steps[at];
	}

	/** Every number if there are few, and otherwise the ones people ask for: 1, 2, 3 ... 16, 32, 64, 128 and so on. */
	static int[] steps(int min, int max) {
		List<Integer> all = new ArrayList<>();
		if (max - min <= 80) {
			for (int i = min; i <= max; i++) {
				all.add(i);
			}
		} else {
			for (int i : new int[] {1, 2, 3, 4, 5, 6, 8, 10, 12, 16, 24, 32, 48, 64, 96, 128, 192, 256, 384, 512, 768, 1024, 1536, 1728, 2304, 3456, 5184, 6912, 8640, 10368, 13824, 17280, 20736}) {
				if (i >= min && i <= max) {
					all.add(i);
				}
			}
			if (all.isEmpty() || all.getLast() != max) {
				all.add(max);
			}
		}
		return all.stream().mapToInt(Integer::intValue).toArray();
	}

	// ---- Text fields ----

	EditBox field(String id, int x, int y, int w, int h, String hint, int most) {
		String key = "field:" + id;
		EditBox box = fields.computeIfAbsent(key, k -> screen.adopt(new EditBox(font, 0, 0, 20, 10, Component.literal(hint)), hint, most));
		boolean mine = screen.getFocused() == box;
		float glow = ease(key, mine || over(key));
		slot(x, y, w, h);
		ring(x, y, w, h, Look.mix(Look.LINE, mine ? Look.TEXT : Look.FAINT, glow));
		box.setX(x + 5);
		box.setY(y + (h - 8) / 2);
		box.setWidth(w - 10);
		box.setHeight(9);
		if (shown > 0.6f) {
			box.extractRenderState(g);
		}
		drawn.add(key);
		area(key, x, y, w, h, hint, null, () -> {
			screen.setFocused(box);
			box.moveCursorToEnd(false);
		}, null, null);
		return box;
	}

	void focusField(String id) {
		EditBox box = fields.get("field:" + id);
		if (box != null) {
			screen.setFocused(box);
			box.moveCursorToEnd(false);
		}
	}

	// ---- Scrolling ----

	/** Returns how far down it is. Everything until {@link #scrollEnd} is cut off at the edges. */
	int scrollBegin(String id, int x, int y, int w, int h) {
		Scroll scroll = scrolls.computeIfAbsent(id, k -> new Scroll());
		scroll.to = Math.clamp(scroll.to, 0, scroll.most);
		scroll.at += (scroll.to - scroll.at) * (1 - (float) Math.exp(-seconds * 20));
		if (Math.abs(scroll.to - scroll.at) < 0.5f) {
			scroll.at = scroll.to;
		}
		area("scroll:" + id, x, y, w, h, "", null, null, null, amount -> scroll.to = Math.clamp(scroll.to - (float) amount * 26, 0, scroll.most));
		g.enableScissor(x, y, x + w, y + h);
		clips.add(new Clip(x, y, w, h));
		return Math.round(scroll.at);
	}

	void scrollEnd(String id, int content) {
		Clip clip = clips.removeLast();
		g.disableScissor();
		Scroll scroll = scrolls.get(id);
		scroll.most = Math.max(0, content - clip.h);
		if (scroll.most > 0) {
			int size = Math.max(12, clip.h * clip.h / content);
			int at = Math.round((clip.h - size) * scroll.at / scroll.most);
			int x = clip.x + clip.w - 3;
			fill(x, clip.y, 2, clip.h, 0x40000000);
			fill(x, clip.y + at, 2, size, over("bar:" + id) ? Look.SOFT : Look.FAINT);
			area("bar:" + id, x - 2, clip.y, 6, clip.h, "", null, null, (px, py, first) ->
					scroll.to = scroll.at = Math.clamp((float) (py - clip.y - size / 2.0) / Math.max(1, clip.h - size), 0f, 1f) * scroll.most, null);
		}
	}

	void scrollTo(String id, int at) {
		Scroll scroll = scrolls.computeIfAbsent(id, k -> new Scroll());
		scroll.to = at;
		scroll.at = at;
	}
}
