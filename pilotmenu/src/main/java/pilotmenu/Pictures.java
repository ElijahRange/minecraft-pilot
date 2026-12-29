package pilotmenu;

import java.util.HashMap;
import java.util.Map;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.FilterMode;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.ExternalTextureProvider;
import net.minecraft.client.renderer.texture.TextureResources;
import net.minecraft.resources.Identifier;

/** Pictures made while the game runs: maps of the ground and views of schematics. They are given back when the menu closes. */
final class Pictures {
	private record Kept(Identifier id, Object of, TextureResources texture) {
	}

	private static final Map<String, Kept> KEPT = new HashMap<>();
	private static int count;

	private Pictures() {
	}

	/** Pixels are ARGB, row by row. The same pixels under the same name are only sent to the graphics card once. */
	static Identifier of(String name, int[] pixels, int width, int height) {
		Kept kept = KEPT.get(name);
		if (kept != null && kept.of() == pixels) {
			return kept.id();
		}
		drop(name);
		NativeImage image = new NativeImage(width, height, false);
		for (int y = 0; y < height; y++) {
			for (int x = 0; x < width; x++) {
				image.setPixel(x, y, pixels[y * width + x]);
			}
		}
		Identifier id = Identifier.fromNamespaceAndPath("pilotmenu", "made/" + ++count);
		TextureResources texture = TextureResources.from2dImage(() -> "pilotmenu " + name, image, RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
		Minecraft.getInstance().getTextureManager().registerProvider(id, new ExternalTextureProvider(texture));
		KEPT.put(name, new Kept(id, pixels, texture));
		return id;
	}

	private static void drop(String name) {
		Kept kept = KEPT.remove(name);
		if (kept != null) {
			Minecraft.getInstance().getTextureManager().release(kept.id());
			kept.texture().close();
		}
	}

	static void clear() {
		new java.util.ArrayList<>(KEPT.keySet()).forEach(Pictures::drop);
	}
}
