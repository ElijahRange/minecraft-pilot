package pilotmenu;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import net.minecraft.util.Util;

/** What the mods said lately, so that the menu can show it. In the chat it would be hidden behind the menu. */
final class Answers {
	record Line(long number, long at, String text) {
	}

	private static final int KEPT = 400;
	private static final List<Line> LINES = new ArrayList<>();
	private static long count;

	private Answers() {
	}

	/** Everything the game shows in the chat comes by here. */
	static void hear(String text) {
		for (Side side : Side.values()) {
			if (text.startsWith(side.mark)) {
				add(text);
				return;
			}
		}
	}

	static void add(String text) {
		String bare = text;
		for (Side side : Side.values()) {
			bare = bare.startsWith(side.mark) ? bare.substring(side.mark.length()) : bare;
		}
		LINES.add(new Line(++count, Util.getMillis(), bare));
		if (LINES.size() > KEPT) {
			LINES.removeFirst();
		}
	}

	/** For another version of the menu. */
	static void handOver(Map<String, Object> left) {
		left.put("said", LINES.stream().map(Line::text).toList());
		left.put("saidAt", LINES.stream().map(Line::at).toList());
	}

	static void takeOver(Map<String, Object> left) {
		if (left.get("said") instanceof List<?> said && left.get("saidAt") instanceof List<?> at && said.size() == at.size()) {
			LINES.clear();
			for (int i = 0; i < said.size(); i++) {
				LINES.add(new Line(++count, (Long) at.get(i), (String) said.get(i)));
			}
		}
	}

	/** To ask later what has been said since. */
	static long now() {
		return count;
	}

	static List<String> since(long number) {
		return LINES.stream().filter(l -> l.number() > number).map(Line::text).toList();
	}

	static Line last() {
		return LINES.isEmpty() ? null : LINES.getLast();
	}
}