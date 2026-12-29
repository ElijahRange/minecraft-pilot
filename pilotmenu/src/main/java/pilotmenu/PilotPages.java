package pilotmenu;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import net.minecraft.client.Minecraft;
import net.minecraft.core.Direction;
import net.minecraft.world.item.Items;

/** The pages of TaskPilot. Most are drawn from the list of commands. Choosing chunks has a map. */
final class PilotPages {
	/** The mod takes no more than this each way. */
	private static final int MOST = 8;
	private static final Entry LOOK_ONE = Entries.of("pilot chunk");
	private static final Entry DIG_ONE = Entries.of("pilot chunk start [<lowest>]");
	private static final Entry LOOK_AREA = Entries.of("pilot area <x1> <z1> <x2> <z2>");
	private static final Entry DIG_AREA = Entries.of("pilot area <x1> <z1> <x2> <z2> start [<lowest>]");
	private static final int[] CHUNKS = {1, 2, 3};
	/** From 1.9.0 on it empties its full boxes into the chests and takes them down again. */
	private static final boolean EMPTIES = Bots.since(Side.PILOT, "1.9.0");

	private final MenuScreen screen;
	private final Ui ui;
	private final GroundMap map = new GroundMap("chunks");
	private final GroundMap small = new GroundMap("chosen chunks");
	/** The marked chunks, from the first to the last. */
	private int x1;
	private int z1;
	private int x2;
	private int z2;
	private boolean marked;
	private int anchorX;
	private int anchorZ;
	private int blocks = 1;
	/** Bedrock when null. */
	private Integer lowest;
	private String counted = "";
	private String amount = "";

	PilotPages(MenuScreen screen) {
		this.screen = screen;
		this.ui = screen.ui;
	}

	void draw(Page page, int x, int y, int w, int h) {
		switch (page) {
			case DIG -> dig(x, y, w, h);
			case PILOT_SETTINGS -> screen.settings.draw(page, x, y, w, h);
			default -> screen.jobs.draw(Entries.on(page), page, x, y, w, h);
		}
	}

	private int here(boolean z) {
		var player = Minecraft.getInstance().player;
		return player == null ? 0 : z ? player.chunkPosition().z() : player.chunkPosition().x();
	}

	private void mark(int fromX, int fromZ, int toX, int toZ) {
		x1 = Math.min(fromX, toX);
		x2 = Math.max(fromX, toX);
		z1 = Math.min(fromZ, toZ);
		z2 = Math.max(fromZ, toZ);
		marked = true;
	}

	private boolean single() {
		return x1 == x2 && z1 == z2 && x1 == here(false) && z1 == here(true);
	}

	private void dig(int x, int y, int w, int h) {
		if (!marked) {
			mark(here(false), here(true), here(false), here(true));
		}
		boolean wide = w >= 310;
		int side = wide ? 176 : w;
		int room = Math.min(h - (wide ? 12 : 100), wide ? w - side - 8 : w);
		int chunk = 16 / blocks;
		int size = Math.max(5, Math.min(208, room) / chunk) * chunk;
		size = Math.min(size, Math.max(chunk, room / chunk * chunk));
		var player = Minecraft.getInstance().player;
		if (player == null) {
			return;
		}
		int mx = wide ? x : x + (w - size) / 2;
		var picture = map.around(here(false) * 16 + 8, here(true) * 16 + 8, size, blocks, 16);
		ui.fill(mx - 1, y - 1, size + 2, size + 2, Look.EDGE);
		ui.picture(picture, mx, y, size, size);
		int cells = size / chunk;
		int firstX = map.left >> 4;
		int firstZ = map.top >> 4;
		for (int i = 1; i < cells; i++) {
			ui.fill(mx + i * chunk, y, 1, size, 0x30000000);
			ui.fill(mx, y + i * chunk, size, 1, 0x30000000);
		}
		ui.area("map", mx, y, size, size, "Map of the chunks around you", null, null, (px, py, first) -> {
			int cx = firstX + Math.clamp((int) Math.floor((px - mx) / chunk), 0, cells - 1);
			int cz = firstZ + Math.clamp((int) Math.floor((py - y) / chunk), 0, cells - 1);
			if (first) {
				anchorX = cx;
				anchorZ = cz;
			}
			mark(anchorX, anchorZ, Math.clamp(cx, anchorX - MOST + 1, anchorX + MOST - 1), Math.clamp(cz, anchorZ - MOST + 1, anchorZ + MOST - 1));
		}, turn -> blocks = turn > 0 ? 1 : 2);
		if (ui.over("map")) {
			int hx = mx + (int) (ui.mouseX - mx) / chunk * chunk;
			int hz = y + (int) (ui.mouseY - y) / chunk * chunk;
			ui.fill(hx, hz, chunk, chunk, 0x38FFFFFF);
		}
		marks(mx, y, size, chunk, firstX, firstZ);
		player(mx, y, size, map);
		if (wide) {
			String hint = "Drag to mark chunks, wheel to zoom.";
			ui.text(ui.font.width(hint) > size + 6 ? "Drag to mark chunks." : hint, mx, y + size + 4, Look.FAINT);
		}
		int cx = wide ? x + w - side : x;
		int cy = wide ? y : y + size + 5;
		choices(cx, cy, side, wide ? h : h - size - 5);
	}

	private void marks(int mx, int my, int size, int chunk, int firstX, int firstZ) {
		int ax = Math.clamp((x1 - firstX) * chunk, 0, size);
		int az = Math.clamp((z1 - firstZ) * chunk, 0, size);
		int bx = Math.clamp((x2 + 1 - firstX) * chunk, 0, size);
		int bz = Math.clamp((z2 + 1 - firstZ) * chunk, 0, size);
		if (bx > ax && bz > az) {
			ui.fill(mx + ax, my + az, bx - ax, bz - az, Look.alpha(Look.PILOT, 0.4f));
			ui.fill(mx + ax, my + az, bx - ax, 1, Look.PILOT);
			ui.fill(mx + ax, my + bz - 1, bx - ax, 1, Look.PILOT);
			ui.fill(mx + ax, my + az, 1, bz - az, Look.PILOT);
			ui.fill(mx + bx - 1, my + az, 1, bz - az, Look.PILOT);
		}
	}

	/** A dot for the player with a line to where they look. */
	void player(int mx, int my, int size, GroundMap on) {
		var player = Minecraft.getInstance().player;
		int px = mx + on.x(player.getBlockX());
		int pz = my + on.z(player.getBlockZ());
		if (px < mx + 3 || pz < my + 3 || px > mx + size - 4 || pz > my + size - 4) {
			return;
		}
		double yaw = Math.toRadians(player.getYRot());
		for (int i = 3; i <= 6; i++) {
			ui.fill(px + (int) Math.round(-Math.sin(yaw) * i), pz + (int) Math.round(Math.cos(yaw) * i), 1, 1, 0xFFFFFFFF);
		}
		ui.round(px - 2, pz - 2, 5, 5, Look.EDGE);
		ui.fill(px - 1, pz - 1, 3, 3, 0xFFFFFFFF);
	}

	private String title() {
		int wide = x2 - x1 + 1;
		int deep = z2 - z1 + 1;
		return single() ? "This chunk" : wide * deep == 1 ? "One chunk" : wide + " x " + deep + " chunks";
	}

	private String range() {
		return "x " + x1 * 16 + " to " + (x2 * 16 + 15) + ", z " + z1 * 16 + " to " + (z2 * 16 + 15);
	}

	private String depth() {
		return lowest == null ? "bedrock" : "y " + lowest;
	}

	private void choices(int x, int y, int w, int h) {
		ui.round(x, y, w, h, Look.CARD);
		ui.ring(x, y, w, h, Look.LINE);
		ui.fill(x + 1, y, w - 2, 2, Look.PILOT);
		int ix = x + 9;
		int iw = w - 18;
		int foot = 48;
		int down = ui.scrollBegin("page:" + Page.DIG, x + 1, y + 3, w - 2, h - foot - 3);
		int at = y + 10 - down;
		ui.bold(title(), ix, at, Look.TEXT);
		at += 12;
		at += ui.paragraph(range(), ix, at, iw, Look.SOFT, 2);
		at += ui.paragraph(count(), ix, at, iw, Look.SOFT, 2) + 7;
		ui.text("Quick choice", ix, at, Look.FAINT);
		at += 11;
		int each = (iw - 8) / 3;
		for (int i = 0; i < 3; i++) {
			int n = CHUNKS[i];
			ui.button("quick:" + n, ix + i * (each + 4), at, each, 16, n == 1 ? "This one" : n + " x " + n, Look.BUTTON, true, n == 1 ? "The chunk you stand in" : "Ahead of you and to your right, starting with the chunk you stand in", () -> ahead(n));
		}
		at += 23;
		ui.text("Dig down to", ix, at, Look.FAINT);
		at += 11;
		int floor = Minecraft.getInstance().level.getMinY();
		int[] depths = new int[26];
		for (int i = 0; i < depths.length; i++) {
			depths[i] = 1000 + floor + 8 + (depths.length - 1 - i) * 8;
		}
		java.util.Arrays.sort(depths);
		// From the lowest up, so bedrock is the first place of the bar and not the last.
		int[] places = new int[depths.length + 1];
		places[0] = 1;
		System.arraycopy(depths, 0, places, 1, depths.length);
		ui.slider("slider:depth", ix, at, iw, lowest == null ? 1 : lowest + 1000, places, false, v -> v <= 1 ? "Bedrock" : "y " + (v - 1000), Look.PILOT, v -> lowest = v <= 1 ? null : v - 1000);
		at += 23;
		at += ui.paragraph("Bring pickaxes, food and empty shulker boxes, and put a bed and chests beside it. Per chunk about 25 diamond pickaxes and "
				+ (EMPTIES ? "room for 24 boxes in the chests." : "24 boxes."), ix, at, iw, Look.FAINT, 8) + 4;
		ui.scrollEnd("page:" + Page.DIG, at + down - y - 3);
		boolean known = single() ? DIG_ONE.known() : DIG_AREA.known();
		int by = y + h - 25;
		ui.button("dig:look", x + 7, by - 20, w - 14, 17, "What would it take?", Look.BUTTON, single() ? LOOK_ONE.known() : LOOK_AREA.known(), "The pilot counts it. Changes nothing.", this::look);
		ui.button("dig:go", x + 7, by, w - 14, 19, "Dig out...", Look.PILOT, known, known ? "Asks once more" : "The installed TaskPilot doesn't have this.", this::sure);
	}

	/** The chunk one stands in, and the others ahead and to the right, as /pilot chunks takes them. */
	private void ahead(int n) {
		Direction ahead = Minecraft.getInstance().player.getDirection();
		Direction right = ahead.getClockWise();
		mark(here(false), here(true), here(false) + (ahead.getStepX() + right.getStepX()) * (n - 1), here(true) + (ahead.getStepZ() + right.getStepZ()) * (n - 1));
	}

	private Map<String, String> values() {
		Map<String, String> values = new TreeMap<>(Map.of("x1", "" + x1 * 16, "z1", "" + z1 * 16, "x2", "" + (x2 * 16 + 15), "z2", "" + (z2 * 16 + 15)));
		if (lowest != null) {
			values.put("lowest", String.valueOf(lowest));
		}
		return values;
	}

	private void look() {
		screen.use(single() ? LOOK_ONE : LOOK_AREA, values());
	}

	private void sure() {
		Entry entry = single() ? DIG_ONE : DIG_AREA;
		String what = single() ? "Dig out this chunk" : "Dig out " + title();
		screen.ask(new MenuScreen.Confirm(screen, what + "?", List.of("Everything there goes, down to " + depth() + ". That can't be undone.", range() + ".", count(),
				"On the map it is what lies inside the orange frame."), "Dig it out", Look.PILOT, this::preview, () ->
				screen.start(Side.PILOT, what + (lowest == null ? "" : " to " + depth()), Items.DIAMOND_SHOVEL, Commands.fill(entry.form(), values()), entry.form())));
	}

	private void preview(int x, int y, int w, int h) {
		int across = Math.max(x2 - x1, z2 - z1) + 3;
		int blocks = across * 16 > w * 2 ? 4 : across * 16 > w ? 2 : 1;
		int chunk = 16 / blocks;
		int size = w / chunk * chunk;
		var picture = small.around((x1 + x2 + 1) * 8, (z1 + z2 + 1) * 8, size, blocks, 16);
		int mx = x + (w - size) / 2;
		int my = y + (h - size) / 2;
		ui.fill(mx - 1, my - 1, size + 2, size + 2, Look.EDGE);
		ui.picture(picture, mx, my, size, size);
		marks(mx, my, size, chunk, small.left >> 4, small.top >> 4);
		player(mx, my, size, small);
	}

	/** Roughly, from the height of the ground. Caves make it less. */
	private String count() {
		String now = range() + lowest;
		if (now.equals(counted)) {
			return amount;
		}
		counted = now;
		long sum = 0;
		int unseen = 0;
		int floor = lowest == null ? Minecraft.getInstance().level.getMinY() + 1 : lowest;
		for (int x = x1 * 16 + 1; x < (x2 + 1) * 16; x += 2) {
			for (int z = z1 * 16 + 1; z < (z2 + 1) * 16; z += 2) {
				Integer top = GroundMap.height(x, z);
				unseen += top == null ? 1 : 0;
				sum += top == null ? 0 : Math.max(0, top - floor) * 4L;
			}
		}
		amount = unseen > 0 ? "Part of it is too far away to see." : "Up to " + Words.number(Math.round(sum / 100.0) * 100) + " blocks.";
		return amount;
	}
}
