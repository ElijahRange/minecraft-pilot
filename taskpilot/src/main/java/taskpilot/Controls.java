package taskpilot;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

/** Presses the player's own keys and turns the camera, so everything goes through normal game input. */
final class Controls {
	private static final float MAX_TURN = 45f;

	boolean forward;
	boolean jump;
	boolean attack;
	boolean use;
	boolean sneak;
	/** The block the attack key is meant for. */
	BlockPos digging;
	/** How fast to walk, and whether to walk up a whole block without jumping. */
	double pace = Tricks.WALK;
	boolean step;
	/** The same while sneaking, for the End mode. */
	boolean climb;

	/** The height to be at under water, or NaN to stay on top. */
	double depth = Double.NaN;

	private final Set<KeyMapping> held = new HashSet<>();

	/** Changes its mind after the keys have been set. */
	void jump(Minecraft mc, boolean want) {
		jump = want;
		set(mc.options.keyJump, want);
	}

	void begin() {
		depth = Double.NaN;
		forward = false;
		jump = false;
		attack = false;
		use = false;
		sneak = false;
		digging = null;
		pace = Tricks.WALK;
		step = false;
		climb = false;
	}

	void apply(Minecraft mc) {
		set(mc.options.keyUp, forward);
		set(mc.options.keyJump, jump);
		set(mc.options.keyAttack, attack);
		set(mc.options.keyUse, use);
		set(mc.options.keyShift, sneak);
		if (attack) {
			Tricks.lend(mc);
		}
	}

	void releaseAll() {
		depth = Double.NaN;
		pace = Tricks.WALK;
		step = false;
		climb = false;
		for (KeyMapping key : List.copyOf(held)) {
			set(key, false);
		}
	}

	/** Whether the player is holding a key to move, and not this. */
	boolean steered(Minecraft mc) {
		return List.of(mc.options.keyUp, mc.options.keyDown, mc.options.keyLeft, mc.options.keyRight, mc.options.keyJump, mc.options.keyShift).stream()
				.anyMatch(key -> key.isDown() && !held.contains(key));
	}

	private void set(KeyMapping key, boolean want) {
		if (!want && !held.contains(key)) {
			return;
		}
		if (key.isDown() != want) {
			key.setDown(want);
			// Keys set to "toggle" in the options flip on every press instead of following the value.
			if (key.isDown() != want) {
				key.setDown(true);
			}
		}
		if (want) {
			held.add(key);
		} else {
			held.remove(key);
		}
	}

	/** Turns towards a point. Returns true once the camera is on it. */
	static boolean lookAt(LocalPlayer player, Vec3 point) {
		Vec3 d = point.subtract(player.getEyePosition());
		double flat = Math.sqrt(d.x * d.x + d.z * d.z);
		float yaw = flat < 1.0e-3 ? player.getYRot() : (float) Math.toDegrees(Math.atan2(d.z, d.x)) - 90f;
		float pitch = (float) -Math.toDegrees(Math.atan2(d.y, flat));
		return turn(player, yaw, pitch);
	}

	static boolean turn(LocalPlayer player, float yaw, float pitch) {
		float dYaw = Mth.wrapDegrees(yaw - player.getYRot());
		float dPitch = pitch - player.getXRot();
		player.setYRot(player.getYRot() + Math.clamp(dYaw, -MAX_TURN, MAX_TURN));
		player.setXRot(Math.clamp(player.getXRot() + Math.clamp(dPitch, -MAX_TURN, MAX_TURN), -90f, 90f));
		return Math.abs(dYaw) <= MAX_TURN && Math.abs(dPitch) <= MAX_TURN;
	}
}
