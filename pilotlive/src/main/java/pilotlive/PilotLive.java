package pilotlive;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.literal;

import com.mojang.brigadier.arguments.StringArgumentType;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

/** The command to see which versions are in, and to go back. */
public final class PilotLive implements ClientModInitializer {
	@Override
	public void onInitializeClient() {
		ClientCommandRegistrationCallback.EVENT.register((dispatcher, context) -> dispatcher.register(literal("live")
				.executes(c -> status(c.getSource()))
				.then(literal("status").executes(c -> status(c.getSource())))
				.then(literal("back").executes(c -> {
					tell(c.getSource(), "Which one? It goes like this: /live back <" + String.join(" or ", Live.SLOTS.keySet()) + ">");
					return 0;
				}).then(argument("mod", StringArgumentType.word()).suggests((c, builder) -> {
					Live.SLOTS.keySet().forEach(builder::suggest);
					return builder.buildFuture();
				}).executes(c -> {
					Slot slot = Live.SLOTS.get(StringArgumentType.getString(c, "mod"));
					Minecraft mc = c.getSource().getClient();
					if (slot == null) {
						tell(c.getSource(), "I don't know that one.");
					} else {
						mc.schedule(() -> {
							if (!slot.back(mc)) {
								tell(c.getSource(), "There is no version before this one.");
							}
						});
					}
					return 1;
				})))));
	}

	private static int status(FabricClientCommandSource source) {
		Live.SLOTS.values().forEach(slot -> tell(source, slot.status()));
		return 1;
	}

	private static void tell(FabricClientCommandSource source, String text) {
		source.sendFeedback(Component.literal("[Pilot Live] " + text));
	}
}
