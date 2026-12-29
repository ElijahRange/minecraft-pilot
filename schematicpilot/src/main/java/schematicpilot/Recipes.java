package schematicpilot;

import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;

/**
 * The standard crafting and smelting recipes, read from the game's own files. A server only tells the client about
 * recipes in its recipe book, so a server with changed recipes can differ.
 */
final class Recipes {
	/**
	 * STRIP takes an axe and a log that stands somewhere. SIFT is putting gravel down and digging it up again until it gives flint.
	 * SOAK is putting concrete powder into water and digging it out. The game has no recipes for these.
	 */
	enum Kind { CRAFT, SMELT, STRIP, SIFT, SOAK }

	/** Item names, or tag names starting with #. Any one of them will do. */
	record Ingredient(List<String> options) {
		List<Item> items() {
			List<Item> items = new ArrayList<>();
			for (String option : options) {
				if (option.startsWith("#")) {
					TagKey<Item> tag = TagKey.create(Registries.ITEM, Identifier.parse(option.substring(1)));
					for (Holder<Item> holder : BuiltInRegistries.ITEM.getTagOrEmpty(tag)) {
						items.add(holder.value());
					}
				} else {
					BuiltInRegistries.ITEM.getOptional(Identifier.parse(option)).ifPresent(items::add);
				}
			}
			return items;
		}
	}

	/** grid is row by row, with null for an empty space. Smelting recipes have one entry. */
	record Recipe(Kind kind, int width, List<Ingredient> grid, Item result, int count) {
		boolean needsTable() {
			return kind == Kind.CRAFT && (width > 2 || grid.size() > 2 * width);
		}

		/** Each different ingredient with how many of it one crafting takes. */
		Map<Ingredient, Integer> amounts() {
			Map<Ingredient, Integer> amounts = new LinkedHashMap<>();
			for (Ingredient ingredient : grid) {
				if (ingredient != null) {
					amounts.merge(ingredient, 1, Integer::sum);
				}
			}
			return amounts;
		}
	}

	private static Map<Item, List<Recipe>> all;

	private Recipes() {
	}

	static Map<Item, List<Recipe>> all() {
		if (all == null) {
			all = load();
		}
		return all;
	}

	private static Map<Item, List<Recipe>> load() {
		Map<Item, List<Recipe>> found = new HashMap<>();
		ServerPacksSource.createVanillaPackSource().fullResources().listResources(PackType.SERVER_DATA, "minecraft", "recipe", (id, supplier) -> {
			// Melting tools down for nuggets is not something to plan with.
			if (id.getPath().contains("_nugget_from_")) {
				return;
			}
			try (Reader reader = new InputStreamReader(supplier.get(), StandardCharsets.UTF_8)) {
				Recipe recipe = parse(JsonParser.parseReader(reader).getAsJsonObject());
				if (recipe != null && recipe.result != Items.AIR) {
					found.computeIfAbsent(recipe.result, i -> new ArrayList<>()).add(recipe);
				}
			} catch (java.io.IOException | RuntimeException e) {
				Pilot.debug("skipped recipe " + id + ": " + e);
			}
		});
		for (Item item : BuiltInRegistries.ITEM) {
			if (net.minecraft.world.level.block.Block.byItem(item) instanceof net.minecraft.world.level.block.ConcretePowderBlock powder) {
				Item concrete = Rules.concrete(powder.defaultBlockState()).asItem();
				found.computeIfAbsent(concrete, i -> new ArrayList<>()).add(new Recipe(Kind.SOAK, 1, List.of(new Ingredient(List.of("minecraft:" + Rules.name(item)))), concrete, 1));
			}
			Item log = Rules.unstripped(item);
			if (log != null) {
				found.computeIfAbsent(item, i -> new ArrayList<>()).add(new Recipe(Kind.STRIP, 1, List.of(new Ingredient(List.of("minecraft:" + Rules.name(log)))), item, 1));
			}
		}
		found.computeIfAbsent(Items.FLINT, i -> new ArrayList<>()).add(new Recipe(Kind.SIFT, 1, List.of(new Ingredient(List.of("minecraft:gravel"))), Items.FLINT, 1));
		return found;
	}

	private static Recipe parse(JsonObject json) {
		String type = json.get("type").getAsString().replace("minecraft:", "");
		if (!json.has("result") || !json.get("result").isJsonObject() || json.getAsJsonObject("result").has("components")) {
			return null;
		}
		JsonObject result = json.getAsJsonObject("result");
		Item item = BuiltInRegistries.ITEM.getValue(Identifier.parse(result.get("id").getAsString()));
		int count = result.has("count") ? result.get("count").getAsInt() : 1;
		switch (type) {
			case "smelting" -> {
				return new Recipe(Kind.SMELT, 1, List.of(ingredient(json.get("ingredient"))), item, count);
			}
			case "crafting_shapeless" -> {
				List<Ingredient> grid = new ArrayList<>();
				json.getAsJsonArray("ingredients").forEach(e -> grid.add(ingredient(e)));
				return new Recipe(Kind.CRAFT, grid.size() <= 4 ? 2 : 3, grid, item, count);
			}
			case "crafting_transmute" -> {
				return new Recipe(Kind.CRAFT, 2, List.of(ingredient(json.get("input")), ingredient(json.get("material"))), item, count);
			}
			case "crafting_shaped" -> {
				Map<String, Ingredient> keys = new HashMap<>();
				json.getAsJsonObject("key").entrySet().forEach(e -> keys.put(e.getKey(), ingredient(e.getValue())));
				List<Ingredient> grid = new ArrayList<>();
				int width = 0;
				for (JsonElement row : json.getAsJsonArray("pattern")) {
					width = Math.max(width, row.getAsString().length());
				}
				for (JsonElement row : json.getAsJsonArray("pattern")) {
					for (int i = 0; i < width; i++) {
						grid.add(i < row.getAsString().length() ? keys.get(row.getAsString().substring(i, i + 1)) : null);
					}
				}
				return new Recipe(Kind.CRAFT, width, grid, item, count);
			}
			default -> {
				return null;
			}
		}
	}

	private static Ingredient ingredient(JsonElement json) {
		List<String> options = new ArrayList<>();
		if (json.isJsonArray()) {
			json.getAsJsonArray().forEach(e -> options.add(e.getAsString()));
		} else {
			options.add(json.getAsString());
		}
		return new Ingredient(options);
	}
}