package taskpilot;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Predicate;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.ShulkerBoxMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;

/**
 * Packs what a trip through the End brings into shulker boxes the player carries: puts one down on firm ground, fills it and
 * takes it along again. Packer does the same for what is dug out of the ground, but it aims and walks like a player, and here
 * the head has to stay down and a step to the side can lead into the void.
 */
final class EndPack {
	private enum Step { NONE, PUT, FILL, TAKE, FETCH }

	private static final int BOX_SLOTS = 27;
	private static final int PUT_LIMIT = 400;
	private static final int FILL_LIMIT = 400;
	private static final int TAKE_LIMIT = 1200;
	/** How long the box may take to show up as an item. */
	private static final int APPEARS = 100;
	private static final int SETTLE = 8;
	private static final int CLICKS = 60;
	private static final int CLICK_AGAIN = 30;
	private static final int BAG_SLOTS = 36;
	/** So many holes around the box it would rather fill up than look for a better place. */
	private static final int FEW = 2;
	private static final double FETCH_FROM = 8;
	private static final int DROP_AGAIN = 60;

	private final EndTask task;
	private final Pilot pilot;
	private final Terrain terrain;
	private final Bag bag;
	private final EndHands arm;
	private final EndWalk walk;
	private final EndMemory memory;
	private Step step = Step.NONE;
	private BlockPos spot;
	private int ticks;
	private int waited;
	private int settle;
	private int clicks;
	/** How many boxes the player had with them before this one was put down. */
	private int had;
	/** Something went into the box that is out now, or into any since it began. */
	private boolean moved;
	private boolean any;
	private boolean walked;

	EndPack(EndTask task, Pilot pilot, EndHands arm, EndWalk walk, EndMemory memory) {
		this.task = task;
		this.pilot = pilot;
		this.terrain = pilot.terrain;
		this.bag = pilot.bag;
		this.arm = arm;
		this.walk = walk;
		this.memory = memory;
	}

	// ---- Which boxes ----

	static List<ItemStack> contents(ItemStack box) {
		var contents = box.get(DataComponents.CONTAINER);
		return contents == null ? List.of() : contents.nonEmptyItemCopyStream().toList();
	}

	/** Packed on a trip like this: nothing but loot, and a shell or an elytra with it. A box with anything else is the player's. */
	static boolean ours(ItemStack stack) {
		if (!Packer.box(stack)) {
			return false;
		}
		List<ItemStack> in = contents(stack);
		return in.stream().anyMatch(EndPack::mark) && in.stream().allMatch(EndTask::prize);
	}

	/** Only with one of these in it can it tell the box from the player's own later. */
	static boolean mark(ItemStack stack) {
		return EndTask.shell(stack) || EndTask.elytra(stack);
	}

	/** What a stack is, enchantments and contents included, but not how worn it is. */
	static String kind(ItemStack stack) {
		StringBuilder text = new StringBuilder(Bag.id(stack));
		stack.getEnchantments().entrySet().stream().map(e -> "," + e.getKey().getRegisteredName() + e.getIntValue()).sorted().forEach(text::append);
		List<ItemStack> in = Packer.box(stack) ? contents(stack) : List.of();
		if (!in.isEmpty()) {
			text.append(",").append(Integer.toHexString(String.join(";", in.stream().map(s -> Bag.id(s) + s.getCount()).toList()).hashCode()));
		}
		return text.toString();
	}

	/** Packed on this trip, not brought along. */
	boolean packed(ItemStack stack) {
		return ours(stack) && !memory.own.containsKey(kind(stack));
	}

	private boolean begun(ItemStack stack) {
		return packed(stack) && hasRoom(stack);
	}

	static boolean hasRoom(ItemStack box) {
		return contents(box).size() < BOX_SLOTS;
	}

	/** Boxes in the bag that it may fill. */
	int boxes() {
		return bag.count(s -> Packer.empty(s) || begun(s));
	}

	/** One that has something in it already goes first. */
	private boolean next(ItemStack stack) {
		return bag.count(this::begun) > 0 ? begun(stack) : Packer.empty(stack);
	}

	/** Whether there is loot in the bag, and a box in the bag for it. */
	boolean ready() {
		return boxes() > 0 && bag.count(task::packs) > 0 && (bag.count(this::begun) > 0 || bag.count(s -> task.packs(s) && mark(s)) > 0);
	}

	// ---- Packing ----

	boolean busy() {
		return step != Step.NONE;
	}

	/** With the box open. */
	boolean filling() {
		return step == Step.FILL && terrain.player.containerMenu instanceof ShulkerBoxMenu;
	}

	void start() {
		had = bag.count(Packer::box);
		spot = null;
		moved = false;
		any = false;
		walked = false;
		enter(Step.PUT);
	}

	/** Goes for the box that was still out when the last trip was stopped. Returns false when there is nothing at that place. */
	boolean recover() {
		spot = memory.box;
		if (!boxAt(spot) && lying(spot) == null) {
			memory.box = null;
			memory.save();
			return false;
		}
		had = bag.count(Packer::box) + 1;
		moved = true;
		enter(boxAt(spot) ? Step.TAKE : Step.FETCH);
		return true;
	}

	private void enter(Step next) {
		Pilot.debug("end packing: " + next + " at " + (spot == null ? "?" : spot.toShortString()) + ", boxes " + bag.count(Packer::box) + " of " + had + ", free slots " + bag.freeSlots());
		step = next;
		ticks = 0;
		waited = 0;
		settle = 0;
		clicks = 0;
		walk.cancel();
	}

	private boolean boxAt(BlockPos pos) {
		return pos != null && terrain.state(pos).is(BlockTags.SHULKER_BOXES);
	}

	/** Call every tick while no window is open. DONE: the box is back in the bag. */
	Hands.Result tick() {
		ticks++;
		if (walk.active()) {
			walk.tick();
			return Hands.Result.BUSY;
		}
		return switch (step) {
			case PUT -> put();
			case FILL -> open();
			case TAKE -> take();
			case FETCH -> fetch();
			case NONE -> Hands.Result.DONE;
		};
	}

	private Hands.Result end(Hands.Result result) {
		Pilot.debug("end packing is over: " + result + ", boxes " + bag.count(Packer::box) + " of " + had);
		step = Step.NONE;
		walk.cancel();
		if (memory.box != null && !boxAt(memory.box)) {
			memory.box = null;
			memory.save();
		}
		return result;
	}

	/** With every slot full the box would stay lying there. Blocks there are more of. */
	private void drop() {
		if (terrain.player.containerMenu != terrain.player.inventoryMenu || ++waited % DROP_AGAIN != 1) {
			return;
		}
		int least = -1;
		for (int i = 0; i < BAG_SLOTS; i++) {
			ItemStack stack = terrain.player.getInventory().getItem(i);
			if (EndHands.block(stack) && (least < 0 || stack.getCount() < terrain.player.getInventory().getItem(least).getCount())) {
				least = i;
			}
		}
		if (least >= 0) {
			Minecraft.getInstance().gameMode.handleContainerInput(terrain.player.inventoryMenu.containerId, least < 9 ? least + BAG_SLOTS : least, 1, ContainerInput.THROW, terrain.player);
		}
	}

	private Hands.Result put() {
		walk.stand();
		if (boxAt(spot)) {
			enter(Step.FILL);
			return Hands.Result.BUSY;
		}
		if (ticks > PUT_LIMIT) {
			return end(Hands.Result.FAILED);
		}
		if (spot == null || !arm.reaches(spot) || !free(spot)) {
			spot = place();
			if (!walked && (spot == null || holes(spot).size() > FEW)) {
				// On a stair or at the edge of a tower. A few steps further on there mostly is a floor.
				walked = true;
				walk.go(firm, task.spare(), EndWay.PLACE);
				spot = null;
			} else if (spot == null) {
				return end(Hands.Result.FAILED);
			}
			return Hands.Result.BUSY;
		}
		if (!task.calm()) {
			return Hands.Result.BUSY;
		}
		if (bag.count(this::next) == 0) {
			return end(Hands.Result.FAILED);
		}
		// Nothing is put down where it could fall further once it is dug up again.
		List<BlockPos> holes = holes(spot);
		if (!holes.isEmpty()) {
			if (arm.blocks() < holes.size()) {
				return end(Hands.Result.FAILED);
			}
			for (BlockPos hole : holes) {
				EndHands.Put put = arm.place(hole);
				if (put == EndHands.Put.SENT || put == EndHands.Put.SWITCHING) {
					break;
				}
			}
			return Hands.Result.BUSY;
		}
		if (arm.put(spot, this::next, Direction.UP) == EndHands.Put.SENT) {
			// Before the answer: it can be stopped in between.
			memory.box = spot;
			memory.save();
		}
		return Hands.Result.BUSY;
	}

	private Hands.Result open() {
		if (!boxAt(spot)) {
			// The server took it back, or something blew it up.
			enter(Step.FETCH);
		} else if (ticks > FILL_LIMIT) {
			enter(Step.TAKE);
		} else if (!arm.reaches(spot)) {
			walk.go(EndWay.reach(new AABB(spot), 3.5), arm.blocks(), EndWay.PLACE);
		} else if (walk.standUpright() && ++waited % CLICK_AGAIN == 5) {
			settle = 0;
			pilot.boxes.expect(spot);
			arm.use(spot, Direction.UP);
		}
		return Hands.Result.BUSY;
	}

	/** Every tick while the box is open. */
	void fill() {
		if (++settle < SETTLE || !pilot.boxes.ready()) {
			return;
		}
		Predicate<ItemStack> fits = s -> task.packs(s) && pilot.boxes.roomFor(s);
		List<Slot> slots = pilot.boxes.bagSlots();
		Slot slot = task.once.find(slots, s -> EndTask.shell(s) && fits.test(s));
		if (slot == null) {
			slot = task.once.find(slots, s -> EndTask.elytra(s) && fits.test(s));
		}
		if (slot == null) {
			slot = task.once.find(slots, fits);
		}
		if (slot == null && !task.once.answered()) {
			return;
		}
		if (slot == null || ++clicks > CLICKS) {
			pilot.boxes.close();
			enter(Step.TAKE);
			return;
		}
		ItemStack stack = slot.getItem().copy();
		pilot.boxes.click(slot, 0, ContainerInput.QUICK_MOVE);
		task.once.clicked(slot);
		task.away(stack, stack.getCount() - slot.getItem().getCount());
		moved = true;
	}

	private Hands.Result take() {
		walk.stand();
		if (!boxAt(spot)) {
			enter(Step.FETCH);
		} else if (ticks > TAKE_LIMIT) {
			pilot.say("I can't get at my shulker box at " + spot.toShortString() + " any more. It's still standing there.");
			return end(Hands.Result.FAILED);
		} else if (!arm.reaches(spot)) {
			walk.go(EndWay.reach(new AABB(spot), 3), arm.blocks(), EndWay.PLACE);
		} else if (bag.freeSlots() == 0) {
			drop();
		} else {
			arm.dig(spot);
		}
		return Hands.Result.BUSY;
	}

	private ItemEntity lying(BlockPos near) {
		return terrain.level.getEntitiesOfClass(ItemEntity.class, new AABB(near).inflate(FETCH_FROM).expandTowards(0, -EndWalk.FAR_DOWN, 0),
				e -> e.isAlive() && Packer.box(e.getItem())).stream().min(Comparator.comparingDouble(e -> e.distanceToSqr(terrain.player))).orElse(null);
	}

	private Hands.Result fetch() {
		walk.stand();
		if (bag.count(Packer::box) >= had) {
			any |= moved;
			if (moved && ready()) {
				// That one is full, and there is more.
				moved = false;
				spot = null;
				memory.box = null;
				enter(Step.PUT);
				return Hands.Result.BUSY;
			}
			return end(any ? Hands.Result.DONE : Hands.Result.FAILED);
		}
		if (boxAt(spot)) {
			enter(Step.TAKE);
			return Hands.Result.BUSY;
		}
		ItemEntity item = lying(spot);
		if (item == null) {
			if (++waited > APPEARS + 2 * arm.answer()) {
				bag.resync();
				pilot.say("My shulker box is gone. It should be near " + spot.toShortString() + ".");
				return end(Hands.Result.FAILED);
			}
			return Hands.Result.BUSY;
		}
		waited = 0;
		if (ticks > TAKE_LIMIT) {
			pilot.say("I can't get at my shulker box, it lies at " + item.blockPosition().toShortString() + ".");
			return end(Hands.Result.FAILED);
		}
		if (item.getDeltaMovement().y > -0.3 && !EndWay.item(item.position()).there(walk.anchor())) {
			walk.go(EndWay.item(item.position()), arm.blocks(), EndWay.PLACE);
		}
		return Hands.Result.BUSY;
	}

	// ---- Where ----

	private boolean open(BlockPos cell) {
		return terrain.state(cell).canBeReplaced();
	}

	/** Room for the box and its lid, and either a floor or nothing below it. */
	private boolean free(BlockPos cell) {
		return terrain.state(cell).isAir() && terrain.state(cell.above()).isAir() && (walk.floor(cell.below()) || open(cell.below()));
	}

	/** Around the box and under it: where something that drops there could fall further down. */
	private List<BlockPos> holes(BlockPos cell) {
		List<BlockPos> holes = new ArrayList<>();
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				BlockPos beside = cell.offset(dx, 0, dz);
				if (open(beside) && open(beside.below())) {
					holes.add(beside.below());
				}
			}
		}
		return holes;
	}

	private BlockPos place() {
		BlockPos feet = walk.anchor();
		return Direction.Plane.HORIZONTAL.stream().map(feet::relative).filter(this::free).min(Comparator.comparingInt(p -> holes(p).size())).orElse(null);
	}

	private final EndWay.Goal firm = new EndWay.Goal() {
		@Override
		public boolean there(BlockPos feet) {
			return Direction.Plane.HORIZONTAL.stream().map(feet::relative).anyMatch(p -> free(p) && holes(p).isEmpty());
		}

		@Override
		public double left(int x, int y, int z) {
			return 0;
		}
	};
}
