package pilotmenu;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.suggestion.Suggestion;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.CommandNode;
import com.mojang.brigadier.tree.LiteralCommandNode;

import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

/**
 * The commands of both mods as the game knows them. What an installed version does not have is not in there, so the menu can tell before
 * it offers something. Commands are run here and never sent as chat, so not even a mistake in the menu can end up on the server.
 */
final class Commands {
	private Commands() {
	}

	private static CommandDispatcher<FabricClientCommandSource> dispatcher() {
		return Minecraft.getInstance().getConnection() == null ? null : ClientCommands.getActiveDispatcher();
	}

	static CommandNode<FabricClientCommandSource> root(Side side) {
		var dispatcher = dispatcher();
		return dispatcher == null ? null : dispatcher.getRoot().getChild(side.command);
	}

	/** Where a command such as "pilot mine <ore> <count>" ends, or null when this version has no such thing. */
	static CommandNode<FabricClientCommandSource> node(String form) {
		var dispatcher = dispatcher();
		CommandNode<FabricClientCommandSource> node = dispatcher == null ? null : dispatcher.getRoot();
		for (String word : form.split(" ")) {
			if (node == null) {
				return null;
			}
			CommandNode<FabricClientCommandSource> next = null;
			if (!word.startsWith("<")) {
				next = node.getChild(word) instanceof LiteralCommandNode<FabricClientCommandSource> literal ? literal : null;
			} else {
				for (CommandNode<FabricClientCommandSource> child : node.getChildren()) {
					// The name of a number may change from one version to the next.
					next = child instanceof ArgumentCommandNode && (next == null || child.getName().equals(word.substring(1, word.length() - 1))) ? child : next;
				}
			}
			node = next;
		}
		return node;
	}

	static boolean has(String form) {
		CommandNode<FabricClientCommandSource> node = node(form);
		return node != null && node.getCommand() != null;
	}

	/** Everything under one of the mods that does something, with names in <> where a value goes. */
	static List<String> all(Side side) {
		List<String> all = new ArrayList<>();
		CommandNode<FabricClientCommandSource> root = root(side);
		if (root != null) {
			collect(root, side.command, all);
		}
		return all;
	}

	private static void collect(CommandNode<FabricClientCommandSource> node, String path, List<String> all) {
		if (node.getCommand() != null) {
			all.add(path);
		}
		for (CommandNode<FabricClientCommandSource> child : node.getChildren()) {
			// Fabric adds one of its own to every command, for its help.
			if (path.length() < 200) {
				collect(child, path + " " + (child instanceof ArgumentCommandNode ? "<" + child.getName() + ">" : child.getName()), all);
			}
		}
	}

	/** What the game would suggest after these words, which is how the mods say what they know, such as the ores. */
	static List<String> choices(String begun) {
		var dispatcher = dispatcher();
		if (dispatcher == null) {
			return List.of();
		}
		try {
			var suggestions = dispatcher.getCompletionSuggestions(dispatcher.parse(begun + " ", source())).getNow(null);
			return suggestions == null ? List.of() : suggestions.getList().stream().map(Suggestion::getText).toList();
		} catch (RuntimeException e) {
			return List.of();
		}
	}

	private static FabricClientCommandSource source() {
		return (FabricClientCommandSource) Minecraft.getInstance().getConnection().getSuggestionsProvider();
	}

	/** Does what typing it into the chat would do. The answers go into the chat as always, and into {@link Answers}. */
	static boolean run(String command) {
		var dispatcher = dispatcher();
		if (dispatcher == null) {
			return false;
		}
		FabricClientCommandSource real = source();
		FabricClientCommandSource heard = (FabricClientCommandSource) Proxy.newProxyInstance(Commands.class.getClassLoader(), new Class<?>[] {FabricClientCommandSource.class}, (proxy, method, args) -> {
			if ((method.getName().equals("sendFeedback") || method.getName().equals("sendError")) && args != null && args[0] instanceof Component text) {
				Answers.add(text.getString());
			}
			try {
				return method.invoke(real, args);
			} catch (InvocationTargetException e) {
				throw e.getCause();
			}
		});
		System.out.println("[PilotMenu] /" + command);
		try {
			dispatcher.execute(command, heard);
			return true;
		} catch (CommandSyntaxException e) {
			real.sendError(Component.literal(e.getMessage()));
			Answers.add(e.getMessage());
		} catch (RuntimeException e) {
			e.printStackTrace(System.out);
			Answers.add("That went wrong: " + e);
		}
		return false;
	}

	private static final Pattern PART = Pattern.compile("\\[([^\\]]*)\\]|<(\\w+)>|\\S+");

	/** Puts values into a form such as "pilot mine <ore> [<count>] [xray]". What is in brackets is left out without one. */
	static String fill(String form, Map<String, String> values) {
		StringBuilder text = new StringBuilder();
		Matcher part = PART.matcher(form);
		while (part.find()) {
			String word = part.group();
			if (part.group(1) != null) {
				String inside = part.group(1);
				String name = inside.replaceAll("[<>]", "");
				if (values.get(name) == null) {
					continue;
				}
				word = inside.startsWith("<") ? values.get(name) : inside;
			} else if (part.group(2) != null) {
				word = String.valueOf(values.get(part.group(2)));
			}
			text.append(text.isEmpty() ? "" : " ").append(word);
		}
		return text.toString();
	}

	/** All commands a form stands for: with and without each part in brackets, and "a|b" both ways. */
	static List<String> forms(String form) {
		List<String> all = new ArrayList<>(List.of(""));
		Matcher part = PART.matcher(form);
		while (part.find()) {
			List<String> next = new ArrayList<>();
			for (String begun : all) {
				String gap = begun.isEmpty() ? "" : " ";
				if (part.group(1) != null) {
					next.add(begun);
					next.add(begun + gap + part.group(1));
				} else {
					for (String word : part.group().split("\\|")) {
						next.add(begun + gap + word);
					}
				}
			}
			all = next;
		}
		return all;
	}
}