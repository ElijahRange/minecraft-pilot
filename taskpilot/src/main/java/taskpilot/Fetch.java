package taskpilot;

import java.util.List;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;

/** After dying: goes back to where it happened, picks everything up and puts the armour back on. */
final class Fetch extends Task {
	/** Things on the ground vanish 5 minutes after someone is near them, so there is no point in taking much longer. */
	private static final int TIME_LIMIT = 9000;
	private static final double TOO_FAR = 500;
	private static final double RADIUS = 12;
	private static final double HEIGHT = 32;
	private static final int PASSES = 3;
	private static final int KEEP_SCAFFOLD = 64;
	private static final int QUIET = 30;
	private static final int DRESS_LIMIT = 400;
	/** So long nothing may turn up in the bag again. The server gives a piece back when something else has just come into that slot. */
	private static final int DRESSED = 20;
	private static final int FALLEN = 48;
	private static final int TRIES = 4;
	/** Loose stone comes into the bag by itself. For so many ticks it may throw some out to make room for its own things. */
	private static final int CLEARING_LIMIT = 200;
	/** From this try on it may dig in the pit. */
	private static final int DIGS_FROM = 2;
	private static final int ARMING_LIMIT = 400;
	/** As close as that to where it died, it can have picked things up while it respawned. */
	private static final int BESIDE = 10;

	enum End { WORK, LEAVE }

	private enum Step { GO, PICK_UP, DRESS }

	final Area area;
	private final BlockPos spot;
	private final int lost;
	private final Trek trek;
	private AreaTask home;
	private Step step = Step.GO;
	private int ticks;
	private int tries;
	private int quiet;
	private int pass;
	private int clearing;
	private int dressing;
	private int dressed;
	private boolean found;
	private boolean climbed;
	private boolean armed;
	private int arming;
	private End end;

	Fetch(Pilot pilot, Area area, BlockPos spot, int lost) {
		super(pilot);
		pilot.wings.allow();
		this.area = area;
		this.spot = spot;
		this.lost = lost;
		this.trek = new Trek(terrain, walker);
		if (kept()) {
			end = End.WORK;
		} else if (PathSearch.flat(terrain.feet(), spot) > TOO_FAR) {
			leave("I respawned too far away to go back.");
		}
	}

	/** Whether the server lets players keep their things. A few in the bag don't show that, they may have lain beside the bed. */
	private boolean kept() {
		Inventory inventory = terrain.player.getInventory();
		if (inventory.isEmpty()) {
			return false;
		}
		for (EquipmentSlot slot : EquipmentSlot.values()) {
			// Nothing that is picked up gets there by itself.
			if (slot != EquipmentSlot.MAINHAND && !terrain.player.getItemBySlot(slot).isEmpty()) {
				return true;
			}
		}
		return terrain.feet().distManhattan(spot) > BESIDE && everything(inventory) * 2 >= lost;
	}

	/** Every item the player has, worn ones too, without the spare stone and dirt. */
	static int everything(Inventory inventory) {
		int total = 0;
		for (int i = 0; i < inventory.getContainerSize(); i++) {
			ItemStack stack = inventory.getItem(i);
			total += stack.isEmpty() || Bag.junk(stack) ? 0 : stack.getCount();
		}
		return total;
	}

	int lost() {
		return lost;
	}

	/** Null while it is still at it. */
	End end() {
		return end;
	}

	/** Where most of the things are when the player dies again on the way. */
	BlockPos things(BlockPos diedAt) {
		return found ? diedAt : spot;
	}

	/** Things on the ground don't wait. */
	@Override
	boolean digsIn() {
		return false;
	}

	@Override
	boolean longRunning() {
		return true;
	}

	@Override
	String status() {
		return "Going back for your things at " + spot.toShortString();
	}

	private void leave(String why) {
		// They stay where they are for as long as nobody is near, so it is better not to hang around.
		end = End.LEAVE;
		finish(why + " Your things should still be at " + spot.toShortString() + ". They vanish about 5 minutes after you get near them.");
	}

	@Override
	void tick() {
		if (end != null) {
			return;
		}
		if (++ticks > TIME_LIMIT) {
			pilot.say("Getting back to where I died took too long. Your things will be gone by now.");
			end = End.WORK;
			return;
		}
		switch (step) {
			case GO -> go();
			case PICK_UP -> pickUp();
			case DRESS -> dress();
		}
	}

	private void go() {
		if (home == null && area.loaded(terrain) && terrain.loaded(spot)) {
			// Knows the pit, its stairs and the base.
			home = new AreaTask(pilot, area);
			trek.cancel();
			terrain.use(Terrain.Rules.ANYWHERE);
		}
		if (!trek.active() && arming()) {
			return;
		}
		if (!trek.active()) {
			if (tries >= TRIES) {
				if (home != null && home.hasChests()) {
					pilot.say("I couldn't get back to where I died, " + spot.toShortString() + ". Carrying on with what is in the chests.");
					end = End.WORK;
				} else {
					leave("I couldn't get back to where I died.");
				}
				return;
			}
			BlockPos ground = ground();
			if (tries == 1 && home != null && home.passage() != null && !high()) {
				if (byStairs(home.passage(), ground)) {
					return;
				}
				tries++;
			}
			if (home != null) {
				use(tries);
			}
			Pilot.debug("going back to " + ground + ", try " + tries);
			PathSearch.Goal goal = tries < TRIES - 1 ? PathSearch.near(ground) : PathSearch.within(p -> p.distManhattan(ground) <= 6, ground);
			trek.start(high() ? Deep.steep(goal, ground.getY()) : goal, ground, false, tries > 0);
		}
		switch (trek.tick()) {
			case DONE -> {
				found = true;
				step = Step.PICK_UP;
				if (home != null && home.inPit(terrain.feet())) {
					// Some of it may lie behind blocks that are going to be dug anyway.
					use(DIGS_FROM);
				}
			}
			case FAILED -> tries++;
			default -> { }
		}
	}

	private void use(int tries) {
		terrain.use(home.rescue(tries));
		if (home.soft()) {
			terrain.maxDrop = ChunkTask.ANY_DROP;
			terrain.soft = true;
		}
	}

	/** Down the staircase beside the pit, as far as there is one. Returns true while busy. */
	private boolean byStairs(Passage passage, BlockPos ground) {
		if (!passage.active()) {
			if (climbed) {
				return false;
			}
			climbed = true;
			passage.down(ground.getY());
		}
		return passage.tick() == Hands.Result.BUSY;
	}

	/** Came back at a bed in the wall of the pit, maybe far above its floor. */
	private boolean high() {
		return home != null && home.atDeep(terrain.feet());
	}

	/** When there is no safe way down from there, it has to dig one. With bare hands the things would be gone before it gets there. */
	private boolean arming() {
		if (armed || tries < 1 || !high() || home.deepChest() == null) {
			return false;
		}
		terrain.use(home.trip());
		armed = home.supplies().tick() || bag.pickaxeUses() > 0 || ++arming > ARMING_LIMIT;
		if (armed) {
			home.supplies().cancel();
		}
		return !armed;
	}

	/** What was dropped falls to the ground below. */
	private BlockPos ground() {
		if (!terrain.loaded(spot)) {
			return spot;
		}
		BlockPos pos = spot;
		for (int i = 0; i < FALLEN && terrain.passable(pos.below()); i++) {
			pos = pos.below();
		}
		return terrain.passable(pos.below()) ? spot : pos;
	}

	/** Tools, armour and food first, because the ground may be covered in mined stone that fills up the inventory. */
	private void pickUp() {
		float yaw = terrain.player.getYRot();
		if (bag.tossJunk(yaw) || bag.full() && clearing < CLEARING_LIMIT && !gearNear().isEmpty() && bag.clearSlot(yaw)) {
			clearing += bag.full() ? 1 : 0;
			return;
		}
		if (!bag.full() && collect(pass == 1 ? this::worthwhile : Fetch::gear, RADIUS, HEIGHT)) {
			quiet = 0;
		} else if (++quiet > QUIET) {
			quiet = 0;
			retrySkippedItems();
			leftBehind();
			if (++pass >= PASSES) {
				step = Step.DRESS;
			}
		}
	}

	/** What was thrown up onto a ledge is out of reach without. In the pit nothing stays of it. */
	@Override
	protected Predicate<ItemStack> bridge() {
		return home != null && home.inPit(terrain.feet()) ? Bag::scaffold : null;
	}

	private List<ItemEntity> gearNear() {
		return terrain.level.getEntitiesOfClass(ItemEntity.class, terrain.player.getBoundingBox().inflate(RADIUS, HEIGHT, RADIUS), e -> e.isAlive() && gear(e.getItem()));
	}

	private void leftBehind() {
		for (ItemEntity item : gearNear()) {
			BlockPos pos = item.blockPosition();
			Pilot.debug("still lies there after pass " + pass + ": " + Bag.id(item.getItem()) + " at " + item.position() + (item.onGround() ? ", resting" : ", moving " + item.getDeltaMovement())
					+ ", in " + Terrain.id(terrain.state(pos)) + ", below " + Terrain.id(terrain.state(pos.below())) + ", above " + Terrain.id(terrain.state(pos.above())) + ", player at "
					+ terrain.player.position());
		}
	}
	private static boolean gear(ItemStack stack) {
		return stack.isDamageableItem() || Bag.food(stack) || Bag.treasure(stack) || Packer.box(stack);
	}

	private boolean worthwhile(ItemStack stack) {
		return !Bag.junk(stack) || (Bag.scaffold(stack) && bag.count(Bag::scaffold) < KEEP_SCAFFOLD) || (Bag.loose(stack) && bag.count(Bag::loose) == 0);
	}

	/** Using armour from the hand puts it on. */
	private void dress() {
		ItemStack next = ++dressing > DRESS_LIMIT ? ItemStack.EMPTY : armour();
		if (!next.isEmpty()) {
			dressed = 0;
			// Looks up so it isn't used on a block.
			if (bag.equip(s -> s == next) && Controls.turn(terrain.player, terrain.player.getYRot(), -60f)) {
				pilot.controls.use = dressing % 5 == 0;
				if (pilot.controls.use) {
					Pilot.debug("putting on " + Bag.id(next) + ", slot " + terrain.player.getInventory().getSelectedSlot() + ", tick " + dressing);
				}
			}
			return;
		}
		if (dressing <= DRESS_LIMIT && ++dressed < DRESSED) {
			return;
		}
		int back = everything(terrain.player.getInventory());
		pilot.say(back == 0 ? "Your things were gone when I got there." : back >= lost ? "Got all your things back. Carrying on."
				: String.format("Got %,d of your %,d items back, not counting stone and dirt. Carrying on.", back, lost));
		end = End.WORK;
	}

	private ItemStack armour() {
		Inventory inventory = terrain.player.getInventory();
		boolean plate = false;
		for (int i = 0; i < Inventory.INVENTORY_SIZE; i++) {
			plate |= Bag.id(inventory.getItem(i)).endsWith("_chestplate");
		}
		for (int i = 0; i < Inventory.INVENTORY_SIZE; i++) {
			ItemStack stack = inventory.getItem(i);
			var worn = stack.get(DataComponents.EQUIPPABLE);
			if (worn != null && worn.slot().getType() == EquipmentSlot.Type.HUMANOID_ARMOR && worn.swappable()
					&& terrain.player.getItemBySlot(worn.slot()).isEmpty() && !(plate && Wings.elytra(stack))) {
				return stack;
			}
		}
		return ItemStack.EMPTY;
	}
}
