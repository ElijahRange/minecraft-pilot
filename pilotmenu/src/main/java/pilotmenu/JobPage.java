package pilotmenu;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.client.gui.components.EditBox;
import net.minecraft.util.Util;

/** Tiles on one side, and beside them what the chosen one does, with its choices and the button. Draws whatever the list has for a page. */
final class JobPage {
	private final MenuScreen screen;
	private final Ui ui;
	private final Map<Page, String> open = new HashMap<>();
	private final Map<String, List<String>> choices = new HashMap<>();
	private final Map<String, String> texts = new HashMap<>();
	private long choicesRead;

	JobPage(MenuScreen screen) {
		this.screen = screen;
		this.ui = screen.ui;
	}

	/** Brings one to the front, for the search. */
	void open(Entry entry, String pick) {
		open.put(entry.page(), entry.id());
		if (pick != null && entry.pick() != null) {
			choose(entry, entry.pick(), pick);
		}
		screen.open(entry.page());
	}

	void draw(List<Entry> entries, Page page, int x, int y, int w, int h) {
		if (entries.isEmpty()) {
			return;
		}
		Entry chosen = entries.stream().filter(e -> e.id().equals(open.get(page))).findFirst().orElse(entries.getFirst());
		boolean wide = w >= 310;
		// A page with a single command that has a kind to pick shows the kinds as its tiles.
		boolean kinds = entries.size() == 1 && chosen.pick() != null && chosen.known();
		int count = kinds ? choices(chosen, chosen.pick()).size() : entries.size();
		int tilesW = wide ? kinds ? w * 52 / 100 : w * 47 / 100 : w;
		int columns = wide ? kinds || count > 8 ? 3 : 2 : Math.max(1, Math.min(count, w / 40));
		int rows = Math.max(1, (count + columns - 1) / columns);
		int gap = 5;
		int tileW = (tilesW - 5 - (columns - 1) * gap) / columns;
		int tileH = wide ? Math.clamp((h - rows * gap) / rows, 50, 62) : 24;
		int tilesH = wide ? h : Math.min(h * 2 / 5, rows * (tileH + gap));
		int down = ui.scrollBegin("page:" + page, x, y - 2, tilesW, tilesH + 2);
		for (int i = 0; i < count; i++) {
			int tx = x + i % columns * (tileW + gap);
			int ty = y + 1 + i / columns * (tileH + gap) - down;
			if (kinds) {
				String kind = choices(chosen, chosen.pick()).get(i);
				boolean mine = kind.equals(value(chosen, chosen.pick()));
				tile("kind:" + kind, tx, ty, tileW, tileH, wide, new Tile(Words.picture(kind), Words.title(kind), null), chosen.side().color, mine, true, () -> choose(chosen, chosen.pick(), kind));
			} else {
				Entry entry = entries.get(i);
				boolean known = entry.known();
				String tip = known ? wide ? null : entry.title() : "The installed " + entry.side().title + " " + Bots.version(entry.side()) + " doesn't have this.";
				tile("tile:" + entry.id(), tx, ty, tileW, tileH, wide, new Tile(entry.icon().getDefaultInstance(), entry.title(), tip), entry.side().color, entry == chosen, known, () -> open.put(page, entry.id()));
			}
		}
		ui.scrollEnd("page:" + page, rows * (tileH + gap));
		if (wide) {
			detail(chosen, kinds, x + tilesW + 6, y, w - tilesW - 6, h);
		} else {
			detail(chosen, kinds, x, y + tilesH + 4, w, h - tilesH - 4);
		}
	}

	private record Tile(net.minecraft.world.item.ItemStack icon, String title, String tip) {
	}

	private void tile(String id, int x, int y, int w, int h, boolean wide, Tile tile, int color, boolean chosen, boolean on, Runnable click) {
		ui.tile(id, x, y, w, h, tile.icon(), wide || w > 70 ? tile.title() : "", color, chosen, on, tile.tip() == null && !wide ? tile.title() : tile.tip(), click);
	}

	private void detail(Entry entry, boolean kinds, int x, int y, int w, int h) {
		ui.round(x, y, w, h, Look.CARD);
		ui.ring(x, y, w, h, Look.LINE);
		ui.fill(x + 1, y, w - 2, 2, entry.side().color);
		int foot = 26;
		boolean small = h < 150;
		int down = ui.scrollBegin("detail:" + entry.id(), x + 1, y + 3, w - 2, h - foot - 4);
		int ix = x + 9;
		int iw = w - 18;
		int at = y + 9 - down;
		String pick = kinds ? value(entry, entry.pick()) : null;
		net.minecraft.world.item.ItemStack icon = pick != null ? Words.picture(pick) : entry.icon().getDefaultInstance();
		int big = small ? 1 : 2;
		int box = 16 * big + 6;
		ui.slot(ix, at, box, box);
		ui.item(icon, ix + 3, at + 3, big);
		String title = pick != null ? "Mine " + Words.title(pick).toLowerCase(java.util.Locale.ROOT) : entry.title();
		int titleY = at + (small ? 7 : 5);
		ui.bold(ui.boldWidth(title) > iw - box - 7 ? ui.fit(title, iw - box - 20) : title, ix + box + 7, titleY, Look.TEXT);
		if (!small) {
			ui.text(ui.fit(entry.side().title, iw - box - 7), ix + box + 7, at + 19, entry.side().color);
		}
		at += box + 7;
		at += ui.paragraph(entry.what(), ix, at, iw, Look.SOFT, 8) + 8;
		for (Option option : entry.options()) {
			if (!kinds || option != entry.pick()) {
				at += option(entry, option, ix, at, iw);
			}
		}
		at += note(entry, ix, at, iw);
		ui.scrollEnd("detail:" + entry.id(), at + down - y - 3);
		button(entry, x + 7, y + h - foot + 1, w - 14, 20);
	}

	/** One more line where something is worth knowing before the click. */
	private int note(Entry entry, int x, int y, int w) {
		String text = switch (entry.form()) {
			case "pilot end seed <seed>" -> Bots.endSeed() ? "It has a seed for this world already." : "Without one it searches, which takes much longer.";
			case "pilot end forget" -> Bots.endDone() + (Bots.endDone() == 1 ? " city is" : " cities are") + " marked as cleared.";
			case "pilot mine <ore> [<count>] [xray]" -> "netherite".equals(value(entry, entry.pick())) ? "Only in the Nether, with a diamond or netherite pickaxe. Stay close by, it is not safe to leave alone there."
					: texts(entry).containsKey("xray") ? "Only where x-ray is allowed." : null;
			default -> null;
		};
		return text == null ? 0 : ui.paragraph(text, x, y, w, Look.FAINT, 4) + 4;
	}

	private int option(Entry entry, Option option, int x, int y, int w) {
		String id = entry.id() + "/" + option.name();
		int color = entry.side().color;
		switch (option.type()) {
			case COUNT -> {
				ui.text(option.label(), x, y, Look.FAINT);
				int value = number(entry, option);
				boolean things = option.max() > 100;
				ui.slider("slider:" + id, x, y + 11, w, value, Ui.steps(option.min(), option.max()), option.endless() != null,
						v -> v == 0 && option.endless() != null ? option.endless() : things ? Words.amount(v) : Words.number(v), color, v -> choose(entry, option, String.valueOf(v)));
				return 34;
			}
			case FLAG -> {
				boolean on = "on".equals(value(entry, option));
				ui.toggle("flag:" + id, x, y, on, color, option.label(), null, () -> choose(entry, option, on ? "off" : "on"));
				ui.text(ui.fit(option.label(), w - Ui.SWITCH_WIDTH - 6), x + Ui.SWITCH_WIDTH + 6, y + 2, Look.TEXT);
				return 19;
			}
			case PICK -> {
				ui.text(option.label(), x, y, Look.FAINT);
				List<String> all = choices(entry, option);
				int each = 24;
				int columns = Math.max(1, (w + 3) / (each + 3));
				for (int i = 0; i < all.size(); i++) {
					String kind = all.get(i);
					ui.tile("pick:" + id + "/" + kind, x + i % columns * (each + 3), y + 12 + i / columns * (each + 3), each, each, Words.picture(kind), "", color,
							kind.equals(value(entry, option)), true, Words.title(kind), () -> choose(entry, option, kind));
				}
				return 16 + (all.size() + columns - 1) / columns * (each + 3);
			}
			default -> {
				ui.text(option.label(), x, y, Look.FAINT);
				EditBox box = ui.field(id, x, y + 11, w, 16, option.label(), 200);
				texts.put(id, box.getValue().strip());
				return 34;
			}
		}
	}

	private void button(Entry entry, int x, int y, int w, int h) {
		boolean known = entry.known();
		boolean all = entry.options().stream().noneMatch(o -> o.type() == Option.Type.TEXT && texts.getOrDefault(entry.id() + "/" + o.name(), "").isEmpty());
		if (entry.kind() == Entry.Kind.SWITCH) {
			screen.settings.onOff(entry, x, y, w, h);
			return;
		}
		String text = switch (entry.kind()) {
			case JOB -> "Start";
			case ASK -> "Show me";
			case LOOK -> "Show it";
			default -> entry.form().endsWith("forget") ? "Forget" : "Save";
		};
		String tip = !known ? "The installed " + entry.side().title + " doesn't have this." : all ? null : "Fill in the field first.";
		ui.button("go:" + entry.id(), x, y, w, h, text, entry.side().color, known && all, tip, () -> screen.use(entry, texts(entry)));
	}

	/** What goes into the form. */
	private Map<String, String> texts(Entry entry) {
		Map<String, String> values = new HashMap<>();
		for (Option option : entry.options()) {
			switch (option.type()) {
				case COUNT -> {
					int value = number(entry, option);
					if (value != 0 || option.endless() == null) {
						values.put(option.name(), String.valueOf(value));
					}
				}
				case FLAG -> {
					if ("on".equals(value(entry, option))) {
						values.put(option.name(), option.name());
					}
				}
				case PICK -> {
					if (value(entry, option) != null) {
						values.put(option.name(), value(entry, option));
					}
				}
				default -> values.put(option.name(), texts.getOrDefault(entry.id() + "/" + option.name(), ""));
			}
		}
		return values;
	}

	private void choose(Entry entry, Option option, String value) {
		screen.memory.choose(entry.id() + "/" + option.name(), value);
	}

	private String value(Entry entry, Option option) {
		String value = screen.memory.chosen(entry.id() + "/" + option.name());
		if (option.type() == Option.Type.PICK) {
			List<String> all = choices(entry, option);
			return all.contains(value) ? value : all.isEmpty() ? null : all.contains("diamond") ? "diamond" : all.contains("wheat") ? "wheat" : all.getFirst();
		}
		return value;
	}

	private int number(Entry entry, Option option) {
		try {
			int value = Integer.parseInt(value(entry, option));
			return value == 0 && option.endless() != null ? 0 : Math.clamp(value, option.min(), option.max());
		} catch (NumberFormatException e) {
			return option.first();
		}
	}

	/** Asked for now and then, because the game works them out anew each time. */
	List<String> choices(Entry entry, Option option) {
		if (Util.getMillis() - choicesRead > 2000) {
			choices.clear();
			choicesRead = Util.getMillis();
		}
		return choices.computeIfAbsent(entry.id() + "/" + option.name(), key -> {
			String before = entry.form().substring(0, Math.max(0, entry.form().indexOf("<" + option.name() + ">"))).replace("[", "").strip();
			Map<String, String> some = new HashMap<>();
			entry.options().stream().filter(o -> o.type() == Option.Type.COUNT).forEach(o -> some.put(o.name(), String.valueOf(o.min())));
			return Commands.choices(Commands.fill(before, some));
		});
	}
}
