package taskpilot;

import java.util.List;
import java.util.function.BooleanSupplier;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.Difficulty;
import net.minecraft.world.phys.AABB;

/**
 * When monsters have hurt the player badly: digs a hole three deep, closes it overhead, eats and heals in there, and comes
 * out again. The hole is filled in on the way up. After SchematicPilot's Shelter.
 * When several zombies are coming, it goes two blocks up instead, before they arrive. Too late for that, it digs in as well,
 * and hits them from in there.
 */
final class Shelter {
	private enum Stage { NONE, RISE, PERCH, WALK, DIG, CLOSE, SIT, OPEN, CLIMB, SLIP }

	/** Only switched off to see what happens without them. */
	static boolean perches = true;
	static boolean lidFirst = true;
	static boolean holdsOut = true;
	static boolean hitsUp = true;
	/** From this high up zombies can be hit and can't hit back. */
	private static final int UP = 2;
	/** From this far away creepers don't go off. */
	private static final int UP_FROM_CREEPERS = 3;
	private static final double CREEPER_NEAR = 7;
	/** With zombies in the way of the first block it doesn't work, and then the hole is the better chance. */
	private static final int RISE_LIMIT = 60;
	/** Once it is that high it only has to come down on the last block. */
	private static final int LANDING = 30;
	private static final double PERCH_CLEAR = 8;
	private static final int DEPTH = 3;
	private static final float HURT = 10;
	/** The same with several monsters around, because then it goes fast. */
	private static final float HURT_BY_MANY = 14;
	private static final float HEALED = 18;
	/** How far to go for a good place. */
	private static final int RADIUS = 10;
	/** Whatever is this close when it sets off would be there again before the hole is dug, so it goes this much further away. */
	private static final double CLOSE = 5;
	private static final double AWAY = 7;
	private static final int WORK_LIMIT = 600;
	private static final int CLOSE_LIMIT = 100;
	/** For this long the lid comes before hitting whatever has jumped in. */
	private static final int LID_FIRST = 40;
	/** After this long the lid is really there. */
	private static final int LID_HOLDS = 60;
	private static final int SIT_LIMIT = 3600;
	private static final double LEAVE_CLEAR = 10;
	/** Monsters that stay around are not waited for any longer than this. */
	private static final int LINGER = 600;
	private static final int RETRY = 300;
	/** For this long after it could not get up out of their reach it goes for a hole at once, instead of when it is badly hurt. */
	private static final int OVERRUN = 100;
	/** Beside a spawner there would be no end to hitting through the lid. */
	private static final int UNDER_LIMIT = 2400;
	/** Something this close to the lid would be in the hole before the player is out of it. */
	private static final double AT_THE_LID = 6;
	/** What it keeps away from when it comes out somewhere else. */
	private static final double AROUND = 16;

	private final Terrain terrain;
	private final Bag bag;
	private final Controls controls;
	private final Guard guard;
	private final Hands hands;
	private final Walker walker;
	private final BooleanSupplier canHeal;
	private final BooleanSupplier eat;
	/** The same without waiting to get hungry. */
	private final BooleanSupplier meal;

	private Task task;
	private Stage stage = Stage.NONE;
	/** The place at ground level over the hole. */
	private BlockPos hole;
	/** Where to stand on the blocks it put up. */
	private BlockPos top;
	private int raised;
	private int clock;
	private int retryAt;
	private int perchAt;
	private int spent;
	private int closing;
	private int sat;
	private int calm;
	private int overrun;
	private int under;

	Shelter(Terrain terrain, Bag bag, Controls controls, Guard guard, BooleanSupplier canHeal, BooleanSupplier eat, BooleanSupplier meal) {
		this.terrain = terrain;
		this.bag = bag;
		this.controls = controls;
		this.guard = guard;
		this.canHeal = canHeal;
		this.eat = eat;
		this.meal = meal;
		this.hands = new Hands(terrain, bag, controls);
		this.walker = new Walker(terrain, bag, controls, hands);
	}

	/** Far enough down that a fight is over and getting closed in comes first. On the way out, fighting would only stop every jump halfway. */
	boolean dugIn() {
		return stage == Stage.CLIMB || (stage != Stage.NONE && stage != Stage.WALK && !up() && below());
	}

	/** Fighting on the ground would only keep it from getting up there. */
	boolean up() {
		return stage == Stage.RISE || stage == Stage.PERCH;
	}

	/** Several zombies are coming, and there is still time to get out of their reach. */
	boolean swarmed(Task current) {
		return perches && stage == Stage.NONE && current.digsIn() && clock >= perchAt && terrain.level.getDifficulty() != Difficulty.PEACEFUL
				&& terrain.player.onGround() && guard.swarm() && !exposed() && bag.count(Bag::scaffold) >= UP_FROM_CREEPERS;
	}

	/** Up there everything that shoots has a clear view. */
	private boolean exposed() {
		return terrain.player.getHealth() <= HURT_BY_MANY && guard.shotAt();
	}

	private boolean below() {
		return terrain.player.getY() < hole.getY() - 0.5;
	}

	/** The hole below ground level, where something may have jumped in after the player. */
	private AABB inside() {
		return new AABB(hole.below()).minmax(new AABB(hole.below(DEPTH)));
	}

	/** Nothing can get at the player in there. */
	boolean closed() {
		return stage == Stage.SIT && terrain.floor(hole.below()) && !guard.within(inside());
	}

	/** It wants to go in or is in there, so this is no time for going after anything. */
	boolean needed(Task current) {
		if (stage != Stage.NONE) {
			return true;
		}
		float health = terrain.player.getHealth();
		boolean hurt = health <= HURT_BY_MANY && (health <= HURT ? guard.threatened() : guard.many());
		return current.digsIn() && clock >= retryAt && terrain.level.getDifficulty() != Difficulty.PEACEFUL
				&& (hurt || clock < overrun && guard.swarm()) && canHeal.getAsBoolean();
	}

	String status() {
		return switch (stage) {
			case NONE -> null;
			case RISE, PERCH -> "fighting from up here";
			case WALK, DIG, CLOSE -> "digging in to heal";
			case SIT -> "healing in a closed hole";
			case OPEN, CLIMB -> "coming out again";
			case SLIP -> "coming out somewhere else";
		};
	}

	/** Returns true while the task has to wait. */
	boolean tick(Task current) {
		task = current;
		clock++;
		boolean swarmed = swarmed(current);
		if (stage == Stage.NONE && !swarmed && !needed(current)) {
			return false;
		}
		// The task's rules are for its own work. Here any natural ground will do, but never the stairs or what was built.
		Terrain.Rules rules = terrain.rules();
		boolean soft = terrain.soft;
		BlockPos from = terrain.feet();
		terrain.use(new Terrain.Rules(p -> false, this::keeps, p -> p.distSqr(from) <= RADIUS * RADIUS, Terrain.SAFE_DROP));
		try {
			if (swarmed) {
				Pilot.debug("zombies are coming, going up at " + terrain.player.getHealth() + " health");
				raised = 0;
				rise(from, guard.creeper(PERCH_CLEAR) ? UP_FROM_CREEPERS : UP);
			} else if (stage == Stage.NONE) {
				Pilot.debug("looking for a place to dig in at " + terrain.player.getHealth() + " health");
				stage = Stage.WALK;
				overrun = 0;
				under = 0;
				spent = 0;
				List<BlockPos> close = guard.close(CLOSE);
				walker.start(PathSearch.within(pos -> good(pos) && close.stream().allMatch(foe -> foe.distSqr(pos) >= AWAY * AWAY), from), true, null);
			}
			return act();
		} finally {
			terrain.use(rules);
			terrain.soft = soft;
		}
	}

	private boolean act() {
		if (stage != Stage.SIT && stage != Stage.PERCH && ++spent > WORK_LIMIT) {
			return giveUp();
		}
		if ((stage == Stage.OPEN || stage == Stage.CLIMB) && below() && terrain.player.hurtTime > 0 && terrain.player.getHealth() <= HURT_BY_MANY
				&& canHeal.getAsBoolean()) {
			Pilot.debug("back down at " + terrain.player.getHealth() + " health");
			walker.cancel();
			stage = Stage.DIG;
			spent = 0;
		}
		if ((stage == Stage.CLOSE || stage == Stage.SIT) && terrain.player.onGround() && !down()) {
			// The server has put back a block on the way down, and the player with it.
			Pilot.debug("not all the way down any more, digging in again");
			controls.use = false;
			spent = stage == Stage.SIT && sat >= LID_HOLDS ? 0 : spent;
			stage = Stage.DIG;
		}
		if (stage != Stage.SIT && dugIn() && !guard.within(inside())) {
			// With what is in hand, because that is needed for digging and climbing.
			guard.aura.strike(false, true);
		}
		switch (stage) {
			case RISE -> {
				Hands.Result result = walker.tick();
				if (result == Hands.Result.DONE) {
					stage = Stage.PERCH;
					sat = 0;
					calm = 0;
				} else if (result == Hands.Result.FAILED || spent > (terrain.player.getY() > top.getY() - 0.5 ? RISE_LIMIT + LANDING : RISE_LIMIT)) {
					comeDown("could not get up there", true);
					overrun = holdsOut ? clock + OVERRUN : 0;
				}
			}
			case PERCH -> perch();
			case WALK -> {
				Hands.Result result = walker.tick();
				if (result == Hands.Result.FAILED) {
					return giveUp();
				}
				if (result == Hands.Result.DONE) {
					hole = terrain.feet();
					if (!good(hole)) {
						return giveUp();
					}
					stage = Stage.DIG;
				}
			}
			case DIG -> {
				return dig();
			}
			case CLOSE -> {
				// With a crowd behind, the next one jumps in before the last is dead. Those inside don't keep the lid off.
				if (lidFirst && closing < LID_FIRST && guard.nobody(hole.below()) || !struggle()) {
					close();
				}
			}
			case SIT -> {
				if (!struggle() && !hitUp()) {
					sit();
				}
			}
			case OPEN -> {
				if (terrain.passable(hole.below()) || hands.dig(hole.below()) == Hands.Result.FAILED) {
					stage = Stage.CLIMB;
					walker.start(PathSearch.at(hole), true, Bag::scaffold);
				}
			}
			case CLIMB -> {
				if (guard.clear(inside())) {
					return true;
				}
				if (walker.tick() != Hands.Result.BUSY) {
					// The hole is filled in now, and that is how it stays.
					for (int i = 1; i <= DEPTH; i++) {
						terrain.placed.remove(hole.below(i));
					}
					finish();
				}
			}
			case SLIP -> {
				if (terrain.player.hurtTime > 0) {
					// It has come out into something else. The lid is no use any more.
					finish();
					return true;
				}
				Hands.Result result = walker.tick();
				if (result == Hands.Result.DONE) {
					finish();
				} else if (result == Hands.Result.FAILED) {
					stage = Stage.OPEN;
				}
			}
			default -> { }
		}
		return true;
	}

	private void rise(BlockPos from, int blocks) {
		top = from.above(blocks);
		raised += blocks;
		stage = Stage.RISE;
		spent = 0;
		walker.start(PathSearch.at(top), true, Bag::scaffold);
	}

	/** Hits everything that comes to the foot of the blocks, and heals before it goes on. */
	private void perch() {
		if (terrain.player.getY() < top.getY() - 0.5) {
			comeDown("no longer up there", false);
			return;
		}
		if (raised < UP_FROM_CREEPERS && guard.creeper(CREEPER_NEAR) && bag.count(Bag::scaffold) > 0) {
			rise(top, UP_FROM_CREEPERS - raised);
			return;
		}
		if (guard.clear(terrain.player.getBoundingBox().inflate(3).expandTowards(0, -1, 0))) {
			calm = 0;
			return;
		}
		if (exposed()) {
			comeDown("too many arrows", true);
			return;
		}
		boolean quiet = guard.close(PERCH_CLEAR).isEmpty();
		boolean heals = terrain.player.getHealth() < HEALED && canHeal.getAsBoolean();
		if (++sat > SIT_LIMIT || (quiet ? !heals : ++calm > LINGER)) {
			comeDown("done", !quiet);
		} else if (heals) {
			eat.getAsBoolean();
		}
	}

	/** notAgain: something is still there, so it has to be dealt with in another way. */
	private void comeDown(String why, boolean notAgain) {
		Pilot.debug("up on blocks: " + why + ", " + terrain.player.getHealth() + " health at " + terrain.feet());
		perchAt = notAgain ? clock + RETRY : clock;
		controls.use = false;
		finish();
	}

	private boolean giveUp() {
		Pilot.debug("no shelter: gave up at " + stage);
		retryAt = clock + RETRY;
		finish();
		return false;
	}

	private void finish() {
		stage = Stage.NONE;
		walker.cancel();
	}

	private boolean dig() {
		if (!terrain.player.onGround()) {
			if (terrain.mason != null && terrain.player.getY() < hole.getY() - DEPTH + 1 && open()) {
				// On the way down the last block already, so the lid is on when it lands.
				stage = Stage.CLOSE;
				closing = 0;
				close();
			}
			return true;
		}
		if (Math.abs(terrain.player.getX() - hole.getX() - 0.5) > 1.2 || Math.abs(terrain.player.getZ() - hole.getZ() - 0.5) > 1.2) {
			// A fight led away from here.
			finish();
			return true;
		}
		for (int i = 1; i <= DEPTH; i++) {
			BlockPos cell = hole.below(i);
			if (!terrain.passable(cell)) {
				return !walker.center(hole, 0.2) || hands.dig(cell) != Hands.Result.FAILED || giveUp();
			}
		}
		if (!down()) {
			// Still standing on the rim.
			walker.center(hole, 0.1);
			return true;
		}
		stage = Stage.CLOSE;
		closing = 0;
		return true;
	}

	private boolean down() {
		return terrain.player.getY() <= hole.getY() - DEPTH + 0.2;
	}

	private boolean open() {
		for (int i = 1; i <= DEPTH; i++) {
			if (!terrain.passable(hole.below(i))) {
				return false;
			}
		}
		return true;
	}

	/** On the way out somewhere else, the ground between the hole and those standing on it stays as it is. */
	private boolean keeps(BlockPos pos) {
		return task.keeps(pos) || stage == Stage.SLIP && pos.getY() >= hole.getY() - 1
				&& Math.abs(pos.getX() - hole.getX()) < AT_THE_LID && Math.abs(pos.getZ() - hole.getZ()) < AT_THE_LID;
	}

	/** Deals with whatever has come in after the player. With a crowd in there, eating keeps the player alive for longer than hitting. */
	private boolean struggle() {
		if (!holdsOut) {
			return guard.clear(inside());
		}
		return guard.within(inside()) && ((terrain.player.isUsingItem() || terrain.player.getHealth() <= HURT_BY_MANY) && meal.getAsBoolean() || guard.clear(inside()));
	}

	/** Under a closed lid nothing can hit back, and whatever waits up there would still be there later. */
	private boolean hitUp() {
		boolean eats = terrain.player.isUsingItem() || terrain.player.getHealth() < HEALED && terrain.player.getFoodData().getFoodLevel() < Pilot.HEALS_FROM && canHeal.getAsBoolean();
		if (!holdsOut || !hitsUp || eats || under >= UNDER_LIMIT || !closed() || !guard.aura.throughLid()) {
			return false;
		}
		if (under++ == 0) {
			Pilot.debug("hitting them through the lid");
		}
		calm = 0;
		return true;
	}

	private void close() {
		BlockPos roof = hole.below();
		if (!terrain.floor(roof) && ++closing <= CLOSE_LIMIT) {
			if (terrain.mason == null || (!terrain.mason.lay(List.of(roof)) && terrain.player.onGround())) {
				hands.fill(roof, Bag::scaffold);
			}
			return;
		}
		// Even without a lid it is better than standing outside.
		Pilot.debug("dug in at " + hole.below(DEPTH) + ", closed: " + terrain.floor(roof) + ", health " + terrain.player.getHealth());
		if (terrain.floor(roof)) {
			terrain.placed.add(roof);
		}
		stage = Stage.SIT;
		sat = 0;
		calm = 0;
	}

	private void sit() {
		// The player's own game shows a block at once, and takes it back when the server had none of it.
		if (terrain.floor(hole.below())) {
			if (sat >= LID_HOLDS) {
				closing = 0;
			}
		} else if (closing <= CLOSE_LIMIT) {
			Pilot.debug("the lid is gone, closing the hole again");
			stage = Stage.CLOSE;
			return;
		}
		if (++sat < SIT_LIMIT && terrain.player.getHealth() < HEALED && canHeal.getAsBoolean()) {
			eat.getAsBoolean();
			calm = 0;
			return;
		}
		if (guard.quiet(LEAVE_CLEAR) || ++calm > LINGER) {
			List<BlockPos> foes = guard.around(AROUND);
			boolean waiting = holdsOut && foes.stream().anyMatch(foe -> foe.distSqr(hole) <= AT_THE_LID * AT_THE_LID);
			Pilot.debug("coming out with " + terrain.player.getHealth() + " health after " + sat + " ticks" + (waiting ? ", but not into those above" : ""));
			controls.use = false;
			stage = waiting ? Stage.SLIP : Stage.OPEN;
			spent = 0;
			if (waiting) {
				// Through the rock, with the lid still on.
				walker.start(PathSearch.within(pos -> pos.distSqr(hole) >= AWAY * AWAY && foes.stream().allMatch(foe -> foe.distSqr(pos) >= AWAY * AWAY), hole.below(DEPTH)), true, null);
			}
		}
	}

	/** Solid natural ground on all sides. */
	private boolean good(BlockPos pos) {
		if (!terrain.passable(pos) || !terrain.passable(pos.above()) || !wall(pos.below(DEPTH + 1))) {
			return false;
		}
		for (int i = 1; i <= DEPTH; i++) {
			BlockPos cell = pos.below(i);
			if (!wall(cell) || !terrain.mayBreak(cell)) {
				return false;
			}
			for (Direction side : Direction.Plane.HORIZONTAL) {
				if (!wall(cell.relative(side))) {
					return false;
				}
			}
		}
		return true;
	}

	private boolean wall(BlockPos pos) {
		return terrain.floor(pos) && terrain.supports(pos);
	}
}
