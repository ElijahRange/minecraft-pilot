package taskpilot;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.phys.Vec3;

/** What an ordinary server lets through although no player could do it by hand. Each has its own switch. The same as in SchematicPilot. */
final class Tricks {
	enum Kind {
		DIG("finishes a block at 70 % and goes on to the next without a pause"),
		MANY("digs several blocks at once, without looking at them"),
		LAYERS("clears up to three layers of a chunk at a time, so that it walks less"),
		FALL("falls from any height without getting hurt"),
		PLACE("puts up to 8 blocks a tick into water and lava without looking at them, and closes its shelter that way"),
		PUSH("is not pushed around by hits and explosions"),
		AURA("hits monsters from 5 blocks away, before they can hit back, and through the lid of its closed hole"),
		PACE("walks faster and up steps without jumping, and doesn't get hungry from it"),
		REACH("digs, places and hits animals from a little further away"),
		LAVA("shoots up out of lava and water"),
		WATER("walks on water instead of swimming in it"),
		FLY("flies out of the pit to the chests and back with the elytra it finds in your inventory, for /pilot chunk, chunks and area, and to the pillars for /pilot obsidian. /pilot end has a switch of its own: /pilot end fly");

		final String does;

		Kind(String does) {
			this.does = does;
		}

		String id() {
			return name().toLowerCase(Locale.ROOT);
		}
	}

	/** Walking, as fast as sprinting, for getting away, and for long straight stretches. */
	static final double WALK = 0.1;
	static final double BRISK = 0.13;
	static final double RUN = 0.16;
	static final double DASH = 0.2;
	private static final double STEP = 0.6;
	/** Of ordinary ground. On ice nothing would stop the player at the end of a step. */
	private static final double FRICTION = 0.6;
	static final double HAND = 4.5;
	/** The server allows one block more than usual, so 5.5. The rest is for when it sees the player a little further back. */
	private static final double LONG_HAND = 5.2;

	private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("taskpilot.properties");
	/** The server takes a block for dug out from 70 % on, counted from its own clock. */
	private static final double DIG_FASTER = 1.42;
	/** From 4 blocks on a fall hurts. */
	private static final double FALL_AT_ONCE = 3.5;
	/** Faster than this and a few packets arriving together look like too big a move to the server. */
	private static final double FALL_SPEED = 1.9;
	/** Falling at least this fast means it has come down more than a step. */
	private static final double DROPPING = -0.5;
	private static final double SHOOT_UP = 0.4;
	private static final int CALM = 20;
	private static final Field PAUSE = field(MultiPlayerGameMode.class, "destroyDelay");
	/** The block the game believes it is digging. The tests take this away to see what happens without. */
	static Field target = field(MultiPlayerGameMode.class, "destroyBlockPos");
	private static final Field GRABBED = field(MouseHandler.class, "mouseGrabbed");
	private static boolean lent;
	private static boolean behind;
	private static final BlockPos NOWHERE = new BlockPos(0, -2000, 0);
	/** Tests switch it off to see what happens without. */
	static boolean insist = true;

	private final Minecraft mc;
	private final LocalPlayer player;
	private final Afloat water;
	private final Set<Kind> on;
	private double lastY;
	/** How far the player fell since the server last took it to be on the ground. */
	private double fallen;
	/** Already falling when this began, so nobody knows how far. */
	private boolean unsure;
	private Vec3 motion;
	private Vec3 place;
	/** The block the attack key was held on in the last tick. */
	private BlockPos hitting;
	/** Where it last began anew. */
	private BlockPos anew;
	/** Ticks on firm ground since the job ended. The last of a step can still go over an edge. */
	private int calm;
	/** Under way with the elytra, which sees to everything by itself. */
	boolean airborne;

	/** before: what the job before this one knew, in case it ended in mid-air. */
	Tricks(Minecraft mc, Set<Kind> kinds, Tricks before) {
		this.mc = mc;
		this.player = mc.player;
		this.on = kinds;
		boolean same = before != null && before.player == player;
		this.lastY = same ? before.lastY : player.getY();
		this.fallen = same ? before.fallen : 0;
		this.unsure = same ? before.unsure : !player.onGround();
		this.place = same ? before.place : null;
		this.water = new Afloat(mc, this.on.contains(Kind.WATER));
	}

	private static Field field(Class<?> owner, String name) {
		try {
			Field field = owner.getDeclaredField(name);
			field.setAccessible(true);
			return field;
		} catch (ReflectiveOperationException | RuntimeException e) {
			System.out.println("[TaskPilot] cannot get at " + name + ", digging goes on without: " + e);
			return null;
		}
	}

	// ---- Settings ----

	/** Something that is on until it is switched off. */
	static boolean setting(String name) {
		return !"off".equals(stored().getProperty(name));
	}

	/** Returns false when it could not be saved. */
	static boolean set(String name, boolean on) {
		Properties stored = stored();
		stored.setProperty(name, on ? "on" : "off");
		try (Writer out = Files.newBufferedWriter(FILE)) {
			stored.store(out, "TaskPilot: /pilot cheat shows what these do");
			return true;
		} catch (IOException e) {
			System.out.println("[TaskPilot] cannot write " + FILE + ": " + e);
			return false;
		}
	}

	private static Properties stored() {
		Properties stored = new Properties();
		if (Files.exists(FILE)) {
			try (Reader in = Files.newBufferedReader(FILE)) {
				stored.load(in);
			} catch (IOException | IllegalArgumentException e) {
				System.out.println("[TaskPilot] cannot read " + FILE + ": " + e);
			}
		}
		return stored;
	}

	/** Everything is on until it is switched off. */
	static Set<Kind> chosen() {
		Properties stored = stored();
		Set<Kind> chosen = EnumSet.noneOf(Kind.class);
		for (Kind kind : Kind.values()) {
			if (!"off".equals(stored.getProperty(kind.id()))) {
				chosen.add(kind);
			}
		}
		return chosen;
	}

	/** Counts from the next task on. Returns false when it could not be saved. */
	static boolean choose(Kind kind, boolean on) {
		return set(kind.id(), on);
	}

	boolean on(Kind kind) {
		return on.contains(kind);
	}

	// ---- Every tick ----

	/** Start of a tick, before anything looks at the player. */
	void begin() {
		set(Attributes.BLOCK_BREAK_SPEED, 1);
		set(Attributes.BLOCK_INTERACTION_RANGE, on(Kind.REACH) ? LONG_HAND : HAND);
		if (on(Kind.PUSH) && motion != null && player.position().distanceToSqr(place) < 1.0e-6 && !player.getDeltaMovement().equals(motion)) {
			// Between two ticks nothing changes the speed but the server.
			player.setDeltaMovement(motion);
		}
		motion = null;
		fall(moved());
		if (!airborne) {
			afloat();
		}
	}

	/** Digging takes five times as long for somebody the server believes to be in the air. So it is told, and before the block is. */
	private boolean afloat() {
		if (!water.begin()) {
			return false;
		}
		if (hitting != null || fallen > 0.5 || player.getDeltaMovement().horizontalDistanceSqr() < 1.0e-6) {
			player.connection.send(new ServerboundMovePlayerPacket.StatusOnly(true, player.horizontalCollision));
		}
		fallen = 0;
		unsure = false;
		return true;
	}

	boolean onWater() {
		return water.riding();
	}

	/** Comes up from under water, whatever there was to do. */
	void up() {
		water.up();
	}

	/** After the keys for this tick are set, and before the game acts on them. */
	void act(Controls controls) {
		if (!airborne) {
			water.act(controls);
		}
		hit(controls.attack && controls.digging != null ? controls.digging.immutable() : null);
		boolean fast = on(Kind.PACE) && !controls.sneak && !player.isInWater();
		set(Attributes.MOVEMENT_SPEED, fast ? controls.pace : WALK);
		set(Attributes.STEP_HEIGHT, controls.climb || fast && controls.step ? 1 : STEP);
		double ground = player.level().getBlockState(player.getBlockPosBelowThatAffectsMyMovement()).getBlock().getFriction();
		set(Attributes.FRICTION_MODIFIER, on(Kind.PACE) && ground > FRICTION + 0.01 ? (1 - FRICTION) / (1 - ground) : 1);
	}

	/** digging: the block the attack key is held on, or null. */
	void hit(BlockPos digging) {
		set(Attributes.BLOCK_BREAK_SPEED, 1);
		if (insist && hitting != null && !hitting.equals(digging) && player.level().getBlockState(hitting).isAir()) {
			// One tick later the server agrees more easily that it was dug long enough.
			done(hitting);
		}
		if (digging != null) {
			startOver(digging);
			if (on(Kind.DIG)) {
				dig(digging);
			}
		}
		hitting = digging;
	}

	/**
	 * The game digs with the attack key only while it holds the mouse. It lets go of it for every window that opens, and takes it back only
	 * when it is the one in front. So with the player busy elsewhere, one look into a chest was enough, and no tree was cut any more.
	 */
	static void lend(Minecraft mc) {
		if (GRABBED == null || mc.gui.screen() != null || mc.mouseHandler.isMouseGrabbed()) {
			return;
		}
		try {
			GRABBED.setBoolean(mc.mouseHandler, true);
			lent = true;
			if (!behind) {
				behind = true;
				System.out.println("[TaskPilot] the game does not hold the mouse, digging all the same");
			}
		} catch (IllegalAccessException e) {
			Pilot.debug("cannot dig without the mouse: " + e);
		}
	}

	/** At the end of the same tick, or the view would turn with a mouse that is busy elsewhere. */
	static void giveBack(Minecraft mc) {
		if (!lent) {
			return;
		}
		lent = false;
		try {
			GRABBED.setBoolean(mc.mouseHandler, false);
		} catch (IllegalAccessException e) {
			Pilot.debug("cannot let go of the mouse: " + e);
		}
	}

	/** End of a tick. */
	void end() {
		motion = player.getDeltaMovement();
		place = player.position();
	}

	/** Puts everything back that would stay changed. */
	void stop() {
		reset(player);
		if (mc.player != null && mc.player != player) {
			// After a respawn or a change of dimension the new player has taken over the changed values.
			reset(mc.player);
		}
	}

	private static void reset(LocalPlayer player) {
		set(player, Attributes.BLOCK_BREAK_SPEED, 1);
		set(player, Attributes.BLOCK_INTERACTION_RANGE, HAND);
		set(player, Attributes.MOVEMENT_SPEED, WALK);
		set(player, Attributes.STEP_HEIGHT, STEP);
		set(player, Attributes.FRICTION_MODIFIER, 1);
	}

	// ---- Falling ----

	/** In the middle of a fall that only this keeps harmless. */
	boolean dropping() {
		return on(Kind.FALL) && !unsure && player == mc.player && !player.isDeadOrDying() && !player.onGround() && !player.isInWater()
				&& !player.isInLava() && player.getDeltaMovement().y < DROPPING;
	}

	/** After the job has ended: a fall that has begun has to be seen through. Returns false once that is over. */
	boolean landing(boolean rival) {
		if (player != mc.player || player.isDeadOrDying()) {
			return false;
		}
		if (on(Kind.FALL)) {
			fall(moved());
		}
		if (airborne) {
			calm = 0;
			return true;
		}
		boolean steered = rival || mc.options.keyUp.isDown() || mc.options.keyDown.isDown() || mc.options.keyLeft.isDown() || mc.options.keyRight.isDown()
				|| mc.options.keyJump.isDown() || mc.options.keyShift.isDown();
		if (water.on() && !steered && (afloat() || player.isInWater())) {
			// Left alone in deep water the player would drown.
			water.act(null);
			calm = 0;
			return true;
		}
		calm = player.onGround() || player.isInWater() ? calm + 1 : 0;
		return on(Kind.FALL) && calm < CALM;
	}

	/** When the server has moved the player, it may not have heard the last packets. It has to be told again at once. */
	private boolean moved() {
		if (place == null || player.position().distanceToSqr(place) <= 1.0e-6) {
			return false;
		}
		fallen = FALL_AT_ONCE;
		return true;
	}

	/**
	 * Every time the server hears that the player is on the ground, it deals out the damage for the way down so far and
	 * starts counting again. So it has to hear that before 4 blocks have come together, over and over until the end.
	 * This has to go out ahead of the position of the same tick.
	 */
	private void fall(boolean moved) {
		double y = player.getY();
		fallen += Math.max(0, lastY - y);
		lastY = y;
		// Moved from the ground into the air, the player still counts as standing until the end of this tick.
		if (!moved && (player.onGround() || player.isInWater())) {
			fallen = 0;
			unsure = false;
			return;
		}
		Vec3 speed = player.getDeltaMovement();
		if (!on(Kind.FALL) || unsure || speed.y >= 0 || player.isPassenger() || player.isFallFlying() || player.getAbilities().flying) {
			return;
		}
		if (speed.y < -FALL_SPEED) {
			player.setDeltaMovement(speed.x, -FALL_SPEED, speed.z);
		}
		if (fallen - player.getDeltaMovement().y > FALL_AT_ONCE) {
			player.connection.send(new ServerboundMovePlayerPacket.StatusOnly(true, player.horizontalCollision));
			fallen = 0;
		}
	}

	// ---- Digging ----

	/**
	 * The game goes by the place and the tool alone. Where it last began on a block, like at the lid of a hole, it takes a new one
	 * for the old one and only tells the server when it is done, not when it begins. The server then puts the block back, every time.
	 */
	private void startOver(BlockPos pos) {
		if (target == null || (pos.equals(hitting) && mc.gameMode.isDestroying())) {
			return;
		}
		try {
			if (pos.equals(target.get(mc.gameMode))) {
				if (insist && pos.equals(anew)) {
					// Of the blocks it thinks were done too early the server finishes one by itself, and drops the others. If that
					// one can't be dug, like bedrock, this never ends. But it still counts from the last start, so now it agrees.
					done(pos);
				}
				anew = pos;
				mc.gameMode.stopDestroyBlock();
				target.set(mc.gameMode, NOWHERE);
				Pilot.debug("beginning anew on " + pos);
			}
		} catch (IllegalAccessException e) {
			Pilot.debug("cannot begin anew: " + e);
		}
	}

	/** Says once more that a block is done. Means nothing to the server when it is gone already or another one was begun. */
	private void done(BlockPos pos) {
		player.connection.send(new ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK, pos, Direction.UP));
	}

	/** The client then thinks it is done when the server is just past 70 %. */
	private void dig(BlockPos pos) {
		float progress = player.level().getBlockState(pos).getDestroyProgress(player, player.level(), pos);
		if (progress > 0 && progress < 1) {
			// Never a whole block in one tick. The client would then not tell the server that it is done.
			set(Attributes.BLOCK_BREAK_SPEED, Math.clamp(0.999 / progress, 1, DIG_FASTER));
		}
		try {
			if (PAUSE != null) {
				PAUSE.setInt(mc.gameMode, 0);
			}
		} catch (IllegalAccessException e) {
			Pilot.debug("cannot skip the pause: " + e);
		}
	}

	private void set(Holder<Attribute> attribute, double value) {
		set(player, attribute, value);
	}

	private static void set(LocalPlayer player, Holder<Attribute> attribute, double value) {
		AttributeInstance instance = player.getAttribute(attribute);
		if (instance != null && instance.getBaseValue() != value) {
			instance.setBaseValue(value);
		}
	}

	// ---- Lava and water ----

	/** Rising in a liquid is left to the client, and so is how fast. shore: where to come out, or null. */
	void shootUp(BlockPos shore) {
		if (on(Kind.LAVA)) {
			player.setDeltaMovement(player.getDeltaMovement().x, SHOOT_UP, player.getDeltaMovement().z);
			if (shore != null) {
				drift(shore);
			}
		}
	}

	void drift(BlockPos to) {
		if (on(Kind.LAVA)) {
			Vec3 way = Vec3.atBottomCenterOf(to).subtract(player.position());
			Vec3 flat = new Vec3(way.x, 0, way.z);
			Vec3 push = flat.length() > SHOOT_UP ? flat.normalize().scale(SHOOT_UP) : flat;
			player.setDeltaMovement(push.x, player.getDeltaMovement().y, push.z);
		}
	}
}
