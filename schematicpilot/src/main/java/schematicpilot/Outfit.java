package schematicpilot;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.IntConsumer;
import java.util.stream.Collectors;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.EnchantmentEffectComponents;
import net.minecraft.world.item.enchantment.EnchantmentHelper;

/**
 * What the player wore and held before something was changed to get it mended, so that it all goes back where it was. It is kept with
 * the settings, because after a lost connection or a death somebody else has to put it back: the next job, or nobody but the clock.
 */
final class Outfit {
	private static final EquipmentSlot[] ARMOUR = {EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET};
	private static final int ARMOUR_AT = 5;
	private static final int HOTBAR = 36;
	private static final int BAG_SLOTS = 36;
	private static final int OTHER_HAND = 40;
	private static final int EVERY = 20;
	/** Ten minutes in the world without a job. What has not turned up by then is gone. */
	private static final int PATIENCE = 600;
	private static int tries;
	private static int clicks;

	private Outfit() {
	}

	private static Map<String, String> kept(Minecraft mc) {
		return mc.player == null || mc.level == null ? null : Project.current(mc).wore(mc);
	}

	/** Something is not yet back where it was. */
	static boolean owed(Minecraft mc) {
		return kept(mc) != null;
	}

	/** Called before every change. Only the first one counts. chest: what is worn there when nothing is up in the air. */
	static void remember(Minecraft mc, ItemStack chest) {
		if (owed(mc)) {
			return;
		}
		Map<String, String> wore = new LinkedHashMap<>();
		for (EquipmentSlot slot : ARMOUR) {
			wore.put(slot.getName(), name(slot == EquipmentSlot.CHEST ? chest : mc.player.getItemBySlot(slot)));
		}
		wore.put(EquipmentSlot.OFFHAND.getName(), name(mc.player.getOffhandItem()));
		tries = 0;
		Project.current(mc).wore(mc, wore);
	}

	/** What was there, such as "minecraft:bread|", or nothing. */
	static String was(Minecraft mc, EquipmentSlot slot) {
		Map<String, String> wore = kept(mc);
		return wore == null ? "" : wore.getOrDefault(slot.getName(), "");
	}

	/** Its kind and what is on it. How worn it is changes, so that does not count. */
	private static String name(ItemStack stack) {
		if (stack.isEmpty()) {
			return "";
		}
		var enchantments = stack.getEnchantments();
		return BuiltInRegistries.ITEM.getKey(stack.getItem()) + "|" + enchantments.keySet().stream().map(e -> e.getRegisteredName() + enchantments.getLevel(e)).sorted().collect(Collectors.joining(","));
	}

	private static String kind(String name) {
		return name.substring(0, Math.max(0, name.indexOf('|')));
	}

	/** Where in the bag or the other hand this is, or -1. */
	private static int find(LocalPlayer player, String name) {
		int like = -1;
		for (int i = 0; i <= BAG_SLOTS && !name.isEmpty(); i++) {
			int slot = i == BAG_SLOTS ? OTHER_HAND : i;
			String here = name(player.getInventory().getItem(slot));
			if (here.equals(name)) {
				return slot;
			}
			if (like < 0 && !here.isEmpty() && kind(here).equals(kind(name))) {
				like = slot;
			}
		}
		return like;
	}

	/** The chestplate that was worn, wherever it is now, or any other. Or -1. */
	static int plate(Minecraft mc) {
		String was = was(mc, EquipmentSlot.CHEST);
		int slot = kind(was).endsWith("_chestplate") ? find(mc.player, was) : -1;
		for (int i = 0; i <= BAG_SLOTS && slot < 0; i++) {
			int at = i == BAG_SLOTS ? OTHER_HAND : i;
			slot = Bag.id(mc.player.getInventory().getItem(at)).endsWith("_chestplate") ? at : -1;
		}
		return slot;
	}

	static int place(int slot) {
		return slot == OTHER_HAND ? 45 : Inventory.isHotbarSlot(slot) ? HOTBAR + slot : slot;
	}

	static int armourAt(EquipmentSlot slot) {
		return ARMOUR_AT + java.util.Arrays.asList(ARMOUR).indexOf(slot);
	}

	private static void swap(Minecraft mc, int place) {
		clicks++;
		mc.gameMode.handleContainerInput(mc.player.inventoryMenu.containerId, place, OTHER_HAND, ContainerInput.SWAP, mc.player);
	}

	/** Exchanges a slot of the bag, or the other hand, with what is worn. The other hand holds the same as before in the end. */
	static void wear(Minecraft mc, int slot, EquipmentSlot at, IntConsumer changed) {
		if (slot == OTHER_HAND) {
			swap(mc, armourAt(at));
			return;
		}
		swap(mc, place(slot));
		swap(mc, armourAt(at));
		swap(mc, place(slot));
		changed.accept(slot);
	}

	/** What was in the other hand goes back there. Returns false when it is there already, or gone. */
	static boolean handBack(Minecraft mc, IntConsumer changed) {
		String was = was(mc, EquipmentSlot.OFFHAND);
		if (was.isEmpty() || name(mc.player.getOffhandItem()).equals(was)) {
			return false;
		}
		int slot = find(mc.player, was);
		if (slot < 0 || slot == OTHER_HAND) {
			return false;
		}
		swap(mc, place(slot));
		changed.accept(slot);
		return true;
	}

	/** Whether the clicks go to the player's own bag, and there is somebody to wear anything. */
	private static boolean able(LocalPlayer player) {
		return !player.isDeadOrDying() && player.containerMenu == player.inventoryMenu && player.inventoryMenu.getCarried().isEmpty();
	}

	/** Puts back everything at once. Returns false while something is still missing. What the player has put on meanwhile stays. */
	static boolean restore(Minecraft mc, IntConsumer changed) {
		if (!owed(mc)) {
			return true;
		}
		LocalPlayer player = mc.player;
		if (!able(player)) {
			return false;
		}
		boolean all = true;
		for (EquipmentSlot at : ARMOUR) {
			ItemStack now = player.getItemBySlot(at);
			String was = was(mc, at);
			boolean chest = at == EquipmentSlot.CHEST;
			if (name(now).equals(was) || !now.isEmpty() && (!chest || !Wings.elytra(now) && !kind(was).endsWith("elytra")) || EnchantmentHelper.has(now, EnchantmentEffectComponents.PREVENT_ARMOR_CHANGE)) {
				continue;
			}
			int slot = was.isEmpty() ? player.getInventory().getFreeSlot() : find(player, was);
			if (slot < 0) {
				all = false;
				continue;
			}
			wear(mc, slot, at, changed);
		}
		ItemStack hand = player.getOffhandItem();
		if (!name(hand).equals(was(mc, EquipmentSlot.OFFHAND)) && (hand.isEmpty() || Mending.mends(hand) || Wings.elytra(hand) || kind(name(hand)).endsWith("_chestplate")) && !handBack(mc, changed) && !hand.isEmpty()) {
			// There was nothing in it, or what there was has been eaten.
			int free = player.getInventory().getFreeSlot();
			if (free < 0) {
				all = false;
			} else {
				swap(mc, place(free));
				changed.accept(free);
			}
		}
		if (all) {
			forget(mc);
		}
		return all;
	}

	private static void forget(Minecraft mc) {
		tries = 0;
		Project.current(mc).wore(mc, null);
	}

	/** Without a job: after a death, a lost connection or with a bag that was full. */
	static void settle(Minecraft mc) {
		if (mc.player == null || mc.level == null || mc.player.tickCount % EVERY != 0 || mc.player.tickCount < 2 * EVERY || mc.gui.screen() != null || mc.gui.overlay() != null || !owed(mc)
				|| !mc.player.onGround() || !able(mc.player) || mc.player.isCreative() || mc.player.isSpectator()) {
			return;
		}
		int before = clicks;
		if (restore(mc, slot -> { })) {
			if (clicks > before) {
				Pilot.say(mc, "I have put back what you wore and held before I repaired your things.");
			}
		} else if (++tries > PATIENCE) {
			Pilot.debug("gives up on what was worn: " + kept(mc));
			forget(mc);
		}
	}
}
