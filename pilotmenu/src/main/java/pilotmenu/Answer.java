package pilotmenu;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import net.minecraft.util.Util;

/** Asks a mod something and shows what it says. A list of materials becomes a table with pictures. */
final class Answer implements MenuScreen.Dialog {
	/** "  oak_planks: 120, 64, 0  - you need to bring 56 (why)", under a line that says what the numbers are. */
	private static final Pattern MATERIAL = Pattern.compile("^\\s*([a-z0-9_:]+): (\\d+), (\\d+), (\\d+)(?:\\s+- you need to bring (\\d+)(?: \\((.*)\\))?)?$");

	private final MenuScreen screen;
	private final String title;
	private final Side side;
	private final long since = Answers.now();
	private final long asked = Util.getMillis();

	private boolean started;

	Answer(MenuScreen screen, String title, Side side, String command) {
		this.screen = screen;
		this.title = title;
		this.side = side;
		boolean before = Bots.state(side).running();
		screen.run(command);
		// So it was a job, and that only gets going once the menu is closed.
		started = !before && Bots.state(side).running();
	}

	@Override
	public int width() {
		return 400;
	}

	@Override
	public int height() {
		return 280;
	}

	@Override
	public void enter() {
		screen.answered();
	}

	@Override
	public void draw(int x, int y, int w, int h) {
		if (started) {
			started = false;
			screen.mc().execute(screen::onClose);
		}
		Ui ui = screen.ui;
		ui.fill(x, y, 3, 9, side.color);
		ui.bold(ui.fit(title, w - 40), x + 8, y, Look.TEXT);
		List<String> lines = Answers.since(since);
		List<Matcher> materials = new ArrayList<>();
		List<String> rest = new ArrayList<>();
		List<String> after = new ArrayList<>();
		for (String line : lines) {
			Matcher material = MATERIAL.matcher(line);
			// How to type it is of no use to somebody with a button for it.
			String bare = line.strip().replaceAll("Type /[^.]*\\.\\s*", "").strip();
			if (material.matches()) {
				materials.add(material);
			} else if (bare.startsWith("Rough time")) {
				rest.add(bare);
			} else if (!bare.startsWith("Materials (") && !bare.isEmpty() && !(bare.startsWith("Counting") && lines.size() > 1)) {
				(materials.isEmpty() ? rest : after).add(bare);
			}
		}
		int top = y + 16;
		int high = h - 16 - 26;
		ui.slot(x, top, w, high);
		int down = ui.scrollBegin("answer", x + 1, top + 1, w - 2, high - 2);
		int at = top + 6 - down;
		int ix = x + 7;
		int iw = w - 18;
		if (lines.isEmpty()) {
			boolean late = Util.getMillis() - asked > 4000;
			ui.text(late ? "No answer so far." : "Asking" + ".".repeat((int) (Util.getMillis() / 300 % 4)), ix, at, Look.SOFT);
		}
		// First what it is and how long it takes, then the long list, and after that what else there is to say.
		for (int i = 0; i < rest.size(); i++) {
			String line = rest.get(i);
			at += ui.paragraph(line, ix, at, iw, line.startsWith("Rough time") ? Look.GOOD : i == 0 ? Look.TEXT : Look.SOFT, 8) + 4;
		}
		if (!materials.isEmpty()) {
			at += 3;
			int[] columns = {ix + iw - 150, ix + iw - 100, ix + iw - 50, ix + iw};
			String[] heads = {"Needed", "Carried", "Chests", "Missing"};
			for (int i = 0; i < 4; i++) {
				ui.right(heads[i], columns[i], at, Look.FAINT);
			}
			at += 11;
			materials.sort((a, b) -> Boolean.compare(b.group(5) != null, a.group(5) != null));
			for (Matcher material : materials) {
				boolean missing = material.group(5) != null;
				ui.fill(ix - 3, at, iw + 5, 18, missing ? 0x33E5564D : (materials.indexOf(material) & 1) == 0 ? 0x18FFFFFF : 0);
				ui.item(Words.picture(material.group(1)), ix, at + 1, 1);
				ui.text(ui.fit(Words.called(material.group(1)), iw - 195), ix + 21, at + 5, Look.TEXT);
				for (int i = 0; i < 3; i++) {
					ui.right(Words.number(Long.parseLong(material.group(i + 2))), columns[i], at + 5, i == 0 ? Look.TEXT : Look.SOFT);
				}
				ui.right(missing ? Words.number(Long.parseLong(material.group(5))) : "-", columns[3], at + 5, missing ? 0xFFFF9088 : Look.FAINT);
				if (missing && material.group(6) != null) {
					ui.area("why:" + material.group(1), ix, at, iw, 18, material.group(1), Words.sentence(material.group(6)), null, null, null);
				}
				at += 18;
			}
			at += 6;
		}
		for (String line : after) {
			at += ui.paragraph(line, ix, at, iw, Look.SOFT, 8) + 4;
		}
		ui.scrollEnd("answer", at + down - top + 4);
		ui.button("answer:close", x + w - 110, y + h - 20, 110, 20, "Close", Look.BUTTON, true, null, screen::answered);
	}
}
