package taskpilot;

import java.lang.reflect.Method;
import java.util.EnumSet;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

/** The miner's fast digging for the player's own left click, while neither mod is pressing the keys. */
final class ByHand {
	private static final String SETTING = "fastbreak";

	private static boolean on = Tricks.setting(SETTING);
	private static Tricks tricks;
	private static LocalPlayer player;
	private static Method builder;
	private static boolean looked;

	private ByHand() { }

	/** Another version may have changed the setting meanwhile. */
	static void again() {
		on = Tricks.setting(SETTING);
		looked = false;
	}

	/** For another version. The player's own speed comes back. */
	static void letGo() {
		end();
		tricks = null;
	}

	static boolean on() {
		return on;
	}

	/** Counts at once. Returns false when it could not be saved for the next start of the game. */
	static boolean choose(boolean want) {
		on = want;
		return Tricks.set(SETTING, want);
	}

	static String text() {
		return "Fast break by hand is " + (on ? "on" : "off");
	}

	/** For the key: says it above the hotbar, where it doesn't fill up the chat. */
	static void toggle(Minecraft mc) {
		boolean saved = choose(!on);
		if (mc.player != null) {
			mc.player.sendOverlayMessage(Component.literal(text() + (saved ? "" : ", but I couldn't save that")));
		}
	}

	/** Start of a tick, before the game acts on the mouse. */
	static void begin(Minecraft mc) {
		try {
			if (!on || mc.player == null || mc.gameMode == null || mc.gameMode.getPlayerMode() != GameType.SURVIVAL || !Pilot.idle() || building()) {
				end();
				tricks = null;
				return;
			}
			if (tricks == null || player != mc.player) {
				player = mc.player;
				tricks = new Tricks(mc, EnumSet.of(Tricks.Kind.DIG), null);
			}
			tricks.hit(target(mc));
		} catch (RuntimeException | LinkageError e) {
			// A mistake here should cost the speed, not the game.
			on = false;
			tricks = null;
			System.out.println("[TaskPilot] fast break by hand is off because of an error");
			e.printStackTrace(System.out);
		}
	}

	/** End of a tick. Only the digging in between was meant to be faster. */
	static void end() {
		if (tricks != null) {
			tricks.stop();
		}
	}

	/** The block that the game is about to dig at, or null. */
	private static BlockPos target(Minecraft mc) {
		if (!mc.options.keyAttack.isDown() || mc.gui.screen() != null || mc.getCameraEntity() != player || player.isUsingItem()) {
			return null;
		}
		HitResult hit = player.raycastHitResult(1f, player);
		return hit instanceof BlockHitResult block && hit.getType() == HitResult.Type.BLOCK ? block.getBlockPos().immutable() : null;
	}

	/** SchematicPilot digs with the same trick and sets the speed itself. */
	@SuppressWarnings("unchecked")
	static boolean building() {
		// SchematicPilot can be replaced while the game runs. Then the class by this name is another one.
		Class<?> live = FabricLoader.getInstance().getObjectShare().get("pilotlive:type") instanceof java.util.function.Function<?, ?> type
				&& ((java.util.function.Function<String, Object>) type).apply("schematicpilot.Pilot") instanceof Class<?> found ? found : null;
		if (!looked || live != null && (builder == null || builder.getDeclaringClass() != live)) {
			looked = true;
			try {
				Method running = (live != null ? live : Class.forName("schematicpilot.Pilot")).getDeclaredMethod("running");
				running.setAccessible(true);
				builder = running;
			} catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
				Pilot.debug("no SchematicPilot: " + e);
			}
		}
		try {
			return builder != null && (boolean) builder.invoke(null);
		} catch (ReflectiveOperationException e) {
			return false;
		}
	}
}