package pilotmenu;

import java.util.List;
import java.util.Map;

/** The switches of a bot, one below the other, each with a line about what it does. */
final class Settings {
	private static final int ROW = 29;
	private final MenuScreen screen;
	private final Ui ui;

	Settings(MenuScreen screen) {
		this.screen = screen;
		this.ui = screen.ui;
	}

	void draw(Page page, int x, int y, int w, int h) {
		List<Entry> all = Entries.on(page);
		List<Entry> usual = all.stream().filter(e -> !e.form().contains(" cheat ")).toList();
		List<Entry> cheats = all.stream().filter(e -> e.form().contains(" cheat ")).toList();
		int down = ui.scrollBegin("page:" + page, x, y - 2, w + 4, h + 4);
		int at = y - down;
		at = rows("How it works", usual, x, at, w);
		if (!cheats.isEmpty()) {
			at += 5;
			int heading = at;
			at = rows("Things no player could do", cheats, x, at, w);
			String every = page.side.command + " cheat all on";
			if (Commands.has(every)) {
				ui.button("all:on", x + w - 104, heading - 1, 50, 13, "All on", Look.BUTTON, true, null, () -> screen.run(every));
				ui.button("all:off", x + w - 52, heading - 1, 50, 13, "All off", Look.BUTTON, true, null, () -> screen.run(page.side.command + " cheat all off"));
			}
		}
		ui.scrollEnd("page:" + page, at + down - y + 4);
	}

	private int rows(String heading, List<Entry> entries, int x, int y, int w) {
		ui.text(heading, x + 2, y + 2, Look.FAINT);
		int at = y + 14;
		for (Entry entry : entries) {
			row(entry, x, at, w - 2);
			at += ROW;
		}
		return at;
	}

	void row(Entry entry, int x, int y, int w) {
		if (entry.kind() == Entry.Kind.JOB) {
			job(entry, x, y, w);
			return;
		}
		if (entry.form().endsWith("auto|on|off")) {
			three(entry, x, y, w);
			return;
		}
		boolean known = entry.known();
		int h = ROW - 3;
		Boolean on = known ? entry.state().get() : null;
		String id = "row:" + entry.id();
		float glow = ui.ease(id, known && (ui.over(id) || ui.over("switch:" + entry.id())));
		ui.round(x, y, w, h, Look.mix(Look.CARD, Look.CARD_OVER, glow));
		ui.fill(x, y + 4, 2, h - 8, Look.alpha(entry.side().color, Boolean.TRUE.equals(on) ? 1 : 0.15f));
		ui.item(entry.icon().getDefaultInstance(), x + 7, y + (h - 16) / 2, 1);
		int room = w - 30 - (on == null && known ? 70 : Ui.SWITCH_WIDTH + 10);
		String what = known ? entry.what() : "The installed " + entry.side().title + " doesn't have this.";
		ui.text(ui.fit(entry.title(), room), x + 28, y + 4, known ? Look.TEXT : Look.FAINT);
		ui.text(ui.fit(what, room), x + 28, y + 15, known ? Look.SOFT : Look.FAINT);
		boolean cut = ui.font.width(what) > room;
		if (!known) {
			ui.area(id, x, y, w, h, entry.title(), cut ? what : null, null, null, null);
			return;
		}
		if (on == null) {
			ui.area(id, x, y, w, h, entry.title(), cut ? what : null, null, null, null);
			onOff(entry, x + w - 68, y + 5, 64, 16);
			return;
		}
		// The whole row works, so nobody has to aim.
		ui.area(id, x, y, w, h, entry.title(), cut ? what : null, () -> flip(entry, on), null, null);
		ui.toggle("switch:" + entry.id(), x + w - Ui.SWITCH_WIDTH - 6, y + 7, on, entry.side().color, entry.title(), null, () -> flip(entry, on));
	}

	/** Something to start that belongs beside the switch above it. */
	private void job(Entry entry, int x, int y, int w) {
		boolean known = entry.known();
		boolean busy = Bots.state(entry.side()).running();
		int h = ROW - 3;
		int wide = 52;
		int room = w - 34 - wide - 6;
		String what = !known ? "The installed " + entry.side().title + " doesn't have this." : busy ? "It is busy. Stop it first." : entry.what();
		ui.round(x, y, w, h, Look.CARD);
		ui.fill(x, y + 4, 2, h - 8, Look.alpha(entry.side().color, 0.15f));
		ui.item(entry.icon().getDefaultInstance(), x + 7, y + (h - 16) / 2, 1);
		ui.text(ui.fit(entry.title(), room), x + 28, y + 4, known ? Look.TEXT : Look.FAINT);
		ui.text(ui.fit(what, room), x + 28, y + 15, known ? Look.SOFT : Look.FAINT);
		ui.area("row:" + entry.id(), x, y, w, h, entry.title(), known ? entry.what() : what, null, null, null);
		ui.button("start:" + entry.id(), x + w - wide - 6, y + 5, wide, 16, "Start", entry.side().color, known && !busy, null, () -> screen.use(entry, Map.of()));
	}

	/** For what the mod can also decide by itself. On automatic the line below says what it has decided. */
	private void three(Entry entry, int x, int y, int w) {
		boolean known = entry.known();
		int h = ROW - 3;
		Boolean on = known ? entry.state().get() : null;
		String state = known ? Bots.mending() : null;
		String set = state == null ? "" : state.split(" ")[0];
		ui.round(x, y, w, h, Look.CARD);
		ui.fill(x, y + 4, 2, h - 8, Look.alpha(entry.side().color, Boolean.TRUE.equals(on) ? 1 : 0.15f));
		ui.item(entry.icon().getDefaultInstance(), x + 7, y + (h - 16) / 2, 1);
		String[] names = {"auto", "on", "off"};
		int each = 34;
		int room = w - 34 - 3 * (each + 2);
		String what = !known ? "The installed " + entry.side().title + " doesn't have this." : !set.equals("auto") ? entry.what()
				: Boolean.TRUE.equals(on) ? "Automatic: on, you carry some" : "Automatic: off, you carry none";
		ui.text(ui.fit(entry.title(), room), x + 28, y + 4, known ? Look.TEXT : Look.FAINT);
		ui.text(ui.fit(what, room), x + 28, y + 15, known ? Look.SOFT : Look.FAINT);
		ui.area("row:" + entry.id(), x, y, w, h, entry.title(), known ? entry.what() : what, null, null, null);
		for (int i = 0; known && i < names.length; i++) {
			String name = names[i];
			ui.button(name + ":" + entry.id(), x + w - 4 - (names.length - i) * (each + 2), y + 5, each, 16, Words.title(name), !name.equals(set) ? Look.BUTTON : name.equals("off") ? Look.PLAIN : entry.side().color, true, null,
					() -> screen.run(entry.form().replace("auto|on|off", name)));
		}
	}

	/** For a switch that doesn't say how it is set: two buttons instead. */
	void onOff(Entry entry, int x, int y, int w, int h) {
		boolean known = entry.known();
		Boolean on = known ? entry.state().get() : null;
		int each = (w - 4) / 2;
		ui.button("on:" + entry.id(), x, y, each, h, "On", Boolean.TRUE.equals(on) ? entry.side().color : Look.BUTTON, known, null, () -> flip(entry, false));
		ui.button("off:" + entry.id(), x + w - each, y, each, h, "Off", Boolean.FALSE.equals(on) ? Look.PLAIN : Look.BUTTON, known, null, () -> flip(entry, true));
	}

	void flip(Entry entry, boolean on) {
		screen.use(new Entry(entry.side(), entry.page(), entry.kind(), entry.title(), entry.icon(), entry.form().replace("on|off", on ? "off" : "on"), entry.what(), entry.options(), entry.state()), Map.of());
	}
}
