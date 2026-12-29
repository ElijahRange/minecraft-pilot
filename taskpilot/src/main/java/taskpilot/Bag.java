package taskpilot;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.HashedStack;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.block.state.BlockState;

/** Finds items in the player's inventory and puts them in hand. */
final class Bag {
	private static final int MAIN_SLOTS = 36;
	static final int MIN_DURABILITY = 5;
	private static final int KEEP_SCAFFOLD = 128;
	private static final int KEEP_LOOSE = 64;
	private static final Set<String> LOOSE = Set.of("gravel", "sand", "red_sand");
	private static final int TOSS_AT_ONCE = 4;
	private static final Set<String> JUNK = Set.of("stone", "gravel", "calcite", "flint", "deepslate", "sandstone", "sand", "red_sand", "rotten_flesh", "stick",
			"clay_ball", "snowball");
	private static final Set<String> VALUABLE = Set.of("coal", "diamond", "emerald", "redstone", "lapis_lazuli", "quartz", "gold_nugget",
			"amethyst_shard", "ancient_debris");
	private static final Set<String> SCAFFOLD = Set.of("dirt", "cobblestone", "cobbled_deepslate", "netherrack", "andesite",
			"diorite", "granite", "tuff");
	/** What digging through the Nether brings in by the stack. */
	private static final Set<String> RUBBLE = Set.of("netherrack", "blackstone", "basalt", "soul_sand", "soul_soil", "gravel");
	private static final int KEEP_NETHERRACK = 64;
	private static final Set<String> BAD_FOOD = Set.of("rotten_flesh", "spider_eye", "poisonous_potato", "pufferfish",
			"chorus_fruit", "suspicious_stew", "golden_apple", "enchanted_golden_apple", "chicken");
	/** Better than starving. The worst it does is make the player hungry again a bit faster. */
	private static final Set<String> LAST_RESORT = Set.of("rotten_flesh", "chicken");
	/** Never thrown out, and worth throwing something else out for. */
	private static final Set<String> PRECIOUS = Set.of("diamond", "emerald", "ancient_debris", "raw_gold", "raw_iron");
	private static final Set<String> RARE = Set.of("diamond", "emerald", "ancient_debris");
	/** What it can do without first when every slot is full of ore. */
	private static final List<String> LEAST_WORTH = List.of("raw_copper", "coal", "amethyst_shard", "quartz", "redstone", "lapis_lazuli", "gold_nugget");

	/** So many pickaxe uses don't get lost by digging within a tick, and for so long it doesn't believe they are. */
	private static final int SUDDEN = 50;
	private static final int MISSING = 40;
	private static final int SYNC_AGAIN = 20;

	private static final int ANSWER = 5;

	private final Minecraft mc;
	private final LocalPlayer player;
	/** What the current task is after. Ordinary as it may be, it is not thrown out to make room. */
	Predicate<ItemStack> keeps = s -> false;
	/** Whether the current task digs everything with the pickaxe that has the most Fortune. Otherwise only speed counts. */
	boolean fortuneFirst;
	/** Pickaxe uses as of the last tick, or -1. */
	private int uses = -1;
	private int missing;
	private long synced;
	private int askedAt = Integer.MIN_VALUE / 2;
	/** When each hotbar slot was last in hand. */
	private final int[] used = new int[Inventory.getSelectionSize()];
	private int unsettled;

	Bag(Minecraft mc, LocalPlayer player) {
		this.mc = mc;
		this.player = player;
	}

	static String id(ItemStack stack) {
		return BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath();
	}

	static boolean scaffold(ItemStack stack) {
		return SCAFFOLD.contains(id(stack));
	}

	static boolean scaffold(String id) {
		return SCAFFOLD.contains(id);
	}

	/** Falls down when placed, for making a stack to climb down on. */
	static boolean loose(ItemStack stack) {
		return LOOSE.contains(id(stack));
	}

	/** Common stone, dirt and the like. */
	static boolean junk(ItemStack stack) {
		return scaffold(stack) || loose(stack) || JUNK.contains(id(stack)) || id(stack).endsWith("_sapling");
	}

	/** Common stone and the like beyond what is kept for climbing and for plugging water and lava. */
	boolean spare(ItemStack stack) {
		if (scaffold(stack)) {
			return count(Bag::scaffold) - stack.getCount() >= KEEP_SCAFFOLD;
		}
		if (loose(stack)) {
			return count(Bag::loose) - stack.getCount() >= KEEP_LOOSE;
		}
		return junk(stack);
	}

	/** How many full stacks of stone and gravel there are beyond that. */
	int spareStacks() {
		return Math.max(0, count(Bag::scaffold) - KEEP_SCAFFOLD) / 64 + Math.max(0, count(Bag::loose) - KEEP_LOOSE) / 64;
	}

	/** A pickaxe that is kept from breaking, but too worn to use. */
	static boolean wornPickaxe(ItemStack stack) {
		return id(stack).endsWith("_pickaxe") && !usablePickaxe(stack);
	}

	static boolean sword(ItemStack stack) {
		return id(stack).endsWith("_sword");
	}

	static boolean weapon(ItemStack stack) {
		return id(stack).endsWith("_sword") || id(stack).endsWith("_axe");
	}

	boolean hasWeapon() {
		return count(Bag::weapon) > 0;
	}

	/** Drops worth walking to. */
	static boolean valuable(ItemStack stack) {
		String id = id(stack);
		return id.startsWith("raw_") || VALUABLE.contains(id);
	}

	/** The few things worth a detour while there is still something to dig. */
	static boolean rare(ItemStack stack) {
		return RARE.contains(id(stack));
	}

	static boolean precious(ItemStack stack) {
		return PRECIOUS.contains(id(stack));
	}

	/** Goes on top of a stack the player already has. */
	boolean stacks(ItemStack stack) {
		return count(s -> ItemStack.isSameItemSameComponents(s, stack) && s.getCount() < s.getMaxStackSize()) > 0;
	}

	/** What gets put away in the chests. */
	static boolean treasure(ItemStack stack) {
		return valuable(stack) || id(stack).equals("gold_ingot");
	}

	int freeSlots() {
		int free = 0;
		for (int i = 0; i < MAIN_SLOTS; i++) {
			free += player.getInventory().getItem(i).isEmpty() ? 1 : 0;
		}
		return free;
	}

	static boolean usablePickaxe(ItemStack stack) {
		return id(stack).endsWith("_pickaxe") && stack.getMaxDamage() - stack.getDamageValue() > MIN_DURABILITY;
	}

	/**
	 * Call every tick. With lag, a pickaxe that changes slots can be gone from the player's own game for a moment. Without
	 * this it would go up for new ones, or end the job.
	 */
	void tick() {
		int now = usesNow();
		if (now >= uses || (now > 0 && now > uses - SUDDEN) || ++missing > MISSING) {
			uses = now;
			missing = 0;
		}
	}

	/**
	 * Has the server send the whole inventory again. When it refuses a block it says so, but not that the item is still there. And what
	 * changes while a chest is being closed never arrives. A click on nothing that carries an old state gets everything as an answer.
	 */
	void resync() {
		long now = player.level().getGameTime();
		if (player.containerMenu != player.inventoryMenu || Math.abs(now - synced) < SYNC_AGAIN) {
			return;
		}
		synced = now;
		Pilot.debug("asking the server for the inventory");
		player.connection.send(new ServerboundContainerClickPacket(player.inventoryMenu.containerId, player.inventoryMenu.getStateId() - 1, (short) -1, (byte) 0,
				ContainerInput.PICKUP, new Int2ObjectOpenHashMap<>(), HashedStack.EMPTY));
	}

	private static int fortune(ItemStack stack) {
		for (var enchantment : stack.getEnchantments().entrySet()) {
			if (enchantment.getKey().is(Enchantments.FORTUNE)) {
				return enchantment.getIntValue();
			}
		}
		return 0;
	}

	/** So worn that it would break soon. */
	private static boolean worn(ItemStack stack) {
		return stack.isDamageableItem() && stack.getMaxDamage() - stack.getDamageValue() <= MIN_DURABILITY;
	}

	/** Dirt and fights wear out whatever is in hand. Takes something else when that would break. Returns true when it is ready. */
	boolean putAwayWorn() {
		Inventory inventory = player.getInventory();
		if (!fortuneFirst || !worn(inventory.getSelectedItem())) {
			return true;
		}
		int other = -1;
		for (int i = 0; i < Inventory.getSelectionSize(); i++) {
			ItemStack stack = inventory.getItem(i);
			if (!stack.isDamageableItem()) {
				other = i;
				break;
			}
			if (other < 0 && !worn(stack)) {
				other = i;
			}
		}
		if (other < 0) {
			return true;
		}
		inventory.setSelectedSlot(other);
		return false;
	}

	int pickaxeUses() {
		return Math.max(uses, usesNow());
	}

	private int usesNow() {
		int total = 0;
		for (int i = 0; i < MAIN_SLOTS; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			if (!stack.isEmpty() && usablePickaxe(stack)) {
				total += stack.getMaxDamage() - stack.getDamageValue() - MIN_DURABILITY;
			}
		}
		return total;
	}

	/**
	 * When no slot is free, throws out a few stacks of common stone and dirt, keeping some for climbing and for
	 * plugging water and lava. Returns true while it is busy.
	 */
	boolean tossJunk(float yaw) {
		return full() && toss(yaw);
	}

	/** The same, until a number of slots is free. For before a trip to the chests. */
	boolean makeRoom(float yaw, int slots) {
		return freeSlots() < slots && toss(yaw);
	}

	/** Empties a slot when something has to fit in, if need be with stone that is kept otherwise. Returns true while it is busy. */
	boolean clearSlot(float yaw) {
		if (toss(yaw)) {
			return true;
		}
		int least = -1;
		for (int i = 0; i < MAIN_SLOTS; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			if (!stack.isEmpty() && junk(stack) && !keeps.test(stack) && !lastResort(stack) && (least < 0 || stack.getCount() < player.getInventory().getItem(least).getCount())) {
				least = i;
			}
		}
		if (least < 0 || player.containerMenu != player.inventoryMenu) {
			return false;
		}
		if (Controls.turn(player, yaw, -25f)) {
			throwOut(least);
		}
		return true;
	}

	private boolean toss(float yaw) {
		if (player.containerMenu != player.inventoryMenu) {
			return false;
		}
		int kept = 0;
		int keptLoose = 0;
		List<Integer> junk = new ArrayList<>();
		for (int i = 0; i < MAIN_SLOTS; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			if (keeps.test(stack)) {
				continue;
			}
			if (scaffold(stack) && kept < KEEP_SCAFFOLD) {
				kept += stack.getCount();
			} else if (loose(stack) && keptLoose < KEEP_LOOSE) {
				keptLoose += stack.getCount();
			} else if (scaffold(stack) || JUNK.contains(id(stack)) || id(stack).endsWith("_sapling")) {
				if (!lastResort(stack) || count(Bag::food) > 0) {
					junk.add(i);
				}
			}
		}
		return throwOut(junk, yaw);
	}

	/** How much rubble the player has now, plus enough netherrack to climb with. That much will not be thrown out. */
	Map<String, Integer> ownRubble() {
		Map<String, Integer> own = new HashMap<>();
		for (String id : RUBBLE) {
			own.put(id, count(s -> id(s).equals(id)));
		}
		own.merge("netherrack", KEEP_NETHERRACK, Math::max);
		return own;
	}

	/** Slots with rubble that was dug up since. */
	List<Integer> spareRubble(Map<String, Integer> own) {
		Map<String, Integer> kept = new HashMap<>();
		List<Integer> spare = new ArrayList<>();
		for (int i = 0; i < MAIN_SLOTS; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			String id = id(stack);
			if (stack.isEmpty() || !own.containsKey(id)) {
				continue;
			}
			if (kept.getOrDefault(id, 0) < own.get(id)) {
				kept.merge(id, stack.getCount(), Integer::sum);
			} else {
				spare.add(i);
			}
		}
		return spare;
	}

	/** For messages. */
	Set<String> kinds(Predicate<ItemStack> wanted) {
		Set<String> kinds = new java.util.TreeSet<>();
		for (int i = 0; i < MAIN_SLOTS; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			if (!stack.isEmpty() && wanted.test(stack)) {
				kinds.add(id(stack));
			}
		}
		return kinds;
	}

	/** The slot with the smallest stack of something, if there is any. */
	List<Integer> smallest(Predicate<ItemStack> wanted) {
		int least = -1;
		for (int i = 0; i < MAIN_SLOTS; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			if (!stack.isEmpty() && wanted.test(stack) && (least < 0 || stack.getCount() < player.getInventory().getItem(least).getCount())) {
				least = i;
			}
		}
		return least < 0 ? List.of() : List.of(least);
	}

	/** Throws out a few of these stacks. Returns true while it is busy, and false when there are none. */
	boolean throwOut(List<Integer> junk, float yaw) {
		if (junk.isEmpty() || player.containerMenu != player.inventoryMenu) {
			return false;
		}
		if (Controls.turn(player, yaw, -25f)) {
			for (int i : junk.subList(0, Math.min(TOSS_AT_ONCE, junk.size()))) {
				throwOut(i);
			}
		}
		return true;
	}

	/** Throws out everything like this. Returns true while it is busy. */
	boolean throwOut(Predicate<ItemStack> unwanted, float yaw) {
		if (player.containerMenu != player.inventoryMenu || count(unwanted) == 0) {
			return false;
		}
		if (Controls.turn(player, yaw, -25f)) {
			for (int i = 0; i < MAIN_SLOTS; i++) {
				ItemStack stack = player.getInventory().getItem(i);
				if (!stack.isEmpty() && unwanted.test(stack)) {
					throwOut(i);
				}
			}
		}
		return true;
	}

	private void throwOut(int index) {
		int slot = Inventory.isHotbarSlot(index) ? MAIN_SLOTS + index : index;
		mc.gameMode.handleContainerInput(player.inventoryMenu.containerId, slot, 1, ContainerInput.THROW, player);
	}

	/** What it throws out first when even ore has to go. */
	static boolean ordinary(ItemStack stack) {
		return LEAST_WORTH.contains(id(stack));
	}

	/** Throws out one stack of the most ordinary ore, to make room for something better. Returns what it was, or null when there is none. */
	String tossOre() {
		if (player.containerMenu != player.inventoryMenu) {
			return null;
		}
		for (String id : LEAST_WORTH) {
			for (int i = 0; i < MAIN_SLOTS; i++) {
				if (id(player.getInventory().getItem(i)).equals(id)) {
					throwOut(i);
					return id;
				}
			}
		}
		return null;
	}

	static boolean food(ItemStack stack) {
		return stack.has(DataComponents.FOOD) && !BAD_FOOD.contains(id(stack));
	}

	static boolean lastResort(ItemStack stack) {
		return stack.has(DataComponents.FOOD) && LAST_RESORT.contains(id(stack));
	}

	/** Anything that keeps the player from starving. */
	boolean hasMeal() {
		return count(s -> food(s) || lastResort(s)) > 0;
	}

	/** Slots with something like this in them. */
	int stacks(Predicate<ItemStack> wanted) {
		int total = 0;
		for (int i = 0; i < MAIN_SLOTS; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			total += !stack.isEmpty() && wanted.test(stack) ? 1 : 0;
		}
		return total;
	}

	int count(Predicate<ItemStack> wanted) {
		int total = 0;
		for (int i = 0; i < MAIN_SLOTS; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			if (!stack.isEmpty() && wanted.test(stack)) {
				total += stack.getCount();
			}
		}
		return total;
	}

	boolean full() {
		return player.getInventory().getFreeSlot() < 0;
	}

	/** Something needs what is in hand, now or a moment ago. Between two blocks of a pillar there is a tick without asking. */
	boolean taken() {
		return player.tickCount - askedAt <= 1;
	}

	/**
	 * Whether the bag can be taken at its word. When an item goes into a slot that was in use a moment ago, the server's
	 * older news about that slot still comes in and shows what was there before.
	 */
	boolean settled() {
		return player.tickCount >= unsettled;
	}

	/** Something else than this class has moved things in here. */
	void touched() {
		var info = player.connection.getPlayerInfo(player.getUUID());
		unsettled = player.tickCount + ANSWER + Math.clamp(info == null ? 0 : info.getLatency() / 50, 0, 40);
	}

	/** Puts a matching item in hand. Returns true when it is ready to use. */
	boolean equip(Predicate<ItemStack> wanted) {
		askedAt = player.tickCount;
		Inventory inventory = player.getInventory();
		ItemStack current = inventory.getSelectedItem();
		if (!current.isEmpty() && wanted.test(current)) {
			return true;
		}
		for (int i = 0; i < MAIN_SLOTS; i++) {
			ItemStack stack = inventory.getItem(i);
			if (!stack.isEmpty() && wanted.test(stack)) {
				select(i);
				return false;
			}
		}
		return false;
	}

	boolean canHarvest(BlockState state) {
		return !state.requiresCorrectToolForDrops() || bestTool(state) >= 0;
	}

	/** Whether this can be dug without taking something else in hand. */
	boolean toolInHand(BlockState state) {
		int best = bestTool(state);
		return best < 0 || best == player.getInventory().getSelectedSlot();
	}

	/** Puts the best tool in hand. Returns true when it is ready to use. */
	boolean equipTool(BlockState state) {
		askedAt = player.tickCount;
		int best = bestTool(state);
		if (best < 0) {
			// The last pickaxe is worn, and it takes two seconds to be sure of that (tick). Until then it must not wear out further.
			boolean last = state.requiresCorrectToolForDrops() && worn(player.getInventory().getSelectedItem()) && pickaxeUses() > 0;
			if (last) {
				return false;
			}
			if (sword(player.getInventory().getSelectedItem()) && putAway()) {
				// Still in hand from a fight, and digging costs it twice as much as a tool.
				return false;
			}
			return putAwayWorn();
		}
		if (best == player.getInventory().getSelectedSlot()) {
			return true;
		}
		select(best);
		return false;
	}

	float toolSpeed(BlockState state) {
		int best = bestTool(state);
		return best < 0 ? 1f : Math.max(1f, speed(player.getInventory().getItem(best), state));
	}

	/** Efficiency only counts on blocks the tool is made for. */
	private static float speed(ItemStack stack, BlockState state) {
		float speed = stack.getDestroySpeed(state);
		return speed > 1 ? speed + efficiency(stack) : speed;
	}

	/** What the enchantment adds to the digging speed: its level squared, plus 1. */
	static int efficiency(ItemStack stack) {
		ItemEnchantments enchantments = stack.getEnchantments();
		for (var enchantment : enchantments.keySet()) {
			if (enchantment.is(Enchantments.EFFICIENCY)) {
				int level = enchantments.getLevel(enchantment);
				return level * level + 1;
			}
		}
		return 0;
	}

	/** Takes something in hand that can't wear out. Returns false when there is nothing like that. */
	boolean putAway() {
		for (int i = 0; i < Inventory.getSelectionSize(); i++) {
			if (!player.getInventory().getItem(i).isDamageableItem()) {
				player.getInventory().setSelectedSlot(i);
				return true;
			}
		}
		return false;
	}

	/** A slot with nothing in it, or at least nothing that wears down, or -1. What is in hand if possible, then one of the hotbar. */
	private int fist() {
		Inventory inventory = player.getInventory();
		if (!inventory.getSelectedItem().isDamageableItem()) {
			return inventory.getSelectedSlot();
		}
		int best = -1;
		for (int i = 0; i < MAIN_SLOTS && (best < 0 || Inventory.isHotbarSlot(i)); i++) {
			ItemStack stack = inventory.getItem(i);
			if (!stack.isDamageableItem() && (best < 0 || stack.isEmpty() && !inventory.getItem(best).isEmpty())) {
				best = i;
			}
		}
		return best;
	}

	/** The slot of the fastest suitable tool, or -1. What is in hand stays there when nothing is faster. */
	int bestTool(BlockState state) {
		if (state.is(BlockTags.LEAVES)) {
			// Two ticks more by hand, and nothing wears down on them.
			return fist();
		}
		Inventory inventory = player.getInventory();
		boolean needsTool = state.requiresCorrectToolForDrops();
		int best = -1;
		int bestFortune = 0;
		float bestSpeed = needsTool ? 0f : 1f;
		float suitable = bestSpeed;
		for (int n = -1; n < MAIN_SLOTS; n++) {
			int i = n < 0 ? inventory.getSelectedSlot() : n;
			ItemStack stack = inventory.getItem(i);
			if (stack.isEmpty() || (needsTool ? !stack.isCorrectToolForDrops(state) : sword(stack))) {
				continue;
			}
			float speed = speed(stack, state);
			if (worn(stack) || speed <= suitable) {
				continue;
			}
			int fortune = fortuneFirst && id(stack).endsWith("_pickaxe") ? fortune(stack) : 0;
			if (fortune > bestFortune || (fortune == bestFortune && speed > bestSpeed)) {
				best = i;
				bestFortune = fortune;
				bestSpeed = speed;
			}
		}
		return best;
	}

	void select(int slot) {
		Inventory inventory = player.getInventory();
		used[inventory.getSelectedSlot()] = player.tickCount;
		if (Inventory.isHotbarSlot(slot)) {
			inventory.setSelectedSlot(slot);
			return;
		}
		if (player.containerMenu != player.inventoryMenu) {
			return;
		}
		// Taking turns, so that pickaxe and blocks don't keep pushing each other out when there is no free slot.
		int hotbar = -1;
		for (int i = 0; i < Inventory.getSelectionSize() && (hotbar < 0 || !inventory.getItem(hotbar).isEmpty()); i++) {
			ItemStack stack = inventory.getItem(i);
			if (stack.isEmpty() || !weapon(stack) && (hotbar < 0 || used[i] < used[hotbar])) {
				hotbar = i;
			}
		}
		hotbar = hotbar < 0 ? inventory.getSelectedSlot() : hotbar;
		mc.gameMode.handleContainerInput(player.inventoryMenu.containerId, slot, hotbar, ContainerInput.SWAP, player);
		inventory.setSelectedSlot(hotbar);
		used[hotbar] = player.tickCount;
		var info = player.connection.getPlayerInfo(player.getUUID());
		unsettled = player.tickCount + ANSWER + Math.clamp(info == null ? 0 : info.getLatency() / 50, 0, 40);
	}
}
