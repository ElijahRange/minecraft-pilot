package taskpilot;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.vehicle.minecart.MinecartHopper;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.ShulkerBoxMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.HopperBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** Puts a shulker box down right beside the player, fills it with certain things and takes it back, without a step away. */
final class SetBox {
	private enum Step { NONE, PUT, FILL, TAKE, GRAB }

	private static final int PUT_LIMIT = 300;
	private static final int FILL_LIMIT = 400;
	private static final int TAKE_LIMIT = 800;
	/** Things on the ground are gone after 6000. */
	private static final int GRAB_LIMIT = 5000;
	private static final int APPEARS = 100;
	private static final int SETTLE = 8;
	/** A second click that the server hears after the first one opens another window, and what was done in the first is lost. */
	private static final int CLICK_AGAIN = 30;
	private static final int FIRST_CLICK = 5;
	private static final int REFUSED = 2;
	/** What drops this close gets picked up by itself. After so many ticks it goes there. */
	static final int COMES = 40;
	private static final int DEEP = 4;
	/** Things this close to the side of where the player stands get picked up. */
	private static final double PICKED_UP_FROM = 1.2;

	/** A box that is still standing there, for when the job is stopped meanwhile. */
	static BlockPos standing;

	private final Pilot pilot;
	private final Terrain terrain;
	private final Bag bag;
	private final EndHands arm;
	private final LocalPlayer player;
	private Step step = Step.NONE;
	private int ticks;
	private int waited;
	private int settle;
	private BlockPos spot;
	private Direction lid = Direction.UP;
	private final Set<BlockPos> bad = new HashSet<>();
	private ItemStack box = ItemStack.EMPTY;
	/** The other boxes in the bag, to tell this one from them later. */
	private final List<ItemStack> others = new ArrayList<>();
	private List<ItemStack> things = List.of();
	private List<ItemStack> all = List.of();
	/** How long the server took to put the box there. */
	private int asked;
	private int took;
	private int again;
	private int window;

	SetBox(Pilot pilot, EndHands arm) {
		this.pilot = pilot;
		this.terrain = pilot.terrain;
		this.bag = pilot.bag;
		this.arm = arm;
		this.player = pilot.terrain.player;
	}

	private static boolean same(ItemStack a, ItemStack b) {
		return ItemStack.isSameItemSameComponents(a, b);
	}

	private List<ItemStack> boxes() {
		List<ItemStack> boxes = new ArrayList<>();
		for (int i = 0; i < 36; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			if (Packer.box(stack)) {
				for (int n = 0; n < stack.getCount(); n++) {
					boxes.add(stack.copyWithCount(1));
				}
			}
		}
		return boxes;
	}

	/** Both have to be in the bag. */
	void start(ItemStack box, List<ItemStack> things) {
		this.box = box.copyWithCount(1);
		this.things = new ArrayList<>(things);
		all = List.copyOf(things);
		others.clear();
		others.addAll(boxes());
		others.stream().filter(b -> same(b, box)).findFirst().ifPresent(others::remove);
		spot = null;
		enter(Step.PUT);
	}

	/** Goes for the one that was still standing there when the job was stopped. */
	boolean recover() {
		if (standing == null || !arm.reaches(standing) || !boxAt(standing)) {
			return false;
		}
		spot = standing;
		things = List.of();
		all = List.of();
		took = 0;
		others.clear();
		others.addAll(boxes());
		enter(Step.TAKE);
		return true;
	}

	/** What came back, as it lies in the bag now. */
	ItemStack box() {
		return box;
	}

	/** What did not go in. */
	List<ItemStack> left() {
		return things;
	}

	private void enter(Step next) {
		Pilot.debug("set box: " + next + " at " + (spot == null ? "?" : spot.toShortString()) + ", " + things.size() + " things to pack, free slots " + bag.freeSlots());
		step = next;
		ticks = 0;
		waited = 0;
		settle = 0;
	}

	private boolean boxAt(BlockPos pos) {
		return pos != null && terrain.state(pos).is(BlockTags.SHULKER_BOXES);
	}

	private boolean open() {
		return player.containerMenu instanceof ShulkerBoxMenu && pilot.boxes.isOpen();
	}

	/** Call every tick, also while the box is open. FAILED: no box, or nothing in it. */
	Hands.Result tick() {
		ticks++;
		return switch (step) {
			case PUT -> put();
			case FILL -> fill();
			case TAKE -> take();
			case GRAB -> grab();
			case NONE -> Hands.Result.DONE;
		};
	}

	private Hands.Result end(Hands.Result result) {
		Pilot.debug("set box is over: " + result);
		step = Step.NONE;
		if (standing != null && !boxAt(standing)) {
			standing = null;
		}
		bag.touched();
		return result;
	}

	private Hands.Result put() {
		if (boxAt(spot)) {
			took = ticks - asked;
			again = FIRST_CLICK;
			window = -1;
			enter(Step.FILL);
			return Hands.Result.BUSY;
		}
		if (ticks > PUT_LIMIT) {
			return end(Hands.Result.FAILED);
		}
		if (spot == null) {
			spot = place();
			if (spot == null) {
				return end(Hands.Result.FAILED);
			}
		}
		switch (arm.put(spot, stack -> same(stack, box), lid)) {
			// Before the answer: it can be stopped in between.
			case SENT -> {
				standing = spot;
				asked = ticks;
			}
			case BLOCKED, FAR -> {
				bad.add(spot);
				spot = null;
			}
			case NONE -> {
				if (++waited > APPEARS) {
					return end(Hands.Result.FAILED);
				}
			}
			default -> {
				if (arm.refused(spot) >= REFUSED) {
					bad.add(spot);
					spot = null;
				}
			}
		}
		return Hands.Result.BUSY;
	}

	private Hands.Result fill() {
		if (!open()) {
			settle = 0;
			if (!boxAt(spot)) {
				enter(Step.GRAB);
			} else if (ticks > FILL_LIMIT) {
				enter(Step.TAKE);
			} else if (++waited >= again) {
				again = waited + CLICK_AGAIN + 2 * Math.max(took, pilot.boxes.lag());
				pilot.boxes.expect(spot);
				arm.use(spot, Direction.UP);
			}
			return Hands.Result.BUSY;
		}
		if (player.containerMenu.containerId != window) {
			window = player.containerMenu.containerId;
			things = new ArrayList<>(all);
			settle = 0;
		}
		if (++settle < SETTLE || !pilot.boxes.ready()) {
			return Hands.Result.BUSY;
		}
		for (ItemStack thing : List.copyOf(things)) {
			// The newest of several alike goes in. The player's own one may be worn from the work here.
			Slot slot = pilot.boxes.bagSlots().stream().filter(s -> s.hasItem() && Gear.same(s.getItem(), thing)).min(Comparator.comparingInt(s -> s.getItem().getDamageValue())).orElse(null);
			things.remove(thing);
			if (slot != null) {
				pilot.boxes.click(slot, 0, ContainerInput.QUICK_MOVE);
				settle = SETTLE - 3;
				return Hands.Result.BUSY;
			}
		}
		if (settle < SETTLE + Math.max(took, pilot.boxes.lag())) {
			return Hands.Result.BUSY;
		}
		pilot.boxes.close();
		enter(Step.TAKE);
		return Hands.Result.BUSY;
	}

	private Hands.Result take() {
		if (!boxAt(spot)) {
			enter(Step.GRAB);
		} else if (ticks > TAKE_LIMIT) {
			pilot.say("I can't get my shulker box at " + spot.toShortString() + " back. It's still standing there.");
			standing = null;
			return end(Hands.Result.FAILED);
		} else {
			arm.dig(spot);
		}
		return Hands.Result.BUSY;
	}

	private Hands.Result grab() {
		List<ItemStack> now = boxes();
		for (ItemStack other : others) {
			now.stream().filter(b -> same(b, other)).findFirst().ifPresent(now::remove);
		}
		if (!now.isEmpty()) {
			box = now.getFirst();
			standing = null;
			pilot.walker.cancel();
			return end(Packer.empty(box) ? Hands.Result.FAILED : Hands.Result.DONE);
		}
		if (boxAt(spot)) {
			enter(Step.TAKE);
			return Hands.Result.BUSY;
		}
		if (pilot.walker.active()) {
			pilot.walker.tick();
			return Hands.Result.BUSY;
		}
		ItemEntity item = terrain.level.getEntitiesOfClass(ItemEntity.class, new AABB(spot).inflate(6), e -> e.isAlive() && Packer.box(e.getItem())).stream()
				.min(Comparator.comparingDouble(e -> e.distanceToSqr(Vec3.atCenterOf(spot)))).orElse(null);
		if (item == null) {
			if (++waited > APPEARS + 2 * arm.answer()) {
				bag.resync();
				pilot.say("My shulker box is gone. It should be near " + spot.toShortString() + ".");
				standing = null;
				return end(Hands.Result.FAILED);
			}
			return Hands.Result.BUSY;
		}
		waited = 0;
		if (ticks > GRAB_LIMIT) {
			pilot.say("I can't get at my shulker box. It lies at " + item.blockPosition().toShortString() + " and will be gone in a minute.");
			standing = null;
			return end(Hands.Result.FAILED);
		}
		if (ticks % COMES == 0) {
			BlockPos near = beside(terrain, item);
			if (near != null) {
				pilot.walker.start(PathSearch.at(near), false, null);
			}
		}
		return Hands.Result.BUSY;
	}

	/** Where to stand to pick it up. It may lie on an anvil or a chest. */
	static BlockPos beside(Terrain terrain, ItemEntity item) {
		BlockPos best = null;
		double closest = PICKED_UP_FROM;
		BlockPos pos = item.blockPosition();
		for (BlockPos near : BlockPos.betweenClosed(pos.offset(-1, -1, -1), pos.offset(1, 1, 1))) {
			double away = Math.max(Math.abs(near.getX() + 0.5 - item.getX()), Math.abs(near.getZ() + 0.5 - item.getZ()));
			if (away < closest && terrain.passable(near) && terrain.passable(near.above()) && terrain.floor(near.below())) {
				closest = away;
				best = near.immutable();
			}
		}
		return best;
	}

	// ---- Where ----

	private boolean empty(BlockPos cell) {
		return terrain.state(cell).getCollisionShape(terrain.level, cell).isEmpty();
	}

	/**
	 * Above the player's head if possible, so that it drops into their hands when it is dug up again. From beside them it may roll away. Then
	 * better behind them, because the endermen come down in front.
	 */
	BlockPos place() {
		BlockPos feet = player.blockPosition();
		Vec3 view = Vec3.directionFromRotation(0, player.getYRot());
		BlockPos best = null;
		double least = Double.MAX_VALUE;
		for (BlockPos near : BlockPos.betweenClosed(feet.offset(-1, 0, -1), feet.offset(1, 2, 1))) {
			BlockPos cell = near.immutable();
			Direction side = side(cell);
			if (bad.contains(cell) || side == null || !fits(cell)) {
				continue;
			}
			Vec3 to = Vec3.atCenterOf(cell).subtract(player.getEyePosition());
			boolean busy = !terrain.level.getEntities(player, new AABB(cell), e -> e.isAlive() && !(e instanceof ItemEntity)).isEmpty();
			double worse = (cell.getX() == feet.getX() && cell.getZ() == feet.getZ() ? -5 : 0) + view.dot(to) + 0.5 * (cell.getY() - feet.getY()) + (cell.getX() != feet.getX() && cell.getZ() != feet.getZ() ? 0.3 : 0) + (busy ? 10 : 0);
			if (worse < least) {
				best = cell;
				least = worse;
				lid = side;
			}
		}
		return best;
	}

	/** Which way the lid can open. */
	private Direction side(BlockPos cell) {
		if (empty(cell.above())) {
			return Direction.UP;
		}
		for (Direction side : Direction.Plane.HORIZONTAL) {
			if (empty(cell.relative(side))) {
				return side;
			}
		}
		return empty(cell.below()) ? Direction.DOWN : null;
	}

	private boolean fits(BlockPos cell) {
		AABB room = new AABB(cell);
		if (!terrain.state(cell).isAir() || player.getBoundingBox().intersects(room)) {
			return false;
		}
		for (Direction side : Direction.values()) {
			BlockState beside = terrain.state(cell.relative(side));
			if (beside.getBlock() instanceof HopperBlock && beside.getValue(HopperBlock.FACING) == side.getOpposite()) {
				return false;
			}
		}
		// Farms collect their pearls with hoppers, and those would empty the box, or swallow it when it is dug up again.
		for (Entity cart : terrain.level.getEntities(player, room.expandTowards(0, -DEEP, 0), e -> e instanceof MinecartHopper)) {
			if (cart.isAlive()) {
				return false;
			}
		}
		for (int down = 1; down <= DEEP; down++) {
			BlockPos below = cell.below(down);
			if (terrain.state(below).getBlock() instanceof HopperBlock) {
				return false;
			}
			if (!empty(below)) {
				// It must not end up lower than the player stands.
				return below.getY() >= player.blockPosition().getY() - 1 && !(terrain.state(below.below()).getBlock() instanceof HopperBlock);
			}
			if (terrain.liquid(below)) {
				return false;
			}
		}
		return false;
	}
}
