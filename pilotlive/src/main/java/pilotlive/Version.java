package pilotlive;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;

import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;

/** One version of a mod with everything it has hooked into. */
final class Version implements Host {
	private static final Map<String, KeyMapping> KEYS = new HashMap<>();
	/** Set once the game has read its settings. From then on it takes no more keys. */
	static boolean started;

	final String name;
	/** The file it came from, by its checksum. Empty for the one the game started with. */
	final String sum;
	final ClassLoader loader;
	final Work work;
	final List<Consumer<Minecraft>> startTick = new ArrayList<>();
	final List<Consumer<Minecraft>> endTick = new ArrayList<>();
	final List<Consumer<Minecraft>> stopping = new ArrayList<>();
	final List<Supplier<LiteralArgumentBuilder<FabricClientCommandSource>>> commands = new ArrayList<>();
	final List<Predicate<KeyEvent>> windowKey = new ArrayList<>();
	final List<Consumer<Component>> heard = new ArrayList<>();
	final List<Consumer<GuiGraphicsExtractor>> hud = new ArrayList<>();
	/** It has worked for a minute, so it may come back after a restart. */
	boolean proven;
	boolean trial;
	/** The first mistake it reported since somebody looked. */
	volatile Throwable failure;

	Version(String name, String sum, ClassLoader loader, Work work) {
		this.name = name;
		this.sum = sum;
		this.loader = loader;
		this.work = work;
		work.begin(this);
	}

	@Override
	public KeyMapping key(String key, int otherwise) {
		KeyMapping known = KEYS.get(key);
		if (known == null) {
			if (started) {
				throw new IllegalStateException("it has a new key, and that takes a restart");
			}
			known = KeyMappingHelper.registerKeyMapping(new KeyMapping(key, InputConstants.Type.KEYBOARD, otherwise, KeyMapping.Category.MISC));
			KEYS.put(key, known);
		}
		return known;
	}

	@Override
	public void startTick(Consumer<Minecraft> run) {
		startTick.add(run);
	}

	@Override
	public void endTick(Consumer<Minecraft> run) {
		endTick.add(run);
	}

	@Override
	public void stopping(Consumer<Minecraft> run) {
		stopping.add(run);
	}

	@Override
	public void commands(Supplier<LiteralArgumentBuilder<FabricClientCommandSource>> tree) {
		commands.add(tree);
	}

	@Override
	public void windowKey(Predicate<KeyEvent> allow) {
		windowKey.add(allow);
	}

	@Override
	public void heard(Consumer<Component> run) {
		heard.add(run);
	}

	@Override
	public void hud(Consumer<GuiGraphicsExtractor> draw) {
		hud.add(draw);
	}

	@Override
	public boolean onTrial() {
		return trial;
	}

	@Override
	public void failed(Throwable error) {
		if (failure == null) {
			failure = error;
		}
	}
}
