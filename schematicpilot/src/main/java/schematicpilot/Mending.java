package schematicpilot;

import java.util.Locale;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.resources.ResourceKey;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.block.state.BlockState;

/**
 * What is different for a player with tools that mend: those are never used up, put into a chest or replaced without need, and the
 * right one of two pickaxes goes to work. Without such tools, or switched off, everything here says no and the rest of the mod works as
 * it always did. How things get mended is in Mender.
 */
final class Mending {
	enum Mode {
		AUTO, ON, OFF;

		String id() {
			return name().toLowerCase(Locale.ROOT);
		}

		/** Whatever is not known, such as nothing at all in an older file, leaves it to the bag. */
		static Mode of(String word) {
			return "on".equals(word) ? ON : "off".equals(word) ? OFF : AUTO;
		}
	}

	/** Kept in reserve by a tool with many uses, by one with few, and by whatever is fought with. */
	private static final int RESERVE = 100;
	private static final int LEAST = 10;
	private static final int FIGHTING = 20;
	/** The part of its uses that a tool keeps, as long as that lies between those two. */
	private static final int PART = 20;
	/** Better than any speed, so that the kind of pickaxe counts before the make. */
	private static final float RATHER = 1000;

	private static boolean on;
	/** Somebody has asked for a repair, so it counts whatever the setting says. */
	static boolean asked;

	private Mending() {
	}

	/** Whether it counts right now. */
	static boolean on() {
		return on;
	}

	/** Once a tick, and before every job. */
	static void look(LocalPlayer player, Mode mode) {
		boolean now = asked || decides(player, mode);
		if (now != on) {
			Pilot.debug("mending tools: " + (now ? "on" : "off") + " (" + mode.id() + ")");
		}
		on = now;
	}

	static boolean decides(LocalPlayer player, Mode mode) {
		return mode == Mode.ON || mode == Mode.AUTO && player != null && carries(player);
	}

	/** For the menu: the setting and what comes of it, such as "auto on". */
	static String state(Minecraft mc) {
		Mode mode = Project.current(mc).mending();
		return mode.id() + " " + (decides(mc.player, mode) ? "on" : "off");
	}

	/** Whether there is a tool or an elytra with Mending in the bag, in the other hand or on the back. */
	private static boolean carries(LocalPlayer player) {
		if (counts(player.getOffhandItem()) || counts(player.getItemBySlot(net.minecraft.world.entity.EquipmentSlot.CHEST))) {
			return true;
		}
		for (ItemStack stack : player.getInventory().getNonEquipmentItems()) {
			if (counts(stack)) {
				return true;
			}
		}
		return false;
	}

	private static boolean counts(ItemStack stack) {
		return (tool(stack) || Wings.elytra(stack)) && mends(stack);
	}

	static boolean tool(ItemStack stack) {
		String id = stack.isEmpty() ? "" : Bag.id(stack);
		return id.endsWith("_pickaxe") || id.endsWith("_axe") || id.endsWith("_shovel") || id.endsWith("_hoe") || id.endsWith("_sword");
	}

	static int level(ItemStack stack, ResourceKey<Enchantment> wanted) {
		var enchantments = stack.getEnchantments();
		for (Holder<Enchantment> enchantment : enchantments.keySet()) {
			if (enchantment.is(wanted)) {
				return enchantments.getLevel(enchantment);
			}
		}
		return 0;
	}

	static boolean mends(ItemStack stack) {
		return stack.isDamageableItem() && level(stack, Enchantments.MENDING) > 0;
	}

	/** One of those that are looked after. */
	static boolean spares(ItemStack stack) {
		return on && !stack.isEmpty() && mends(stack);
	}

	/** Uses that such a tool keeps in any case. */
	static int reserve(ItemStack stack) {
		return stack.is(ItemTags.SWORDS) ? FIGHTING : Math.clamp(stack.getMaxDamage() / PART, LEAST, RESERVE);
	}

	/** The same in a fight, where a blow less may cost more than one use. */
	static int fighting() {
		return FIGHTING;
	}

	static int left(ItemStack stack) {
		return stack.getMaxDamage() - stack.getDamageValue();
	}

	/** How much of it is left, from 0 to 1. */
	static double part(ItemStack stack) {
		return stack.isDamageableItem() ? (double) left(stack) / stack.getMaxDamage() : 1;
	}

	/** So many blocks it lasts for by calculation. With Unbreaking only every second, third or fourth one takes a use. */
	static int lasts(ItemStack stack, int uses) {
		return on ? uses * (1 + level(stack, Enchantments.UNBREAKING)) : uses;
	}

	/** Counts as one of its kind for the everyday work. A pickaxe with Silk Touch does not, but there is seldom more than one shovel. */
	static boolean everyday(ItemStack stack, String kind) {
		return !Bag.silkTouch(stack) || !kind.equals("pickaxe") && spares(stack);
	}

	/**
	 * How well a tool suits a block, instead of its bare speed. whole: the block itself is wanted, and not what it breaks into.
	 * Without any other pickaxe the one with Silk Touch still digs, but never while there is another.
	 */
	static float worth(ItemStack stack, BlockState state, float speed, boolean whole) {
		float fast = speed > 1 ? speed + Bag.efficiency(stack) : speed;
		if (Bag.silkTouch(stack) && Bag.id(stack).endsWith("_pickaxe")) {
			return whole ? RATHER + fast : 1 + fast / RATHER;
		}
		return more(state) && level(stack, Enchantments.FORTUNE) > 0 ? RATHER / 2 + fast : fast;
	}

	/** With Fortune more comes out of it. */
	private static boolean more(BlockState state) {
		String id = Terrain.id(state);
		return id.endsWith("_ore") || id.equals("glowstone") || id.equals("sea_lantern") || id.equals("amethyst_cluster") || id.equals("melon");
	}

	/** As the player would call it. */
	static String called(ItemStack stack) {
		return Bag.id(stack).replace('_', ' ');
	}

	static int percent(ItemStack stack) {
		return (int) Math.round(100 * part(stack));
	}
}
