package pilotlive;

import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;

import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;

/**
 * What a version of a mod may hook into. Each hook is there once in the game and passes on to the version that is in. Anything new in
 * here takes a restart, and then {@link Live#LEVEL} goes up.
 */
public interface Host {
	/** The key by this name. A name that was not there when the game started takes a restart. */
	KeyMapping key(String name, int otherwise);

	void startTick(Consumer<Minecraft> run);

	void endTick(Consumer<Minecraft> run);

	void stopping(Consumer<Minecraft> run);

	void commands(Supplier<LiteralArgumentBuilder<FabricClientCommandSource>> tree);

	/** A key pressed while a chest or another window with slots is open. False keeps it from the game. */
	void windowKey(Predicate<KeyEvent> allow);

	/** Messages in the chat that come from the game, not from players. */
	void heard(Consumer<Component> run);

	/** Drawn over the game, on top of everything else. */
	void hud(Consumer<GuiGraphicsExtractor> draw);

	/** The version caught a mistake of its own. In its first minute the one before comes back then. */
	void failed(Throwable error);

	/** It is in its first minute, so after a mistake it only has to let go. The one before sees to the rest. Since level 2. */
	boolean onTrial();
}
