package pilotmenu;

import java.util.List;
import java.util.function.Supplier;

import net.minecraft.world.item.Item;

/** One thing the bots can do, and so one tile or row of the menu. They are all listed in {@link Entries}. */
record Entry(Side side, Page page, Kind kind, String title, Item icon, String form, String what, List<Option> options, Supplier<Boolean> state) {
	enum Kind {
		/** Sends a bot off to work, so the menu closes. */
		JOB,
		/** The answer is the point, so it is shown in the menu. */
		ASK,
		/** Changes something, and the menu stays open. */
		SET,
		/** Has an on and an off. The form ends in "on|off". */
		SWITCH,
		/** Something to look at in the world, so the menu closes, but no bot starts. */
		LOOK
	}

	String id() {
		return form;
	}

	/** Whether the installed version of the mod knows it. */
	boolean known() {
		return Commands.forms(form).stream().anyMatch(Commands::has);
	}

	Option pick() {
		return options.stream().filter(o -> o.type() == Option.Type.PICK).findFirst().orElse(null);
	}
}
