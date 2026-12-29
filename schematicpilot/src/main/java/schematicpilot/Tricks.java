package schematicpilot;

import java.lang.reflect.Field;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;

import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.phys.Vec3;

/** What an ordinary server lets through although no player could do it by hand. Each has its own switch. */
final class Tricks {
	enum Kind {
		DIG("finishes a block at 70 %, goes on to the next without a pause, and digs what is in the way without looking at it, even behind walls"),
		FALL("falls from any height without getting hurt"),
		PUSH("is not pushed around by hits and explosions"),
		LAVA("shoots up out of lava and water"),
		AURA("hits monsters from 5 blocks away, before they can hit back"),
		PACE("walks as fast as sprinting or faster, without getting hungry"),
		REACH("places twice as many blocks at once, and digs, places and opens chests from a little further away"),
		WATER("walks on water instead of swimming in it"),
		FLY("flies with the elytra it finds in your inventory, up to the top of the build, to the chests and to materials further away, instead of climbing and walking");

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

	/** The server takes a block for dug out from 70 % on, counted from its own clock. */
	private static final double DIG_FASTER = 1.42;
	private static final double STEP = 0.6;
	static final double HAND = 4.5;
	/** The server allows one block more than usual, so 5.5. The rest is for when it sees the player a little further back. */
	private static final double LONG_HAND = 5.2;
	/** From 4 blocks on a fall hurts. */
	private static final double FALL_AT_ONCE = 3.5;
	/** Faster than this and a few packets arriving together look like too big a move to the server. */
	private static final double FALL_SPEED = 1.9;
	private static final int CALM = 20;
	private static final int MANY_BACK = 8;
	private static final Field PAUSE = field(MultiPlayerGameMode.class, "destroyDelay");
	/** The block the game last began to dig. */
	private static final Field TARGET = field(MultiPlayerGameMode.class, "destroyBlockPos");
	private static final Field GRABBED = field(MouseHandler.class, "mouseGrabbed");
	private static boolean lent;
	private static final BlockPos NOWHERE = new BlockPos(-1, -10000, -1);

	private final Minecraft mc;
	private final LocalPlayer player;
	private final Afloat water;
	private final Set<Kind> on = EnumSet.noneOf(Kind.class);
	private double lastY;
	/** How far the player fell since the server last took it to be on the ground. */
	private double fallen;
	/** Already falling when this began, so nobody knows how far. */
	private boolean unsure;
	private Vec3 motion;
	private Vec3 place;
	/** What the last tick was spent on digging. */
	private BlockPos hitting;
	/** Has said that it digs without the mouse. */
	private boolean behind;
	/** Blocks that came back one after the other, and when the last one did. */
	private int back;
	private int backAt;
	/** Ticks on firm ground since the job ended. The last of a step can still go over an edge. */
	private int calm;
	/** Under way with the elytra, which sees to everything by itself. */
	boolean airborne;

	/** before: what the job before this one knew, in case it ended in mid-air. */
	Tricks(Minecraft mc, Set<Kind> kinds, Tricks before) {
		this.mc = mc;
		this.player = mc.player;
		this.on.addAll(kinds);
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
			Pilot.debug("no way to change " + name + ": " + e);
			return null;
		}
	}

	boolean on(Kind kind) {
		return on.contains(kind);
	}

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

	/** Comes up from under water, whatever there was to do. */
	void up() {
		water.up();
	}

	/** After the keys for this tick are set, and before the game acts on them. */
	void act(Controls controls) {
		if (!airborne) {
			water.act(controls);
		}
		if (controls.attack) {
			lend();
		}
		BlockPos digging = controls.attack && controls.digging != null ? controls.digging.immutable() : null;
		if (digging != null) {
			startOver(digging);
			if (on(Kind.DIG)) {
				dig(digging);
			}
		}
		hitting = digging;
		boolean fast = on(Kind.PACE) && !controls.sneak && !player.isInWater();
		set(Attributes.MOVEMENT_SPEED, fast ? controls.pace : WALK);
		set(Attributes.STEP_HEIGHT, fast && controls.step ? 1 : STEP);
	}

	/**
	 * The game digs only while it holds the mouse. It lets go of it for every window that opens, and takes it back only when it is
	 * the one in front. So with the player busy elsewhere, one look into a chest was enough, and nothing could be dug any more.
	 */
	private void lend() {
		if (GRABBED == null || mc.gui.screen() != null || mc.mouseHandler.isMouseGrabbed()) {
			return;
		}
		try {
			GRABBED.setBoolean(mc.mouseHandler, true);
			lent = true;
			if (!behind) {
				behind = true;
				Helper.note(mc, Helper.SAID, "The game does not hold the mouse. I dig all the same.");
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
			// After a change of dimension the new player has taken over the changed values.
			reset(mc.player);
		}
	}

	private static void reset(LocalPlayer player) {
		set(player, Attributes.BLOCK_BREAK_SPEED, 1);
		set(player, Attributes.BLOCK_INTERACTION_RANGE, HAND);
		set(player, Attributes.MOVEMENT_SPEED, WALK);
		set(player, Attributes.STEP_HEIGHT, STEP);
	}

	/** Whether the player is still falling after the job has ended, which has to be seen through. */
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

	/**
	 * The game goes by the place and the tool alone. Where it dug a block before and a new one stands now, it takes the new one
	 * for the old one, and tells the server only when it is done, not when it begins. The server then puts the block back, every time.
	 */
	private void startOver(BlockPos pos) {
		if (TARGET == null || pos.equals(hitting) && mc.gameMode.isDestroying()) {
			return;
		}
		try {
			if (pos.equals(TARGET.get(mc.gameMode))) {
				mc.gameMode.stopDestroyBlock();
				TARGET.set(mc.gameMode, NOWHERE);
				Pilot.debug("beginning anew on " + pos.toShortString() + (player.onGround() ? "" : ", not on the ground") + (player.isInWater() ? ", in water" : ""));
				back = player.tickCount - backAt > CALM * 5 ? 1 : back + 1;
				backAt = player.tickCount;
				if (back % MANY_BACK == 0) {
					// Perhaps the server has something else in hand than what shows here.
					Slots.doubt();
				}
			}
		} catch (IllegalAccessException e) {
			Pilot.debug("cannot begin anew: " + e);
		}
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
}
