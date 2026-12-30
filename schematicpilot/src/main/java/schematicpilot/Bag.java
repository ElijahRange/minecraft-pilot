package schematicpilot;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemAttributeModifiers;
import net.minecraft.world.level.block.state.BlockState;

/** Finds items in the player's inventory and puts them in hand. */
final class Bag {
	private static final int MAIN_SLOTS = 36;
	private static final int MIN_DURABILITY = 5;
	private static final int TOSS_AT_ONCE = 4;
	private static final int ANSWER = 5;
	/** Ticks until something can be hurt again. */
	private static final double HURT_AGAIN = 10;
	private static final double ARMED = 3;
	private static final Set<String> JUNK = Set.of("stone", "gravel", "calcite", "flint", "deepslate", "sandstone", "rotten_flesh", "stick", "leaf_litter", "wheat_seeds");
	private static final Set<String> VALUABLE = Set.of("coal", "diamond", "emerald", "redstone", "lapis_lazuli", "quartz", "gold_nugget",
			"amethyst_shard", "ancient_debris");
	private static final Set<String> SCAFFOLD = Set.of("dirt", "cobblestone", "cobbled_deepslate", "netherrack", "andesite",
			"diorite", "granite", "tuff");
	private static final Set<String> BAD_FOOD = Set.of("rotten_flesh", "spider_eye", "poisonous_potato", "pufferfish",
			"chorus_fruit", "suspicious_stew", "golden_apple", "enchanted_golden_apple", "chicken");

	/** How many tools of a kind stay in a full bag. Of anything else that wears out, none. */
	private static final java.util.Map<String, Integer> TOOLS = java.util.Map.of("pickaxe", 3, "axe", 1, "shovel", 1, "sword", 1, "hoe", 1, "shears", 1, "steel", 1);
	private static final int MEALS = 64;
	/** Stacks of the same rock that are enough to go on with. */
	private static final int PLENTY = 4;
	/** With a full bag, a stack of climbing blocks as small as this is not worth its slot once there are enough others. */
	private static final int SCRAP = 32;
	/** Fewer than this are not worth a slot in a full bag. Four kinds of rock took four slots that way, with 26 blocks in all. */
	private static final int REST = 16;

	/** Climbing blocks that are not thrown out to make room. */
	int keepScaffold = 64;
	/** What it has only picked up by the way, far from home. */
	private Predicate<ItemStack> litter = s -> false;

	/** From now on blocks of a kind it doesn't carry yet are of no use, except for these. */
	void travels(Predicate<ItemStack> wanted) {
		java.util.Set<net.minecraft.world.item.Item> own = new java.util.HashSet<>(counts().keySet());
		litter = s -> s.getItem() instanceof net.minecraft.world.item.BlockItem && !own.contains(s.getItem()) && !BoxTask.box(s) && !food(s) && !wanted.test(s);
	}

	void home() {
		litter = s -> false;
	}

	/** While it stocks up, nothing the build has use for is thrown out for something else. */
	boolean hoards;

	private final Minecraft mc;
	private final LocalPlayer player;
	/** How many of an item the build still has use for, so that they are not thrown out. */
	java.util.function.ToIntFunction<net.minecraft.world.item.Item> reserve = item -> 0;
	/** Blocks that give something else when dug with silk touch, and blocks that are only wanted as they are. */
	Predicate<BlockState> bare = state -> false;
	Predicate<BlockState> silky = state -> false;
	/** Blocks that are only had with shears, and blocks that give more with a lot of Fortune. */
	Predicate<BlockState> sheared = state -> false;
	Predicate<BlockState> lucky = state -> false;

	/** When each hotbar slot was last in use. */
	private final int[] used = new int[Inventory.getSelectionSize()];
	private int unsettled;
	/** What was put into a slot a moment ago, until when that counts, and how many of it were last seen there. */
	private final net.minecraft.world.item.Item[] put = new net.minecraft.world.item.Item[MAIN_SLOTS];
	private final int[] putUntil = new int[MAIN_SLOTS];
	private final int[] seen = new int[MAIN_SLOTS];
	/** How many of it there still are. The number shown goes up again with every bit of older news, and what is placed beyond the last one can be anything. */
	private final int[] left = new int[MAIN_SLOTS];
	private int shuffles;
	private int swapped = -1;
	/** Longer than any news from before can be on its way. */
	private static final int OLD_NEWS = 60;
	/** The most that is placed out of one slot in a tick. */
	private static final int HANDFUL = 8;

	Bag(Minecraft mc, LocalPlayer player) {
		this.mc = mc;
		this.player = player;
	}

	static String id(ItemStack stack) {
		return BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath();
	}

	/** Named, enchanted or filled things are the player's own: never built in, used up or thrown out. */
	static boolean personal(ItemStack stack) {
		return stack.has(DataComponents.CUSTOM_NAME) || stack.isEnchanted() || contents(stack).findAny().isPresent();
	}

	static boolean junk(ItemStack stack) {
		return JUNK.contains(id(stack)) || id(stack).endsWith("_sapling");
	}

	/** What is inside a shulker box or bundle. */
	static java.util.stream.Stream<ItemStack> contents(ItemStack stack) {
		var box = stack.get(DataComponents.CONTAINER);
		var bundle = stack.get(DataComponents.BUNDLE_CONTENTS);
		return box != null ? box.nonEmptyItemCopyStream() : bundle != null ? bundle.itemCopies() : java.util.stream.Stream.empty();
	}

	/** May go into a recipe. Worn tools may not either, the same as in the game's own recipe book. */
	static boolean material(ItemStack stack) {
		return !personal(stack) && !stack.isDamaged();
	}

	/** With fewer uses left the way to the chest costs more than the tool still saves, and it would be fetched again and again. */
	private static final int WORTH_FETCHING = 40;

	/** To be taken out of a chest: also an enchanted one, which digs several times as fast, but none that is meant for something better than rock. */
	static boolean sparePickaxe(ItemStack stack) {
		return usablePickaxe(stack) && uses(stack) >= WORTH_FETCHING && !stack.has(DataComponents.CUSTOM_NAME) && !silkTouch(stack)
				&& stack.getEnchantments().keySet().stream().noneMatch(e -> e.is(net.minecraft.world.item.enchantment.Enchantments.FORTUNE));
	}

	/** The same for shovels. */
	static boolean spareShovel(ItemStack stack) {
		return id(stack).endsWith("_shovel") && uses(stack) >= WORTH_FETCHING && !stack.has(DataComponents.CUSTOM_NAME) && !silkTouch(stack);
	}

	/** The same for axes, which take the bark off logs. */
	static boolean spareAxe(ItemStack stack) {
		return strips(stack) && uses(stack) >= WORTH_FETCHING && !silkTouch(stack);
	}

	/** An axe to strip logs with. One with a name is the player's own, and a hall takes thousands of uses. */
	static boolean strips(ItemStack stack) {
		return id(stack).endsWith("_axe") && uses(stack) > 0 && !stack.has(DataComponents.CUSTOM_NAME);
	}

	/** So many logs can be stripped with what is there. */
	int strips() {
		return player.getInventory().getNonEquipmentItems().stream().filter(s -> !s.isEmpty() && strips(s)).mapToInt(s -> Mending.lasts(s, uses(s))).sum();
	}

	/** A good one that has only the uses left that it is not to go below. */
	static boolean spentPickaxe(ItemStack stack) {
		return !Mending.spares(stack) && id(stack).endsWith("_pickaxe") && uses(stack) <= 0 && !stack.has(DataComponents.CUSTOM_NAME);
	}

	/** One more use will not break it. */
	static boolean sound(ItemStack stack) {
		return Mending.spares(stack) ? uses(stack) > 0 : !stack.isDamageableItem() || stack.getMaxDamage() - stack.getDamageValue() > 1;
	}

	static boolean silkTouch(ItemStack stack) {
		return stack.getEnchantments().keySet().stream().anyMatch(e -> e.is(net.minecraft.world.item.enchantment.Enchantments.SILK_TOUCH));
	}

	/** Tools do their work whatever they are called, but anything else that is personal is left where it is. */
	private boolean offLimits(ItemStack stack) {
		return !stack.isDamageableItem() && personal(stack) && !lent.test(stack);
	}

	/** Something of the player's own that is put down for a moment and taken along again. */
	Predicate<ItemStack> lent = stack -> false;

	/** What can be used as material out of the shulker boxes in the bag. */
	java.util.Map<net.minecraft.world.item.Item, Integer> packed() {
		java.util.Map<net.minecraft.world.item.Item, Integer> packed = new java.util.HashMap<>();
		for (ItemStack box : player.getInventory().getNonEquipmentItems()) {
			if (BoxTask.box(box)) {
				contents(box).filter(Bag::material).forEach(s -> packed.merge(s.getItem(), s.getCount(), Integer::sum));
			}
		}
		return packed;
	}

	/** Something to fill a gap with. Dirt first, because the build may need every other block. */
	Predicate<ItemStack> filler() {
		Predicate<ItemStack> dirt = s -> s.is(Items.DIRT);
		return count(dirt) > 0 ? dirt : Bag::scaffold;
	}

	static boolean scaffold(ItemStack stack) {
		return SCAFFOLD.contains(id(stack));
	}

	static boolean scaffold(String id) {
		return SCAFFOLD.contains(id);
	}

	static boolean weapon(ItemStack stack) {
		return id(stack).endsWith("_sword") || id(stack).endsWith("_axe");
	}

	boolean hasWeapon() {
		return count(Bag::weapon) > 0;
	}

	/** The slot with the best thing to hit with, going by damage over time, or -1 for bare hands. */
	private int bestWeapon() {
		return bestWeapon(s -> true);
	}

	private int bestWeapon(Predicate<ItemStack> wanted) {
		int best = -1;
		double most = 1.0 / HURT_AGAIN;
		for (int i = 0; i < MAIN_SLOTS; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			// The server ignores an ordinary hit with a spear.
			if (stack.isEmpty() || !wanted.test(stack) || stack.has(DataComponents.PIERCING_WEAPON) || stack.isDamageableItem() && Mending.left(stack) <= (Mending.spares(stack) ? Mending.fighting() : MIN_DURABILITY)) {
				continue;
			}
			double strength = damage(stack) / Math.max(HURT_AGAIN, 20 / modified(stack, Attributes.ATTACK_SPEED, Attributes.DEFAULT_ATTACK_SPEED));
			if (strength > most + (i == player.getInventory().getSelectedSlot() ? -1.0e-6 : 1.0e-6)) {
				best = i;
				most = strength;
			}
		}
		return best;
	}

	private static double modified(ItemStack stack, Holder<Attribute> attribute, double base) {
		return stack.getOrDefault(DataComponents.ATTRIBUTE_MODIFIERS, ItemAttributeModifiers.EMPTY).compute(attribute, base, EquipmentSlot.MAINHAND);
	}

	private static double damage(ItemStack stack) {
		var enchantments = stack.getEnchantments();
		int sharp = enchantments.keySet().stream().filter(e -> e.is(net.minecraft.world.item.enchantment.Enchantments.SHARPNESS)).mapToInt(enchantments::getLevel).max().orElse(0);
		return modified(stack, Attributes.ATTACK_DAMAGE, 1) + (sharp > 0 ? 0.5 * sharp + 0.5 : 0);
	}

	/** What one hit with the best weapon takes off. */
	double damage() {
		int best = bestWeapon();
		return best < 0 ? 1 : damage(player.getInventory().getItem(best));
	}

	/** Has something to fight with that is worth the name. */
	boolean armed() {
		return damage() >= ARMED;
	}

	/** Puts the best weapon in hand. Returns true when it is there. */
	boolean wield() {
		return wield(false);
	}

	/** careful: with something that hits only what it is aimed at, if there is an axe. */
	boolean wield(boolean careful) {
		return wield(careful, Mending.on());
	}

	/** strict: if need be with bare hands, but not with a sword. */
	boolean wield(boolean careful, boolean strict) {
		int best = careful ? bestWeapon(s -> id(s).endsWith("_axe")) : -1;
		if (best < 0 && careful && strict) {
			// Anything but a sword, which hits whoever stands beside.
			// And nothing that a fight wears out faster than the experience from it mends.
			best = bestWeapon(s -> !s.is(ItemTags.SWORDS) && !(Mending.spares(s) && Mending.level(s, net.minecraft.world.item.enchantment.Enchantments.UNBREAKING) < 2));
			best = best < 0 ? bareSlot() : best;
		}
		if (best < 0) {
			best = bestWeapon();
		}
		if (best < 0 && Mending.spares(player.getInventory().getSelectedItem())) {
			// The last of what is fought with is spared as well.
			best = bareSlot();
		}
		if (best < 0 || best == player.getInventory().getSelectedSlot()) {
			return true;
		}
		select(best);
		return false;
	}

	/** Drops worth walking to. */
	static boolean valuable(ItemStack stack) {
		String id = id(stack);
		return id.startsWith("raw_") || VALUABLE.contains(id);
	}

	private static boolean usablePickaxe(ItemStack stack) {
		return id(stack).endsWith("_pickaxe") && uses(stack) > 0;
	}

	/** Uses before it is put away. Plain wooden and stone ones may break, or dozens of worn ones would fill the bag. */
	static int uses(ItemStack stack) {
		boolean simple = !personal(stack) && (id(stack).startsWith("stone_") || id(stack).startsWith("wooden_"));
		return stack.getMaxDamage() - stack.getDamageValue() - (simple ? 0 : Mending.spares(stack) ? Mending.reserve(stack) : MIN_DURABILITY);
	}

	/** Whether there is a tool of this kind left that it may still use. */
	boolean equipped(String kind) {
		return player.getInventory().getNonEquipmentItems().stream().anyMatch(s -> !s.isEmpty() && Rules.isTool(s, kind) && Mending.everyday(s, kind) && uses(s) > 0);
	}

	/** The same as a number, for all of them together. */
	int usesOf(String kind) {
		return player.getInventory().getNonEquipmentItems().stream().filter(s -> !s.isEmpty() && Rules.isTool(s, kind) && Mending.everyday(s, kind)).mapToInt(s -> Mending.lasts(s, Math.max(0, uses(s)))).sum();
	}

	/** Blocks that all pickaxes together can still dig. */
	int pickaxeUses() {
		int uses = 0;
		for (int i = 0; i < MAIN_SLOTS; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			uses += !stack.isEmpty() && usablePickaxe(stack) && !silkTouch(stack) ? Mending.lasts(stack, uses(stack)) : 0;
		}
		return uses;
	}

	/** 0 for wood and gold, 1 for stone, 2 for iron and better, -1 for no usable pickaxe. Only ones without silk touch count. */
	int pickaxeLevel() {
		int best = -1;
		for (int i = 0; i < MAIN_SLOTS; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			if (!stack.isEmpty() && usablePickaxe(stack) && !silkTouch(stack)) {
				best = Math.max(best, pickaxeLevel(id(stack)));
			}
		}
		return best;
	}

	static int pickaxeLevel(String id) {
		return switch (id) {
			case "wooden_pickaxe", "golden_pickaxe" -> 0;
			case "stone_pickaxe", "copper_pickaxe" -> 1;
			default -> 2;
		};
	}

	static boolean cuts(ItemStack stack) {
		return id(stack).equals("shears") && uses(stack) > 0;
	}

	private static boolean fortunate(ItemStack stack) {
		return stack.getEnchantments().entrySet().stream().anyMatch(e -> e.getKey().is(net.minecraft.world.item.enchantment.Enchantments.FORTUNE) && e.getIntValue() >= 3);
	}

	/** Has a tool of this kind with silk touch, or of any kind when it is empty. */
	boolean hasSilk(String kind) {
		return count(s -> silkTouch(s) && s.isDamageableItem() && (Mending.spares(s) ? uses(s) > 0 : s.getMaxDamage() - s.getDamageValue() > MIN_DURABILITY) && id(s).endsWith(kind)) > 0;
	}

	/** How many more of an item there is room for. */
	int room(net.minecraft.world.item.Item item) {
		int room = 0;
		for (int i = 0; i < MAIN_SLOTS; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			room += stack.isEmpty() ? item.getDefaultMaxStackSize()
					: stack.is(item) && stack.getComponentsPatch().isEmpty() ? stack.getMaxStackSize() - stack.getCount() : 0;
		}
		return room;
	}

	/** What can be used as material. */
	java.util.Map<net.minecraft.world.item.Item, Integer> counts() {
		java.util.Map<net.minecraft.world.item.Item, Integer> counts = new java.util.HashMap<>();
		for (int i = 0; i < MAIN_SLOTS; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			if (!stack.isEmpty() && material(stack)) {
				counts.merge(stack.getItem(), stack.getCount(), Integer::sum);
			}
		}
		return counts;
	}

	/**
	 * When no slot is free, throws out a few stacks of common stone and dirt, keeping some for climbing and anything
	 * that is not spare. Returns true while it is busy.
	 */
	boolean tossJunk(float yaw, Predicate<ItemStack> spare) {
		return full() && toss(yaw, spare);
	}

	/** The same while there is still room. */
	boolean toss(float yaw, Predicate<ItemStack> spare) {
		if (player.containerMenu != player.inventoryMenu) {
			return false;
		}
		int kept = 0;
		boolean tight = full();
		List<Integer> junk = new ArrayList<>();
		java.util.Map<net.minecraft.world.item.Item, Integer> reserved = new java.util.HashMap<>();
		// The big stacks first. A few pieces each of granite, diorite and andesite take a slot each.
		for (int i : java.util.stream.IntStream.range(0, MAIN_SLOTS).boxed().sorted(java.util.Comparator.comparingInt(i -> -player.getInventory().getItem(i).getCount())).toList()) {
			ItemStack stack = player.getInventory().getItem(i);
			if (stack.isEmpty() || personal(stack)) {
				continue;
			}
			int keep = reserved.computeIfAbsent(stack.getItem(), reserve::applyAsInt);
			if (keep > 0) {
				reserved.put(stack.getItem(), keep - stack.getCount());
				continue;
			}
			if (scaffold(stack) && kept < keepScaffold && (!tight || kept == 0 || stack.getCount() > SCRAP || kept < keepScaffold / 2 && stack.getCount() >= REST)) {
				kept += stack.getCount();
			} else if (stack.isEmpty() || !spare.test(stack)) {
				continue;
			} else if (scaffold(stack) || junk(stack) || litter.test(stack)) {
				junk.add(i);
			}
		}
		if (junk.isEmpty()) {
			return false;
		}
		if (Controls.turn(player, yaw, -25f)) {
			for (int i : junk.subList(0, Math.min(TOSS_AT_ONCE, junk.size()))) {
				int slot = Inventory.isHotbarSlot(i) ? MAIN_SLOTS + i : i;
				put[i] = null;
				mc.gameMode.handleContainerInput(player.inventoryMenu.containerId, slot, 1, ContainerInput.THROW, player);
			}
		}
		return true;
	}

	/** Throws out some of the rock there is most of, even when the build has use for it. For when nothing else makes room. Returns true while it is busy. */
	boolean tossPlenty(float yaw, Predicate<ItemStack> spare) {
		if (!full() || player.containerMenu != player.inventoryMenu) {
			return false;
		}
		java.util.Map<net.minecraft.world.item.Item, List<Integer>> rock = new java.util.HashMap<>();
		for (int i = 0; i < MAIN_SLOTS; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			if (!stack.isEmpty() && !personal(stack) && (scaffold(stack) || junk(stack)) && spare.test(stack) && !(hoards && reserve.applyAsInt(stack.getItem()) > 0)) {
				rock.computeIfAbsent(stack.getItem(), item -> new ArrayList<>()).add(i);
			}
		}
		List<Integer> most = rock.values().stream().max(java.util.Comparator.comparingInt(List::size)).orElse(List.of());
		if (most.size() <= PLENTY) {
			return false;
		}
		if (Controls.turn(player, yaw, -25f)) {
			for (int i : most.subList(PLENTY, Math.min(PLENTY + TOSS_AT_ONCE, most.size()))) {
				put[i] = null;
				mc.gameMode.handleContainerInput(player.inventoryMenu.containerId, Inventory.isHotbarSlot(i) ? MAIN_SLOTS + i : i, 1, ContainerInput.THROW, player);
			}
		}
		return true;
	}

	/** Slots with tools, food and climbing blocks beyond what the work takes. What has a name, an enchantment or something in it stays. */
	/** Something to fly with, which stays whatever happens. */
	static boolean elytra(ItemStack stack) {
		return Wings.elytra(stack);
	}

	Set<Integer> surplus(Predicate<ItemStack> wanted) {
		java.util.Map<String, Integer> kept = new java.util.HashMap<>();
		Set<Integer> surplus = new java.util.TreeSet<>();
		int blocks = 0;
		int meals = 0;
		for (int i : java.util.stream.IntStream.range(0, MAIN_SLOTS).boxed().sorted(java.util.Comparator.comparingInt(i -> -worth(player.getInventory().getItem(i)))).toList()) {
			ItemStack stack = player.getInventory().getItem(i);
			if (stack.isEmpty() || elytra(stack) || Wings.elytra(player.getItemBySlot(EquipmentSlot.CHEST)) && id(stack).endsWith("_chestplate")) {
				continue;
			}
			if (stack.isDamageableItem()) {
				String kind = id(stack).substring(id(stack).lastIndexOf('_') + 1);
				// One with silk touch is no use for cobblestone, so it does not count.
				boolean good = uses(stack) > 0 && !(kind.equals("pickaxe") && silkTouch(stack));
				if (!(good && kept.merge(kind, 1, Integer::sum) <= TOOLS.getOrDefault(kind, 0)) && !personal(stack)) {
					surplus.add(i);
				}
			} else if (personal(stack) || wanted.test(stack)) {
				continue;
			} else if (food(stack)) {
				if (meals >= MEALS) {
					surplus.add(i);
				}
				meals += stack.getCount();
			} else if (scaffold(stack)) {
				if (blocks >= keepScaffold) {
					surplus.add(i);
				}
				blocks += stack.getCount();
			}
		}
		return surplus;
	}

	/** The best first, among things of the same kind. */
	private static int worth(ItemStack stack) {
		var food = stack.get(DataComponents.FOOD);
		return stack.isEmpty() ? 0 : stack.isDamageableItem() ? (personal(stack) ? 100000 : 0) + uses(stack) : (food == null ? 1 : food.nutrition()) * stack.getCount();
	}

	/** Slots with pickaxes, shovels and axes that are used up, without the one that lends the others its enchantment. */
	Set<Integer> usedUp() {
		int lender = quickest();
		Set<Integer> spent = new java.util.TreeSet<>();
		for (int i = 0; i < MAIN_SLOTS; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			if (stack.isDamageableItem() && (Rules.isTool(stack, "pickaxe") || Rules.isTool(stack, "shovel") || Rules.isTool(stack, "axe")) && uses(stack) <= 0 && !stack.has(DataComponents.CUSTOM_NAME) && !Mending.spares(stack) && i != lender) {
				spent.add(i);
			}
		}
		return spent;
	}

	/** The slot with the stack of dirt or rock that is the least loss: of what the build has no use for, or else dirt or cobblestone, or else any. Or -1. */
	int ballast() {
		int best = -1;
		int least = Integer.MAX_VALUE;
		for (int i = 0; i < MAIN_SLOTS; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			if (stack.isEmpty() || !material(stack) || !junk(stack) && !scaffold(stack)) {
				continue;
			}
			boolean common = id(stack).equals("dirt") || id(stack).equals("cobblestone");
			int loss = stack.getCount() + (reserve.applyAsInt(stack.getItem()) == 0 ? 0 : common ? 100 : 200);
			if (loss < least) {
				best = i;
				least = loss;
			}
		}
		return best;
	}

	/** What is in the bag, slot by slot, for the log. */
	String slots() {
		StringBuilder all = new StringBuilder();
		for (int i = 0; i < MAIN_SLOTS; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			if (!stack.isEmpty() && !personal(stack)) {
				all.append(' ').append(stack.getCount()).append(' ').append(id(stack)).append(reserve.applyAsInt(stack.getItem()) > 0 ? "*" : "");
			}
		}
		return ownSlots() + " of its own," + all;
	}

	/** Slots taken up by things that are left alone. */
	int ownSlots() {
		int own = 0;
		for (int i = 0; i < MAIN_SLOTS; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			own += !stack.isEmpty() && personal(stack) ? 1 : 0;
		}
		return own;
	}

	/** Throws out one stack the build has no use for, whatever it is, but nothing of the player's own. For when something better needs the slot. */
	boolean tossOne(float yaw) {
		for (int i = 0; i < MAIN_SLOTS; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			if (stack.isEmpty() || personal(stack) || !material(stack) || stack.isDamageableItem() || food(stack) || reserve.applyAsInt(stack.getItem()) > 0) {
				continue;
			}
			if (Controls.turn(player, yaw, -25f)) {
				put[i] = null;
				mc.gameMode.handleContainerInput(player.inventoryMenu.containerId, Inventory.isHotbarSlot(i) ? MAIN_SLOTS + i : i, 1, ContainerInput.THROW, player);
			}
			return true;
		}
		return false;
	}

	/** Digging speed with the best tool there is, compared with what is in hand now. */
	float gain(BlockState state) {
		int best = bestTool(state);
		return best < 0 ? 1f : Math.max(1f, speed(player.getInventory().getItem(best), state) / Math.max(1f, speed(player.getInventory().getSelectedItem(), state)));
	}

	static boolean food(ItemStack stack) {
		return stack.has(DataComponents.FOOD) && !BAD_FOOD.contains(id(stack));
	}

	/** Better than starving, but it can upset the stomach. */
	static boolean lastResort(ItemStack stack) {
		return id(stack).equals("rotten_flesh") || id(stack).equals("chicken");
	}

	/** How much there is to eat, with what the player keeps in the other hand. It starved with a stack of bread in there. */
	int meals(Predicate<ItemStack> wanted) {
		return count(wanted) + (inOtherHand(wanted) && harmless() >= 0 ? player.getOffhandItem().getCount() : 0);
	}

	private boolean inOtherHand(Predicate<ItemStack> wanted) {
		ItemStack other = player.getOffhandItem();
		return !other.isEmpty() && !offLimits(other) && wanted.test(other);
	}

	/** A slot with nothing in it or with something that does nothing when it is used, so that the other hand gets its turn. Or -1. */
	private int harmless() {
		Inventory inventory = player.getInventory();
		if (idle(inventory.getSelectedItem())) {
			return inventory.getSelectedSlot();
		}
		for (int i = 0; i < MAIN_SLOTS; i++) {
			if (idle(inventory.getItem(i))) {
				return i;
			}
		}
		return -1;
	}

	private static boolean idle(ItemStack stack) {
		return stack.isEmpty() || id(stack).endsWith("_pickaxe") || id(stack).endsWith("_sword");
	}

	/** Gets ready to eat, from the bag first and then from the other hand. Returns true when a click with either hand eats. */
	boolean equipMeal(Predicate<ItemStack> wanted) {
		if (count(wanted) > 0 || !inOtherHand(wanted)) {
			return equip(wanted);
		}
		int slot = harmless();
		if (slot < 0 || !sure()) {
			return false;
		}
		if (slot != player.getInventory().getSelectedSlot()) {
			select(slot);
			return false;
		}
		return true;
	}

	/** How many of these there are beyond what is kept for the build. */
	int extra(net.minecraft.world.item.Item item) {
		return Math.max(0, count(s -> s.is(item)) - reserve.applyAsInt(item));
	}

	int extra(Predicate<ItemStack> wanted) {
		return counts().keySet().stream().filter(i -> wanted.test(new ItemStack(i))).mapToInt(this::extra).sum();
	}

	int count(Predicate<ItemStack> wanted) {
		int total = 0;
		for (int i = 0; i < MAIN_SLOTS; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			if (!stack.isEmpty() && !offLimits(stack) && wanted.test(stack)) {
				total += stack.getCount();
			}
		}
		return total;
	}

	boolean full() {
		return player.getInventory().getFreeSlot() < 0;
	}

	/** How many ticks the server's answer to a click takes, with some to spare. */
	int answer() {
		var info = player.connection.getPlayerInfo(player.getUUID());
		return ANSWER + Math.clamp(info == null ? 0 : info.getLatency() / 50, 0, 40);
	}

	/**
	 * Whether the bag can be taken at its word. When an item goes into a slot that was in use a moment ago, the server's
	 * older news about that slot still comes in and shows what was there before. Placing then puts down the wrong block.
	 */
	boolean settled() {
		return player.tickCount >= unsettled;
	}

	/**
	 * Whether every slot shows what was last put there. The server works off everything in the order in which it was sent, so
	 * what was swapped into the hand can be used right away. Only its older news about that slot must not be believed: for a
	 * moment it shows what was there before, and what is placed then is something else for the server than it is here.
	 */
	boolean sure() {
		boolean sure = true;
		for (int i = 0; i < MAIN_SLOTS; i++) {
			// In one that should be empty something may have been picked up. That is not taken for real yet, but nothing waits for it.
			sure &= sure(i) || put[i] == net.minecraft.world.item.Items.AIR;
		}
		return sure;
	}

	private boolean sure(int slot) {
		if (shuffles != Slots.clicks || player.containerMenu != player.inventoryMenu) {
			shuffles = Slots.clicks;
			java.util.Arrays.fill(put, null);
		}
		if (put[slot] == null) {
			return true;
		}
		ItemStack stack = player.getInventory().getItem(slot);
		if (stack.getItem() == put[slot]) {
			seen[slot] = stack.getCount();
		} else if (player.tickCount > putUntil[slot]) {
			// It really is something else by now.
			put[slot] = null;
			return true;
		} else if (stack.isEmpty() && seen[slot] <= HANDFUL) {
			// Used up. Older news can still make it look as if there were some left.
			expect(slot, 0);
			return true;
		} else {
			return false;
		}
		if (player.tickCount > putUntil[slot]) {
			put[slot] = null;
		}
		return true;
	}

	private void expect(int slot, int count) {
		ItemStack stack = player.getInventory().getItem(slot);
		put[slot] = stack.getItem();
		putUntil[slot] = player.tickCount + OLD_NEWS;
		seen[slot] = stack.getCount();
		left[slot] = count;
	}

	private int left(int slot) {
		return put[slot] == null ? player.getInventory().getItem(slot).getCount() : left[slot];
	}

	/** Something else than this class has changed what is in this slot. */
	void changed(int slot) {
		put[slot] = null;
		Slots.movedAt = player.tickCount;
	}

	/** One of what is in hand has just been placed. */
	void spent() {
		int slot = player.getInventory().getSelectedSlot();
		ItemStack now = player.getInventory().getItem(slot);
		if (put[slot] != null && !now.isEmpty() && now.getItem() != put[slot]) {
			// Such as the empty bucket after one of powder snow.
			expect(slot, now.getCount());
			return;
		}
		if (put[slot] == null || put[slot] == net.minecraft.world.item.Items.AIR) {
			return;
		}
		putUntil[slot] = player.tickCount + OLD_NEWS;
		if (--left[slot] <= 0) {
			put[slot] = net.minecraft.world.item.Items.AIR;
		}
	}

	/** This is in hand, and there is at least one left. */
	boolean holds(net.minecraft.world.item.Item item) {
		return ready(player.getInventory().getSelectedSlot(), item);
	}

	/** Puts it in hand, and returns whether it can be used in this very tick. */
	boolean hold(net.minecraft.world.item.Item item) {
		Inventory inventory = player.getInventory();
		int held = inventory.getSelectedSlot();
		if (ready(held, item)) {
			used[held] = player.tickCount;
			// Once the last one is placed, older news can bring some back that are not there any more.
			expect(held, left(held));
			return true;
		}
		for (int i = 0; i < MAIN_SLOTS; i++) {
			if (!ready(i, item)) {
				continue;
			}
			if (!Inventory.isHotbarSlot(i) && busy()) {
				return false;
			}
			select(i);
			if (!ready(inventory.getSelectedSlot(), item)) {
				return false;
			}
			expect(inventory.getSelectedSlot(), left(inventory.getSelectedSlot()));
			return true;
		}
		return false;
	}

	/** Puts something in hand that does no harm when the block it is meant for is not there after all: a tool, or nothing. Null when there is neither. */
	Boolean blunt(Predicate<ItemStack> harmless) {
		Inventory inventory = player.getInventory();
		for (int i = -1; i < MAIN_SLOTS; i++) {
			int slot = i < 0 ? inventory.getSelectedSlot() : i;
			ItemStack stack = inventory.getItem(slot);
			boolean tool = (id(stack).endsWith("_pickaxe") || id(stack).endsWith("_sword")) && harmless.test(stack);
			if (!tool && !(stack.isEmpty() && Inventory.isHotbarSlot(slot)) || !sure(slot)) {
				continue;
			}
			if (!Inventory.isHotbarSlot(slot) && busy()) {
				return false;
			}
			if (slot != inventory.getSelectedSlot()) {
				select(slot);
			}
			return true;
		}
		return settled() ? null : false;
	}

	/** Nothing can be swapped into the hand right now. */
	private boolean busy() {
		return swapped == player.tickCount || player.containerMenu != player.inventoryMenu || Slots.asking(player, answer());
	}

	private boolean ready(int slot, net.minecraft.world.item.Item item) {
		ItemStack stack = player.getInventory().getItem(slot);
		return stack.is(item) && !stack.isEmpty() && !offLimits(stack) && sure(slot) && left(slot) > 0;
	}

	/** Puts a matching item in hand. Returns true when it is ready to use. */
	boolean equip(Predicate<ItemStack> wanted) {
		if (!sure()) {
			return false;
		}
		Inventory inventory = player.getInventory();
		ItemStack current = inventory.getSelectedItem();
		if (!current.isEmpty() && !offLimits(current) && wanted.test(current) && sure(inventory.getSelectedSlot())) {
			used[inventory.getSelectedSlot()] = player.tickCount;
			return true;
		}
		for (int i = 0; i < MAIN_SLOTS; i++) {
			ItemStack stack = inventory.getItem(i);
			if (!stack.isEmpty() && !offLimits(stack) && wanted.test(stack) && sure(i)) {
				select(i);
				return false;
			}
		}
		return false;
	}

	boolean canHarvest(BlockState state) {
		return !state.requiresCorrectToolForDrops() && !silky.test(state) && !sheared.test(state) || bestTool(state) >= 0;
	}

	/** Puts the fastest suitable tool in hand. Returns true when it is ready to use. */
	boolean equipTool(BlockState state) {
		int best = bestTool(state);
		if (best < 0 && bare.test(state) && silkTouch(player.getInventory().getSelectedItem())) {
			for (int i = 0; i < Inventory.getSelectionSize(); i++) {
				if (!silkTouch(player.getInventory().getItem(i))) {
					select(i);
					return false;
				}
			}
		}
		if (best < 0 && player.getInventory().getSelectedItem().isDamageableItem() && state.getDestroySpeed(player.level(), player.blockPosition()) > 0) {
			// Whatever is in hand wears down all the same, a sword even twice as fast.
			best = fist();
		}
		if (best < 0 || best == player.getInventory().getSelectedSlot()) {
			used[player.getInventory().getSelectedSlot()] = player.tickCount;
			return true;
		}
		if (settled()) {
			select(best);
		}
		return false;
	}

	/** A slot with nothing in it, or at least nothing that wears down. In the hotbar if possible. */
	private int fist() {
		Inventory inventory = player.getInventory();
		int best = -1;
		for (int i = 0; i < MAIN_SLOTS; i++) {
			ItemStack stack = inventory.getItem(i);
			if (stack.isDamageableItem() || !Inventory.isHotbarSlot(i) && best >= 0) {
				continue;
			}
			if (best < 0 || stack.isEmpty() && !inventory.getItem(best).isEmpty()) {
				best = i;
			}
		}
		return best;
	}

	float toolSpeed(BlockState state) {
		int best = bestTool(state);
		return best < 0 ? 1f : Math.max(1f, speed(player.getInventory().getItem(best), state));
	}

	/** With what Efficiency adds, for those who count on such tools. */
	private static float speed(ItemStack stack, BlockState state) {
		float speed = stack.getDestroySpeed(state);
		return Mending.on() && speed > 1 ? speed + efficiency(stack) : speed;
	}

	/** What Efficiency adds to the digging speed: its level squared, plus 1. */
	static int efficiency(ItemStack stack) {
		var enchantments = stack.getEnchantments();
		for (var enchantment : enchantments.keySet()) {
			if (enchantment.is(net.minecraft.world.item.enchantment.Enchantments.EFFICIENCY)) {
				int level = enchantments.getLevel(enchantment);
				return level * level + 1;
			}
		}
		return 0;
	}

	/** The slot of the tool with the most Efficiency, or -1. A worn one does as well, because nothing is dug with it. */
	int quickest() {
		int best = -1;
		ItemStack held = player.getInventory().getSelectedItem();
		int most = Mending.spares(held) && uses(held) <= 0 ? 0 : efficiency(held);
		if (most > 0) {
			best = player.getInventory().getSelectedSlot();
		}
		for (int i = 0; i < MAIN_SLOTS; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			int adds = efficiency(stack);
			// A server that is late finishes a block with it now and then, and one after the other that would use up the reserve too.
			if (adds > most && !(Mending.spares(stack) && uses(stack) <= 0)) {
				best = i;
				most = adds;
			}
		}
		return best;
	}

	/** Takes what is in this slot in hand. */
	void hold(int slot) {
		if (settled() && slot != player.getInventory().getSelectedSlot()) {
			select(slot);
		}
	}

	/** So that it stays in the hotbar. */
	void touch(int slot) {
		used[slot] = player.tickCount;
	}

	/** How often the thing in this slot can still be used. */
	int usesIn(int slot) {
		ItemStack stack = player.getInventory().getItem(slot);
		return stack.isDamageableItem() ? uses(stack) : Integer.MAX_VALUE / 2;
	}

	/** A slot of the hotbar with nothing in it that wears out, or -1. */
	int bareSlot() {
		for (int i = 0; i < Inventory.getSelectionSize(); i++) {
			if (!player.getInventory().getItem(i).isDamageableItem()) {
				return i;
			}
		}
		return -1;
	}

	/** The slot of the fastest tool for this that is not worn, or -1 when a hand does as well. */
	int bestTool(BlockState state) {
		Inventory inventory = player.getInventory();
		boolean needsTool = state.requiresCorrectToolForDrops();
		int best = -1;
		boolean noSilk = bare.test(state);
		boolean onlySilk = silky.test(state);
		if (sheared.test(state)) {
			for (int i = 0; i < MAIN_SLOTS; i++) {
				if (cuts(inventory.getItem(i))) {
					return i;
				}
			}
			return -1;
		}
		if (state.is(BlockTags.LEAVES) && !onlySilk) {
			// Two ticks more by hand, and no tool wears down on them.
			return -1;
		}
		float bestSpeed = needsTool || onlySilk ? 0f : 1f;
		for (int i = 0; i < MAIN_SLOTS; i++) {
			ItemStack stack = inventory.getItem(i);
			if (stack.isEmpty() || (needsTool && !stack.isCorrectToolForDrops(state))) {
				continue;
			}
			if (noSilk && silkTouch(stack) || onlySilk && !silkTouch(stack) || stack.is(ItemTags.SWORDS) && !needsTool) {
				continue;
			}
			if (stack.isDamageableItem() && uses(stack) <= 0) {
				continue;
			}
			// With Fortune III gravel gives flint every time.
			float speed = stack.getDestroySpeed(state) + (lucky.test(state) && fortunate(stack) ? 100 : 0);
			if (Mending.on() && (speed > 1 || needsTool || onlySilk)) {
				speed = Mending.worth(stack, state, speed, onlySilk || silkTouch(stack) && whole(state));
			}
			if (speed > bestSpeed) {
				best = i;
				bestSpeed = speed;
			}
		}
		return best;
	}

	/** The build still takes this block as it is, and something else would come out of it without Silk Touch. Not while blocks to climb with are short. */
	private boolean whole(BlockState state) {
		if (!Supply.SILK.containsKey(Terrain.id(state))) {
			return false;
		}
		if (wholeAt != player.tickCount) {
			wholeAt = player.tickCount;
			whole.clear();
		}
		net.minecraft.world.item.Item item = state.getBlock().asItem();
		return whole.computeIfAbsent(item, i -> reserve.applyAsInt(i) > count(s -> s.is(i)) && count(Bag::scaffold) >= keepScaffold);
	}

	/** Asked for again and again while it looks for a way, so it is only worked out once a tick. */
	private final java.util.Map<net.minecraft.world.item.Item, Boolean> whole = new java.util.HashMap<>();
	private int wholeAt = -1;

	/** The slot of what it would fight with, or -1. */
	int weaponSlot() {
		return bestWeapon();
	}

	private void select(int slot) {
		Inventory inventory = player.getInventory();
		// In use until now, even if nobody has asked for it since it was put in hand.
		used[inventory.getSelectedSlot()] = player.tickCount;
		if (Inventory.isHotbarSlot(slot)) {
			inventory.setSelectedSlot(slot);
			return;
		}
		if (player.containerMenu != player.inventoryMenu || Slots.asking(player, answer())) {
			return;
		}
		// Taking turns, so that two items that are both needed all the time don't keep pushing each other out.
		int hotbar = -1;
		for (int i = 0; i < Inventory.getSelectionSize() && (hotbar < 0 || !inventory.getItem(hotbar).isEmpty()); i++) {
			ItemStack stack = inventory.getItem(i);
			// Where it shows something old, something else than that would end up in the bag.
			if (sure(i) && (stack.isEmpty() || !weapon(stack) && (hotbar < 0 || used[i] < used[hotbar]))) {
				hotbar = i;
			}
		}
		hotbar = hotbar < 0 ? inventory.getSelectedSlot() : hotbar;
		if (!sure(hotbar) || !sure(slot)) {
			return;
		}
		int up = left(slot);
		int down = left(hotbar);
		mc.gameMode.handleContainerInput(player.inventoryMenu.containerId, slot, hotbar, ContainerInput.SWAP, player);
		inventory.setSelectedSlot(hotbar);
		used[hotbar] = player.tickCount;
		swapped = player.tickCount;
		Slots.movedAt = swapped;
		expect(slot, down);
		expect(hotbar, up);
		// Always, because blocks placed from this slot and things picked up into it make news that nobody here notes down.
		unsettled = player.tickCount + answer();
	}
}
