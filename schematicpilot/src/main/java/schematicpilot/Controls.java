package schematicpilot;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** Presses the player's own keys and turns the camera, so everything goes through normal game input. */
final class Controls {
	private static final float MAX_TURN = 45f;

	boolean forward;
	boolean back;
	boolean sprint;
	boolean jump;
	boolean attack;
	boolean use;
	boolean sneak;
	/** One single right-click, unlike use, which holds the button down. */
	boolean clickUse;
	/** The block the attack is meant for. */
	BlockPos digging;
	/** How fast to walk, and whether to walk up a whole block without jumping. */
	double pace = Tricks.WALK;
	boolean step;

	/** The height to be at under water, or NaN to stay on top. */
	double depth = Double.NaN;

	/** Swims under water by itself, with the keys, so nothing keeps it on top. */
	boolean dive;

	/** Where to go in the water, whichever way that runs, or null. */
	net.minecraft.world.phys.Vec3 wade;

	private final Set<KeyMapping> held = new HashSet<>();

	/** Changes its mind after the keys have been set. */
	void jump(Minecraft mc, boolean want) {
		jump = want;
		set(mc.options.keyJump, want);
	}

	void begin() {
		depth = Double.NaN;
		dive = false;
		wade = null;
		forward = false;
		back = false;
		sprint = false;
		jump = false;
		attack = false;
		use = false;
		sneak = false;
		clickUse = false;
		digging = null;
		pace = Tricks.WALK;
		step = false;
	}

	void apply(Minecraft mc) {
		sneak |= slipping(mc);
		set(mc.options.keyUp, forward);
		set(mc.options.keyDown, back);
		set(mc.options.keySprint, sprint);
		set(mc.options.keyJump, jump);
		set(mc.options.keyAttack, attack);
		set(mc.options.keyUse, use);
		set(mc.options.keyShift, sneak);
		if (clickUse) {
			KeyMapping.click(net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper.getBoundKeyOf(mc.options.keyUse));
		}
	}

	/** Leaning out over an edge and not quite at rest. Letting go of sneak now, the last of the slide can go over it. */
	private boolean slipping(Minecraft mc) {
		LocalPlayer player = mc.player;
		if (forward || jump || !player.onGround() || player.getDeltaMovement().horizontalDistanceSqr() < 1.0e-6) {
			return false;
		}
		Vec3 at = player.position();
		return player.level().noCollision(player, new AABB(at.x - 0.05, at.y - 0.6, at.z - 0.05, at.x + 0.05, at.y - 0.01, at.z + 0.05));
	}

	void releaseAll() {
		depth = Double.NaN;
		dive = false;
		wade = null;
		digging = null;
		pace = Tricks.WALK;
		step = false;
		for (KeyMapping key : List.copyOf(held)) {
			set(key, false);
		}
	}

	/** It is this mod that holds it down, and not the player. */
	boolean holds(KeyMapping key) {
		return held.contains(key);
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
		return turn(player, yaw(d, player.getYRot()), pitch(d));
	}

	static float yaw(Vec3 d, float straightDown) {
		return d.x * d.x + d.z * d.z < 1.0e-6 ? straightDown : Mth.wrapDegrees((float) Math.toDegrees(Math.atan2(d.z, d.x)) - 90f);
	}

	static float pitch(Vec3 d) {
		return (float) -Math.toDegrees(Math.atan2(d.y, Math.sqrt(d.x * d.x + d.z * d.z)));
	}

	static boolean turn(LocalPlayer player, float yaw, float pitch) {
		float dYaw = Mth.wrapDegrees(yaw - player.getYRot());
		float dPitch = pitch - player.getXRot();
		player.setYRot(player.getYRot() + Math.clamp(dYaw, -MAX_TURN, MAX_TURN));
		player.setXRot(Math.clamp(player.getXRot() + Math.clamp(dPitch, -MAX_TURN, MAX_TURN), -90f, 90f));
		return Math.abs(dYaw) <= MAX_TURN && Math.abs(dPitch) <= MAX_TURN;
	}
}
