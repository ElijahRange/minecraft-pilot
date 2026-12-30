package schematicpilot;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.Difficulty;
import net.minecraft.world.item.ItemStack;

/** What comes before the work: danger, food and rest. It never hides, day or night: what comes too close gets fought. */
final class Survival {
	private static final float REST_BELOW = 10f;
	private static final float RESTED = 16f;
	private static final int REST_LIMIT = 1200;
	private static final int EAT_BELOW = 14;
	private static final int EAT_LIMIT = 80;
	private static final int STARVING = 6;
	private static final int REGENERATES = 18;
	private static final float LAST = 4;
	/** An iron chestplate, or most of a leather outfit. */
	private static final int ARMOUR = 5;

	private final Pilot pilot;
	private final LocalPlayer player;
	private final Bag bag;
	private final Guard guard;
	final Mender mender;
	private int eating;
	private int resting;
	private int restAgain;
	private boolean fighting;
	/** It was away to get something mended. */
	private boolean mending;
	/** The task had to wait, and the player may be somewhere else by now. */
	private boolean interrupted;

	/** Called away from its work this often in a row at one place, it lets things be for a while. */
	private static final int MAX_CALLS = 12;
	private static final int CALL_GAP = 200;
	private net.minecraft.core.BlockPos post;
	private int calls;
	private int calledAt;
	private int clock;
	private boolean told;
	private String caller = "";

	Survival(Pilot pilot) {
		this.pilot = pilot;
		this.player = pilot.terrain.player;
		this.bag = pilot.bag;
		this.guard = new Guard(pilot);
		this.mender = new Mender(pilot, guard);
	}

	/** Returns true while the task has to wait. */
	boolean tick(Task task) {
		boolean longRunning = task.longRunning();
		clock++;
		if (clock == 1 && longRunning && !task.hurries() && !missing().isEmpty() && pilot.terrain.level.getDifficulty() != Difficulty.PEACEFUL && pilot.terrain.level.dimensionType().hasSkyLight()) {
			pilot.say("I work through the night and fight what comes. For that I should have " + missing() + ".");
		}
		if (refuge(longRunning)) {
			interrupted = true;
			return true;
		}
		mender.save();
		fighting = guard.tick();
		if (fighting) {
			caller = "a fight with " + guard.nearest();
			interrupted = true;
			return true;
		}
		if (longRunning) {
			starve();
		}
		if (eat(longRunning) || longRunning && rest()) {
			return true;
		}
		if (mender.tick(task)) {
			mending = true;
			return true;
		}
		if (mending) {
			mending = false;
			interrupted = false;
			pilot.walker.again();
		}
		if (interrupted) {
			interrupted = false;
			pilot.walker.again();
			count();
		}
		return false;
	}

	/** Called away at every jump of a climb, it never got any higher, for as long as anybody watched. */
	private void count() {
		net.minecraft.core.BlockPos at = player.blockPosition();
		calls = post != null && post.distManhattan(at) <= 2 && clock - calledAt < CALL_GAP ? calls + 1 : 1;
		if (calls == 1) {
			post = at;
		}
		calledAt = clock;
		if (calls >= MAX_CALLS) {
			calls = 0;
			Pilot.debug("called away " + MAX_CALLS + " times in a row at " + at.toShortString() + ", the last time for " + caller + ". It goes on working now");
			guard.leaveAll();
		}
	}

	/** An open window has to be closed now. */
	boolean urgent(Task task) {
		return guard.threatened();
	}

	boolean fighting() {
		return fighting;
	}

	/** Something may still come, now or when it gets dark, and once the work has ended nobody would defend the player. */
	boolean exposed() {
		return pilot.terrain.level.getDifficulty() != Difficulty.PEACEFUL;
	}

	private String missing() {
		List<String> missing = new ArrayList<>();
		if (!bag.hasWeapon()) {
			missing.add("a sword or axe");
		}
		if (player.getArmorValue() < ARMOUR) {
			missing.add("armour on, such as an iron chestplate");
		}
		if (bag.meals(Bag::food) == 0) {
			missing.add("food");
		}
		return String.join(" and ", missing);
	}

	private boolean canHeal() {
		return player.getFoodData().getFoodLevel() >= REGENERATES || bag.meals(Bag::food) > 0 || bag.meals(Bag::lastResort) > 0;
	}

	private void starve() {
		if (player.getHealth() > LAST || canHeal()) {
			told &= player.getHealth() <= REST_BELOW;
		} else if (!told) {
			told = true;
			pilot.trouble("I am badly hurt and have nothing to eat, so I do not heal. Give me some food.");
		}
	}

	/** What it is doing instead of the task, or null. */
	String status() {
		return pilot.wings.aloft() ? "Up in the air to heal" : fleeing > 0 ? "Looking for open sky to get away" : resting > 0 ? "Standing still to heal" : mender.status();
	}

	/** Nothing to fight, to flee from or to heal at this moment. */
	boolean still() {
		return !pilot.wings.aloft() && fleeing == 0 && resting == 0 && !fighting && mender.still();
	}

	/** The job is over. */
	void tidy() {
		mender.tidy();
	}

	void avertEyes() {
		guard.avertEyes();
	}

	/** Under a tree or in a gorge there is a way out into the open. Up from a mine that would take too long. */
	private static final int ROOF = 24;
	private static final int FLEE_LIMIT = 300;
	private static final int NOT_AGAIN = 400;
	private int fleeing;
	private int noRefuge;

	/** Badly hurt, it goes up into the air with the elytra, where nothing can reach it, and heals there. */
	private boolean refuge(boolean longRunning) {
		Terrain terrain = pilot.terrain;
		if (!longRunning || clock < noRefuge || player.getHealth() > REST_BELOW || terrain.level.getDifficulty() == Difficulty.PEACEFUL || !canHeal() || !pilot.wings.ready() || player.isInWater()
				|| terrain.top(terrain.feet()) - terrain.feet().getY() > ROOF || !terrain.level.dimensionType().hasSkyLight()) {
			if (fleeing > 0) {
				pilot.walker.cancel();
				fleeing = 0;
			}
			return false;
		}
		if (player.onGround() && pilot.wings.perch()) {
			pilot.walker.cancel();
			fleeing = 0;
			resting = 0;
			noRefuge = clock + NOT_AGAIN / 4;
			return true;
		}
		if (fleeing == 0) {
			if (pilot.site.test(terrain.feet())) {
				// Not through the walls of the build.
				return false;
			}
			pilot.walker.cancel();
			pilot.walker.start(PathSearch.outside(PathSearch.sky(terrain, pilot.wings::sky), pilot.site), terrain.abroad, Bag::scaffold);
		}
		if (++fleeing > FLEE_LIMIT || !pilot.walker.active() || pilot.walker.tick() == Hands.Result.FAILED) {
			pilot.walker.cancel();
			fleeing = 0;
			noRefuge = clock + NOT_AGAIN;
			return false;
		}
		return true;
	}

	/** Eats while it hangs up there. */
	void snack() {
		if ((player.getFoodData().needsFood() || player.isUsingItem()) && bag.meals(Bag::food) > 0 && bag.equipMeal(Bag::food)) {
			pilot.controls.use = true;
		}
	}

	/** Stands still to heal when badly hurt, but not to be shot at. */
	private boolean rest() {
		restAgain = Math.max(0, restAgain - 1);
		if (restAgain > 0 || resting == 0 && player.getHealth() > REST_BELOW) {
			return false;
		}
		if (player.getHealth() >= RESTED || !canHeal() || guard.alarmed() || ++resting > REST_LIMIT) {
			restAgain = resting > REST_LIMIT ? REST_LIMIT : 0;
			resting = 0;
			return false;
		}
		return true;
	}

	private boolean eat(boolean longRunning) {
		// Health only comes back on a nearly full stomach.
		boolean healing = longRunning && player.getHealth() < player.getMaxHealth();
		int level = player.getFoodData().getFoodLevel();
		Predicate<ItemStack> meal = bag.meals(Bag::food) > 0 || level > STARVING && player.getHealth() > REST_BELOW ? Bag::food : Bag::lastResort;
		boolean hungry = level < (healing ? 18 : EAT_BELOW) && bag.meals(meal) > 0;
		if (!hungry && !player.isUsingItem()) {
			eating = 0;
			return false;
		}
		if (++eating > EAT_LIMIT) {
			eating = 0;
			return false;
		}
		if (!player.onGround() && !player.isUsingItem()) {
			return false;
		}
		// Looks up and sneaks, so the food is eaten instead of being used on a block, and turns away from animals that would like it.
		pilot.controls.sneak = true;
		boolean fed = !player.isUsingItem() && Guard.inFront(player, 4) != null;
		if (bag.equipMeal(meal) && Controls.turn(player, player.getYRot() + (fed ? 40 : 0), -60f) && !fed) {
			pilot.controls.use = true;
		}
		return true;
	}
}
