package taskpilot;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.IntStream;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Digs the obsidian pillars on the End's main island and packs the obsidian into the shulker boxes the player carries. It lands on top of
 * one with the elytra, or climbs up, and hollows it out from the inside down to the last layers above the void.
 */
final class ObsidianTask extends Task {
	private enum Stage { CHOOSE, COME, GO, DIG, REST, OUT, HOME }

	private enum Way { TREK, CLIMB, DOOR }

	private static final BlockState OBSIDIAN = Blocks.OBSIDIAN.defaultBlockState();
	private static final ItemStack ONE = new ItemStack(Blocks.OBSIDIAN);
	private static final String NAME = "obsidian";
	/** From the middle of the island. Further out it is another one. */
	private static final int FAR_OUT = 250;
	private static final int AT_HOME = 180;
	/** To climb out with, when there is nothing to fly with. */
	private static final int KEEP = 64;
	/** With fewer free slots than this, and wings to get out with, that stack would be all there is room for. */
	private static final int ROOMY = 5;
	/** As in Wings: what an elytra keeps. */
	private static final int WINGS = 30;
	/** Once for each full box and a few to spare. */
	private static final int FOR_CHEST = 30;
	private static final int WORTH_IT_LAST = 2;
	private static final int BOX = 27;
	/** With fewer uses than this left it looks into the ender chest for another pickaxe. */
	private static final int FEW = 40;
	private static final int BOX_NEAR = 24;
	private static final int FLIGHTS = 3;
	private static final int WALKS = 3;
	private static final int LOOK = 20;
	/** With lag a pickaxe that changes slots can be gone for a moment. */
	private static final int SURE = 60;
	private static final int GATHER = 160;
	private static final int DROP = 4;
	private static final double PICKED_UP_FROM = 1.1;
	private static final float DOWN = 60f;
	private static final int UNSTICKS = 3;
	private static final int PACK_LIMIT = 600;
	/** So many crystals around the exit portal bring the dragon back, and with it all the pillars. */
	private static final int RESPAWN = 3;

	private final int wanted;
	private final Packer packer;
	private final Vault vault;
	private final Drill drill;
	private final Trek trek;
	private final Set<BlockPos> finished = new HashSet<>();
	/** On foot it may have been in the lower part only, and comes back once for the rest. */
	private final Set<BlockPos> halves = new HashSet<>();
	private Stage stage = Stage.CHOOSE;
	private Way way = Way.TREK;
	private Spike spike;
	private int number;
	/** The layer it is at, and the last one that may go. */
	private int level;
	private int lowest;
	private BlockPos foot;
	private BlockPos home;
	private int flights;
	private int walks;
	private boolean grounded;
	private boolean came;

	private boolean begun;
	private int brought;
	private int gained;
	private int boxes;
	/** What has gone into the ender chest, and how many of its boxes. */
	private int stored;
	private int storedBoxes;
	private boolean packed;
	private int stuffed;
	private int worn;
	private int ticks;
	private int resting;

	/** Since the last block went, and how often it had to help itself. */
	private int quiet;
	private int dug;
	private int unstuck;
	private int brim;
	private String why;
	private boolean hurry;

	/** wanted: Integer.MAX_VALUE to go on until everything is full. */
	ObsidianTask(Pilot pilot, int wanted) {
		super(pilot);
		this.wanted = wanted;
		this.drill = new Drill(terrain, bag, pilot.tricks.on(Tricks.Kind.DIG), pilot.tricks.on(Tricks.Kind.MANY), stack -> left(stack) == 0);
		this.trek = new Trek(terrain, walker);
		pilot.wings.allow();
		Spike.falls = pilot.tricks.on(Tricks.Kind.FALL);
		pilot.boxes.quick = true;
		bag.keeps = ObsidianTask::obsidian;
		this.packer = new Packer(pilot, this, new Packer.Place() {
			@Override
			public boolean mine(BlockPos pos) {
				return pos.closerThan(terrain.player.blockPosition(), BOX_NEAR);
			}

			@Override
			public boolean free(BlockPos pos) {
				return spike != null && spike.within(pos) && pos.getY() < spike.height && !drill.has(pos.below());
			}

			@Override
			public float away() {
				return terrain.player.getYRot();
			}

			@Override
			public boolean bears(BlockPos pos) {
				return spike != null && spike.obsidian(pos);
			}
		}, ObsidianTask::obsidian, NAME, winged() && bag.freeSlots() < ROOMY ? 0 : KEEP);
		this.vault = new Vault(pilot, this, ObsidianTask::fullBox, stack -> hard(stack) && Bag.usablePickaxe(stack) && uses() < FEW,
				pos -> spike != null && spike.within(pos) && pos.getY() < spike.height && !drill.has(pos.below()));
	}

	private static boolean obsidian(ItemStack stack) {
		return stack.is(ONE.getItem());
	}

	/** As the packing sees it: no slot left. The last stack may be a few short. */
	private static boolean fullBox(ItemStack stack) {
		var inside = Packer.box(stack) ? stack.get(DataComponents.CONTAINER) : null;
		return inside != null && inside.nonEmptyItemCopyStream().filter(ObsidianTask::obsidian).count() >= BOX;
	}

	/** What it may put down to climb. */
	private static boolean climbs(ItemStack stack) {
		return Bag.scaffold(stack) || obsidian(stack) || stack.is(Blocks.END_STONE.asItem());
	}

	private static boolean hard(ItemStack stack) {
		return stack.isCorrectToolForDrops(OBSIDIAN);
	}

	/** Blocks this pickaxe is good for. Without Silk Touch the ender chest would not come back, so that one keeps some more. */
	private int left(ItemStack stack) {
		int kept = Bag.MIN_DURABILITY + (Vault.silky(stack) && (vault.busy() || bag.count(Vault::chest) > 0) ? FOR_CHEST : 0);
		return Math.max(0, stack.getMaxDamage() - stack.getDamageValue() - kept);
	}

	/** Blocks its pickaxes are good for at least. */
	private int uses() {
		int uses = 0;
		for (int i = 0; i < 36; i++) {
			ItemStack stack = terrain.player.getInventory().getItem(i);
			uses += hard(stack) ? left(stack) : 0;
		}
		return uses;
	}

	// ---- What it has ----

	private int inBoxes() {
		int inside = 0;
		for (int i = 0; i < 36; i++) {
			ItemStack stack = terrain.player.getInventory().getItem(i);
			inside += Packer.box(stack) ? Packer.inside(stack, ObsidianTask::obsidian) : 0;
		}
		return inside;
	}

	private int total() {
		return bag.count(ObsidianTask::obsidian) + inBoxes();
	}

	private int gained() {
		// While a box stands somewhere, what is in it is missing.
		if (begun && !packer.busy() && !vault.busy()) {
			int gone = vault.takeMoved();
			stored += vault.takeItems();
			storedBoxes += gone;
			int now = bag.count(Packer::box);
			boxes -= gone;
			if (now > boxes) {
				// One that lay there since last time. What is in it wasn't dug just now.
				boxes = now;
				brought = total() + stored - gained;
			}
			gained = Math.max(gained, total() + stored - brought);
		}
		return gained;
	}

	private boolean endless() {
		return wanted == Integer.MAX_VALUE;
	}

	private boolean fits() {
		// Not compared with a stack from before: after joining again the game doesn't take the two for the same.
		return !bag.full() || bag.stacks(s -> obsidian(s) && s.getCount() < s.getMaxStackSize()) > 0;
	}

	// ---- Start ----

	@Override
	String check() {
		if (terrain.level.dimension() != Level.END) {
			return "The obsidian pillars are in the End. Go there first, then start this again.";
		}
		if (bag.count(ObsidianTask::hard) == 0) {
			return "You need a diamond or netherite pickaxe. Nothing else gets obsidian.";
		}
		if (uses() == 0) {
			return "Your pickaxe is about to break. Bring another diamond or netherite one.";
		}
		if (terrain.player.isPassenger()) {
			return "Get off what you are riding first.";
		}
		if (out(terrain.player.blockPosition()) > FAR_OUT) {
			return "The pillars stand on the main island, around 0 0. Go there first, then start this again.";
		}
		String danger = danger();
		return danger == null ? null : danger + ". I stay away from the pillars until it is beaten.";
	}

	private static double out(BlockPos pos) {
		return Math.hypot(pos.getX(), pos.getZ());
	}

	private String danger() {
		AABB island = new AABB(-FAR_OUT, terrain.level.getMinY(), -FAR_OUT, FAR_OUT, terrain.level.getMaxY(), FAR_OUT);
		if (!terrain.level.getEntitiesOfClass(EnderDragon.class, island, LivingEntity::isAlive).isEmpty()) {
			return "The dragon is alive";
		}
		AABB portal = new AABB(-5, 40, -5, 6, 90, 6);
		return terrain.level.getEntitiesOfClass(EndCrystal.class, portal).size() >= RESPAWN ? "Somebody is bringing the dragon back" : null;
	}

	@Override
	String warning() {
		int boxed = packer.space();
		int room = boxed + bag.freeSlots() * ONE.getMaxStackSize();
		List<String> text = new ArrayList<>();
		if (endless() || room < wanted) {
			text.add(String.format("There is room for about %,d obsidian, %,d of that in your shulker boxes.", room, boxed));
		}
		if (uses() < Math.min(room, wanted)) {
			text.add(String.format("Your pickaxes last for at least %,d.", uses()));
		}
		long guarded = Spike.find(terrain).stream().filter(Spike::crystal).count();
		if (guarded > 0) {
			text.add(guarded == 1 ? "One pillar still has its crystal, so I leave that one alone." : guarded + " pillars still have their crystals, so I leave those alone.");
		}
		if (!winged()) {
			text.add("Without an elytra to fly with I go in on foot, which takes longer.");
		}
		return text.isEmpty() ? null : String.join(" ", text);
	}

	@Override
	Predicate<BlockPos> breakable() {
		return pos -> spike != null && spike.holds(pos) && spike.obsidian(pos);
	}

	/** After hours there may be nobody around. */
	@Override
	boolean longRunning() {
		return true;
	}

	/** Inside a pillar it is dug in already. */
	@Override
	boolean digsIn() {
		return false;
	}

	@Override
	String status() {
		return "Obsidian " + gained() + (endless() ? "" : "/" + wanted) + switch (stage) {
			case DIG -> " (pillar " + number + ", y " + terrain.player.getBlockY() + ", down to " + lowest + ")";
			case CHOOSE, COME, GO -> ", on the way to a pillar";
			default -> ", nearly done";
		} + (packer.busy() ? ", packing a shulker box" : vault.busy() ? ", at the ender chest" : "");
	}

	// ---- Work ----

	@Override
	void tick() {
		ticks++;
		if (packer.busy()) {
			packer.tick();
			return;
		}
		if (vault.busy()) {
			vault.tick();
			return;
		}
		if (!begun) {
			if (packer.recover() || vault.recover()) {
				return;
			}
			brought = total();
			boxes = bag.count(Packer::box);
			begun = true;
			home = ownPlace();
		}
		if (ticks % LOOK == 0 && why == null) {
			String danger = danger();
			if (danger != null) {
				hurry = true;
				over(danger + ", so I stop here.");
			}
		}
		switch (stage) {
			case CHOOSE -> choose();
			case COME -> come();
			case GO -> go();
			case DIG -> dig();
			case REST -> rest();
			case OUT -> out();
			case HOME -> home();
		}
	}

	/** Where the player stood on the ground of the island, or null. */
	private BlockPos ownPlace() {
		BlockPos feet = terrain.feet();
		boolean pillar = Spike.find(terrain).stream().anyMatch(s -> s.holds(feet.below()));
		return terrain.player.onGround() && !pillar && terrain.lands(feet) && out(feet) < AT_HOME ? feet : null;
	}

	/** Ends the work. What is left to do is to pack, and to get out of here. */
	private void over(String reason) {
		if (why == null) {
			why = reason;
			stage = Stage.REST;
			resting = 0;
			walker.cancel();
			trek.cancel();
			usual();
		}
	}

	private void usual() {
		terrain.bounds = p -> true;
		terrain.maxDrop = Terrain.SAFE_DROP;
		terrain.soft = false;
		walker.highest = Walker.HIGHEST;
	}

	/** An elytra to go by. Whether it can set out in this moment is another thing: a window may still be closing. */
	private boolean winged() {
		return pilot.tricks.on(Tricks.Kind.FLY) && pilot.wings.uses() > WINGS;
	}

	private boolean flies() {
		return !grounded && pilot.wings.ready();
	}

	private void choose() {
		if (!terrain.player.onGround()) {
			return;
		}
		BlockPos feet = terrain.feet();
		List<Spike> all = Spike.find(terrain);
		if (all.isEmpty()) {
			if (came) {
				over("I can't find the obsidian pillars around here.");
			} else {
				trek.start(PathSearch.toward(BlockPos.ZERO, 30), BlockPos.ZERO, true, true);
				stage = Stage.COME;
			}
			return;
		}
		Spike in = all.stream().filter(s -> s.has(feet)).findFirst().orElse(null);
		if (in != null && !finished.contains(key(in)) && !in.crystal() && in.left(in.top(feet)) > 0) {
			begin(in, feet);
			return;
		}
		if (in != null && !flies()) {
			spike = in;
			walks = 0;
			stage = Stage.OUT;
			return;
		}
		Spike best = all.stream().filter(s -> !finished.contains(key(s)) && !s.crystal() && open(s, feet))
				.max(Comparator.<Spike>comparingInt(Spike::perLayer).thenComparingDouble(s -> -Math.hypot(s.x - feet.getX(), s.z - feet.getZ()))).orElse(null);
		if (best == null) {
			over(finished.isEmpty() ? "There is no pillar here that I can get into." : "There is no more obsidian in the pillars that I can get at.");
			return;
		}
		spike = best;
		foot = null;
		way = Way.TREK;
		flights = 0;
		walks = 0;
		Pilot.debug("next pillar: " + spike + ", " + (flies() ? "flying" : "on foot"));
		stage = Stage.GO;
	}

	/** There is a way in, and something to get. */
	private boolean open(Spike s, BlockPos feet) {
		if (flies()) {
			return s.landing() != null && s.left(s.height - 1) > 0;
		}
		BlockPos ground = s.foot(feet);
		if (ground == null) {
			return false;
		}
		return s.landing() != null && climbable(s, ground) && s.left(s.height - 1) > 0 || s.left(ground.getY() + 1) > 0;
	}

	private boolean climbable(Spike s, BlockPos ground) {
		return bag.count(ObsidianTask::climbs) >= s.height - ground.getY() + 2 && s.height - ground.getY() < Walker.HIGHEST;
	}

	private static BlockPos key(Spike s) {
		return new BlockPos(s.x, 0, s.z);
	}

	private void come() {
		if (trek.tick() != Hands.Result.BUSY) {
			came = true;
			stage = Stage.CHOOSE;
		}
	}

	private void begin(Spike here, BlockPos feet) {
		spike = here;
		number++;
		level = here.top(feet);
		lowest = here.lowest();
		quiet = 0;
		unstuck = 0;
		walker.cancel();
		usual();
		Pilot.debug("in the pillar at " + here + " from " + feet + ", layers " + level + " to " + lowest + ", " + here.left(level) + " blocks");
		stage = Stage.DIG;
	}

	/** This one is nothing for it. */
	private void skip(String reason) {
		Pilot.debug("leaves the pillar at " + spike + ": " + reason);
		finished.add(key(spike));
		walker.cancel();
		trek.cancel();
		usual();
		stage = Stage.CHOOSE;
	}

	// ---- Getting there ----

	private void go() {
		BlockPos feet = terrain.feet();
		if (!walker.active() && terrain.player.onGround() && spike.has(feet)) {
			begin(spike, feet);
			return;
		}
		if (flies()) {
			BlockPos to = spike.landing();
			if (to == null) {
				skip("nowhere to land");
			} else if (!fly(to)) {
				Pilot.debug("goes on foot from here on");
				grounded = true;
				stage = Stage.CHOOSE;
			}
			return;
		}
		walk();
	}

	/** Straight up from here there is nothing in the way. */
	private boolean rises(BlockPos feet) {
		for (int y = feet.getY() + 1; y <= Spike.OVER_ALL; y++) {
			if (!terrain.airy(feet.atY(y))) {
				return false;
			}
		}
		return true;
	}

	/** Call every tick until it stands there. Returns false when it has tried often enough. During the flight itself no job gets a turn. */
	private boolean fly(BlockPos to) {
		if (walker.active()) {
			walker.tick();
			return true;
		}
		if (!terrain.player.onGround()) {
			return true;
		}
		if (flights >= FLIGHTS || walks > WALKS) {
			return false;
		}
		BlockPos feet = terrain.feet();
		if (!rises(feet)) {
			walks++;
			walker.start(PathSearch.within(this::rises, feet), false, null);
		} else if (walker.center(feet, 0.15)) {
			flights++;
			pilot.wings.hop(route(feet, to));
		}
		return true;
	}

	/** Up over all the pillars, across and down. */
	private static List<BlockPos> route(BlockPos from, BlockPos to) {
		List<BlockPos> cells = new ArrayList<>();
		BlockPos at = from;
		while (at.getY() < Spike.OVER_ALL) {
			at = at.above();
			cells.add(at);
		}
		while (at.getX() != to.getX() || at.getZ() != to.getZ()) {
			int dx = to.getX() - at.getX();
			int dz = to.getZ() - at.getZ();
			at = Math.abs(dx) >= Math.abs(dz) ? at.offset(Integer.signum(dx), 0, 0) : at.offset(0, 0, Integer.signum(dz));
			cells.add(at);
		}
		while (at.getY() > to.getY()) {
			at = at.below();
			cells.add(at);
		}
		cells.add(to);
		return cells;
	}

	/** To the foot of the pillar, and then up on the outside, or in through a door in the wall. */
	private void walk() {
		if (foot == null) {
			foot = spike.foot(terrain.feet());
			if (foot == null) {
				skip("no ground around it");
				return;
			}
			trek.start(PathSearch.at(foot), foot, false, true);
			way = Way.TREK;
		}
		Hands.Result result = way == Way.TREK ? trek.tick() : walker.tick();
		if (result == Hands.Result.BUSY) {
			return;
		}
		if (result == Hands.Result.FAILED && (way != Way.CLIMB || ++walks > WALKS)) {
			skip("no way there, " + way);
			return;
		}
		if (result == Hands.Result.DONE && way != Way.TREK) {
			// In there, so it begins in the next tick. Pushed off in the last moment, it comes back.
			foot = null;
			usual();
			if (++walks > WALKS) {
				skip("does not stay in there");
			}
			return;
		}
		BlockPos ground = foot;
		Spike to = spike;
		if (way != Way.CLIMB && climbable(spike, ground) && spike.landing() != null) {
			way = Way.CLIMB;
			terrain.bounds = p -> to.beside(ground, p) || p.getY() == to.height && to.within(p);
			walker.start(PathSearch.within(p -> p.getY() == to.height && to.within(p), ground.atY(to.height)), false, ObsidianTask::climbs);
		} else {
			way = Way.DOOR;
			terrain.bounds = p -> to.beside(ground, p) && p.getY() >= ground.getY() && p.getY() <= ground.getY() + 1;
			walker.start(PathSearch.at(spike.behind(ground)), true, null);
		}
	}

	// ---- Digging ----

	private void dig() {
		if (gained() >= wanted) {
			over("Done.");
			return;
		}
		if (vault.wants(uses() < FEW)) {
			if (!drill.idle()) {
				drill.tick(List.of(), OBSIDIAN);
				return;
			}
			// In the air it has to wait. Until the box is out of the way the bag may look full.
			if (vault.due(uses() < FEW)) {
				walker.cancel();
			}
			return;
		}
		worn = uses() == 0 ? worn + 1 : 0;
		if (worn > SURE) {
			over("Your pickaxes are used up.");
			return;
		}
		if (!fits()) {
			full();
			return;
		}
		stuffed = 0;
		brim = 0;
		if (walker.active()) {
			drill.tick(List.of(), OBSIDIAN);
			if (walker.tick() != Hands.Result.BUSY) {
				usual();
			}
			return;
		}
		List<BlockPos> layer = spike.layer(level);
		while (layer.isEmpty() && level >= lowest) {
			level--;
			if (level <= Spike.DEEP) {
				lowest = spike.lowest();
			}
			layer = spike.layer(level);
		}
		if (level < lowest) {
			drill.tick(List.of(), OBSIDIAN);
			if (!drill.idle() || gather()) {
				return;
			}
			boolean half = spike.left(spike.height - 1) > 0 && halves.add(key(spike));
			Pilot.debug("done with " + (half ? "the lower part of " : "") + spike + ", " + drill.report());
			if (half) {
				stage = Stage.CHOOSE;
			} else {
				skip("done");
			}
			return;
		}
		resting = 0;
		List<BlockPos> wishes = wishes(layer);
		drill.tick(wishes, OBSIDIAN);
		stroll(wishes);
		watch(wishes);
	}

	private String slots() {
		return IntStream.range(0, 36).mapToObj(i -> terrain.player.getInventory().getItem(i)).filter(s -> !s.is(Items.STONE_HOE)).toList().toString();
	}

	private void full() {
		if (!drill.idle()) {
			drill.tick(List.of(), OBSIDIAN);
			return;
		}
		// Now and then the game still shows something in a slot that is long empty on the server. So it asks, and waits for the answer.
		brim = packer.helps() ? 0 : brim + 1;
		if (brim == 1) {
			Pilot.debug("full: " + slots());
			bag.resync();
		}
		if (brim > SURE || ++stuffed > PACK_LIMIT) {
			Pilot.debug("still full: " + slots());
			over("Everything is full.");
		} else if (brim == 0 && terrain.player.onGround() && packer.due(1)) {
			walker.cancel();
			packed = true;
		}
	}

	/** The best first: this layer, what is close, and what it stands on last. */
	private List<BlockPos> wishes(List<BlockPos> layer) {
		List<BlockPos> wishes = new ArrayList<>(layer);
		// Under a ceiling, in from a door in the wall, there is no room to step up, so what is before its feet goes as well.
		boolean low = terrain.feet().getY() < level;
		if ((low || layer.stream().filter(p -> !drill.has(p)).count() < 2) && level > lowest) {
			spike.layer(level - 1).stream().filter(p -> terrain.passable(p.above())).forEach(wishes::add);
		}
		Vec3 eye = terrain.player.getEyePosition();
		wishes.sort(Comparator.<BlockPos>comparingInt(p -> -p.getY()).thenComparingInt(p -> terrain.underfoot(p) ? 1 : 0).thenComparingDouble(p -> Digger.distance(eye, p)));
		return wishes;
	}

	/** Picks up in passing, and walks closer when there is nothing left to dig from here. */
	private void stroll(List<BlockPos> wishes) {
		if (!terrain.player.onGround()) {
			return;
		}
		List<ItemEntity> items = lying();
		BlockPos next = items.isEmpty() ? null : step(at -> items.stream().anyMatch(e -> picks(at, e)), false);
		if (next == null || next.equals(terrain.feet())) {
			Vec3 eye = terrain.player.getEyePosition();
			boolean near = wishes.stream().anyMatch(p -> drill.has(p) || Digger.distance(eye, p) < Drill.REACH - 0.1);
			next = near ? null : step(at -> wishes.stream().anyMatch(p -> Digger.distance(PathSearch.eyeAt(at), p) < Drill.REACH - 0.4), true);
		}
		if (next != null) {
			steer(next);
		}
	}

	private List<ItemEntity> lying() {
		AABB area = new AABB(spike.x - spike.radius, lowest - 1, spike.z - spike.radius, spike.x + spike.radius + 1, terrain.player.getY() + 1.5, spike.z + spike.radius + 1);
		return terrain.level.getEntitiesOfClass(ItemEntity.class, area, e -> e.isAlive() && obsidian(e.getItem()) && spike.within(e.blockPosition()));
	}

	/** Standing there the player gets it. */
	private static boolean picks(BlockPos at, ItemEntity item) {
		return Math.abs(item.getX() - at.getX() - 0.5) < PICKED_UP_FROM && Math.abs(item.getZ() - at.getZ() - 0.5) < PICKED_UP_FROM
				&& item.getY() > at.getY() - 0.6 && item.getY() < at.getY() + 2;
	}

	/** What is left on the floor at the end. Returns false when there is no more of it, or it takes too long. */
	private boolean gather() {
		if (++resting > GATHER || !fits()) {
			return false;
		}
		List<ItemEntity> items = lying();
		if (items.isEmpty()) {
			return resting < LOOK;
		}
		BlockPos next = terrain.player.onGround() ? step(at -> items.stream().anyMatch(e -> picks(at, e)), true) : null;
		if (next != null && !next.equals(terrain.feet())) {
			steer(next);
		}
		return true;
	}

	/** The first step of the shortest way to a place like this inside the pillar, where it stands already, or null. up: also over single blocks. */
	private BlockPos step(Predicate<BlockPos> there, boolean up) {
		BlockPos start = terrain.feet();
		if (!spike.within(start)) {
			// On the wall, with nothing but air behind it.
			return start.relative(Direction.getApproximateNearest(spike.x - start.getX(), 0, spike.z - start.getZ()));
		}
		if (there.test(start)) {
			return start;
		}
		Map<BlockPos, BlockPos> first = new HashMap<>();
		Set<BlockPos> seen = new HashSet<>(Set.of(start.atY(0)));
		ArrayDeque<BlockPos> open = new ArrayDeque<>(List.of(start));
		while (!open.isEmpty()) {
			BlockPos at = open.poll();
			for (Direction side : Direction.Plane.HORIZONTAL) {
				BlockPos column = at.relative(side);
				if (seen.contains(column.atY(0)) || !spike.within(column)) {
					continue;
				}
				BlockPos to = stand(at, column, up);
				if (to == null) {
					continue;
				}
				seen.add(column.atY(0));
				BlockPos begin = at.equals(start) ? to : first.get(at);
				if (there.test(to)) {
					return begin;
				}
				first.put(to, begin);
				open.add(to);
			}
		}
		return null;
	}

	private BlockPos stand(BlockPos at, BlockPos beside, boolean up) {
		if (!terrain.passable(beside.above())) {
			return null;
		}
		if (!terrain.passable(beside)) {
			return up && terrain.floor(beside) && terrain.passable(beside.above(2)) && terrain.passable(at.above(2)) ? beside.above() : null;
		}
		for (int fall = 0; fall <= DROP; fall++) {
			if (terrain.floor(beside.below(fall + 1))) {
				return beside.below(fall);
			}
			if (!terrain.passable(beside.below(fall + 1))) {
				return null;
			}
		}
		return null;
	}

	/** Not so far that it would lose the block it is digging. Looks down, so that no enderman takes it personally. */
	private void steer(BlockPos to) {
		if (drill.current() != null && Digger.distance(PathSearch.eyeAt(to), drill.current()) > Drill.REACH - 0.1) {
			return;
		}
		double dx = to.getX() + 0.5 - terrain.player.getX();
		double dz = to.getZ() + 0.5 - terrain.player.getZ();
		if (Math.hypot(dx, dz) < 0.1) {
			return;
		}
		pilot.controls.forward = Controls.turn(terrain.player, (float) Math.toDegrees(Math.atan2(dz, dx)) - 90f, DOWN);
		if (to.getY() > terrain.player.getY() + 0.6) {
			pilot.controls.step = terrain.strides;
			pilot.controls.jump = !terrain.strides;
		}
	}

	/** The net below all of that: after a long time without a block it begins anew, looks for a way closer, and in the end leaves this one. */
	private void watch(List<BlockPos> wishes) {
		if (drill.gone() != dug) {
			dug = drill.gone();
			quiet = 0;
			unstuck = 0;
			return;
		}
		if (++quiet < 200 + 3 * drill.takes(wishes.getFirst())) {
			return;
		}
		quiet = 0;
		Pilot.debug("nothing has gone for a while at " + terrain.player.position() + ", layer " + level + ", next " + wishes.getFirst() + ", " + drill.report());
		drill.stop();
		bag.resync();
		if (++unstuck > UNSTICKS) {
			skip("stuck");
		} else if (unstuck > 1) {
			Spike here = spike;
			terrain.bounds = here::within;
			terrain.maxDrop = here.height;
			terrain.soft = true;
			walker.start(PathSearch.near(wishes.getFirst().above()), true, ObsidianTask::climbs);
		}
	}

	// ---- The end ----

	/** Picks up and packs what is left. Then home. */
	private void rest() {
		if (!hurry && spike != null && spike.has(terrain.feet())) {
			if (!drill.idle() && resting < GATHER) {
				resting++;
				drill.tick(List.of(), OBSIDIAN);
				return;
			}
			if (gather()) {
				return;
			}
			if (terrain.player.onGround() && packer.due(packed ? 1 : WORTH_IT_LAST)) {
				packed = true;
				return;
			}
			if (vault.due(false)) {
				return;
			}
		}
		flights = 0;
		walks = 0;
		stage = flies() ? Stage.HOME : inside() ? Stage.OUT : Stage.HOME;
	}

	private boolean inside() {
		BlockPos feet = terrain.feet();
		return spike != null && spike.has(feet);
	}

	/** On foot: up on blocks to where the ground is outside and through the wall, or over the top and down. */
	private void out() {
		if (walker.active()) {
			if (walker.tick() == Hands.Result.BUSY) {
				return;
			}
		} else if (!terrain.player.onGround()) {
			return;
		}
		if (!inside() || ++walks > WALKS) {
			usual();
			if (why == null && inside()) {
				over("I don't get out of the pillar at " + spike.x + " " + spike.z + " by myself.");
			}
			stage = why == null ? Stage.CHOOSE : Stage.HOME;
			return;
		}
		BlockPos feet = terrain.feet();
		BlockPos ground = spike.foot(feet);
		if (ground == null) {
			walks = WALKS;
			return;
		}
		Spike here = spike;
		terrain.bounds = p -> here.beside(ground, p) || here.within(p) && p.getY() <= feet.getY() + 2;
		// It falls beside the pillar, where there is nothing but the island.
		terrain.soft = pilot.tricks.on(Tricks.Kind.FALL);
		terrain.maxDrop = terrain.soft ? 2 * Walker.HIGHEST : Terrain.SAFE_DROP;
		walker.highest = 2 * Walker.HIGHEST;
		walker.start(PathSearch.at(ground), true, ObsidianTask::climbs);
	}

	private void home() {
		BlockPos feet = terrain.feet();
		boolean up = spike != null && spike.has(feet);
		BlockPos to = home != null ? home : up ? spike.foot(feet) : null;
		boolean there = to == null || feet.closerThan(to, 3);
		if (!there && flies() && terrain.lands(to) && fly(to)) {
			return;
		}
		if (!terrain.player.onGround()) {
			return;
		}
		BlockPos lost = packer.lost();
		boolean in = inside();
		finish(why + " Got " + gained() + " obsidian" + (inBoxes() > 0 ? ", " + inBoxes() + " are in your shulker boxes" : "") + "."
				+ (storedBoxes == 0 ? "" : storedBoxes == 1 ? " One full shulker box is in your ender chest." : " " + storedBoxes + " full shulker boxes are in your ender chest.")
				+ (in ? " You are in the pillar at " + spike.x + " " + spike.z + "." : "")
				+ (lost == null ? "" : " One of your shulker boxes is missing. It should be near " + lost.toShortString() + "."));
	}

	@Override
	void stopped() {
		Pilot.debug("obsidian: " + drill.report());
		drill.stop();
		usual();
	}
}
