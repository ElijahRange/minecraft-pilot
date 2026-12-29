package pilotmenu;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import net.minecraft.client.Minecraft;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/** Home, what a search finds, and the pages about the menu itself. */
final class MainPages {
	private final MenuScreen screen;
	private final Ui ui;

	MainPages(MenuScreen screen) {
		this.screen = screen;
		this.ui = screen.ui;
	}

	void draw(Page page, int x, int y, int w, int h) {
		switch (page) {
			case HOME -> home(x, y, w, h);
			case OTHER -> other(x, y, w, h);
			default -> menu(x, y, w, h);
		}
	}

	// ---- Home ----

	private void home(int x, int y, int w, int h) {
		boolean wide = w >= 380;
		int down = ui.scrollBegin("page:" + Page.HOME, x - 2, y - 2, w + 6, h + 4);
		int at = y - down;
		int cw = wide ? (w - 8) / 2 : w;
		// The cards take what the rest leaves free.
		int again = 14 + ((screen.memory.done().isEmpty() ? 6 : screen.memory.done().size()) + 2) / (wide ? 3 : 2) * 29;
		int ch = wide ? Math.clamp(h - again - 34 - FLY, 104, 168) : 92;
		if (!wide) {
			// In a small window it would be out of sight below the two bots.
			fly(x, at, w);
			at += FLY;
		}
		status(Side.PILOT, x, at, cw, ch);
		status(Side.BUILDER, wide ? x + w - cw : x, wide ? at : at + ch + 6, cw, ch);
		at += wide ? ch + 6 : 2 * ch + 12;
		if (wide) {
			fly(x, at, w);
			at += FLY + 2;
		}
		body(x, at, w, wide);
		at += 24;
		at += again(x, at, w, wide);
		ui.scrollEnd("page:" + Page.HOME, at + down - y);
	}

	private void status(Side side, int x, int y, int w, int h) {
		Bots.State state = Bots.state(side);
		ui.round(x, y, w, h, Look.CARD);
		ui.ring(x, y, w, h, state.busy() ? Look.alpha(side.color, 0.8f) : Look.LINE);
		ui.fill(x + 1, y, w - 2, 2, side.color);
		ItemStack icon = (side == Side.PILOT ? Items.DIAMOND_PICKAXE : Items.BRICKS).getDefaultInstance();
		ui.slot(x + 8, y + 9, 22, 22);
		ui.item(icon, x + 11, y + 12, 1);
		ui.bold(side.title, x + 37, y + 11, Look.TEXT);
		ui.text(side == Side.PILOT ? "Gathers, mines and digs out" : "Builds your schematics", x + 37, y + 22, Look.FAINT);
		int ix = x + 9;
		int iw = w - 18;
		int at = y + 38;
		boolean tall = h > 100;
		if (!state.there()) {
			ui.paragraph("Not installed. Its half of the menu stays closed.", ix, at, iw, Look.FAINT, 2);
			return;
		}
		if (state.busy()) {
			at += ui.paragraph(state.status(), ix, at, iw, Look.TEXT, tall ? 2 : 1) + 3;
			if (state.part() >= 0) {
				ui.bar(ix, at, iw, 5, state.part(), side.color);
				at += 8;
			}
			String count = state.count().isEmpty() ? state.part() >= 0 ? Math.round(state.part() * 100) + " %" : "" : state.count();
			ui.text(ui.fit(count, iw - 40), ix, at, Look.SOFT);
			if (state.running()) {
				ui.right(Words.time(Bots.seconds(side)), ix + iw, at, Look.SOFT);
			}
		} else if (!state.status().equals("Ready")) {
			// It may well be at work, so nothing here may say that it is not.
			ui.paragraph("This menu can't read this version, so it can't tell what the bot is doing. Its commands work, and " + MenuScreen.key(side.stopKey) + " stops it.", ix, at, iw, Look.WARN, tall ? 5 : 3);
		} else {
			ui.fill(ix, at + 1, 5, 5, Look.GOOD);
			ui.text("Ready", ix + 9, at, Look.GOOD);
			at += 12;
			String last = state.last().isEmpty() ? side == Side.BUILDER ? set() : "Nothing done yet since the game started." : "Last: " + state.last();
			ui.paragraph(last, ix, at, iw, Look.SOFT, tall ? 3 : 1);
		}
		int by = y + h - 25;
		if (state.busy()) {
			ui.button("home:stop:" + side, x + 7, by, w - 14, 19, "Stop  (" + MenuScreen.key(side.stopKey) + ")", Look.STOP, true, null, () -> screen.stop(side));
		} else {
			ui.button("home:open:" + side, x + 7, by, w - 14, 19, side == Side.PILOT ? "Give it something to do" : "Set up a build", side.color, true, null, () -> screen.open(side == Side.PILOT ? Page.GATHER : Page.BUILD));
		}
	}

	private static final int FLY = 24;

	/** One switch for both bots, because the player has one elytra and thinks of it as one thing. */
	private void fly(int x, int y, int w) {
		List<Side> able = java.util.Arrays.stream(Side.values()).filter(side -> Commands.has(side.command + " cheat fly on")).toList();
		List<Side> on = able.stream().filter(side -> Boolean.TRUE.equals(Bots.cheat(side, "fly"))).toList();
		boolean known = !able.isEmpty();
		boolean all = known && on.size() == able.size();
		String what = !known ? "The installed bots can't do this yet." : able.size() == 1 ? (all ? "On" : "Off") + ", only for " + able.getFirst().title + "." : all ? "On for both bots."
				: on.isEmpty() ? "Off for both bots." : "Only on for " + on.getFirst().title + ".";
		if (!on.isEmpty() && !elytra()) {
			what += " You have no elytra with you.";
		}
		int h = 22;
		float glow = ui.ease("fly", known && (ui.over("fly") || ui.over("fly:switch")));
		ui.round(x, y, w, h, Look.mix(Look.CARD, Look.CARD_OVER, glow));
		ui.ring(x, y, w, h, on.isEmpty() ? Look.LINE : Look.alpha(Look.GOOD, 0.7f));
		ui.item(Items.ELYTRA.getDefaultInstance(), x + 6, y + 3, 1);
		String title = "Fly with the elytra";
		ui.bold(title, x + 28, y + 7, known ? Look.TEXT : Look.FAINT);
		int from = x + 28 + ui.font.width(title) + 30;
		int room = x + w - (known ? Ui.SWITCH_WIDTH + 14 : 8) - from;
		if (room > 30) {
			ui.text(ui.fit(what, room), from, y + 7, known ? Look.SOFT : Look.FAINT);
		}
		String tip = what + (known ? " Flying up to the top, to the chests and to blocks further away, wherever that is quicker than walking." : "");
		if (!known) {
			ui.area("fly", x, y, w, h, title, tip, null, null, null);
			return;
		}
		Runnable click = () -> able.forEach(side -> screen.run(side.command + " cheat fly " + (all ? "off" : "on")));
		ui.area("fly", x, y, w, h, title + (all ? ", on" : ", off"), tip, click, null, null);
		ui.toggle("fly:switch", x + w - Ui.SWITCH_WIDTH - 7, y + 5, all, Look.GOOD, title, tip, click);
	}

	private static boolean elytra() {
		var player = Minecraft.getInstance().player;
		return player != null && (player.getItemBySlot(net.minecraft.world.entity.EquipmentSlot.CHEST).is(Items.ELYTRA) || player.getInventory().contains(stack -> stack.is(Items.ELYTRA)));
	}

	private static String set() {
		Bots.Plan plan = Bots.plan();
		return plan == null || plan.file() == null ? "No schematic chosen yet." : "Set up: " + plan.file() + (plan.corner() == null ? ", without a place yet." : ".");
	}

	/** Health, food and room in the bag, which decide whether sending a bot off is a good idea. */
	private void body(int x, int y, int w, boolean wide) {
		var player = Minecraft.getInstance().player;
		if (player == null) {
			return;
		}
		ui.round(x, y, w, 18, Look.CARD);
		int each = w / 3;
		int health = Math.round(player.getHealth());
		int food = player.getFoodData().getFoodLevel();
		int free = free();
		part(x + 6, y, "Health", health + " of " + Math.round(player.getMaxHealth()), health <= 8 ? 0xFFFF8078 : Look.TEXT, wide);
		part(x + 6 + each, y, "Food", food + " of 20", food <= 6 ? 0xFFFF8078 : Look.TEXT, wide);
		part(x + 6 + 2 * each, y, "Free slots", free + " of 36", free <= 3 ? Look.WARN : Look.TEXT, wide);
	}

	private void part(int x, int y, String name, String value, int color, boolean wide) {
		int at = x;
		if (wide || name.length() < 7) {
			ui.text(name, at, y + 5, Look.FAINT);
			at += ui.font.width(name) + 6;
		} else {
			ui.text("Free", at, y + 5, Look.FAINT);
			at += ui.font.width("Free") + 6;
		}
		ui.text(wide ? value : value.split(" ")[0], at, y + 5, color);
	}

	static int free() {
		var player = Minecraft.getInstance().player;
		return player == null ? 0 : (int) player.getInventory().getNonEquipmentItems().stream().filter(ItemStack::isEmpty).count();
	}

	/** The same in short, for the bar at the bottom of the other pages. */
	void body(int x, int y) {
		var player = Minecraft.getInstance().player;
		int health = Math.round(player.getHealth());
		int free = free();
		ui.text("Health", x, y, Look.FAINT);
		ui.right(String.valueOf(health), x + 82, y, health <= 8 ? 0xFFFF8078 : Look.TEXT);
		ui.text("Free slots", x, y + 10, Look.FAINT);
		ui.right(String.valueOf(free), x + 82, y + 10, free <= 3 ? Look.WARN : Look.TEXT);
	}

	private record Quick(Side side, String title, Item icon, Runnable click) {
	}

	private int again(int x, int y, int w, boolean wide) {
		List<Memory.Done> done = screen.memory.done();
		List<Quick> all = new ArrayList<>();
		for (Memory.Done one : done) {
			Side side = one.side().equals(Side.BUILDER.name()) ? Side.BUILDER : Side.PILOT;
			all.add(new Quick(side, one.title(), one.item() == null ? Items.PAPER : Words.item(one.item()), () -> repeat(side, one)));
		}
		boolean first = all.isEmpty();
		if (first) {
			all.add(new Quick(Side.PILOT, "Chop trees", Items.OAK_LOG, () -> screen.jobs.open(Entries.of("pilot wood [<logs>]"), null)));
			all.add(new Quick(Side.PILOT, "Mine diamonds", Items.DIAMOND, () -> screen.jobs.open(Entries.of("pilot mine <ore> [<count>] [xray]"), "diamond")));
			all.add(new Quick(Side.PILOT, "Dig out chunks", Items.DIAMOND_SHOVEL, () -> screen.open(Page.DIG)));
			all.add(new Quick(Side.BUILDER, "Schematics", Items.FILLED_MAP, () -> screen.open(Page.SCHEMATICS)));
			all.add(new Quick(Side.BUILDER, "Chests", Items.CHEST, () -> screen.open(Page.CHESTS)));
			all.add(new Quick(Side.BUILDER, "Build", Items.BRICKS, () -> screen.open(Page.BUILD)));
		}
		ui.text(first ? "Good places to begin" : "Do it again", x + 2, y, Look.FAINT);
		int columns = wide ? 3 : 2;
		int gap = 5;
		int tw = (w - (columns - 1) * gap) / columns;
		for (int i = 0; i < all.size(); i++) {
			Quick quick = all.get(i);
			boolean on = Bots.there(quick.side());
			ui.tile("again:" + i, x + i % columns * (tw + gap), y + 12 + i / columns * 29, tw, 24, quick.icon().getDefaultInstance(), quick.title(), quick.side().color, false, on,
					!on ? quick.side().title + " is not installed." : first ? null : "Starts it just as before", quick.click());
		}
		return 14 + (all.size() + columns - 1) / columns * 29;
	}

	/** What digs away land or builds asks again, also the second time: the player may stand somewhere else by now. */
	private void repeat(Side side, Memory.Done one) {
		Item icon = one.item() == null ? Items.PAPER : Words.item(one.item());
		Runnable go = () -> screen.start(side, one.title(), icon, one.command(), one.form() == null ? one.command() : one.form());
		boolean digs = one.command().startsWith("pilot chunk") || one.command().startsWith("pilot area");
		if (!digs && !one.command().equals("builder start")) {
			go.run();
			return;
		}
		var player = Minecraft.getInstance().player;
		String where = one.command().startsWith("pilot chunk") && player != null ? "This time it is the chunk you stand in now, x " + (player.chunkPosition().x() * 16) + " to " + (player.chunkPosition().x() * 16 + 15) + ", z "
				+ (player.chunkPosition().z() * 16) + " to " + (player.chunkPosition().z() * 16 + 15) + "." : digs ? "The same chunks as before, at " + one.command().replaceAll("pilot area (-?\\d+) (-?\\d+) (-?\\d+) (-?\\d+).*", "x $1 to $3, z $2 to $4") + "." : builds();
		screen.ask(new MenuScreen.Confirm(screen, one.title() + "?", List.of(where, digs ? "Everything there goes. That can't be undone." : "It carries on where it stopped."), digs ? "Dig it out" : "Start building", side.color, null, go));
	}

	private static String builds() {
		Bots.Plan plan = Bots.plan();
		return plan == null || plan.file() == null || plan.corner() == null ? "Nothing is set up to build right now." : plan.file() + " at x " + plan.corner().getX() + ", y " + plan.corner().getY() + ", z " + plan.corner().getZ() + ".";
	}

	// ---- Search ----

	private record Found(Side side, String title, String what, ItemStack icon, Runnable open, int rank) {
	}

	private List<Found> results = List.of();

	private void look(String text) {
		String[] words = text.toLowerCase(Locale.ROOT).split("\\s+");
		List<Found> all = new ArrayList<>();
		for (Page page : Page.values()) {
			if (page.side == null || Bots.there(page.side)) {
				add(all, words, page.side, page.title, page.what, "page", page.icon.getDefaultInstance(), () -> screen.open(page), 1);
			}
			for (Entry entry : Entries.on(page)) {
				if (!Bots.there(entry.side())) {
					continue;
				}
				add(all, words, entry.side(), entry.title(), entry.what(), entry.form(), entry.icon().getDefaultInstance(), () -> go(entry, null), 0);
				if (entry.pick() != null && entry.known()) {
					for (String kind : screen.jobs.choices(entry, entry.pick())) {
						add(all, words, entry.side(), entry.page() == Page.MINE ? "Mine " + Words.title(kind).toLowerCase(Locale.ROOT) : entry.title() + ": " + Words.title(kind).toLowerCase(Locale.ROOT), entry.what(), entry.form(),
								Words.picture(kind), () -> go(entry, kind), 0);
					}
				}
			}
		}
		for (Entry entry : Entries.others()) {
			add(all, words, entry.side(), entry.title(), entry.what(), entry.form(), entry.icon().getDefaultInstance(), () -> go(entry, null), 2);
		}
		if (Bots.there(Side.BUILDER)) {
			for (String file : Bots.schematics()) {
				add(all, words, Side.BUILDER, file, "A schematic. Choosing it changes what the builder builds.", "schematic", Items.FILLED_MAP.getDefaultInstance(), () -> {
					screen.open(Page.BUILD);
					screen.builder.load(file);
				}, 3);
			}
		}
		all.sort(java.util.Comparator.comparingInt(Found::rank));
		results = all;
	}

	private static void add(List<Found> all, String[] words, Side side, String title, String what, String more, ItemStack icon, Runnable open, int rank) {
		String name = title.toLowerCase(Locale.ROOT);
		String rest = (what + " " + more + " " + (side == null ? "" : side.title)).toLowerCase(Locale.ROOT);
		int score = rank;
		for (String word : words) {
			if (name.contains(word)) {
				score += name.startsWith(word) || name.contains(" " + word) ? 0 : 5;
			} else if (rest.contains(word)) {
				score += 20;
			} else {
				return;
			}
		}
		all.add(new Found(side, title, what, icon, open, score));
	}

	private void go(Entry entry, String pick) {
		boolean own = entry.page().side == Side.BUILDER || entry.page() == Page.DIG || entry.kind() == Entry.Kind.SWITCH && entry.page() == Page.PILOT_SETTINGS;
		if (own) {
			screen.open(entry.page());
		} else {
			screen.jobs.open(entry, pick);
		}
	}

	void found(String text, int x, int y, int w, int h) {
		look(text);
		if (results.isEmpty()) {
			ui.bold("Nothing found", x, y + 6, Look.TEXT);
			ui.text("Try another word, such as wood, chest or water.", x, y + 20, Look.SOFT);
			return;
		}
		int down = ui.scrollBegin("found", x, y, w, h);
		int at = y - down;
		for (int i = 0; i < results.size(); i++) {
			Found found = results.get(i);
			String id = "found:" + i;
			float glow = ui.ease(id, ui.over(id));
			ui.round(x, at, w - 5, 26, Look.mix(i == 0 ? 0xFF262E38 : Look.CARD, Look.CARD_OVER, glow));
			ui.fill(x, at + 4, 2, 18, found.side() == null ? Look.PLAIN : found.side().color);
			ui.item(found.icon(), x + 7, at + 5, 1);
			ui.text(ui.fit(found.title(), w - 40), x + 29, at + 4, Look.TEXT);
			ui.text(ui.fit(found.what(), w - 40), x + 29, at + 15, Look.FAINT);
			ui.area(id, x, at, w - 5, 26, found.title(), null, found.open(), null, null);
			at += 29;
		}
		ui.scrollEnd("found", results.size() * 29);
	}

	void firstFound() {
		if (!results.isEmpty()) {
			results.getFirst().open().run();
		}
	}

	// ---- The rest ----

	private void other(int x, int y, int w, int h) {
		List<Entry> others = Entries.others();
		if (!others.isEmpty()) {
			screen.jobs.draw(others, Page.OTHER, x, y, w, h);
			return;
		}
		ui.round(x, y, w, 58, Look.CARD);
		ui.fill(x, y + 5, 2, 48, Look.GOOD);
		ui.bold("Every command has its place", x + 10, y + 9, Look.TEXT);
		ui.paragraph("When a new version of one of the bots brings commands this menu doesn't know yet, they turn up here, ready to use.", x + 10, y + 23, w - 20, Look.SOFT, 4);
	}

	private void menu(int x, int y, int w, int h) {
		Memory memory = screen.memory;
		int down = ui.scrollBegin("page:" + Page.MENU, x, y - 2, w + 4, h + 4);
		int at = y - down;
		ui.text("While you play", x + 2, at + 2, Look.FAINT);
		at += 14;
		ui.round(x, at, w - 2, 62, Look.CARD);
		ui.toggle("menu:display", x + 9, at + 9, memory.display, Look.GOOD, "Show the running job on the screen", null, () -> {
			memory.display ^= true;
			memory.save();
		});
		ui.text(ui.fit("Show the running job on the screen", w - 50), x + 40, at + 11, Look.TEXT);
		String[] corners = {"Top left", "Top right", "Bottom left", "Bottom right"};
		int each = (w - 20 - 9) / 4;
		for (int i = 0; i < 4; i++) {
			int corner = i;
			ui.button("menu:corner" + i, x + 9 + i * (each + 3), at + 33, each, 18, w < 330 ? corners[i].replaceAll("[a-z]+ (\\w)\\w*", "$1").toUpperCase(Locale.ROOT) : corners[i], memory.corner == i ? Look.PLAIN : Look.BUTTON, memory.display, corners[i], () -> {
				memory.corner = corner;
				memory.save();
			});
		}
		at += 70;
		ui.text("Keys, to change in Options, Controls", x + 2, at, Look.FAINT);
		at += 12;
		Map<String, String> keys = new java.util.LinkedHashMap<>();
		keys.put("key.pilotmenu.open", "Open and close this menu");
		keys.put(Side.PILOT.stopKey, "Stop the pilot");
		keys.put(Side.BUILDER.stopKey, "Stop the builder");
		keys.put("key.taskpilot.fastbreak", "Dig faster by hand, on or off");
		for (var key : keys.entrySet()) {
			ui.round(x, at, w - 2, 17, Look.CARD);
			String name = MenuScreen.key(key.getKey());
			int kw = Math.max(16, ui.font.width(name) + 10);
			ui.slot(x + 6, at + 2, kw, 13);
			ui.centered(name, x + 6, at + 5, kw, Look.TEXT);
			ui.text(ui.fit(key.getValue(), w - 80), x + 66, at + 5, Look.SOFT);
			at += 19;
		}
		at += 6;
		ui.text("Installed", x + 2, at, Look.FAINT);
		at += 12;
		for (Side side : Side.values()) {
			ui.text(side.title, x + 6, at, side.color);
			ui.text(Bots.version(side), x + 100, at, Look.SOFT);
			at += 11;
		}
		at += 6;
		ui.button("menu:forget", x, at, Math.min(w - 2, 170), 17, "Empty \"Do it again\"", Look.BUTTON, !memory.done().isEmpty(), null, memory::forget);
		at += 22;
		ui.scrollEnd("page:" + Page.MENU, at + down - y);
	}
}
