package pilotmenu;

import java.util.Arrays;
import java.util.List;

import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;

/** The pages, by tab. Those without a side are about the menu itself. */
enum Page {
	HOME(null, "Home", Items.COMPASS, ""),
	GATHER(Side.PILOT, "Gather", Items.OAK_LOG, "Wood, sand, calcite, obsidian and food"),
	MINE(Side.PILOT, "Mine", Items.DIAMOND_PICKAXE, "Dig down for ore"),
	DIG(Side.PILOT, "Dig out", Items.DIAMOND_SHOVEL, "Clear whole chunks down to bedrock"),
	END(Side.PILOT, "End trip", Items.SHULKER_SHELL, "Collect shulker shells and elytra"),
	PILOT_SETTINGS(Side.PILOT, "Settings", Items.COMPARATOR, "Switches of the pilot"),
	BUILD(Side.BUILDER, "Build", Items.BRICKS, "Everything a build needs, in order"),
	SCHEMATICS(Side.BUILDER, "Schematics", Items.FILLED_MAP, "Choose what to build"),
	PLACE(Side.BUILDER, "Place", Items.RECOVERY_COMPASS, "Where it goes"),
	CHESTS(Side.BUILDER, "Chests", Items.CHEST, "Where the builder finds its materials"),
	SWAPS(Side.BUILDER, "Swap blocks", Items.CHERRY_PLANKS, "Use other blocks than the schematic"),
	BUILDER_SETTINGS(Side.BUILDER, "Settings", Items.COMPARATOR, "Switches of the builder"),
	OTHER(null, "Commands", Items.COMMAND_BLOCK, "Everything the other pages don't have"),
	MENU(null, "This menu", Items.PAINTING, "Display on the screen, keys and versions");

	final Side side;
	final String title;
	final Item icon;
	final String what;

	Page(Side side, String title, Item icon, String what) {
		this.side = side;
		this.title = title;
		this.icon = icon;
		this.what = what;
	}

	boolean more() {
		return this == OTHER || this == MENU;
	}

	/** The pages that share a tab with this one. */
	List<Page> together() {
		return this == HOME ? List.of(HOME) : Arrays.stream(values()).filter(p -> p != HOME && p.side == side && p.more() == more()).toList();
	}
}
