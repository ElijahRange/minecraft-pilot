package schematicpilot;

import java.util.List;
import java.util.function.ToIntFunction;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Flies along a route with an elytra, without rockets, and wears the usual armour again as soon as it stands. While one is open the
 * server neither throws anybody out for hanging in the air nor minds up to 17 blocks in a tick, so the speed can just be set, straight
 * up included. The way it is done comes from the End mode of TaskPilot.
 */
final class Wings {
	private enum Step { NONE, OFF, GLIDE, CRUISE, SINK, SEEK, DROP }

	private static final double SPEED = 1.4;
	private static final int AHEAD = 24;
	/** Close to the ground. The server forgets the way down only once in every tick of its own, and it may be late. */
	private static final double SOFT = 0.3;
	private static final double GENTLY = 0.15;
	private static final double SLOWLY = 0.25;
	private static final double JUMP = 0.42;
	private static final int RISE = 14;
	/** Kept from walls when it takes a short cut, and the body itself. */
	private static final double WIDE = 0.42;
	private static final double BODY = 0.31;
	/** So low that the whole body fits into two blocks: for a moment after it has taken off the server still sees it standing. */
	private static final double HOVER_AT = 0.15;
	private static final double TALL = 1.8;
	private static final double PUSHED = 0.3;
	private static final double NARROW = 0.05;
	private static final double THROWN = 1;
	private static final int STILL = 20;
	private static final int DRIFTS = 3;
	private static final int SEEK_LIMIT = 100;
	private static final int DROP_LIMIT = 1200;
	private static final int DOWN_NODES = 20000;
	/** The server moves the player by itself too, always the way they look, and hurts them for the walls it runs into like that. */
	private static final double HARMLESS = 0.15;
	private static final double GRAVITY = 0.08;
	private static final int SPIN = 15;
	/** Without wings: only just fast enough down that the server doesn't take it for hanging in the air. */
	private static final double WINGLESS_SINK = 0.05;
	private static final double WINGLESS_SPEED = 1;

	private static final int CHEST = 6;
	private static final int HOTBAR = 36;
	private static final int BAG_SLOTS = 36;
	private static final int SPARE_HAND = 4;
	private static final int OTHER_HAND = 40;
	/** What an elytra keeps in any case, and so many uses all of them together keep besides. The game itself only closes it at the last one. */
	private static final int LAST_USES = 10;
	private static final int KEPT = 30;
	/** For a flight that takes no longer than this the server counts no use at all. */
	private static final int FREE = 20;
	/** Not worth putting it into the other hand for less. */
	private static final int WORTH_MENDING = 20;
	private static final int REFUSALS = 3;

	private final Minecraft mc;
	private final LocalPlayer player;
	private final Terrain terrain;
	private final Bag bag;
	private final Level level;
	private final boolean on;

	private Step step = Step.NONE;
	private int ticks;
	private int since;
	private int limit;
	private List<BlockPos> route = List.of();
	private int leg;
	private int drifts;
	private Vec3 lately;
	private Vec3 aimed;
	private int still;
	private int asked = -1000;
	private int clicked = -1000;
	private boolean jumped;
	private double sunk;
	/** How the server's own idea of the player moves. */
	private Vec3 ghost = Vec3.ZERO;
	private PathSearch search;
	private boolean astray;
	/** What it wore before, and whether it has ever changed that. */
	private ItemStack before = ItemStack.EMPTY;
	private boolean flew;
	private int refused;
	private boolean told;
	/** Until then it stays on the ground. */
	private int restUntil;
	/** The elytra is in the other hand because it was put there from here. */
	private boolean lent;
	/** Worn on the ground as well for now, to get it mended. See Mender. */
	boolean kept;
	/** The job is over, and the player steers. */
	private boolean released;
	/** For the scenes: flights, blocks flown, and ticks in the air. */
	static int flights;
	static double flown;
	static int airtime;

	Wings(Minecraft mc, Terrain terrain, Bag bag, boolean on) {
		this.mc = mc;
		this.player = terrain.player;
		this.terrain = terrain;
		this.bag = bag;
		this.level = terrain.level;
		this.on = on;
	}

	// ---- What there is to fly with ----

	/** Has one with some uses left. */
	static boolean carried(LocalPlayer player) {
		for (int i = 0; i <= OTHER_HAND; i++) {
			if (uses(player.getInventory().getItem(i)) > KEPT) {
				return true;
			}
		}
		return false;
	}

	static boolean elytra(ItemStack stack) {
		return stack.has(DataComponents.GLIDER);
	}

	private static int level(ItemStack stack, ResourceKey<Enchantment> wanted) {
		var enchantments = stack.getEnchantments();
		for (Holder<Enchantment> enchantment : enchantments.keySet()) {
			if (enchantment.is(wanted)) {
				return enchantments.getLevel(enchantment);
			}
		}
		return 0;
	}

	private static int uses(ItemStack stack) {
		return !elytra(stack) ? 0 : stack.isDamageableItem() ? Math.max(0, stack.getMaxDamage() - stack.getDamageValue() - LAST_USES) : 10000;
	}

	/** With Unbreaking only every second, third or fourth second in the air takes a use. */
	private static int seconds(ItemStack stack) {
		return uses(stack) * (1 + level(stack, Enchantments.UNBREAKING));
	}

	/** All the uses that are left, wherever an elytra may be. */
	int uses() {
		int uses = uses(worn());
		for (int i = 0; i <= BAG_SLOTS; i++) {
			uses += uses(at(slot(i)));
		}
		return uses;
	}

	private ItemStack worn() {
		return player.getItemBySlot(EquipmentSlot.CHEST);
	}

	/** No flights for so many ticks. */
	void rest(int ticks) {
		restUntil = player.tickCount + ticks;
	}

	/** Whether it can set out right now. Without that everything goes on foot, as if there were no elytra. */
	boolean ready() {
		if (!on || refused >= REFUSALS || player.tickCount < restUntil) {
			return false;
		}
		int uses = uses();
		if (uses > 0 && uses <= KEPT && !told) {
			told = true;
			Pilot.say(mc, "The elytra is nearly used up, so I walk and climb from here on. With Mending it gets better by itself while I dig ore and smelt, otherwise it takes phantom membranes or another one.");
		}
		return uses > KEPT && !player.isPassenger() && !player.hasEffect(MobEffects.LEVITATION) && player.containerMenu == player.inventoryMenu;
	}

	// ---- The flight ----

	/** Along these blocks: the first is right over the player's head, the last is where it stands again. Returns false when it stays on the ground. */
	boolean hop(List<BlockPos> cells) {
		if (!ready() || !player.onGround() || cells.size() < 2 || 2 + (int) (cells.size() / SPEED / 20) > uses() - KEPT || !clear(cells)) {
			return false;
		}
		if (uses(worn()) <= 0 || seconds(worn()) * 20 * SPEED < 2 * cells.size()) {
			int slot = best(Wings::seconds);
			if (slot >= 0 && uses(at(slot)) > uses(worn())) {
				if (!elytra(worn())) {
					before = worn().copy();
				}
				change(slot);
			}
		}
		if (uses(worn()) <= 0) {
			refused++;
			Pilot.debug("could not put the elytra on, wearing " + Bag.id(worn()));
			return false;
		}
		follow(cells);
		setOut(null);
		return true;
	}

	/** Under a roof, as in the Nether: as far as there is open space towards the target. Returns false when it goes on foot. */
	boolean cavern(BlockPos target, double near, java.util.Set<BlockPos> been) {
		if (!ready() || !player.onGround() || player.isInWater()) {
			return false;
		}
		List<BlockPos> cells = Caverns.way(terrain, target, near, been);
		if (cells == null || !hop(cells)) {
			return false;
		}
		been.add(cells.getLast());
		return true;
	}

	private void setOut(BlockPos far) {
		goal = far;
		flew = true;
		released = false;
		drifts = 0;
		ticks = 0;
		asked = -1000;
		ghost = Vec3.ZERO;
		jumped = false;
		flights++;
		enter(Step.OFF);
	}

	private void follow(List<BlockPos> cells) {
		route = List.copyOf(cells);
		leg = 0;
		lately = null;
		aimed = null;
		still = 0;
		astray = false;
		limit = ticks + 160 + 4 * cells.size();
	}

	// ---- A long way ----

	/** As fast as with rockets, so the land has time to load. */
	private static final double CRUISING = 1.6;
	private static final double CLIMB = 0.9;
	private static final double SINKING = 0.9;
	private static final double SOFT_FROM = 6;
	/** For less than this a route from block to block will do, and it needs nobody to look for a place to land. */
	static final int LONG = 144;
	/** Of what the elytra would last for by calculation, and what stays left for finding a place to land. */
	private static final double PART = 0.6;
	private static final int EXTRA = 400;
	private static final int LOOK = 40;
	private static final int MARGIN = 5;
	/** So far it stays above what is ahead. */
	private static final int OVER = 5;
	private static final int USUAL = 14;
	private static final int CHOOSE_EVERY = 10;
	/** So long it waits for land to load. */
	private static final int HOVER = 1200;
	private static final int WIDEST = 128;
	private static final double TREETOP = 40;
	private static final double BETTER = 12;

	private BlockPos goal;
	private int near;
	private BlockPos spot;
	private double score;
	private int hovering;
	private boolean wide;

	/** Nothing overhead, and no walls right beside. */
	boolean sky(BlockPos feet) {
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				if (top(feet.getX() + dx, feet.getZ() + dz) > feet.getY() + (dx == 0 && dz == 0 ? 0 : 1)) {
					return false;
				}
			}
		}
		return true;
	}

	private int top(int x, int z) {
		return level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, x, z);
	}

	/** Whether what it can put on lasts for so many blocks in one go. */
	boolean lasts(double blocks) {
		return lasts(blocks, Wings::uses);
	}

	/** Whether it would last for that once it is mended. */
	boolean wouldLast(double blocks) {
		return lasts(blocks, s -> elytra(s) && Mending.mends(s) ? Math.max(uses(s), (int) (MENDED * s.getMaxDamage()) - LAST_USES) : uses(s));
	}

	/** Too worn to set out, but not once it is mended. */
	boolean mendable() {
		return on && Mending.on() && refused < REFUSALS && uses() <= KEPT && wouldLast(0);
	}

	/** Nearly full, as far as a repair goes. */
	static final double MENDED = 0.95;

	private boolean lasts(double blocks, ToIntFunction<ItemStack> left) {
		int best = left.applyAsInt(worn()) * (1 + level(worn(), Enchantments.UNBREAKING));
		int uses = left.applyAsInt(worn());
		for (int i = 0; i <= BAG_SLOTS; i++) {
			ItemStack stack = at(slot(i));
			best = Math.max(best, left.applyAsInt(stack) * (1 + level(stack, Enchantments.UNBREAKING)));
			uses += left.applyAsInt(stack);
		}
		return uses > KEPT && best * 20.0 * CRUISING * PART * (uses - KEPT) / uses > blocks + EXTRA;
	}

	/** What belongs on the chest when it does not fly. */
	ItemStack usuallyWorn() {
		return elytra(worn()) && !before.isEmpty() ? before : worn();
	}

	private static double flat(Vec3 at, BlockPos to) {
		return Math.hypot(to.getX() + 0.5 - at.x, to.getZ() + 0.5 - at.z);
	}

	/** Over the land to somewhere within so many blocks of a place, wherever there is ground to stand on. Returns false when it stays where it is. */
	boolean voyage(BlockPos target, int near) {
		double away = flat(player.position(), target);
		if (!ready() || !player.onGround() || !sky(terrain.feet()) || !lasts(away)) {
			return false;
		}
		int slot = best(Wings::seconds);
		if (slot >= 0 && seconds(at(slot)) > seconds(worn()) && (uses(worn()) <= 0 || seconds(worn()) * 20 * CRUISING * PART < away + EXTRA)) {
			if (!elytra(worn())) {
				before = worn().copy();
			}
			change(slot);
		}
		if (uses(worn()) <= 0) {
			refused++;
			Pilot.debug("could not put the elytra on for a long flight, wearing " + Bag.id(worn()));
			return false;
		}
		route = List.of();
		lately = null;
		aimed = null;
		astray = false;
		spot = null;
		wide = false;
		hovering = 0;
		this.near = near;
		setOut(target.immutable());
		limit = 1200 + 3 * (int) (away / CRUISING);
		Pilot.debug("flies " + (int) away + " blocks from " + terrain.feet().toShortString() + " to " + target.toShortString() + ", " + uses() + " uses");
		return true;
	}

	// ---- Out of everybody's reach ----

	/** So high over everything around that no arrow gets there. */
	private static final int ALOFT = 32;
	private static final int ALOFT_LIMIT = 1600;
	private static final int ALOFT_USES = 30;
	private static final float HEALED = 18;
	private boolean healing;
	private float health;

	/** Up into the air, to eat and heal there until it is well again. Returns false when it can't go up from here. */
	boolean perch() {
		if (!ready() || !player.onGround() || !level.dimensionType().hasSkyLight() || !sky(terrain.feet()) || uses() <= KEPT + ALOFT_USES || !voyage(terrain.feet(), AHEAD)) {
			return false;
		}
		healing = true;
		health = player.getHealth();
		Pilot.debug("goes up to heal, health " + health);
		return true;
	}

	/** Resting up there. */
	boolean aloft() {
		return healing && busy();
	}

	private boolean heals() {
		if (!healing) {
			return false;
		}
		// A phantom, or a witch's poison. Hanging there is no help against the one, and the other passes.
		boolean bitten = player.hurtTime > 0 && player.getLastDamageSource() != null && player.getLastDamageSource().getEntity() != null && since > LOOK;
		if (player.getHealth() >= HEALED || ticks > ALOFT_LIMIT || uses() <= KEPT + ALOFT_USES / 3 || bitten) {
			Pilot.debug("comes down again after " + ticks + " ticks, health " + player.getHealth() + (bitten ? ", bitten" : ""));
			healing = false;
			limit = ticks + 1200;
			return false;
		}
		int high = level.getSeaLevel();
		for (int dx = -16; dx <= 16; dx += 4) {
			for (int dz = -16; dz <= 16; dz += 4) {
				high = Math.max(high, top(player.getBlockX() + dx, player.getBlockZ() + dz));
			}
		}
		double up = high + ALOFT - player.getY();
		steer(new Vec3(0, up > 0 ? Math.min(CLIMB, up) : 0, 0));
		return true;
	}

	/** Blocks still to go on a long flight, or 0. */
	int toGo() {
		return goal == null || !busy() ? 0 : (int) flat(player.position(), goal);
	}

	private void cruise() {
		if (heals()) {
			return;
		}
		if (player.onGround() && since > 2) {
			astray |= flat(player.position(), goal) > (wide ? WIDEST : near) + 8;
			touched();
			return;
		}
		if (!astray && (ticks > limit || ticks % 20 == 0 && player.isFallFlying() && uses() <= KEPT)) {
			land(ticks > limit ? "it takes too long" : "the elytra is nearly used up");
		}
		Vec3 at = player.position();
		if (step == Step.SINK && (spot == null || at.y < spot.getY() - 0.5 || rate(spot.getX(), spot.getZ(), true) < 0)) {
			spot = null;
			enter(Step.CRUISE);
		}
		if (step == Step.CRUISE && ticks % CHOOSE_EVERY == 0) {
			choose();
			if (goal == null) {
				return;
			}
		}
		Vec3 to = Vec3.atBottomCenterOf(spot != null ? spot : goal);
		double far = Math.hypot(to.x - at.x, to.z - at.z);
		if (step == Step.SINK && far > 2) {
			enter(Step.CRUISE);
		} else if (step == Step.CRUISE && spot != null && far < 0.3 && at.y >= spot.getY()) {
			enter(Step.SINK);
		}
		if (step == Step.SINK) {
			double left = at.y - to.y;
			double fall = left < SOFT_FROM ? SOFT : Math.min(SINKING, SOFT + 0.1 * (left - SOFT_FROM));
			steer(new Vec3(to.x - at.x, -fall, to.z - at.z));
			return;
		}
		onwards(at, to, far);
	}

	/** Ahead and over whatever is in the way, as far as that is loaded. */
	private void onwards(Vec3 at, Vec3 to, double far) {
		Vec3 way = far < 1.0e-3 ? Vec3.ZERO : new Vec3((to.x - at.x) / far, 0, (to.z - at.z) / far);
		double speed = Math.min(far, Math.min(CRUISING, 0.1 + 0.25 * far));
		double highest = level.getSeaLevel();
		boolean waits = false;
		boolean clear = true;
		for (int i = 0; i <= Math.min(LOOK, far + 2); i += 2) {
			BlockPos column = BlockPos.containing(at.add(way.scale(i)));
			if (!terrain.loaded(column)) {
				speed = Math.min(speed, Math.max(0, (i - MARGIN) * 0.2));
				waits = true;
				break;
			}
			double top = 0;
			for (int dx = -1; dx <= 1; dx++) {
				for (int dz = -1; dz <= 1; dz++) {
					top = Math.max(top, top(column.getX() + dx, column.getZ() + dz));
				}
			}
			highest = Math.max(highest, top);
			double over = top + OVER - at.y;
			if (over > 0 && (i > 2 || spot == null)) {
				speed = Math.min(speed, Math.max(0, (i - 3) * CLIMB / over));
				clear = false;
			}
		}
		// Straight over a place it only needs to be above that.
		double height = far < 3 && spot != null ? spot.getY() + 2 : highest + (spot != null && far < LOOK ? OVER : USUAL);
		double rise = at.y < height ? Math.min(CLIMB, height - at.y) : at.y > height + USUAL ? -SOFT : 0;
		hovering = waits && speed < 0.05 ? hovering + 1 : 0;
		if (hovering > HOVER && !astray) {
			land("the land ahead does not load");
		}
		steer(new Vec3(way.x * speed, rise, way.z * speed), !clear || waits || since < LOOK || far < LOOK);
	}

	/** Down wherever it is now. */
	private void land(String why) {
		Pilot.debug("the long flight ends early at " + player.position() + ": " + why);
		astray = true;
		goal = player.blockPosition();
		near = 48;
		wide = false;
		spot = null;
		hovering = 0;
		limit = ticks + 1200;
	}

	/** How good a column is to land on, less is better, or -1. rough: when nothing better is to be had. */
	private double rate(int x, int z, boolean rough) {
		BlockPos feet = new BlockPos(x, top(x, z), z);
		if (feet.getY() <= level.getMinY() || !terrain.lands(feet)) {
			return -1;
		}
		var below = terrain.state(feet.below());
		boolean tree = below.is(net.minecraft.tags.BlockTags.LEAVES) || below.is(net.minecraft.tags.BlockTags.LOGS);
		if (!terrain.natural(below) && !tree) {
			// Not onto the roof of a house.
			return -1;
		}
		if (tree && !rough) {
			return -1;
		}
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				if (top(x + dx, z + dz) - feet.getY() > (rough ? 3 : 1)) {
					return -1;
				}
			}
		}
		return Math.hypot(x - goal.getX(), z - goal.getZ()) + (tree ? TREETOP : 0);
	}

	private void choose() {
		if (flat(player.position(), goal) > WIDEST + 160) {
			return;
		}
		if (spot != null) {
			score = rate(spot.getX(), spot.getZ(), true);
			if (score < 0 || top(spot.getX(), spot.getZ()) != spot.getY()) {
				spot = null;
			}
		}
		BlockPos best = null;
		double least = spot == null ? Double.MAX_VALUE : score - BETTER;
		boolean loaded = true;
		int far = wide ? WIDEST : near;
		for (int pass = 0; pass < 2 && best == null && spot == null || pass == 0; pass++) {
			for (int dx = -far; dx <= far; dx += wide ? 3 : 2) {
				for (int dz = -far; dz <= far; dz += wide ? 3 : 2) {
					double away = Math.hypot(dx, dz);
					if (away > far || away >= least) {
						continue;
					}
					int x = goal.getX() + dx;
					int z = goal.getZ() + dz;
					if (!terrain.loaded(new BlockPos(x, 64, z))) {
						loaded = false;
						continue;
					}
					double value = rate(x, z, pass > 0);
					if (value >= 0 && value < least) {
						least = value;
						best = new BlockPos(x, top(x, z), z);
					}
				}
			}
		}
		if (best != null) {
			spot = best;
			score = least;
		} else if (spot == null && (loaded || flat(player.position(), goal) < 3)) {
			if (!wide) {
				wide = true;
			} else if (!astray) {
				land("no place to land around " + goal.toShortString());
			} else {
				// Nothing but water or treetops of the worst kind. Water does no harm.
				goal = null;
				enter(Step.DROP);
			}
		}
	}

	private boolean clear(List<BlockPos> cells) {
		for (int i = 0; i < cells.size() - 1; i++) {
			if (!terrain.airy(cells.get(i))) {
				return false;
			}
		}
		return terrain.lands(cells.getLast());
	}

	boolean busy() {
		return step != Step.NONE;
	}

	/** Where it was to come down, as long as nothing came in between. */
	boolean landed(BlockPos last) {
		return !astray && terrain.feet().equals(last);
	}

	private void enter(Step next) {
		if (next != Step.OFF && next != Step.GLIDE) {
			Pilot.debug("flight, tick " + ticks + ": " + next + " at " + player.position());
		}
		step = next;
		since = 0;
	}

	/** One tick of the flight. */
	void tick() {
		ticks++;
		since++;
		airtime++;
		if (player.isInWater() && jumped && ticks < RISE) {
			// Off the surface first. Under water no elytra opens.
			player.setDeltaMovement(0, JUMP, 0);
			return;
		}
		if (player.isInWater() && (step != Step.OFF || jumped)) {
			// It closes in there. Swimming is somebody else's business.
			end(false);
			return;
		}
		switch (step) {
			case OFF -> off();
			case GLIDE -> glide();
			case CRUISE, SINK -> cruise();
			case SEEK -> seek();
			case DROP -> drop();
			case NONE -> { }
		}
		if (busy() && lately != null) {
			flown += player.getDeltaMovement().length();
		}
	}

	private boolean afloat() {
		return !level.getFluidState(BlockPos.containing(player.getX(), player.getY() - 0.2, player.getZ())).isEmpty();
	}

	private void off() {
		if (!jumped) {
			// On top of water it doesn't count as standing.
			if (!player.onGround() && !afloat() || since > 60) {
				end(false);
				return;
			}
			if (player.isShiftKeyDown() || player.isCrouching()) {
				// First the keys have to be let go of.
				return;
			}
			jumped = true;
			player.setDeltaMovement(0, JUMP, 0);
			return;
		}
		if (player.onGround()) {
			if (since > 6) {
				end(false);
			}
			return;
		}
		if (goal != null) {
			enter(Step.CRUISE);
			cruise();
			return;
		}
		enter(Step.GLIDE);
		glide();
	}

	private Vec3 point(int i) {
		return point(route.get(i));
	}

	private static Vec3 point(BlockPos cell) {
		return new Vec3(cell.getX() + 0.5, cell.getY() + HOVER_AT, cell.getZ() + 0.5);
	}

	/** Whether the body can go there in a straight line, past nothing that hurts or closes the elytra. */
	private boolean open(Vec3 from, Vec3 to) {
		Vec3 way = to.subtract(from);
		int parts = Math.max(1, (int) Math.ceil(way.length() / 0.35));
		for (int i = 1; i <= parts; i++) {
			Vec3 at = from.add(way.scale((double) i / parts));
			AABB body = new AABB(at.x - WIDE, at.y - 0.1, at.z - WIDE, at.x + WIDE, at.y + TALL, at.z + WIDE);
			if (!level.noCollision(player, body)) {
				return false;
			}
			for (BlockPos pos : BlockPos.betweenClosed(Mth.floor(body.minX), Mth.floor(body.minY), Mth.floor(body.minZ), Mth.floor(body.maxX), Mth.floor(body.maxY), Mth.floor(body.maxZ))) {
				if (!terrain.free(pos) && terrain.state(pos).getCollisionShape(level, pos).isEmpty()) {
					return false;
				}
			}
		}
		return true;
	}

	private void glide() {
		if (player.onGround() && since > 2) {
			touched();
			return;
		}
		if (player.hasEffect(MobEffects.LEVITATION) || ticks > limit) {
			drift(ticks > limit ? "it takes too long" : "it is lifted");
			return;
		}
		Vec3 at = player.position();
		BlockPos last = route.getLast();
		int cells = route.size() - 1;
		if (aimed != null && at.distanceTo(aimed) > PUSHED && !back(at)) {
			drift("the server has moved it");
			return;
		}
		still = lately != null && at.distanceTo(lately) < 0.02 ? still + 1 : 0;
		lately = at;
		aimed = null;
		if (still > STILL) {
			drift("it is stuck");
			return;
		}
		for (int far = 8; far > 0; far /= 2) {
			while (leg + far < cells && at.distanceTo(point(leg + far)) < AHEAD && open(at, point(leg + far))) {
				leg += far;
			}
		}
		Vec3 to = point(leg);
		Vec3 way = to.subtract(at);
		double far = way.length();
		// The last bit is up to a block deep, down onto a slab for example, so once begun it goes on to the end.
		if (leg == cells - 1 && way.horizontalDistance() < 0.1 && way.y > -0.5 && at.y > last.getY() - 0.5) {
			if (!terrain.lands(last)) {
				drift("nothing to land on any more at " + last.toShortString());
				return;
			}
			steer(new Vec3(last.getX() + 0.5 - at.x, -SOFT, last.getZ() + 0.5 - at.z));
			return;
		}
		if (far < NARROW && leg + 1 < cells) {
			// Too narrow for a short cut, but from the middle of one block into the next there is room.
			leg++;
			way = point(leg).subtract(at);
			far = way.length();
		}
		Vec3 want = far < 1.0e-3 ? Vec3.ZERO : way.scale(pace(at, way, far, last) / far);
		steer(want);
		aimed = player.isFallFlying() ? at.add(want) : null;
	}

	/** Not where it wanted to be: from there straight on to where it was going could lead into a wall. Returns false when it is off the route. */
	private boolean back(Vec3 at) {
		int best = -1;
		double least = THROWN;
		for (int i = 0; i < route.size() - 1; i++) {
			double far = at.distanceTo(point(i));
			if (far < least) {
				least = far;
				best = i;
			}
		}
		leg = Math.max(0, best);
		return best >= 0;
	}

	/** How far it goes in this tick. The game moves the body down or up first and to the side after that, so all of that has to be free. */
	private double pace(Vec3 at, Vec3 way, double far, BlockPos last) {
		double speed = Math.min(SPEED, far);
		double fall = SOFT + GENTLY * Math.max(0, at.y - last.getY());
		if (-way.y / far * speed > fall) {
			// The server adds up the way down, and it may hear of several ticks at once.
			speed = fall * far / -way.y;
		}
		AABB body = new AABB(at.x - BODY, at.y, at.z - BODY, at.x + BODY, at.y + TALL, at.z + BODY);
		while (speed > SLOWLY && !level.noCollision(player, body.expandTowards(way.scale(speed / far)))) {
			speed *= 0.6;
		}
		return speed;
	}

	/** On its feet again. The server has just been told, and closes the elytra by itself. */
	private void touched() {
		player.setDeltaMovement(0, -0.1, 0);
		boolean there = !astray;
		end(there);
	}

	private void end(boolean good) {
		Pilot.debug("flight of " + route.size() + (good ? "" : ", failed,") + " over after " + ticks + " ticks at " + terrain.feet().toShortString() + ", " + uses() + " uses left");
		astray |= !good;
		healing = false;
		step = Step.NONE;
		search = null;
		ghost = Vec3.ZERO;
		if (player.isFallFlying()) {
			player.stopFallFlying();
		}
		dress();
		if (ticks > FREE - 5) {
			// The elytra may have been used just before it was taken off, and that news shows it where it no longer is.
			Slots.doubt();
		}
	}

	// ---- When something goes wrong up there ----

	private void drift(String why) {
		Pilot.debug("flight looks for another way at " + player.position() + ": " + why);
		BlockPos last = route.isEmpty() ? null : route.getLast();
		astray = true;
		if (++drifts > DRIFTS) {
			enter(Step.DROP);
			return;
		}
		enter(Step.SEEK);
		BlockPos here = hold();
		if (here == null) {
			enter(Step.DROP);
			return;
		}
		boolean again = drifts == 1 && !released && last != null && terrain.lands(last);
		search = new PathSearch(terrain, bag, here, again ? PathSearch.at(last) : PathSearch.down(terrain), false, 0, true, true);
		search.limit = again ? DOWN_NODES / 4 : DOWN_NODES;
	}

	/** The block it hangs in, or the closest it can get into. */
	private BlockPos hold() {
		BlockPos here = BlockPos.containing(player.getX(), player.getY() + 0.1, player.getZ());
		BlockPos best = null;
		for (BlockPos pos : BlockPos.betweenClosed(here.offset(-1, -1, -1), here.offset(1, 1, 1))) {
			if (terrain.airy(pos) && (best == null || player.position().distanceToSqr(point(pos)) < player.position().distanceToSqr(point(best)))) {
				best = pos.immutable();
			}
		}
		return best;
	}

	/** Hangs there until it knows a way. */
	private void seek() {
		steer(Vec3.ZERO);
		PathSearch.State state = search.step(1500);
		if (state == PathSearch.State.RUNNING && since < SEEK_LIMIT) {
			return;
		}
		if (state != PathSearch.State.FOUND) {
			search = null;
			if (drifts < 2) {
				drift("no way back to where it was to land");
			} else {
				enter(Step.DROP);
			}
			return;
		}
		List<PathSearch.Node> path = search.path();
		search = null;
		int end = 0;
		while (path.get(end).move != PathSearch.Move.LAND) {
			end++;
		}
		follow(path.subList(0, end + 1).stream().map(n -> n.pos).toList());
		astray = true;
		enter(Step.GLIDE);
	}

	/** Straight down, whatever is there. */
	private void drop() {
		if (player.onGround()) {
			touched();
			return;
		}
		if (since > DROP_LIMIT) {
			end(false);
			return;
		}
		double ground = level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, player.getBlockX(), player.getBlockZ());
		steer(new Vec3(0, -Math.min(1, SOFT + (player.getY() > ground ? GENTLY * (player.getY() - ground) : 0)), 0));
	}

	/** The job is over while it is still up there. It comes down wherever it can. */
	void release() {
		released = true;
		healing = false;
		if (goal != null && (step == Step.CRUISE || step == Step.SINK)) {
			land("the job is over");
			return;
		}
		if (step == Step.OFF && !jumped) {
			end(false);
			return;
		}
		drifts = 1;
		drift("the job is over");
	}

	private boolean handsOff;

	/** After that, in every tick. Returns false once the player stands. Whoever presses a key flies on by themselves. */
	boolean comeDown() {
		if (player != mc.player || player.isDeadOrDying() || !busy()) {
			return false;
		}
		var keys = mc.options;
		handsOff |= mc.gui.screen() == null && (keys.keyUp.isDown() || keys.keyDown.isDown() || keys.keyLeft.isDown() || keys.keyRight.isDown() || keys.keyJump.isDown() || keys.keyShift.isDown());
		if (!handsOff) {
			tick();
			return busy();
		}
		if (player.onGround() || player.isInWater()) {
			step = Step.NONE;
			dress();
			return false;
		}
		return true;
	}

	// ---- Steering ----

	/** The speed for this tick. */
	private void steer(Vec3 want) {
		steer(want, true);
	}

	/** careful: close to walls, or to where it comes down. Otherwise it looks where it flies. */
	private void steer(Vec3 want, boolean careful) {
		if (player.hasEffect(MobEffects.LEVITATION)) {
			// No elytra opens now, and it only goes up. To the side it is free to go.
			double part = Math.min(1, WINGLESS_SPEED / Math.max(0.01, want.horizontalDistance()));
			player.setDeltaMovement(want.x * part, player.getDeltaMovement().y, want.z * part);
			ghost = Vec3.ZERO;
			return;
		}
		if (!player.isFallFlying()) {
			open();
		}
		if (!player.isFallFlying()) {
			sink(want);
			return;
		}
		// Turning round and round, the server's own idea never gets fast in any direction.
		float yaw = !careful && want.horizontalDistance() > 0.1 ? yaw(want) : ghost.horizontalDistance() > HARMLESS ? yaw(ghost.scale(-1)) : player.getYRot() + SPIN;
		player.setYRot(Mth.wrapDegrees(yaw));
		player.setXRot(0);
		Vec3 speed = want;
		for (int i = 0; i < 8; i++) {
			speed = speed.add(want.subtract(glide(speed, yaw, 0)));
		}
		player.setDeltaMovement(speed);
		ghost = glide(ghost, yaw, 0);
		sunk = 0;
	}

	private static float yaw(Vec3 way) {
		return (float) Math.toDegrees(Math.atan2(way.z, way.x)) - 90f;
	}

	private void open() {
		if (player.tickCount - asked <= bag.answer() + 2 || !elytra(worn()) || worn().nextDamageWillBreak()) {
			return;
		}
		asked = player.tickCount;
		// It may have heard "on the ground" a moment ago, and opens none then. Hearing this twice it would close it again.
		player.connection.send(new ServerboundMovePlayerPacket.StatusOnly(false, player.horizontalCollision));
		if (player.tryToStartFallFlying()) {
			player.connection.send(new ServerboundPlayerCommandPacket(player, ServerboundPlayerCommandPacket.Action.START_FALL_FLYING));
		}
	}

	/** Without wings the way goes down, but so slowly that it still gets far. */
	private void sink(Vec3 want) {
		double part = Math.min(1, WINGLESS_SPEED / Math.max(0.01, want.horizontalDistance()));
		double fall = Math.clamp(-want.y, WINGLESS_SINK, 1);
		player.setDeltaMovement(want.x * part, -fall, want.z * part);
		ghost = Vec3.ZERO;
		sunk += fall;
		if (sunk > 2) {
			// It counts how far down it was since it last heard this.
			sunk = 0;
			player.connection.send(new ServerboundMovePlayerPacket.StatusOnly(true, player.horizontalCollision));
		}
	}

	/** What the game makes of a speed in one tick with an open elytra. */
	private static Vec3 glide(Vec3 speed, float yaw, float pitch) {
		Vec3 look = Vec3.directionFromRotation(pitch, yaw);
		double lean = Math.toRadians(pitch);
		double side = Math.hypot(look.x, look.z);
		double fast = speed.horizontalDistance();
		double level = Math.cos(lean) * Math.cos(lean);
		Vec3 v = speed.add(0, GRAVITY * (-1 + 0.75 * level), 0);
		if (v.y < 0) {
			double lift = v.y * -0.1 * level;
			v = v.add(look.x * lift / side, lift, look.z * lift / side);
		}
		v = v.add((look.x / side * fast - v.x) * 0.1, 0, (look.z / side * fast - v.z) * 0.1);
		return v.multiply(0.99, 0.98, 0.99);
	}

	// ---- What the player wears ----

	/** The other hand counts as the last place of the bag. */
	private static int slot(int i) {
		return i == BAG_SLOTS ? OTHER_HAND : i;
	}

	private ItemStack at(int slot) {
		return slot == OTHER_HAND ? player.getOffhandItem() : player.getInventory().getItem(slot);
	}

	private int best(ToIntFunction<ItemStack> worth) {
		int best = -1;
		int most = 0;
		for (int i = 0; i <= BAG_SLOTS; i++) {
			int value = worth.applyAsInt(at(slot(i)));
			if (value > most) {
				most = value;
				best = slot(i);
			}
		}
		return best;
	}

	/** The place of the best thing to wear in place of an elytra, or -1. What it wore before comes first. */
	private int armour() {
		return best(s -> {
			String id = Bag.id(s);
			if (!id.endsWith("_chestplate")) {
				return 0;
			}
			boolean same = !before.isEmpty() && s.is(before.getItem()) && s.getEnchantments().equals(before.getEnchantments());
			return (same ? 100 : 0) + (id.startsWith("netherite") ? 6 : id.startsWith("diamond") ? 5 : id.startsWith("iron") ? 4 : id.startsWith("copper") || id.startsWith("chainmail") ? 3 : 2);
		});
	}

	/** Changes what is on the chest for something in the bag. */
	private void change(int slot) {
		if (player.containerMenu != player.inventoryMenu) {
			return;
		}
		clicked = player.tickCount;
		if (Inventory.isHotbarSlot(slot) || slot == OTHER_HAND) {
			swap(CHEST, slot);
		} else {
			// Only a slot of the hotbar can be swapped with the armour. What was in there comes back.
			swap(slot, SPARE_HAND);
			swap(CHEST, SPARE_HAND);
			swap(slot, SPARE_HAND);
		}
		if (slot != OTHER_HAND) {
			bag.changed(slot);
		}
	}

	/** place: a slot of the inventory screen. other: one of the hotbar, or the other hand. */
	private void swap(int place, int other) {
		mc.gameMode.handleContainerInput(player.inventoryMenu.containerId, place, other, ContainerInput.SWAP, player);
	}

	private void dress() {
		if (elytra(worn()) && armour() >= 0) {
			change(armour());
		}
	}

	private static int mendable(ItemStack stack) {
		return elytra(stack) && level(stack, Enchantments.MENDING) > 0 && stack.getDamageValue() >= WORTH_MENDING ? stack.getDamageValue() : 0;
	}

	/** Between two flights: sees to it that it has its armour on, and that experience mends the elytra. That only gets at what is worn or held. */
	void tend() {
		if (busy()) {
			return;
		}
		if (player.isFallFlying() && player.onGround() && flew) {
			// Older news from the start of a very short flight.
			player.stopFallFlying();
		}
		if (!flew || !player.onGround() || player.containerMenu != player.inventoryMenu || player.tickCount - clicked <= bag.answer() || !player.inventoryMenu.getCarried().isEmpty()) {
			return;
		}
		if (elytra(worn()) && !kept && armour() >= 0) {
			dress();
			return;
		}
		if (Mending.on()) {
			// Then that is up to Mender, for this one like for everything else.
			return;
		}
		int slot = best(Wings::mendable);
		if (slot >= 0 && slot != OTHER_HAND && player.getOffhandItem().isEmpty() && !Slots.asking(player, bag.answer())) {
			clicked = player.tickCount;
			lent = true;
			swap(Inventory.isHotbarSlot(slot) ? HOTBAR + slot : slot, OTHER_HAND);
			bag.changed(slot);
		}
	}

	/** Takes the elytra out of the other hand again, when it is all over. */
	void tidy() {
		if (!lent || !elytra(player.getOffhandItem()) || player.containerMenu != player.inventoryMenu) {
			return;
		}
		for (int i = BAG_SLOTS - 1; i >= 0; i--) {
			if (at(i).isEmpty()) {
				lent = false;
				swap(Inventory.isHotbarSlot(i) ? HOTBAR + i : i, OTHER_HAND);
				bag.changed(i);
				return;
			}
		}
	}
}
