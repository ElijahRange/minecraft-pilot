package pilotmenu;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;

/** Names and pictures for what the mods call things. */
final class Words {
	private static final Map<String, Item> ITEMS = Map.ofEntries(
			Map.entry("iron", Items.RAW_IRON), Map.entry("gold", Items.RAW_GOLD), Map.entry("copper", Items.RAW_COPPER),
			Map.entry("lapis", Items.LAPIS_LAZULI), Map.entry("netherite", Items.ANCIENT_DEBRIS), Map.entry("carrots", Items.CARROT),
			Map.entry("potatoes", Items.POTATO), Map.entry("beetroots", Items.BEETROOT), Map.entry("water", Items.WATER_BUCKET),
			Map.entry("lava", Items.LAVA_BUCKET), Map.entry("air", Items.GLASS), Map.entry("fire", Items.FLINT_AND_STEEL),
			Map.entry("redstone_wire", Items.REDSTONE), Map.entry("tripwire", Items.STRING));

	/** They only say how to write the command, and there is nothing to click in that. */
	private static final Set<String> USAGE = Set.of("pilot mine", "pilot chunks", "pilot chunks <wide>", "pilot area", "pilot area <x1>", "pilot area <x1> <z1>",
			"pilot area <x1> <z1> <x2>", "pilot farm <width>", "pilot end seed", "builder load", "builder at", "builder at <x>", "builder at <x> <y>", "builder swap",
			"builder swap <from>", "builder rotate", "builder chest", "builder fast", "builder boxes", "builder stock", "builder workshop", "builder water", "builder helper");

	private Words() {
	}

	static boolean usage(Side side, String path) {
		return USAGE.contains(path) || path.matches("(pilot|builder) cheat (?!<)\\w+") && Commands.has(path + " on");
	}

	static String title(String name) {
		String words = name.replace('_', ' ').replaceAll("[<>\\[\\]]", "").strip();
		return words.isEmpty() ? words : words.substring(0, 1).toUpperCase(Locale.ROOT) + words.substring(1);
	}

	static String sentence(String text) {
		String begun = title(text);
		return begun.isEmpty() || begun.endsWith(".") ? begun : begun + ".";
	}

	static String number(long number) {
		return String.format(Locale.ROOT, "%,d", number);
	}

	/** "192, 3 stacks" */
	static String amount(int count) {
		return number(count) + (count >= 64 && count % 64 == 0 ? count == 64 ? " (1 stack)" : " (" + number(count / 64) + " stacks)" : "");
	}

	static Item item(String name) {
		Item known = ITEMS.get(name);
		if (known != null) {
			return known;
		}
		Identifier id = Identifier.tryParse(name);
		if (id == null) {
			return Items.PAPER;
		}
		Item item = BuiltInRegistries.ITEM.getOptional(id).orElse(Items.AIR);
		if (item == Items.AIR) {
			item = BuiltInRegistries.BLOCK.getOptional(id).map(Block::asItem).orElse(Items.AIR);
		}
		return item == Items.AIR ? Items.PAPER : item;
	}

	static ItemStack picture(String name) {
		return item(name).getDefaultInstance();
	}

	/** What the game calls a block or an item, in the language it is set to. */
	static String called(String name) {
		Identifier id = Identifier.tryParse(name);
		if (id != null && BuiltInRegistries.BLOCK.containsKey(id)) {
			return BuiltInRegistries.BLOCK.getValue(id).getName().getString();
		}
		Item item = item(name);
		return item == Items.PAPER ? title(name) : item.getDefaultInstance().getHoverName().getString();
	}

	static String bare(String id) {
		return id.startsWith("minecraft:") ? id.substring(10) : id;
	}

	static String time(long seconds) {
		return seconds < 3600 ? String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
				: String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60);
	}
}
