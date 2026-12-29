package taskpilot;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.monster.Enderman;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;

/**
 * Flies from one place to another with an elytra, without rockets. While one is open the server neither throws anybody out for
 * hanging in the air nor minds up to 17 blocks in a tick, so the speed can just be set, up and standing still included.
 */
final class EndFly {
	private enum Step { NONE, WALK, WEAR, OFF, FLY, LAND, DRESS, GLIDE, ADRIFT }

	/** As fast as with rockets, so the land has time to load. */
	private static final double SPEED = 1.6;
	private static final double CLIMB = 0.9;
	private static final double SINK = 0.9;
	/** Close to the ground. The server forgets the way down only once in every tick of its own, and it may be late. */
	private static final double SOFT = 0.3;
	private static final double SOFT_FROM = 6;
	/** Over the islands, but not over the highest towers. */
	private static final int HEIGHT = 100;
	private static final int OVER_START = 10;
	private static final int LOOK = 40;
	private static final int MARGIN = 5;
	/** A shulker shoots from up to 20 blocks away. */
	static final double SHOT = 22;
	private static final double SHOT_LEAST = 18;
	/** Where the way to the city begins on foot. */
	private static final int LAND_NEAR = 56;
	private static final int LAND_FAR = 120;
	private static final double THIN = 40;
	private static final double BETTER = 12;
	private static final int CHOOSE_EVERY = 20;
	/** So long it waits for land to load. */
	private static final int HOVER = 400;
	private static final int TRIES = 4;
	private static final int LET_GO = 4;
	private static final double JUMP = 0.42;
	/** The server moves the player by itself too, always the way they look, and hurts them for the walls it runs into like that. */
	private static final double HARMLESS = 0.15;
	private static final double GRAVITY = 0.08;
	private static final int SPIN = 15;
	private static final int CHEST = 6;
	private static final int HOTBAR = 36;
	private static final int BAG_SLOTS = 36;
	private static final int SPARE_HAND = 4;
	/** What an elytra keeps in any case. The game itself only closes it at the last one. */
	private static final int LAST_USES = 10;
	/** So many uses an elytra always keeps. With fewer it comes down wherever it is. */
	private static final int KEPT = 30;
	private static final int OTHER_HAND = 40;
	private static final String TOTEM = "totem_of_undying";
	/** In blocks. */
	private static final double LOW = 3000;
	/** So far it sees land. */
	private static final int SEEN = 160;
	private static final int LOWEST = 30;
	/** Without wings: only just fast enough down that the server doesn't take it for hanging in the air. */
	private static final double WINGLESS_SINK = 0.05;
	private static final double WINGLESS_SPEED = 1;
	private static final double WINGLESS_CLIMB = 0.4;
	private static final int DIP_EVERY = 24;
	/** How high it stays without wings as long as it knows no land. */
	private static final int HOLD = 60;
	/** It comes down from so far above a place, and is up there so far before it. */
	private static final int OVER = 3;
	private static final int UP_BEFORE = 8;
	private static final int DIP = 9;
	/** Of what the elytra would last for by calculation. */
	private static final double PART = 0.6;
	static final int EXTRA = 400;
	/** For a flight inside a city: in ticks, to get off the ground and to come down. */
	static final double HOP_UP = 12;
	static final double HOP_DOWN = 14;
	private static final double HOP_SPEED = 1.4;
	private static final int HOP_AHEAD = 24;
	/** Kept from walls when it takes a short cut. */
	private static final double WIDE = 0.42;
	/** So low that the whole body fits into two cells: for a moment after it has taken off the server still sees it standing. */
	private static final double HOVER_AT = 0.15;
	private static final double TALL = 1.8;
	private static final double PUSHED = 0.3;
	private static final double NARROW = 0.05;
	private static final double THROWN = 1;
	private static final int STILL = 20;
	private static final double BODY = 0.31;
	private static final double SLOWLY = 0.25;
	private static final double GENTLY = 0.12;
	private static final int REFUSED = 3;
	private static final int ADRIFT_LIMIT = 200;

	private final Pilot pilot;
	private final Terrain terrain;
	private final LocalPlayer player;
	private final Level level;
	private final EndHands arm;
	private final EndWalk walk;
	private Step step = Step.NONE;
	private int now;
	private int ticks;
	private int since;
	private BlockPos from;
	private BlockPos centre;
	/** Whether to come down there. Otherwise it waits overhead. */
	private boolean landing;
	/** Whether only thick land will do. */
	private boolean solid;
	private Supplier<List<Vec3>> foes = List::of;
	private BlockPos spot;
	private double score;
	private double cruise;
	private boolean failed;
	/** Where it really wanted to go, and places that turned out to have no land. */
	private BlockPos goal;
	private final Set<BlockPos> empty = new HashSet<>();
	private int hovering;
	private int limit;
	private int tries;
	private int asked = -1000;
	private int clicked = -1000;
	private int down;
	private boolean jumped;
	private double sunk;
	/** How the server's own idea of the player moves. */
	private Vec3 ghost = Vec3.ZERO;
	private ItemStack before = ItemStack.EMPTY;
	private boolean told;
	/** Has come down, or is about to, because the elytra is nearly used up. */
	private boolean worn;
	/** The elytra is in the other hand because it was put there from here. */
	private boolean lent;
	/** What the player had in that hand, or empty. It goes back there at the end. */
	private String kept = "";
	/** Mending is what matters now, more than what else that hand is good for. */
	private boolean urgent;
	/** The cells of a flight inside a city, the last one is where it stands again. Empty on a long flight. */
	private List<BlockPos> route = List.of();
	private int leg;
	private int drifts;
	/** Where it was a tick ago, and for how long it has been there. */
	private Vec3 lately;
	private Vec3 aimed;
	private int still;
	private boolean lifted;
	private boolean flew;

	EndFly(Pilot pilot, EndHands arm, EndWalk walk) {
		this.pilot = pilot;
		this.terrain = pilot.terrain;
		this.player = pilot.terrain.player;
		this.level = pilot.terrain.level;
		this.arm = arm;
		this.walk = walk;
	}

	// ---- What there is to fly with ----

	static int uses(ItemStack stack) {
		return EndTask.elytra(stack) ? Math.max(0, stack.getMaxDamage() - stack.getDamageValue() - LAST_USES) : 0;
	}

	/** Everywhere an elytra can be: in the bag, on the back or in the other hand. */
	static List<ItemStack> elytras(Player player) {
		List<ItemStack> all = new ArrayList<>(List.of(player.getItemBySlot(EquipmentSlot.CHEST), player.getOffhandItem()));
		for (int i = 0; i < BAG_SLOTS; i++) {
			all.add(player.getInventory().getItem(i));
		}
		return all.stream().filter(EndTask::elytra).toList();
	}

	static int uses(Player player) {
		return elytras(player).stream().mapToInt(EndFly::uses).sum();
	}

	/** How far all of them together last, in blocks, without what is always left over. */
	static double range(Player player) {
		int uses = uses(player);
		return uses <= KEPT ? 0 : elytras(player).stream().mapToDouble(EndFly::range).sum() * (uses - KEPT) / uses;
	}

	/** With Unbreaking only every second, third or fourth second in the air takes a use. */
	private static double range(ItemStack stack) {
		return uses(stack) * (1 + EndHands.level(stack, Enchantments.UNBREAKING)) * 20 * SPEED * PART;
	}

	/** How far away a place may be that it sets out for. */
	double reach() {
		return range(player) - EXTRA;
	}

	private ItemStack worn() {
		return player.getItemBySlot(EquipmentSlot.CHEST);
	}

	boolean lasts(double blocks) {
		return reach() > blocks;
	}

	/** Whether what the shulkers leave behind makes up for what it uses. */
	boolean mends() {
		return elytras(player).stream().anyMatch(s -> EndHands.level(s, Enchantments.MENDING) > 0);
	}

	/** Whether it wears an elytra although it has armour for that place. */
	boolean undressed() {
		return EndTask.elytra(worn()) && armour() >= 0;
	}

	// ---- The trip ----

	/** land: whether to come down there. solid: only where the ground is thick enough to dig. foes: what to keep away from. */
	void go(BlockPos centre, boolean land, boolean solid, Supplier<List<Vec3>> foes) {
		route = List.of();
		flew = true;
		this.from = walk.anchor();
		this.foes = foes;
		failed = false;
		empty.clear();
		told = false;
		worn = false;
		tries = 0;
		cruise = Math.max(HEIGHT, player.getY() + OVER_START);
		aim(centre, land, solid);
		limit = 1200 + 4 * (int) (flat(centre) / SPEED);
		ticks = 0;
		enter(Step.WALK);
	}

	/** Along these cells, from where it stands. The route search has made sure that there is room. */
	void hop(List<BlockPos> route, Supplier<List<Vec3>> foes) {
		flew = true;
		from = walk.anchor();
		centre = from;
		goal = from;
		spot = null;
		this.foes = foes;
		failed = false;
		landing = true;
		solid = false;
		empty.clear();
		told = false;
		worn = false;
		tries = 0;
		drifts = 0;
		ticks = 0;
		cruise = player.getY();
		enter(Step.WEAR);
		follow(route);
	}

	private void follow(List<BlockPos> route) {
		this.route = route;
		lately = null;
		aimed = null;
		still = 0;
		leg = 0;
		lifted = false;
		limit = ticks + 160 + 4 * route.size();
	}

	/** Whether it hangs in the air and waits for another route. */
	boolean adrift() {
		return step == Step.ADRIFT;
	}

	/** The answer to that. Without one it comes down wherever it can. */
	void onwards(List<BlockPos> route) {
		if (route.isEmpty()) {
			abandon("no way on from up here");
			return;
		}
		follow(route);
		enter(Step.GLIDE);
	}

	private void abandon(String why) {
		route = List.of();
		cruise = player.getY();
		giveUp(why);
		limit = ticks + 1200;
		enter(Step.FLY);
	}

	/** Another goal in the middle of the flight. */
	void aim(BlockPos centre, boolean land, boolean solid) {
		this.centre = centre;
		if (!failed) {
			goal = centre;
		}
		this.landing = land;
		this.solid = solid;
		spot = null;
		hovering = 0;
		limit = ticks + 1200 + 4 * (int) (flat(centre) / SPEED);
	}

	private double flat(BlockPos to) {
		return Math.hypot(to.getX() + 0.5 - player.getX(), to.getZ() + 0.5 - player.getZ());
	}

	boolean busy() {
		return step != Step.NONE;
	}

	/** In the air, or about to be. Nothing else may move the player then. */
	boolean aloft() {
		return step == Step.FLY || step == Step.LAND || step == Step.GLIDE || step == Step.ADRIFT || (step == Step.OFF && jumped);
	}

	/** Has waited overhead for this many ticks. */
	int hovering() {
		return hovering;
	}

	void cancel() {
		step = Step.NONE;
	}

	/** Back into the armour, on the ground. */
	void dress() {
		failed = false;
		tries = 0;
		enter(Step.DRESS);
	}

	private void enter(Step next) {
		Pilot.debug("end flight, tick " + ticks + ": " + next + " at " + player.blockPosition().toShortString() + (spot == null ? "" : ", to land at " + spot.toShortString()) + ", uses " + uses(player));
		step = next;
		since = 0;
		down = 0;
		jumped = false;
	}

	private Hands.Result end(boolean good) {
		Pilot.debug("end flight is over at " + player.blockPosition().toShortString() + (good ? "" : ", failed") + " after " + ticks + " ticks");
		step = Step.NONE;
		return good ? Hands.Result.DONE : Hands.Result.FAILED;
	}

	/** DONE: landed there. FAILED: it stands somewhere else, mostly where it came from. */
	Hands.Result tick(List<Enderman> endermen) {
		now++;
		ticks++;
		since++;
		return switch (step) {
			case WALK -> out();
			case WEAR -> wear();
			case OFF -> off(endermen);
			case FLY, LAND -> fly(endermen);
			case GLIDE -> glide(endermen);
			case ADRIFT -> drift(endermen);
			case DRESS -> undress();
			case NONE -> Hands.Result.DONE;
		};
	}

	// ---- On the ground ----

	/** Nothing overhead, and no walls right beside. */
	private final EndWay.Goal sky = new EndWay.Goal() {
		@Override
		public boolean there(BlockPos feet) {
			for (int dx = -1; dx <= 1; dx++) {
				for (int dz = -1; dz <= 1; dz++) {
					if (top(feet.getX() + dx, feet.getZ() + dz) > feet.getY() + (dx == 0 && dz == 0 ? 0 : 1)) {
						return false;
					}
				}
			}
			return true;
		}

		@Override
		public double left(int x, int y, int z) {
			return 0;
		}
	};

	private int top(int x, int z) {
		return level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z);
	}

	private Hands.Result out() {
		if (since == 1) {
			walk.go(sky, arm.blocks(), EndWay.WORTH);
		}
		Hands.Result result = walk.tick();
		if (result == Hands.Result.FAILED) {
			return end(false);
		}
		if (result == Hands.Result.DONE && !sky.there(walk.anchor())) {
			// Something more urgent came in between and broke it off.
			if (++tries > TRIES) {
				return end(false);
			}
			since = 0;
			return Hands.Result.BUSY;
		}
		if (result == Hands.Result.DONE) {
			from = walk.anchor();
			tries = 0;
			enter(Step.WEAR);
		}
		return Hands.Result.BUSY;
	}

	/** The place in the bag of the elytra that lasts longest, or -1. The other hand counts as one. */
	private int elytra() {
		return best(s -> uses(s) > 0 ? uses(s) : 0);
	}

	/** The place in the bag of the best thing to wear in place of an elytra, or -1. What it wore before comes first. */
	private int armour() {
		return best(s -> {
			String id = Bag.id(s);
			if (!id.endsWith("_chestplate")) {
				return 0;
			}
			boolean same = !before.isEmpty() && EndPack.kind(s).equals(EndPack.kind(before));
			return (same ? 100 : 0) + (id.startsWith("netherite") ? 6 : id.startsWith("diamond") ? 5 : id.startsWith("iron") ? 4 : id.startsWith("copper") || id.startsWith("chainmail") ? 3 : 2);
		});
	}

	private ItemStack at(int slot) {
		return slot == OTHER_HAND ? player.getOffhandItem() : player.getInventory().getItem(slot);
	}

	private int best(java.util.function.ToIntFunction<ItemStack> worth) {
		int best = -1;
		int most = 0;
		for (int i = 0; i <= BAG_SLOTS; i++) {
			int slot = i == BAG_SLOTS ? OTHER_HAND : i;
			int value = worth.applyAsInt(at(slot));
			if (value > most) {
				most = value;
				best = slot;
			}
		}
		return best;
	}

	/** Changes what is on the chest for something in the bag. */
	private void change(int slot) {
		clicked = now;
		if (player.containerMenu != player.inventoryMenu) {
			return;
		}
		if (Inventory.isHotbarSlot(slot) || slot == OTHER_HAND) {
			swap(CHEST, slot);
			return;
		}
		// Only a slot of the hotbar can be swapped with the armour. What was in there comes back.
		swap(slot, SPARE_HAND);
		swap(CHEST, SPARE_HAND);
		swap(slot, SPARE_HAND);
	}

	/** place: a slot of the inventory screen. other: one of the hotbar, or the other hand. */
	private void swap(int place, int other) {
		Minecraft.getInstance().gameMode.handleContainerInput(player.inventoryMenu.containerId, place, other, ContainerInput.SWAP, player);
	}

	private static int place(int slot) {
		return Inventory.isHotbarSlot(slot) ? HOTBAR + slot : slot;
	}

	/** What Mending still has to do on an elytra. */
	private static int mendable(ItemStack stack) {
		return EndTask.elytra(stack) && EndHands.level(stack, Enchantments.MENDING) > 0 ? stack.getDamageValue() : 0;
	}

	/** The same for the one that needs it most. */
	int mendable() {
		return elytras(player).stream().mapToInt(EndFly::mendable).max().orElse(0);
	}

	/** Before a hunt: sees to it that the elytra is held, whatever the other hand holds now. Returns true once it is. */
	boolean hold() {
		flew = true;
		urgent = true;
		return mendable(player.getOffhandItem()) > 0 || mendable(worn()) > 0;
	}

	void letGo() {
		urgent = false;
	}

	/** Mending comes before a totem now. */
	private boolean low() {
		return urgent || range(player) < LOW;
	}

	/** An elytra with Mending goes into the other hand: what a shulker or an enderman leaves behind mends only what is worn or held. */
	private boolean mend() {
		int slot = best(EndFly::mendable);
		ItemStack held = player.getOffhandItem();
		if (slot < 0 || slot == OTHER_HAND || EndTask.elytra(held) || player.containerMenu != player.inventoryMenu || (!low() && Bag.id(held).equals(TOTEM))) {
			return false;
		}
		clicked = now;
		lent = true;
		kept = held.isEmpty() ? "" : EndPack.kind(held);
		swap(place(slot), OTHER_HAND);
		return true;
	}

	/** In every tick between two flights: sees to it that it has its armour on, and that the elytra gets mended. */
	void tend() {
		now++;
		if (!flew || step != Step.NONE || !player.onGround() || now - clicked <= arm.answer() || player.containerMenu != player.inventoryMenu) {
			return;
		}
		if (undressed()) {
			change(armour());
		} else if (lent && kept.startsWith(TOTEM) && !low()) {
			tidy();
		} else {
			mend();
		}
	}

	/** Takes it out of the other hand again, when it is all over. */
	void tidy() {
		if (!lent || !EndTask.elytra(player.getOffhandItem()) || player.containerMenu != player.inventoryMenu) {
			return;
		}
		for (int i = 0; i < BAG_SLOTS; i++) {
			if (kept.isEmpty() ? at(i).isEmpty() : !at(i).isEmpty() && EndPack.kind(at(i)).equals(kept)) {
				lent = false;
				kept = "";
				clicked = now;
				swap(place(i), OTHER_HAND);
				return;
			}
		}
	}

	private Hands.Result wear() {
		walk.stand();
		boolean ready = uses(worn()) > 0;
		if (now - clicked <= arm.answer()) {
			return Hands.Result.BUSY;
		}
		if (ready && range(worn()) < flat(centre) + EXTRA && elytra() >= 0 && uses(at(elytra())) > uses(worn())) {
			ready = false;
		}
		if (ready) {
			enter(Step.OFF);
			return Hands.Result.BUSY;
		}
		int slot = elytra();
		if (slot < 0 || ++tries > TRIES) {
			return end(false);
		}
		if (!EndTask.elytra(worn())) {
			before = worn().copy();
		}
		change(slot);
		if (!route.isEmpty()) {
			// The server gets to this first and to the jump after it, so there is nothing to wait for.
			enter(Step.OFF);
		}
		return Hands.Result.BUSY;
	}

	private Hands.Result undress() {
		walk.stand();
		if (now - clicked <= arm.answer()) {
			return Hands.Result.BUSY;
		}
		if (undressed() && ++tries <= 2 * TRIES) {
			change(armour());
			return Hands.Result.BUSY;
		}
		if (mend()) {
			return Hands.Result.BUSY;
		}
		return end(!failed);
	}

	private Hands.Result off(List<Enderman> endermen) {
		if (!jumped) {
			walk.standUpright();
			if (since > LET_GO && player.onGround()) {
				jumped = true;
				down = 0;
				ghost = Vec3.ZERO;
				asked = -1000;
				look(player.getYRot(), 0);
				player.setDeltaMovement(0, JUMP, 0);
			} else if (since > 100) {
				return end(false);
			}
			return Hands.Result.BUSY;
		}
		if (player.onGround()) {
			if (++down > 2) {
				return end(false);
			}
			return Hands.Result.BUSY;
		}
		if (!route.isEmpty()) {
			enter(Step.GLIDE);
			return glide(endermen);
		}
		enter(Step.FLY);
		return fly(endermen);
	}

	// ---- Inside a city ----

	private Vec3 point(int i) {
		BlockPos cell = route.get(i);
		return new Vec3(cell.getX() + 0.5, cell.getY() + HOVER_AT, cell.getZ() + 0.5);
	}

	/** Whether the body can go there in a straight line. */
	private boolean open(Vec3 from, Vec3 to) {
		Vec3 way = to.subtract(from);
		int parts = Math.max(1, (int) Math.ceil(way.length() / 0.35));
		for (int i = 1; i <= parts; i++) {
			Vec3 at = from.add(way.scale((double) i / parts));
			if (!level.noCollision(player, new net.minecraft.world.phys.AABB(at.x - WIDE, at.y - 0.1, at.z - WIDE, at.x + WIDE, at.y + TALL, at.z + WIDE))) {
				return false;
			}
		}
		return true;
	}

	private Hands.Result glide(List<Enderman> endermen) {
		pilot.controls.sneak = false;
		if (player.hasEffect(MobEffects.LEVITATION)) {
			// A bullet has hit it. It only goes up until that is over.
			lifted = true;
			limit++;
			steer(Vec3.ZERO, true, endermen);
			return Hands.Result.BUSY;
		}
		BlockPos last = route.getLast();
		if (player.onGround() && since > 3) {
			player.setDeltaMovement(0, -0.1, 0);
			ghost = Vec3.ZERO;
			if (++down < 2 || (player.isFallFlying() && down < 40)) {
				return Hands.Result.BUSY;
			}
			if (!walk.anchor().equals(last) && since < 12 && ++tries <= TRIES) {
				enter(Step.OFF);
				return Hands.Result.BUSY;
			}
			if (undressed()) {
				// Whether that has worked is looked at later.
				change(armour());
			}
			return end(walk.anchor().equals(last));
		}
		down = 0;
		if (lifted) {
			drift("it was lifted off its way");
			return drift(endermen);
		}
		if (ticks > limit) {
			drift("it takes too long");
			return drift(endermen);
		}
		Vec3 at = player.position();
		if (aimed != null && at.distanceTo(aimed) > PUSHED && !back(at)) {
			drift("the server has moved it");
			return drift(endermen);
		}
		still = lately != null && at.distanceTo(lately) < 0.02 ? still + 1 : 0;
		lately = at;
		aimed = null;
		int cells = route.size() - 1;
		if (still > STILL) {
			drift("it is stuck");
			return drift(endermen);
		}
		if (cells == 0) {
			land(at, last, endermen);
			return Hands.Result.BUSY;
		}
		while (leg + 1 < cells && at.distanceTo(point(leg + 1)) < HOP_AHEAD && open(at, point(leg + 1))) {
			leg++;
		}
		Vec3 to = point(leg);
		Vec3 way = to.subtract(at);
		double far = way.length();
		if (leg == cells - 1 && way.horizontalDistance() < 0.1 && way.y > -0.5 && way.y < 0.3) {
			land(at, last, endermen);
			return Hands.Result.BUSY;
		}
		if (far < NARROW && leg + 1 < cells) {
			// Too narrow for a short cut, but from the middle of one cell into the next there is room.
			leg++;
			way = point(leg).subtract(at);
			far = way.length();
		}
		Vec3 want = far < 1.0e-3 ? Vec3.ZERO : way.scale(pace(at, way, far, last) / far);
		steer(want, true, endermen);
		aimed = player.isFallFlying() ? at.add(want) : null;
		return Hands.Result.BUSY;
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
		double speed = Math.min(HOP_SPEED, far);
		double fall = SOFT + GENTLY * Math.max(0, at.y - last.getY());
		if (-way.y / far * speed > fall) {
			// The server adds up the way down, and it may hear of several ticks at once.
			speed = fall * far / -way.y;
		}
		net.minecraft.world.phys.AABB body = new net.minecraft.world.phys.AABB(at.x - BODY, at.y, at.z - BODY, at.x + BODY, at.y + TALL, at.z + BODY);
		while (speed > SLOWLY && !level.noCollision(player, body.expandTowards(way.scale(speed / far)))) {
			speed *= 0.6;
		}
		return speed;
	}

	/** Down the last bit, onto a block that it may have to put there first. */
	private void land(Vec3 at, BlockPos last, List<Enderman> endermen) {
		// Here it may have to wait for a block.
		still = 0;
		Vec3 way = new Vec3(last.getX() + 0.5 - at.x, 0, last.getZ() + 0.5 - at.z);
		if (walk.floor(last.below())) {
			steer(way.add(0, -SOFT, 0), true, endermen);
			return;
		}
		steer(way.add(0, last.getY() + HOVER_AT - at.y, 0), true, endermen);
		arm.place(last.below());
		if (arm.refused(last.below()) >= REFUSED || arm.blocks() == 0) {
			drift("no block to land on");
		}
	}

	private void drift(String why) {
		Pilot.debug("end flight looks for another way at " + player.blockPosition().toShortString() + ": " + why);
		enter(Step.ADRIFT);
		if (++drifts > TRIES) {
			abandon("too many tries");
		}
	}

	/** Stays where it is until it is told where to go. */
	private Hands.Result drift(List<Enderman> endermen) {
		if (step != Step.ADRIFT) {
			return Hands.Result.BUSY;
		}
		steer(Vec3.ZERO, true, endermen);
		if (since > ADRIFT_LIMIT) {
			abandon("nobody knows where to go");
		}
		return Hands.Result.BUSY;
	}

	// ---- In the air ----

	private Hands.Result fly(List<Enderman> endermen) {
		pilot.controls.sneak = false;
		if (player.onGround() && since > 3) {
			// Down where it wanted to, or on something else. Either way the server has to notice first.
			player.setDeltaMovement(0, -0.1, 0);
			ghost = Vec3.ZERO;
			if (++down < 3 || (player.isFallFlying() && down < 40)) {
				return Hands.Result.BUSY;
			}
			boolean there = step == Step.LAND;
			if (!there && since < 40 && ++tries <= TRIES) {
				enter(Step.OFF);
				return Hands.Result.BUSY;
			}
			failed |= !there;
			tries = 0;
			enter(Step.DRESS);
			return Hands.Result.BUSY;
		}
		down = 0;
		if (landing && ticks % CHOOSE_EVERY == 0) {
			choose();
		}
		if (ticks > limit && !failed) {
			giveUp("I can't find my way there through the air");
		}
		if (ticks % CHOOSE_EVERY == 0 && !worn && uses(player) <= KEPT) {
			// It still flies for half a minute with that, and there is enough left to mend.
			worn = true;
			failed = true;
			pilot.say("The elytra is nearly used up, " + uses(player) + " uses left. I'm coming down before it is.");
			aim(refuge(), true, false);
			choose();
		}
		if (ticks > limit && spot == null && player.getY() < LOWEST && wingless()) {
			// Without wings and with nothing to come down on. A few blocks under the feet are the way out then.
			return end(false);
		}
		Vec3 at = player.position();
		Vec3 to = spot != null ? Vec3.atBottomCenterOf(spot) : Vec3.atBottomCenterOf(centre);
		double far = Math.hypot(to.x - at.x, to.z - at.z);
		if (step == Step.LAND && spot != null && at.y < spot.getY() - 0.5) {
			// Beside it and under it already.
			spot = null;
			to = Vec3.atBottomCenterOf(centre);
			far = Math.hypot(to.x - at.x, to.z - at.z);
		}
		if (step == Step.LAND && (spot == null || far > 2)) {
			enter(Step.FLY);
		} else if (step == Step.FLY && spot != null && far < 0.3) {
			enter(Step.LAND);
		}
		if (step == Step.LAND) {
			double left = at.y - to.y;
			double fall = left < SOFT_FROM ? SOFT : Math.min(SINK, SOFT + 0.1 * (left - SOFT_FROM));
			steer(new Vec3(to.x - at.x, -fall, to.z - at.z), true, endermen);
			return Hands.Result.BUSY;
		}
		onwards(at, to, far, endermen);
		return Hands.Result.BUSY;
	}

	private void onwards(Vec3 at, Vec3 to, double far, List<Enderman> endermen) {
		Vec3 way = far < 1.0e-3 ? Vec3.ZERO : new Vec3((to.x - at.x) / far, 0, (to.z - at.z) / far);
		boolean blocked = false;
		double free = LOOK;
		for (int i = 1; i <= Math.min(LOOK, far + 1); i++) {
			Vec3 point = at.add(way.scale(i));
			if (!terrain.loaded(BlockPos.containing(point))) {
				free = i;
				break;
			}
			if (closed(point) || shot(point)) {
				free = i;
				blocked = true;
				break;
			}
		}
		double speed = Math.min(far, Math.min(SPEED, 0.1 + 0.25 * far));
		if (free < LOOK) {
			speed = Math.min(speed, Math.max(0, (free - MARGIN) * 0.2));
		}
		double least = spot != null ? spot.getY() + OVER : wingless() ? HOLD : 0;
		if (at.y < least) {
			// Up first, and then over it.
			speed = Math.min(speed, Math.max(0, (far - UP_BEFORE) * 0.2));
		}
		double height = wingless() ? least : Math.max(cruise, least);
		double rise = at.y < height ? Math.min(CLIMB, height - at.y) : 0;
		if (blocked) {
			rise = CLIMB;
			cruise = Math.max(cruise, at.y + 2);
		}
		hovering = speed < 0.05 && !blocked ? hovering + 1 : 0;
		if (rise > 0 && roofed(at)) {
			// Something hangs over it. Back a little, and up there.
			rise = 0;
			speed = -0.5;
		}
		steer(new Vec3(way.x * speed, rise, way.z * speed), far < LOOK || free < LOOK || since < LOOK, endermen);
	}

	/** Whether there is something solid close to a point. */
	private boolean closed(Vec3 point) {
		BlockPos middle = BlockPos.containing(point);
		for (BlockPos pos : BlockPos.betweenClosed(middle.offset(-1, -2, -1), middle.offset(1, 2, 1))) {
			if (!terrain.state(pos).isAir()) {
				return true;
			}
		}
		return false;
	}

	private boolean roofed(Vec3 at) {
		BlockPos middle = BlockPos.containing(at);
		for (BlockPos pos : BlockPos.betweenClosed(middle.offset(-1, 1, -1), middle.offset(1, 4, 1))) {
			if (!terrain.state(pos).isAir()) {
				return true;
			}
		}
		return false;
	}

	private boolean shot(Vec3 point) {
		for (Vec3 foe : foes.get()) {
			// Not when it is that near anyway, or it would never get away from there.
			if (foe.distanceTo(point) < SHOT && foe.distanceTo(point) < foe.distanceTo(player.position())) {
				return true;
			}
		}
		return false;
	}

	/** The speed for this tick. careful: close to walls, or to where it comes down. */
	private void steer(Vec3 want, boolean careful, List<Enderman> endermen) {
		if (player.hasEffect(MobEffects.LEVITATION)) {
			// No elytra opens now, and it only goes up. To the side it is free to go.
			double part = Math.min(1, WINGLESS_SPEED / Math.max(0.01, want.horizontalDistance()));
			player.setDeltaMovement(want.x * part, player.getDeltaMovement().y, want.z * part);
			ghost = Vec3.ZERO;
			asked = now;
			return;
		}
		if (!player.isFallFlying()) {
			open();
		} else if (uses(worn()) <= 0 && elytra() >= 0 && now - clicked > arm.answer()) {
			// One for the other, and it never closes.
			change(elytra());
		}
		if (!player.isFallFlying()) {
			sink(want);
			return;
		}
		float yaw = player.getYRot();
		if (careful && ghost.horizontalDistance() > HARMLESS) {
			yaw = yaw(ghost.scale(-1));
		} else if (careful) {
			// Turning round and round the server's idea never gets fast in any direction.
			yaw += SPIN;
		} else if (want.horizontalDistance() > 0.1) {
			yaw = yaw(want);
		}
		float pitch = careful || arm.looksFine(yaw, 0, endermen) ? 0 : arm.looksFine(yaw, -20, endermen) ? -20 : 20;
		look(yaw, pitch);
		Vec3 speed = want;
		for (int i = 0; i < 8; i++) {
			speed = speed.add(want.subtract(glide(speed, yaw, pitch)));
		}
		player.setDeltaMovement(speed);
		ghost = glide(ghost, yaw, pitch);
		sunk = 0;
	}

	private static float yaw(Vec3 way) {
		return (float) Math.toDegrees(Math.atan2(way.z, way.x)) - 90f;
	}

	private void look(float yaw, float pitch) {
		player.setYRot(Mth.wrapDegrees(yaw));
		player.setXRot(pitch);
	}

	/** Opens the elytra, or puts on another when this one is used up. */
	private void open() {
		if (now - asked <= arm.answer() + 2 || now - clicked <= arm.answer()) {
			return;
		}
		if (uses(worn()) <= 0 && elytra() >= 0) {
			change(elytra());
			return;
		}
		if (!EndTask.elytra(worn()) || worn().nextDamageWillBreak()) {
			if (!told) {
				told = true;
				Pilot.debug("end flight goes on without an elytra from " + player.blockPosition().toShortString());
			}
			return;
		}
		asked = now;
		// It may have heard "on the ground" a moment ago, and opens none then. Hearing this twice it would close it again.
		player.connection.send(new ServerboundMovePlayerPacket.StatusOnly(false, player.horizontalCollision));
		if (player.tryToStartFallFlying()) {
			player.connection.send(new ServerboundPlayerCommandPacket(player, ServerboundPlayerCommandPacket.Action.START_FALL_FLYING));
		}
	}

	/** Whether nothing holds it up any more. */
	private boolean wingless() {
		return !player.isFallFlying() && !player.hasEffect(MobEffects.LEVITATION) && elytra() < 0 && (!EndTask.elytra(worn()) || worn().nextDamageWillBreak());
	}

	/** Without wings the way goes down, but so slowly that it still gets far. */
	private void sink(Vec3 want) {
		double part = Math.min(1, WINGLESS_SPEED / Math.max(0.01, want.horizontalDistance()));
		double fall = step == Step.LAND ? Math.max(WINGLESS_SINK, -want.y) : WINGLESS_SINK;
		if (want.y > 0 && now % DIP_EVERY >= DIP && wingless()) {
			// Over a wall. It only minds whoever goes 80 ticks without going down once.
			fall = -Math.min(want.y, WINGLESS_CLIMB);
		}
		player.setDeltaMovement(want.x * part, -fall, want.z * part);
		ghost = Vec3.ZERO;
		sunk += Math.max(0, fall);
		if (sunk > 2) {
			// It counts how far down it was since it last heard this.
			sunk = 0;
			player.connection.send(new ServerboundMovePlayerPacket.StatusOnly(true, player.horizontalCollision));
		}
	}

	/** What the game makes of a speed in one tick with an open elytra. */
	static Vec3 glide(Vec3 speed, float yaw, float pitch) {
		Vec3 look = Vec3.directionFromRotation(pitch, yaw);
		double lean = Math.toRadians(pitch);
		double side = Math.hypot(look.x, look.z);
		double fast = speed.horizontalDistance();
		double level = Math.cos(lean) * Math.cos(lean);
		Vec3 v = speed.add(0, GRAVITY * (-1 + 0.75 * level), 0);
		if (side <= 0) {
			return v.multiply(0.99, 0.98, 0.99);
		}
		if (v.y < 0) {
			double lift = v.y * -0.1 * level;
			v = v.add(look.x * lift / side, lift, look.z * lift / side);
		}
		if (lean < 0) {
			double up = fast * -Math.sin(lean) * 0.04;
			v = v.add(-look.x * up / side, up * 3.2, -look.z * up / side);
		}
		v = v.add((look.x / side * fast - v.x) * 0.1, 0, (look.z / side * fast - v.z) * 0.1);
		return v.multiply(0.99, 0.98, 0.99);
	}

	// ---- Where to come down ----

	/** How good a column is to land on, less is better, or -1. */
	private double rate(int x, int z, double apart, List<Vec3> foes) {
		int y = top(x, z);
		BlockPos feet = new BlockPos(x, y, z);
		if (y < 5 || !walk.floor(feet.below())) {
			return -1;
		}
		for (Vec3 foe : foes) {
			if (foe.y > y - apart && Math.hypot(foe.x - x - 0.5, foe.z - z - 0.5) < apart) {
				return -1;
			}
		}
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				if (Math.abs(top(x + dx, z + dz) - y) > 1) {
					return -1;
				}
			}
		}
		boolean thick = Terrain.id(terrain.state(feet.below())).equals("end_stone") && Terrain.id(terrain.state(feet.below(4))).equals("end_stone");
		// Up without wings is slow.
		double up = wingless() ? 3 * Math.max(0, y + OVER - player.getY()) : 0;
		return Math.hypot(x - centre.getX(), z - centre.getZ()) + (solid && !thick ? THIN : 0) + up;
	}

	private void choose() {
		List<Vec3> around = foes.get();
		if (spot != null) {
			score = rate(spot.getX(), spot.getZ(), SHOT_LEAST, around);
			if (score < 0 || top(spot.getX(), spot.getZ()) != spot.getY()) {
				spot = null;
			} else if (step == Step.LAND) {
				return;
			}
		}
		BlockPos best = null;
		double least = spot == null ? Double.MAX_VALUE : score - BETTER;
		boolean loaded = true;
		for (int far : new int[] {LAND_NEAR, LAND_FAR}) {
			for (double apart : new double[] {SHOT, SHOT_LEAST}) {
				for (int dx = -far; dx <= far && (best == null || far == LAND_NEAR); dx += 2) {
					for (int dz = -far; dz <= far; dz += 2) {
						int x = centre.getX() + dx;
						int z = centre.getZ() + dz;
						if (!terrain.loaded(new BlockPos(x, 64, z))) {
							loaded = false;
							continue;
						}
						if (Math.hypot(dx, dz) > far || Math.hypot(dx, dz) >= least) {
							continue;
						}
						double value = rate(x, z, apart, around);
						if (value >= 0 && value < least) {
							least = value;
							best = new BlockPos(x, top(x, z), z);
						}
					}
				}
				if (best != null || spot != null) {
					break;
				}
			}
			if (best != null || spot != null) {
				break;
			}
		}
		if (best != null) {
			spot = best;
			score = least;
		} else if (spot == null && (loaded && flat(centre) < LAND_FAR || hovering > HOVER)) {
			empty.add(centre);
			if (!failed) {
				giveUp("There is no place to land there");
			} else {
				aim(refuge(), true, false);
				Pilot.debug("end flight looks for land at " + centre.toShortString());
			}
		} else if (spot == null && failed && ticks % (3 * CHOOSE_EVERY) == 0) {
			// Something may have come into sight on the way.
			BlockPos near = nearest();
			if (near != null) {
				aim(near, true, false);
			}
		}
	}

	/** Back to where it came from if that is close, and otherwise down on whatever is nearest. */
	private void giveUp(String why) {
		Pilot.debug("end flight gives up at " + player.blockPosition().toShortString() + ": " + why);
		failed = true;
		landing = true;
		aim(empty.contains(from) || flat(from) > SEEN ? refuge() : from, true, false);
	}

	/** The land closest to it that it can see, or null. */
	private BlockPos nearest() {
		BlockPos here = player.blockPosition();
		BlockPos best = null;
		double least = Double.MAX_VALUE;
		for (int dx = -SEEN; dx <= SEEN; dx += 4) {
			for (int dz = -SEEN; dz <= SEEN; dz += 4) {
				BlockPos pos = here.offset(dx, 0, dz);
				double far = Math.hypot(dx, dz);
				if (far < least && terrain.loaded(pos) && rate(pos.getX(), pos.getZ(), SHOT, foes.get()) >= 0) {
					least = far;
					best = pos;
				}
			}
		}
		return best;
	}

	/** That, or else a place where there was land or should be. */
	private BlockPos refuge() {
		BlockPos near = nearest();
		if (near != null) {
			return near;
		}
		if (empty.contains(from) && empty.contains(goal)) {
			// To and fro between them, and it sees other land on the way.
			empty.clear();
			empty.add(centre);
		}
		return empty.contains(goal) || (!empty.contains(from) && flat(from) < flat(goal)) ? from : goal;
	}

	/** Whether it has given up on where it was to go. */
	boolean lost() {
		return failed;
	}
}
