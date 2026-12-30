package taskpilot;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.game.ServerboundPlayerInputPacket;
import net.minecraft.util.Util;
import net.minecraft.world.entity.player.Input;

/**
 * Keeps a server from throwing the player out for being idle. Its clock starts anew with every message about the keys the player
 * holds, also one that changes nothing. Nothing is pressed here, so it works in the background and with a chest or a menu open.
 */
final class Awake {
	private static final String SETTING = "afk";

	/** Milliseconds. The limit of a Realm can't be seen from here. The one known kick came at most 68 minutes after the last key. */
	static long every = 4 * 60 * 1000;

	private static boolean on = Tricks.setting(SETTING);
	private static ClientPacketListener server;
	private static long last;
	private static boolean ducked;

	private Awake() { }

	/** Another version may have changed the setting meanwhile. */
	static void again() {
		on = Tricks.setting(SETTING);
	}

	/** The next sneak on the spot is still to be ended. */
	static boolean ducked() {
		return ducked;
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
		return "Staying online while you are idle is " + (on ? "on" : "off");
	}

	/** End of a tick, when the game has told the server about the keys. */
	static void tick(Minecraft mc) {
		LocalPlayer player = mc.player;
		if (player == null || player.connection != server) {
			server = player == null ? null : player.connection;
			last = Util.getMillis();
			ducked = false;
			return;
		}
		Input keys = player.getLastSentInput();
		if (ducked) {
			ducked = false;
			server.send(new ServerboundPlayerInputPacket(keys));
			return;
		}
		if (!on || Util.getMillis() - last < every) {
			return;
		}
		last = Util.getMillis();
		// A sneak of one tick, where it can't do anything: it would throw a rider off, and a bot tells the server itself when it sneaks.
		ducked = keys.equals(Input.EMPTY) && player.onGround() && !player.isPassenger() && Pilot.idle() && !ByHand.building();
		server.send(new ServerboundPlayerInputPacket(ducked ? new Input(false, false, false, false, false, true, false) : keys));
	}
}