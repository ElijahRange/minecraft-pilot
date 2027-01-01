package taskpilot;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.ToDoubleFunction;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.monster.Enderman;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

/**
 * Places, digs and hits without turning the head, by telling the server directly. All of it carries the number 0, so
 * the game shows a block only once the server has said that it is there.
 */
final class EndHands {
	enum Put { SENT, WAITING, SWITCHING, FAR, BLOCKED, NONE }

	/** The server allows 5.5 to a block and nearly 6 to a creature. */
	private static final double REACH = 5.1;
	static final double HIT_REACH = 4.9;
	private static final int BAG = 36;
	private static final int WEAPON = 0;
	private static final int PICK = 1;
	private static final int BLOCK = 2;
	private static final int FOOD = 3;
	private static final int OTHER = 4;
	private static final int LEAST_USES = 5;
	/** So many uses of a Silk Touch pickaxe are only for ender chests, as long as there is another one to dig with. */
	private static final int SILK_SPARED = 60;
	private static final double DUG = 0.7;
	private static final int EAT_LIMIT = 80;
	private static final int SLOWEST = 40;
	private static final Set<String> BUILD = Set.of("end_stone", "end_stone_bricks", "stone", "deepslate", "blackstone", "basalt", "smooth_basalt",
			"purpur_block", "calcite", "sandstone", "red_sandstone", "stone_bricks", "mossy_cobblestone", "bricks", "nether_bricks", "polished_andesite",
			"polished_diorite", "polished_granite", "polished_deepslate", "deepslate_bricks", "dripstone_block", "coarse_dirt", "terracotta");

	private final Minecraft mc = Minecraft.getInstance();
	private final Terrain terrain;
	private final Bag bag;
	private final Controls controls;
	private final Tricks tricks;
	private final LocalPlayer player;
	private final Map<BlockPos, Integer> asked = new HashMap<>();
	private final Map<BlockPos, Integer> refused = new HashMap<>();
	private final Map<BlockPos, Integer> finished = new HashMap<>();
	private int now;
	private int held;
	private int swapped = -100;
	/** The longest the server lately took to put a block where it was asked to. */
	private double slowest;
	private BlockPos digging;
	private int began;
	private int eating;
	/** Since the start. */
	int placed;
	int mined;

	EndHands(Pilot pilot) {
		terrain = pilot.terrain;
		bag = pilot.bag;
		controls = pilot.controls;
		tricks = pilot.tricks;
		player = pilot.terrain.player;
	}

	void begin() {
		now++;
		slowest *= 0.998;
		asked.entrySet().removeIf(e -> {
			boolean there = !terrain.state(e.getKey()).canBeReplaced();
			if (there) {
				slowest = Math.max(slowest, Math.min(SLOWEST, now - e.getValue()));
			}
			return there;
		});
		if (now % 100 == 0) {
			asked.values().removeIf(at -> now - at > 200);
			finished.values().removeIf(at -> now - at > 200);
		}
	}

	/** Ticks until the server's answer to something sent now has surely come. */
	int answer() {
		PlayerInfo info = player.connection.getPlayerInfo(player.getUUID());
		int latency = info == null ? 0 : info.getLatency();
		return 6 + (int) Math.ceil(Math.min(latency, 1000) / terrain.level.tickRateManager().millisecondsPerTick());
	}

	// ---- What is in the hand ----

	/** Puts the best of something in hand. True when the server knows about it too. */
	private boolean take(ToDoubleFunction<ItemStack> worth, int role) {
		Inventory inventory = player.getInventory();
		int selected = inventory.getSelectedSlot();
		int best = -1;
		double most = 0;
		for (int i = 0; i < BAG; i++) {
			ItemStack stack = inventory.getItem(i);
			double value = stack.isEmpty() ? 0 : worth.applyAsDouble(stack);
			if (value > most || (value == most && value > 0 && i == selected)) {
				best = i;
				most = value;
			}
		}
		if (best < 0) {
			return false;
		}
		if (best == selected) {
			return held < now;
		}
		if (Inventory.isHotbarSlot(best)) {
			inventory.setSelectedSlot(best);
			held = now;
		} else if (now - swapped >= answer() && player.containerMenu == player.inventoryMenu) {
			mc.gameMode.handleContainerInput(player.inventoryMenu.containerId, best, role, ContainerInput.SWAP, player);
			inventory.setSelectedSlot(role);
			swapped = now;
			held = now;
		}
		return false;
	}

	private static boolean worn(ItemStack stack) {
		return stack.isDamageableItem() && stack.getMaxDamage() - stack.getDamageValue() <= LEAST_USES;
	}

	private static double weaponWorth(ItemStack stack) {
		String id = Bag.id(stack);
		if (!Bag.weapon(stack) || worn(stack)) {
			return 0;
		}
		double worth = id.startsWith("netherite") ? 8 : id.startsWith("diamond") ? 7 : id.startsWith("iron") ? 6 : id.startsWith("stone") ? 5 : 4;
		// A shulker drops its shell more often to a sword with Looting.
		return worth + (id.endsWith("_sword") ? 10 : 0) + 4 * level(stack, Enchantments.LOOTING) + 0.5 * level(stack, Enchantments.SHARPNESS);
	}

	static int level(ItemStack stack, net.minecraft.resources.ResourceKey<net.minecraft.world.item.enchantment.Enchantment> wanted) {
		for (var entry : stack.getEnchantments().entrySet()) {
			if (entry.getKey().is(wanted)) {
				return entry.getIntValue();
			}
		}
		return 0;
	}

	boolean armed() {
		return weapons() > 0;
	}

	int weapons() {
		return bag.count(s -> weaponWorth(s) > 0);
	}

	/** Weapons that are only used when there is no other one. */
	Predicate<ItemStack> heldBack = s -> false;

	boolean takeWeapon() {
		return take(s -> weaponWorth(s) * (weaponWorth(s) > 0 && heldBack.test(s) ? 0.01 : 1), WEAPON);
	}

	/** An axe only hits what it is meant for, a sword everything beside it too. */
	private static double axeWorth(ItemStack stack) {
		return Bag.id(stack).endsWith("_axe") ? weaponWorth(stack) : 0;
	}

	boolean hasAxe() {
		return bag.count(s -> axeWorth(s) > 0) > 0;
	}

	boolean takeAxe() {
		return take(EndHands::axeWorth, WEAPON);
	}

	static boolean block(ItemStack stack) {
		String id = Bag.id(stack);
		return BUILD.contains(id) || Bag.scaffold(id) || id.endsWith("_planks") || id.endsWith("_terracotta");
	}

	int blocks() {
		return bag.count(EndHands::block);
	}

	/** Endermen carry dirt away, so that goes last. Otherwise it stays with what it holds. */
	private boolean takeBlock() {
		ItemStack current = player.getInventory().getSelectedItem();
		return take(s -> !block(s) ? 0 : ItemStack.isSameItemSameComponents(s, current) ? 3 : Bag.id(s).equals("dirt") ? 1 : 2, BLOCK);
	}

	private boolean takeTool(BlockState state) {
		if (!state.requiresCorrectToolForDrops() && state.getDestroySpeed(terrain.level, BlockPos.ZERO) < 0.6) {
			return held < now;
		}
		boolean any = bag.count(s -> toolWorth(s, state) > 1) > 0;
		return any ? take(s -> toolWorth(s, state) * spared(s), PICK) : held < now;
	}

	/** Every ender chest needs the Silk Touch pickaxe, so others go first. */
	private static double spared(ItemStack stack) {
		return !silky(stack) ? 1 : stack.getMaxDamage() - stack.getDamageValue() > SILK_SPARED ? 0.99 : 0.001;
	}

	private static double toolWorth(ItemStack stack, BlockState state) {
		return worn(stack) || (state.requiresCorrectToolForDrops() && !stack.isCorrectToolForDrops(state)) ? 0 : stack.getDestroySpeed(state);
	}

	boolean silkTouch() {
		return bag.count(EndHands::silky) > 0;
	}

	static boolean silky(ItemStack stack) {
		return Bag.usablePickaxe(stack) && level(stack, Enchantments.SILK_TOUCH) > 0;
	}

	// ---- Blocks ----

	private double distance(BlockPos cell) {
		return Math.sqrt(new AABB(cell).distanceToSqr(player.getEyePosition()));
	}

	boolean reaches(BlockPos cell) {
		return distance(cell) < REACH;
	}

	/** Asks for a block in an empty cell. No other block has to be next to it. */
	Put place(BlockPos cell) {
		return put(cell, null);
	}

	/** item: a certain thing to place, or null for any building block. */
	Put put(BlockPos cell, Predicate<ItemStack> item) {
		return put(cell, item, Direction.DOWN);
	}

	/** face: which way it looks. A shulker box opens to that side. */
	Put put(BlockPos cell, Predicate<ItemStack> item, Direction face) {
		if (!terrain.state(cell).canBeReplaced()) {
			return Put.BLOCKED;
		}
		if (!reaches(cell)) {
			return Put.FAR;
		}
		Integer at = asked.get(cell);
		// Asking again too early puts a second block below the first.
		if (at != null && now - at < 2 * Math.max(answer(), slowest) + 8) {
			return Put.WAITING;
		}
		if (item == null ? blocks() == 0 : bag.count(item) == 0) {
			return Put.NONE;
		}
		if (!terrain.level.isUnobstructed(Blocks.END_STONE.defaultBlockState(), cell, CollisionContext.empty())) {
			return Put.BLOCKED;
		}
		if (item == null ? !takeBlock() : !take(s -> item.test(s) ? 1 : 0, OTHER)) {
			return Put.SWITCHING;
		}
		if (at != null) {
			refused.merge(cell, 1, Integer::sum);
		}
		use(cell, face);
		asked.put(cell.immutable(), now);
		placed += item == null ? 1 : 0;
		finished.remove(cell);
		if (cell.equals(digging)) {
			// A new block there has to be begun anew.
			digging = null;
		}
		return Put.SENT;
	}

	/** Clicks a block with whatever is in hand. */
	void use(BlockPos cell, Direction face) {
		player.connection.send(new ServerboundUseItemOnPacket(InteractionHand.MAIN_HAND, new BlockHitResult(Vec3.atCenterOf(cell), face, cell, false), 0));
	}

	/** How often the server has not put a block there although it was asked to. */
	int refused(BlockPos cell) {
		return refused.getOrDefault(cell, 0);
	}

	/** Dug through as far as this side knows, and the server's answer is on its way. */
	boolean dug(BlockPos cell) {
		Integer at = finished.get(cell);
		return at != null && now - at < answer();
	}

	void dig(BlockPos cell) {
		dig(cell, false);
	}

	/** Digs at a block a little further. The server has no pause between two blocks, so the next one can start at once. */
	void dig(BlockPos cell, boolean silk) {
		BlockState state = terrain.state(cell);
		if (state.isAir() || dug(cell) || !reaches(cell)) {
			return;
		}
		if (!(silk ? take(s -> silky(s) ? 1 : 0, PICK) : takeTool(state))) {
			digging = null;
			return;
		}
		float progress = state.getDestroyProgress(player, terrain.level, cell);
		if (!cell.equals(digging)) {
			digging = cell.immutable();
			began = now;
			send(ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK, cell);
			if (progress < 1) {
				return;
			}
		} else if (progress * (now - began + 1) < (tricks.on(Tricks.Kind.DIG) ? DUG : 1)) {
			return;
		} else {
			send(ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK, cell);
		}
		finished.put(digging, now);
		mined++;
		asked.remove(digging);
		digging = null;
	}

	private void send(ServerboundPlayerActionPacket.Action action, BlockPos cell) {
		player.connection.send(new ServerboundPlayerActionPacket(action, cell, Direction.UP));
	}

	// ---- Creatures ----

	double distance(Entity entity) {
		return Math.sqrt(entity.getBoundingBox().distanceToSqr(player.getEyePosition()));
	}

	float charge() {
		return player.getAttackStrengthScale(0.5f);
	}

	void hit(Entity entity) {
		mc.gameMode.attack(player, entity);
		digging = null;
	}

	boolean masked() {
		return Bag.id(player.getItemBySlot(EquipmentSlot.HEAD)).equals("carved_pumpkin");
	}

	/** Keeps the head down, and turns it away if an enderman should be right there. */
	void gaze(List<Enderman> endermen) {
		if (looksFine(player.getYRot(), 86, endermen)) {
			look(player.getYRot(), 86);
			return;
		}
		for (float pitch : new float[] {86, 70, 50, 30}) {
			for (int turn = 0; turn < 360; turn += 45) {
				if (looksFine(turn, pitch, endermen)) {
					look(turn, pitch);
					return;
				}
			}
		}
	}

	/** Looks an enderman in the eye. After a few ticks of that it comes by itself. */
	void stare(Enderman enderman) {
		Vec3 to = enderman.getEyePosition().subtract(player.getEyePosition());
		look((float) Math.toDegrees(Math.atan2(-to.x, to.z)), (float) -Math.toDegrees(Math.atan2(to.y, to.horizontalDistance())));
	}

	private void look(float yaw, float pitch) {
		player.setYRot(yaw);
		player.setXRot(pitch);
	}

	boolean looksFine(float yaw, float pitch, List<Enderman> endermen) {
		if (masked()) {
			return true;
		}
		Vec3 way = Vec3.directionFromRotation(pitch, yaw);
		for (Enderman enderman : endermen) {
			Vec3 to = enderman.getEyePosition().subtract(player.getEyePosition());
			// The game's own limit is 0.025. It may have moved since.
			if (way.dot(to.normalize()) > 1 - 0.1 / Math.max(1, to.length())) {
				return false;
			}
		}
		return true;
	}

	// ---- Eating ----

	private static double foodWorth(ItemStack stack, boolean badly) {
		String id = Bag.id(stack);
		if (id.equals("golden_apple") || id.equals("enchanted_golden_apple")) {
			return badly ? 1000 : 0;
		}
		if (!Bag.food(stack)) {
			return 0;
		}
		return stack.get(net.minecraft.core.component.DataComponents.FOOD).nutrition();
	}

	boolean hasFood() {
		return bag.count(s -> foodWorth(s, true) > 0) > 0;
	}

	/** Eats when hungry, or when hurt and not full. Returns true while it is busy with that. */
	boolean eat(boolean badly) {
		int food = player.getFoodData().getFoodLevel();
		boolean hurt = player.getHealth() < player.getMaxHealth() - 1;
		boolean gold = badly && bag.count(s -> foodWorth(s, true) >= 1000) > 0 && player.getAbsorptionAmount() <= 0;
		boolean hungry = gold || ((food < 14 || (hurt && food < Pilot.HEALS_FROM)) && bag.count(s -> foodWorth(s, false) > 0) > 0);
		if ((!hungry && !player.isUsingItem()) || eating > EAT_LIMIT) {
			eating = 0;
			return false;
		}
		eating++;
		if (player.isUsingItem() || take(s -> foodWorth(s, gold), FOOD)) {
			controls.use = true;
		}
		return true;
	}
}
