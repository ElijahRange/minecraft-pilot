package pilotmenu;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

/** The pages of SchematicPilot: what to build, where, out of which chests, and the start. */
final class BuilderPages {
	private static final Entry LOAD = Entries.of("builder load <name>");
	private static final Entry HERE = Entries.of("builder here");
	private static final Entry AT = Entries.of("builder at <x> <y> <z>");
	private static final Entry START = Entries.of("builder start");
	private static final Entry PREVIEW = Entries.of("builder preview");
	private static final Entry SHOW = Entries.of("builder show");
	private static final Entry ADD = Entries.of("builder chest add");
	private static final Entry REMOVE = Entries.of("builder chest remove");
	private static final Entry SCAN = Entries.of("builder chest scan");
	private static final Entry LIST = Entries.of("builder chest list");
	private static final Entry SWAP = Entries.of("builder swap <from> <to>");

	private final MenuScreen screen;
	private final Ui ui;
	private final GroundMap map = new GroundMap("place");
	private final GroundMap small = new GroundMap("where it is built");
	/** Where the page would put it, until the button is pressed. */
	private int[] corner;
	private BlockPos cornerOf;

	BuilderPages(MenuScreen screen) {
		this.screen = screen;
		this.ui = screen.ui;
	}

	void draw(Page page, int x, int y, int w, int h) {
		Bots.Plan plan = Bots.plan();
		if (plan == null) {
			// Then what needs no more than a click is left, and the rest has to be typed.
			List<Entry> plain = Entries.on(page).stream().filter(e -> !e.form().contains("<") && !e.form().contains("|")).toList();
			if (page == Page.BUILDER_SETTINGS) {
				screen.settings.draw(page, x, y, w, h);
			} else if (plain.isEmpty()) {
				ui.paragraph("This version of the builder doesn't say how the build is set up. Type /builder help in the chat for the commands.", x, y, w, Look.SOFT, 4);
			} else {
				screen.jobs.draw(plain, page, x, y, w, h);
			}
			return;
		}
		switch (page) {
			case BUILD -> build(plan, x, y, w, h);
			case SCHEMATICS -> gallery(plan, x, y, w, h);
			case PLACE -> place(plan, x, y, w, h);
			case CHESTS -> chests(plan, x, y, w, h);
			case SWAPS -> swaps(plan, x, y, w, h);
			default -> screen.settings.draw(page, x, y, w, h);
		}
	}

	// ---- Build ----

	private int[] size(Bots.Plan plan) {
		if (plan.sizeX() > 0) {
			return new int[] {plan.sizeX(), plan.sizeY(), plan.sizeZ()};
		}
		Model model = plan.file() == null ? null : Model.of(plan.file());
		if (model == null || !model.ready || model.sizeX == 0) {
			return null;
		}
		return plan.turns() % 2 == 0 ? new int[] {model.sizeX, model.sizeY, model.sizeZ} : new int[] {model.sizeZ, model.sizeY, model.sizeX};
	}

	private void build(Bots.Plan plan, int x, int y, int w, int h) {
		boolean wide = w >= 330;
		int side = wide ? 146 : 0;
		int left = w - side - (wide ? 8 : 0);
		boolean file = plan.file() != null;
		boolean placed = plan.corner() != null;
		Bots.State state = Bots.state(Side.BUILDER);
		int foot = 46;
		rowHigh = Math.clamp((h - foot) / 4 - 4, 34, 44);
		int down = ui.scrollBegin("page:" + Page.BUILD, x, y - 1, left, h - foot + 1);
		int at = y - down;
		at += step(1, x, at, left, "Schematic", file ? plan.file() : "Choose what to build", file, Items.FILLED_MAP, file ? "Change" : "Choose", Page.SCHEMATICS);
		at += step(2, x, at, left, "Place", placed ? "x " + plan.corner().getX() + ", y " + plan.corner().getY() + ", z " + plan.corner().getZ() + (plan.turns() == 0 ? "" : ", turned " + plan.turns() * 90) : "Not chosen yet",
				placed, Items.RECOVERY_COMPASS, placed ? "Change" : "Choose", Page.PLACE);
		int unseen = (int) plan.chests().values().stream().filter(c -> c == null).count();
		at += step(3, x, at, left, "Chests", plan.chests().isEmpty() ? "None yet" : plan.chests().size() + (plan.chests().size() == 1 ? " chest" : " chests") + (unseen > 0 ? ", " + unseen + " not looked into" : ""),
				!plan.chests().isEmpty(), Items.CHEST, "Open", Page.CHESTS);
		at += step(4, x, at, left, "Swapped blocks", plan.swaps().isEmpty() ? "None" : plan.swaps().size() + (plan.swaps().size() == 1 ? " kind" : " kinds") + " swapped", true, Items.CHERRY_PLANKS, "Open", Page.SWAPS);
		ui.scrollEnd("page:" + Page.BUILD, at + down - y);
		int by = y + h - 23;
		int half = (left - 5) / 2;
		ui.button("build:check", x, by - 21, half, 18, "Check materials", Look.BUTTON, file && PREVIEW.known(), PREVIEW.what(), () -> screen.use(PREVIEW, Map.of()));
		ui.button("build:show", x + left - half, by - 21, half, 18, "Show the outline", Look.BUTTON, placed && SHOW.known(), SHOW.what(), () -> screen.use(SHOW, Map.of()));
		if (state.busy()) {
			ui.button("build:stop", x, by, left, 22, "Stop the builder", Look.STOP, true, null, () -> screen.stop(Side.BUILDER));
		} else {
			boolean ready = file && placed && START.known();
			ui.button("build:start", x, by, left, 22, "Start building...", Look.BUILDER, ready, ready ? "Also carries on with a half-finished build. Asks once more." : file ? "Choose a place first." : "Choose a schematic first.", () -> sure(plan));
		}
		if (wide) {
			card(plan, state, x + w - side, y, side, h);
		}
	}

	private int rowHigh = 34;

	private int step(int number, int x, int y, int w, String title, String value, boolean done, Item icon, String button, Page to) {
		int h = rowHigh;
		String id = "step:" + number;
		float glow = ui.ease(id, ui.over(id));
		ui.round(x, y, w, h, Look.mix(Look.CARD, Look.CARD_OVER, glow));
		ui.fill(x, y + 5, 2, h - 10, done ? Look.BUILDER : Look.WARN);
		ui.item(icon.getDefaultInstance(), x + 9, y + (h - 16) / 2, 1);
		int bw = 48;
		ui.text(title, x + 32, y + h / 2 - 10, Look.FAINT);
		ui.text(ui.fit(value, w - 38 - bw - 8), x + 32, y + h / 2 + 1, done ? Look.TEXT : Look.WARN);
		ui.area(id, x, y, w, h, title + ": " + value, null, () -> screen.open(to), null, null);
		ui.button(id + ":go", x + w - bw - 7, y + (h - 16) / 2, bw, 16, button, done ? Look.BUTTON : Look.BUILDER, true, null, () -> screen.open(to));
		return h + 4;
	}

	/** What it looks like, and how far it is. */
	private void card(Bots.Plan plan, Bots.State state, int x, int y, int w, int h) {
		ui.round(x, y, w, h, Look.CARD);
		ui.ring(x, y, w, h, Look.LINE);
		ui.fill(x + 1, y, w - 2, 2, Look.BUILDER);
		int pw = w - 12;
		int ph = pw * Model.HIGH / Model.WIDE;
		picture(plan.file(), x + 6, y + 8, pw, ph);
		int at = y + ph + 16;
		if (plan.file() == null) {
			ui.paragraph("Nothing chosen yet.", x + 8, at, w - 16, Look.SOFT, 2);
			return;
		}
		Model model = Model.of(plan.file());
		at += ui.paragraph(plan.file(), x + 8, at, w - 16, Look.TEXT, 2) + 3;
		int[] size = size(plan);
		if (size != null) {
			ui.text(size[0] + " x " + size[2] + ", " + size[1] + " high", x + 8, at, Look.SOFT);
			at += 11;
		}
		if (model.ready && model.blocks > 0) {
			ui.text(Words.number(model.blocks) + " blocks", x + 8, at, Look.SOFT);
			at += 11;
			ui.text(model.kinds.size() + (model.kinds.size() == 1 ? " kind" : " kinds"), x + 8, at, Look.SOFT);
			at += 11;
		}
		if (state.part() >= 0) {
			ui.bar(x + 8, at + 3, w - 16, 5, state.part(), Look.BUILDER);
			ui.text(state.count(), x + 8, at + 12, Look.TEXT);
		}
	}

	private void picture(String file, int x, int y, int w, int h) {
		ui.slot(x, y, w, h);
		if (file == null) {
			ui.item(Items.FILLED_MAP.getDefaultInstance(), x + w / 2 - 16, y + h / 2 - 16, 2);
			return;
		}
		Model model = Model.of(file);
		if (model.ready && model.picture != null) {
			ui.picture(Pictures.of("model " + file, model.picture, Model.WIDE, Model.HIGH), x + 1, y + 1, w - 2, h - 2);
		} else {
			ui.centered(!model.ready ? "..." : model.problem == null ? "No picture" : model.problem, x + 3, y + h / 2 - 4, w - 6, Look.FAINT);
		}
	}

	private void sure(Bots.Plan plan) {
		int[] size = size(plan);
		List<String> lines = new ArrayList<>();
		lines.add(plan.file() + (size == null ? "" : ", " + size[0] + " x " + size[2] + " and " + size[1] + " high"));
		BlockPos at = plan.corner();
		lines.add(size == null ? "Corner x " + at.getX() + ", y " + at.getY() + ", z " + at.getZ() : "x " + at.getX() + " to " + (at.getX() + size[0] - 1) + ", y " + at.getY() + " to " + (at.getY() + size[1] - 1)
				+ ", z " + at.getZ() + " to " + (at.getZ() + size[2] - 1) + ".");
		lines.add("It clears what stands in the way there, gathers what is missing and builds.");
		screen.ask(new MenuScreen.Confirm(screen, "Build it here?", lines, "Start building", Look.BUILDER, (x, y, w, h) -> where(plan, x, y, w), () ->
				screen.start(Side.BUILDER, "Build " + plan.file(), Items.BRICKS, START.form(), START.form())));
	}

	private void where(Bots.Plan plan, int x, int y, int w) {
		int[] size = size(plan);
		int across = size == null ? 32 : Math.max(size[0], size[2]);
		int blocks = across > w * 3 / 2 ? 4 : across > w * 2 / 3 ? 2 : 1;
		int middleX = plan.corner().getX() + (size == null ? 0 : size[0] / 2);
		int middleZ = plan.corner().getZ() + (size == null ? 0 : size[2] / 2);
		var picture = small.around(middleX, middleZ, w, blocks, blocks);
		ui.fill(x - 1, y - 1, w + 2, w + 2, Look.EDGE);
		ui.picture(picture, x, y, w, w);
		footprint(plan, small, x, y, w, plan.corner().getX(), plan.corner().getZ(), size);
		screen.pilot.player(x, y, w, small);
	}

	/** The build itself from above, on the map, with a frame around it. */
	private void footprint(Bots.Plan plan, GroundMap on, int mx, int my, int mapSize, int x, int z, int[] size) {
		if (size == null) {
			return;
		}
		int ax = mx + on.x(x);
		int az = my + on.z(z);
		int fw = Math.max(1, size[0] / on.blocks);
		int fh = Math.max(1, size[2] / on.blocks);
		ui.g.enableScissor(mx, my, mx + mapSize, my + mapSize);
		Model model = Model.of(plan.file());
		int[] above = model.ready ? model.above(plan.turns()) : null;
		if (above != null) {
			ui.picture(Pictures.of("above", above, size[0], size[2]), ax, az, fw, fh);
		} else {
			ui.fill(ax, az, fw, fh, Look.alpha(Look.BUILDER, 0.4f));
		}
		ui.fill(ax - 1, az - 1, fw + 2, 1, Look.BUILDER);
		ui.fill(ax - 1, az + fh, fw + 2, 1, Look.BUILDER);
		ui.fill(ax - 1, az, 1, fh, Look.BUILDER);
		ui.fill(ax + fw, az, 1, fh, Look.BUILDER);
		ui.g.disableScissor();
	}

	// ---- Schematics ----

	private void gallery(Bots.Plan plan, int x, int y, int w, int h) {
		List<String> files = Bots.schematics();
		if (files.isEmpty()) {
			ui.bold("No schematics yet", x, y + 4, Look.TEXT);
			ui.paragraph("Put .litematic files into the folder schematics of this Minecraft, the same one Litematica uses. They turn up here at once.", x, y + 18, w, Look.SOFT, 6);
			return;
		}
		int columns = Math.max(1, w / 128);
		int gap = 6;
		int tw = (w - 4 - (columns - 1) * gap) / columns;
		int ph = (tw - 8) * Model.HIGH / Model.WIDE;
		int th = ph + 33;
		int down = ui.scrollBegin("page:" + Page.SCHEMATICS, x, y - 2, w, h + 4);
		for (int i = 0; i < files.size(); i++) {
			String file = files.get(i);
			int tx = x + i % columns * (tw + gap);
			int ty = y + i / columns * (th + gap) - down;
			if (ty > y + h || ty + th < y - 4) {
				continue;
			}
			boolean mine = file.equals(plan.file());
			String id = "file:" + file;
			float glow = ui.ease(id, ui.over(id));
			ui.round(tx, ty, tw, th, Look.mix(Look.mix(Look.CARD, Look.CARD_OVER, glow), Look.BUILDER, mine ? 0.16f : 0));
			ui.ring(tx, ty, tw, th, mine ? Look.BUILDER : Look.mix(Look.LINE, Look.alpha(Look.BUILDER, 0.75f), glow));
			picture(file, tx + 4, ty + 4, tw - 8, ph);
			ui.text(ui.fit(file, tw - 10), tx + 6, ty + ph + 9, Look.TEXT);
			Model model = Model.of(file);
			ui.text(ui.fit(model.ready && model.sizeX > 0 ? model.sizeX + " x " + model.sizeZ + ", " + model.sizeY + " high" : "", tw - 10), tx + 6, ty + ph + 20, Look.FAINT);
			if (mine) {
				ui.round(tx + tw - 47, ty + 7, 40, 12, Look.BUILDER);
				ui.centered("Chosen", tx + tw - 47, ty + 9, 40, Look.DARK);
			}
			String tip = ui.font.width(file) > tw - 10 ? file : null;
			ui.area(id, tx, ty, tw, th, file, tip, () -> load(file), null, null);
		}
		ui.scrollEnd("page:" + Page.SCHEMATICS, (files.size() + columns - 1) / columns * (th + gap) + 2);
	}

	void load(String file) {
		screen.use(LOAD, Map.of("name", file));
	}

	// ---- Place ----

	private void place(Bots.Plan plan, int x, int y, int w, int h) {
		if (plan.file() == null) {
			ui.paragraph("Choose a schematic first. Then this page has a map to put it on.", x, y + 4, w, Look.SOFT, 4);
			ui.button("place:choose", x, y + 30, 120, 18, "Schematics", Look.BUILDER, true, null, () -> screen.open(Page.SCHEMATICS));
			return;
		}
		var player = Minecraft.getInstance().player;
		if (corner == null || plan.corner() != null && !plan.corner().equals(cornerOf)) {
			BlockPos from = plan.corner() != null ? plan.corner() : player.blockPosition();
			corner = new int[] {from.getX(), from.getY(), from.getZ()};
			cornerOf = plan.corner();
		}
		int[] size = size(plan);
		boolean wide = w >= 310;
		int side = wide ? 176 : w;
		int room = Math.min(208, Math.min(h - (wide ? 12 : 100), wide ? w - side - 8 : w)) / 2 * 2;
		int across = size == null ? 32 : Math.max(size[0], size[2]);
		int blocks = across > room * 3 / 2 ? 4 : across > room * 3 / 4 ? 2 : 1;
		int middleX = corner[0] + (size == null ? 0 : size[0] / 2);
		int middleZ = corner[2] + (size == null ? 0 : size[2] / 2);
		int mx = wide ? x : x + (w - room) / 2;
		var picture = map.around(held ? heldX : middleX, held ? heldZ : middleZ, room, blocks, blocks);
		ui.fill(mx - 1, y - 1, room + 2, room + 2, Look.EDGE);
		ui.picture(picture, mx, y, room, room);
		ui.area("map", mx, y, room, room, "Map to put the build on", null, null, (px, py, first) -> {
			if (first) {
				held = true;
				heldX = middleX;
				heldZ = middleZ;
			}
			corner[0] = map.left + (int) (px - mx) * blocks - (size == null ? 0 : size[0] / 2);
			corner[2] = map.top + (int) (py - y) * blocks - (size == null ? 0 : size[2] / 2);
		}, null);
		if (held && !ui.holding("map")) {
			held = false;
		}
		footprint(plan, map, mx, y, room, corner[0], corner[2], size);
		screen.pilot.player(mx, y, room, map);
		if (wide) {
			ui.text(ui.fit("Click or drag to place it.", room + 6), mx, y + room + 4, Look.FAINT);
		}
		position(plan, size, wide ? x + w - side : x, wide ? y : y + room + 5, side, wide ? h : h - room - 5);
	}

	/** While it is dragged, the map stays where it is and only the build moves. */
	private boolean held;
	private int heldX;
	private int heldZ;

	private void position(Bots.Plan plan, int[] size, int x, int y, int w, int h) {
		ui.round(x, y, w, h, Look.CARD);
		ui.ring(x, y, w, h, Look.LINE);
		ui.fill(x + 1, y, w - 2, 2, Look.BUILDER);
		int ix = x + 9;
		int iw = w - 18;
		int down = ui.scrollBegin("page:" + Page.PLACE, x + 1, y + 3, w - 2, h - 29);
		int at = y + 10 - down;
		ui.bold("Lowest corner", ix, at, Look.TEXT);
		at += 13;
		String[] names = {"x", "y", "z"};
		for (int i = 0; i < 3; i++) {
			int axis = i;
			ui.text(names[i], ix, at + 4, Look.FAINT);
			ui.button("less:" + names[i], ix + 10, at, 16, 16, "-", Look.BUTTON, true, null, () -> corner[axis]--);
			ui.slot(ix + 28, at, iw - 46, 16);
			ui.centered(String.valueOf(corner[i]), ix + 28, at + 4, iw - 46, Look.TEXT);
			ui.area("turn:" + names[i], ix + 28, at, iw - 46, 16, names[i] + " " + corner[i], "The mouse wheel changes it", null, null, turn -> corner[axis] += turn > 0 ? 1 : -1);
			ui.button("more:" + names[i], ix + iw - 16, at, 16, 16, "+", Look.BUTTON, true, null, () -> corner[axis]++);
			at += 19;
		}
		Integer ground = GroundMap.height(corner[0] + (size == null ? 0 : size[0] / 2), corner[2] + (size == null ? 0 : size[2] / 2));
		if (ground != null) {
			// The height map gives the first free place above the ground.
			String word = corner[1] == ground ? "Its lowest layer stands on the ground." : corner[1] == ground - 1 ? "Its lowest layer takes the place of the grass." : "The grass in the middle is at y " + (ground - 1) + ".";
			at += ui.paragraph(word, ix, at + 1, iw, Look.SOFT, 3) + 4;
			ui.button("place:ground", ix, at, iw, 15, "Set it level with the grass", Look.BUTTON, corner[1] != ground - 1, "Its lowest layer then replaces the top layer of the ground. Good for builds that bring their own floor.", () -> corner[1] = ground - 1);
			at += 21;
		}
		BlockPos seen = seen();
		int half = (iw - 4) / 2;
		ui.button("place:here", ix, at, half, 15, "Where I am", Look.BUTTON, HERE.known(), HERE.what(), () -> {
			screen.use(HERE, Map.of());
			corner = null;
		});
		ui.button("place:seen", ix + iw - half, at, half, 15, "Where I look", Look.BUTTON, seen != null, "The block in your crosshair", () -> {
			corner[0] = seen.getX();
			corner[1] = seen.getY();
			corner[2] = seen.getZ();
		});
		at += 22;
		ui.text("Turned", ix, at, Look.FAINT);
		at += 11;
		int each = (iw - 9) / 4;
		for (int i = 0; i < 4; i++) {
			String angle = String.valueOf(i * 90);
			ui.button("turned:" + angle, ix + i * (each + 3), at, each, 16, angle, plan.turns() == i ? Look.BUILDER : Look.BUTTON, Commands.has("builder rotate " + angle), i == 0 ? "As in the file" : "To the right, seen from above", () -> screen.run("builder rotate " + angle));
		}
		at += 22;
		ui.scrollEnd("page:" + Page.PLACE, at + down - y - 3);
		boolean there = plan.corner() != null && plan.corner().equals(new BlockPos(corner[0], corner[1], corner[2]));
		ui.button("place:put", x + 7, y + h - 24, w - 14, 19, there ? "It is there" : "Put it there", Look.BUILDER, !there && AT.known(), null, () ->
				screen.use(AT, Map.of("x", "" + corner[0], "y", "" + corner[1], "z", "" + corner[2])));
	}

	private static BlockPos seen() {
		return Minecraft.getInstance().hitResult instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK ? hit.getBlockPos() : null;
	}

	// ---- Chests ----

	private void chests(Bots.Plan plan, int x, int y, int w, int h) {
		BlockPos seen = seen();
		var level = Minecraft.getInstance().level;
		boolean box = seen != null && level.getBlockState(seen).getBlock() instanceof EntityBlock;
		boolean listed = box && plan.chests().containsKey(seen);
		int each = (w - 8) / 3;
		ui.button("chest:add", x, y, each, 20, Items.CHEST.getDefaultInstance(), "Add", Look.BUILDER, box && !listed && ADD.known(), listed ? "It is on the list already." : box ? "Adds the " + Words.called(name(seen)) + " in your crosshair." : "Close the menu, look at a chest, and open the menu again.", () -> screen.use(ADD, Map.of()));
		ui.button("chest:remove", x + each + 4, y, each, 20, Items.BARRIER.getDefaultInstance(), "Take off", Look.BUTTON, box && REMOVE.known(), listed ? "Takes the one in your crosshair off the list. Nothing in it is touched." : "Look at a chest on the list first.", () -> screen.use(REMOVE, Map.of()));
		ui.button("chest:scan", x + 2 * (each + 4), y, each, 20, Items.ENDER_EYE.getDefaultInstance(), w > 330 ? "Look into all" : "Look", Look.BUTTON, !plan.chests().isEmpty() && SCAN.known(), SCAN.what(), () -> screen.use(SCAN, Map.of()));
		String state = box ? "In your crosshair: " + Words.called(name(seen)) + " at " + seen.getX() + " " + seen.getY() + " " + seen.getZ() + (listed ? ", on the list." : ".") : "Look at a chest before you open the menu to add it.";
		ui.text(ui.fit(state, w - 70), x + 1, y + 27, Look.FAINT);
		ui.button("chest:list", x + w - 60, y + 24, 60, 14, "As text", Look.BUTTON, LIST.known() && !plan.chests().isEmpty(), LIST.what(), () -> screen.use(LIST, Map.of()));
		int top = y + 42;
		int high = h - 42;
		if (plan.chests().isEmpty()) {
			ui.round(x, top, w, Math.min(high, 60), Look.CARD);
			ui.paragraph("No chests on the list. The builder then gathers everything itself, which takes much longer. Put materials into chests beside the site and add them here.", x + 10, top + 8, w - 20, Look.SOFT, 5);
			return;
		}
		var player = Minecraft.getInstance().player;
		List<Map.Entry<BlockPos, Map<Item, Integer>>> all = new ArrayList<>(plan.chests().entrySet());
		all.sort(Comparator.comparingDouble(e -> e.getKey().distToCenterSqr(player.position())));
		int down = ui.scrollBegin("page:" + Page.CHESTS, x, top, w, high);
		int at = top - down;
		for (var chest : all) {
			BlockPos pos = chest.getKey();
			if (at < top + high && at + 32 > top) {
				ui.round(x, at, w - 5, 30, pos.equals(seen) ? Look.CARD_OVER : Look.CARD);
				ui.item(Words.picture(level.hasChunkAt(pos) ? name(pos) : "chest"), x + 6, at + 7, 1);
				ui.text(pos.getX() + " " + pos.getY() + " " + pos.getZ(), x + 28, at + 5, Look.TEXT);
				ui.text((int) Math.sqrt(pos.distToCenterSqr(player.position())) + " blocks away", x + 28, at + 16, Look.FAINT);
				contents(chest.getValue(), pos, x + 122, at + 7, w - 130);
			}
			at += 33;
		}
		ui.scrollEnd("page:" + Page.CHESTS, all.size() * 33);
	}

	private static String name(BlockPos pos) {
		return BuiltInRegistries.BLOCK.getKey(Minecraft.getInstance().level.getBlockState(pos).getBlock()).getPath();
	}

	private void contents(Map<Item, Integer> items, BlockPos pos, int x, int y, int w) {
		if (items == null) {
			ui.text(ui.fit("Not looked into yet", w), x, y + 4, Look.WARN);
			return;
		}
		if (items.isEmpty()) {
			ui.text("Empty", x, y + 4, Look.FAINT);
			return;
		}
		List<Map.Entry<Item, Integer>> most = items.entrySet().stream().sorted(Map.Entry.<Item, Integer>comparingByValue().reversed()).toList();
		int room = Math.max(1, w / 20 - (most.size() > w / 20 ? 1 : 0));
		for (int i = 0; i < Math.min(room, most.size()); i++) {
			ItemStack stack = most.get(i).getKey().getDefaultInstance();
			int count = most.get(i).getValue();
			ui.item(stack, x + i * 20, y, 1);
			ui.g.itemDecorations(ui.font, stack, x + i * 20, y, count == 1 ? null : count > 999 ? count / 1000 + "k" : String.valueOf(count));
			ui.area("in:" + pos + i, x + i * 20, y, 18, 18, "", stack.getHoverName().getString() + ", " + Words.amount(count), null, null, null);
		}
		if (most.size() > room) {
			ui.text("+" + (most.size() - room), x + room * 20 + 2, y + 5, Look.FAINT);
		}
	}

	// ---- Swaps ----

	private void swaps(Bots.Plan plan, int x, int y, int w, int h) {
		Model model = plan.file() == null ? null : Model.of(plan.file());
		if (model == null || !model.ready || model.kinds.isEmpty()) {
			ui.paragraph(model == null ? "Choose a schematic first. Then all its blocks are listed here." : model.ready ? model.problem : "Reading the schematic...", x, y + 4, w, Look.SOFT, 4);
			return;
		}
		ui.text(ui.fit("Click a block to use another one in its place.", w), x + 1, y + 1, Look.FAINT);
		int top = y + 14;
		int high = h - 14;
		int down = ui.scrollBegin("page:" + Page.SWAPS, x, top, w, high);
		int at = top - down;
		Map<String, Integer> kinds = new LinkedHashMap<>();
		// What is swapped comes first, also when it is not in this schematic.
		plan.swaps().keySet().forEach(k -> kinds.put(k, model.kinds.getOrDefault(k, 0)));
		model.kinds.forEach(kinds::putIfAbsent);
		for (var kind : kinds.entrySet()) {
			String from = kind.getKey();
			String to = plan.swaps().get(from);
			if (at < top + high && at + 22 > top) {
				String id = "swap:" + from;
				float glow = ui.ease(id, ui.over(id));
				int rw = w - 5;
				ui.round(x, at, rw, 20, Look.mix(Look.mix(Look.CARD, Look.BUILDER, to == null ? 0 : 0.14f), Look.CARD_OVER, glow));
				ui.item(Words.picture(from), x + 4, at + 2, 1);
				int half = (rw - 80) / 2;
				ui.text(ui.fit(Words.called(from), half - 26), x + 25, at + 6, Look.TEXT);
				ui.right(kind.getValue() == 0 ? "-" : Words.number(kind.getValue()), x + half + 34, at + 6, Look.FAINT);
				if (to != null) {
					ui.text("->", x + half + 41, at + 6, Look.BUILDER);
					ui.item(Words.picture(to), x + half + 56, at + 2, 1);
					ui.text(ui.fit(Words.called(to), rw - half - 77 - 44), x + half + 76, at + 6, Look.TEXT);
				}
				ui.area(id, x, at, rw, 20, Words.called(from), null, SWAP.known() ? () -> screen.ask(new Picker(from, to)) : null, null, null);
				if (to != null) {
					ui.button("undo:" + from, x + rw - 42, at + 3, 38, 14, "Undo", Look.BUTTON, SWAP.known(), null, () -> screen.use(SWAP, Map.of("from", from, "to", from)));
				}
			}
			at += 22;
		}
		ui.scrollEnd("page:" + Page.SWAPS, at + down - top);
	}

	/** All blocks one can hold, to choose one by its picture. */
	private final class Picker implements MenuScreen.Dialog {
		private static final List<BlockItem> ALL = BuiltInRegistries.ITEM.stream().filter(i -> i instanceof BlockItem).map(i -> (BlockItem) i).toList();
		private final String from;
		private final String now;
		private boolean begun;
		private List<BlockItem> shown = List.of();

		Picker(String from, String now) {
			this.from = from;
			this.now = now;
		}

		@Override
		public int width() {
			return 330;
		}

		@Override
		public int height() {
			return 260;
		}

		@Override
		public void enter() {
			if (!shown.isEmpty()) {
				take(shown.getFirst());
			}
		}

		private void take(BlockItem item) {
			String to = BuiltInRegistries.BLOCK.getKey(item.getBlock()).getPath();
			screen.answered();
			screen.use(SWAP, Map.of("from", from, "to", to));
		}

		@Override
		public void draw(int x, int y, int w, int h) {
			ui.item(Words.picture(from), x, y - 3, 1);
			ui.bold(ui.fit("Instead of " + Words.called(from), w - 40), x + 21, y + 1, Look.TEXT);
			EditBox box = ui.field("picker", x, y + 17, w, 17, "Search blocks", 40);
			if (!begun) {
				begun = true;
				box.setValue("");
				ui.focusField("picker");
			}
			String wanted = box.getValue().strip().toLowerCase(Locale.ROOT);
			// Without a search, those most like it: another wood, another stone, another colour.
			String last = from.substring(from.lastIndexOf('_') + 1);
			shown = ALL.stream().filter(i -> {
				String name = BuiltInRegistries.BLOCK.getKey(i.getBlock()).getPath();
				return !name.equals(from) && (wanted.isEmpty() || name.replace('_', ' ').contains(wanted) || i.getDefaultInstance().getHoverName().getString().toLowerCase(Locale.ROOT).contains(wanted));
			}).sorted(Comparator.comparing(i -> !(wanted.isEmpty() && BuiltInRegistries.BLOCK.getKey(i.getBlock()).getPath().endsWith(last)))).toList();
			int top = y + 40;
			int high = h - 40 - 25;
			ui.slot(x, top, w, high);
			int columns = (w - 10) / 22;
			int down = ui.scrollBegin("picker", x + 1, top + 1, w - 2, high - 2);
			for (int i = down / 22 * columns; i < Math.min(shown.size(), (down + high) / 22 * columns + columns); i++) {
				BlockItem item = shown.get(i);
				int ix = x + 5 + i % columns * 22;
				int iy = top + 4 + i / columns * 22 - down;
				String name = BuiltInRegistries.BLOCK.getKey(item.getBlock()).getPath();
				String id = "take:" + name;
				if (ui.over(id) || name.equals(now)) {
					ui.round(ix, iy, 20, 20, name.equals(now) ? Look.alpha(Look.BUILDER, 0.5f) : Look.CARD_OVER);
				}
				ui.item(item.getDefaultInstance(), ix + 2, iy + 2, 1);
				ui.area(id, ix, iy, 20, 20, name, item.getDefaultInstance().getHoverName().getString(), () -> take(item), null, null);
			}
			ui.scrollEnd("picker", (shown.size() + columns - 1) / columns * 22 + 8);
			if (shown.isEmpty()) {
				ui.text("No block is called that.", x + 8, top + 8, Look.SOFT);
			}
			ui.button("picker:close", x + w - 90, y + h - 19, 90, 19, "Go back", Look.BUTTON, true, null, screen::answered);
		}
	}
}
