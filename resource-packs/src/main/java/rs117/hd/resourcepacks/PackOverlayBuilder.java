package rs117.hd.resourcepacks;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;
import javax.inject.Inject;
import javax.inject.Singleton;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.RuneLite;
import rs117.hd.resourcepacks.impl.DefaultResourcePack;
import rs117.hd.utils.ResourcePath;

/**
 * Builds a finished overlay folder for 117 HD: pack files first, classic assets
 * last, with disabled shipped entries removed.
 */
@Slf4j
@Singleton
public class PackOverlayBuilder {
	public static final String MATERIALS = "materials";
	public static final String ENVIRONMENTS = "environments";
	public static final String LIGHTS = "lights";
	public static final String WATER_TYPES = "waterTypes";
	public static final String SKY_PRESETS = "skyPresets";
	public static final String TILE_OVERRIDES = "tileOverrides";
	public static final String MODEL_OVERRIDES = "modelOverrides";

	@Inject
	private Gson gson;

	@Inject
	private ResourcePackManager resourcePackManager;

	public File overlayDirectory() {
		File packDirectory = resourcePackManager.getPackDirectory();
		File parent = packDirectory.getParentFile();
		return new File(parent == null ? packDirectory : parent, "overlay");
	}

	public Map<String, Object> listShippedAssets() {
		DefaultResourcePack defaults = defaultPack();
		Map<String, Object> assets = new LinkedHashMap<>();
		assets.put(MATERIALS, listNamed(defaults.getResource("materials.json"), "name"));
		assets.put(ENVIRONMENTS, listEnvironments(defaults.getResource("environments.json")));
		assets.put(LIGHTS, listLights(defaults.getResource("lights.json")));
		assets.put(WATER_TYPES, listNamed(defaults.getResource("water_types.json"), "name"));
		assets.put(SKY_PRESETS, listNamed(defaults.getResource("sky_presets.json"), "name"));
		assets.put(TILE_OVERRIDES, listNamedOrDescribed(defaults.getResource("tile_overrides.json")));
		assets.put(MODEL_OVERRIDES, listDescribed(defaults.getResource("model_overrides.json")));
		return assets;
	}

	public synchronized BuildResult build(boolean enabled) throws IOException {
		resourcePackManager.beginPackRead();
		try {
			return buildOverlay(enabled);
		} finally {
			resourcePackManager.endPackRead();
		}
	}

	private BuildResult buildOverlay(boolean enabled) throws IOException {
		File leftover = new File(resourcePackManager.getPackDirectory(), ".overlay");
		deleteTree(leftover);
		if (ResourcePackRepository.PLUGIN_DIR.equals(overlayDirectory().getParentFile()))
			deleteTree(new File(RuneLite.RUNELITE_DIR, "117hd-resource-pack-overlay"));
		File overlay = overlayDirectory();
		deleteTree(overlay);
		List<Map<String, String>> ignored = new ArrayList<>();
		if (!enabled)
			return new BuildResult(null, ignored, Set.of());

		List<AbstractResourcePack> packs = new ArrayList<>();
		for (AbstractResourcePack pack : resourcePackManager.getEnabledPacks()) {
			if (pack instanceof DefaultResourcePack || !pack.path.isFileSystemResource())
				continue;
			File file = pack.path.toFile();
			if (!file.exists()) {
				ignored.add(ignore(file.getAbsolutePath(), "missing"));
				continue;
			}
			packs.add(pack);
		}

		Map<String, List<String>> disabled = resourcePackManager.collectDisabledShipped();
		boolean needsOverlay = !packs.isEmpty() || !disabled.isEmpty();
		if (!needsOverlay)
			return new BuildResult(null, ignored, Set.of());

		Files.createDirectories(overlay.toPath());
		DefaultResourcePack defaults = defaultPack();

		if (categoryActive(packs, MATERIALS) || disabled.containsKey(MATERIALS)) {
			writeJson(overlay, "materials.json", mergeNamed(
				packs, MATERIALS, "materials.json", defaults.getResource("materials.json"), "name", disabled.get(MATERIALS)));
			copyTextures(packs, overlay, disabled.get(MATERIALS));
		}
		if (categoryActive(packs, ENVIRONMENTS) || disabled.containsKey(ENVIRONMENTS)) {
			writeJson(overlay, "environments.json", concat(
				packs, ENVIRONMENTS, "environments.json", defaults.getResource("environments.json"), ENVIRONMENTS, disabled.get(ENVIRONMENTS)));
		}
		if (categoryActive(packs, LIGHTS) || disabled.containsKey(LIGHTS)) {
			writeJson(overlay, "lights.json", concat(
				packs, LIGHTS, "lights.json", defaults.getResource("lights.json"), LIGHTS, disabled.get(LIGHTS)));
		}
		if (categoryActive(packs, WATER_TYPES) || disabled.containsKey(WATER_TYPES)) {
			writeJson(overlay, "water_types.json", mergeNamed(
				packs, WATER_TYPES, "water_types.json", defaults.getResource("water_types.json"), "name", disabled.get(WATER_TYPES)));
		}
		if (categoryActive(packs, SKY_PRESETS) || disabled.containsKey(SKY_PRESETS)) {
			writeJson(overlay, "sky_presets.json", mergeNamed(
				packs, SKY_PRESETS, "sky_presets.json", defaults.getResource("sky_presets.json"), "name", disabled.get(SKY_PRESETS)));
		}
		if (categoryActive(packs, TILE_OVERRIDES) || disabled.containsKey(TILE_OVERRIDES)) {
			writeJson(overlay, "tile_overrides.json", concat(
				packs, TILE_OVERRIDES, "tile_overrides.json", defaults.getResource("tile_overrides.json"), TILE_OVERRIDES, disabled.get(TILE_OVERRIDES)));
		}
		if (categoryActive(packs, MODEL_OVERRIDES) || disabled.containsKey(MODEL_OVERRIDES)) {
			writeJson(overlay, "model_overrides.json", concat(
				packs, MODEL_OVERRIDES, "model_overrides.json", defaults.getResource("model_overrides.json"), MODEL_OVERRIDES, disabled.get(MODEL_OVERRIDES)));
		}

		Set<String> disabledMaterials = disabled.get(MATERIALS) == null
			? Set.of()
			: Set.copyOf(disabled.get(MATERIALS));
		validateOverlayJson(overlay);
		return new BuildResult(overlay.getAbsolutePath(), ignored, disabledMaterials);
	}

	private boolean categoryActive(List<AbstractResourcePack> packs, String category) {
		for (AbstractResourcePack pack : packs) {
			if (resourcePackManager.isCategoryEnabled(pack, category) && pack.hasCategoryContent(category))
				return true;
		}
		return false;
	}

	private JsonArray mergeNamed(
		List<AbstractResourcePack> packs,
		String category,
		String fileName,
		ResourcePath classic,
		String nameField,
		List<String> disabled
	) throws IOException {
		LinkedHashMap<String, JsonObject> named = new LinkedHashMap<>();
		JsonArray unnamed = new JsonArray();
		collectNamed(classic, nameField, named, unnamed);
		for (AbstractResourcePack pack : packs) {
			if (resourcePackManager.isCategoryEnabled(pack, category))
				collectNamed(pack.getResource(fileName), nameField, named, unnamed);
		}

		Set<String> disabledIds = disabled == null ? Set.of() : Set.copyOf(disabled);
		JsonArray combined = new JsonArray();
		for (JsonObject object : named.values()) {
			String id = stringField(object, nameField);
			if (id != null && disabledIds.contains(id) && !("GIELINOR".equals(id) && SKY_PRESETS.equals(category)))
				continue;
			combined.add(object);
		}
		for (JsonElement element : unnamed)
			combined.add(element);
		return combined;
	}

	private JsonArray concat(
		List<AbstractResourcePack> packs,
		String category,
		String fileName,
		ResourcePath classic,
		String identityCategory,
		List<String> disabled
	) throws IOException {
		JsonArray combined = new JsonArray();
		for (AbstractResourcePack pack : packs) {
			if (!resourcePackManager.isCategoryEnabled(pack, category))
				continue;
			appendArray(combined, pack.getResource(fileName));
			if (ENVIRONMENTS.equals(category)) {
				for (ResourcePath jsonPath : pack.listJsonFiles("environments"))
					appendArray(combined, jsonPath);
			}
		}
		appendArray(combined, classic);
		return filterDisabled(identityCategory, combined, disabled);
	}

	private void copyTextures(List<AbstractResourcePack> packs, File overlay, List<String> disabled) throws IOException {
		File materials = new File(overlay, "materials");
		Files.createDirectories(materials.toPath());
		Set<String> disabledIds = disabled == null ? Set.of() : Set.copyOf(disabled);
		Set<String> copied = new LinkedHashSet<>();
		for (AbstractResourcePack pack : packs) {
			if (!resourcePackManager.isCategoryEnabled(pack, MATERIALS))
				continue;
			for (String filename : pack.listFiles("materials")) {
				String textureName = stripExtension(filename);
				if (textureName == null || disabledIds.contains(textureName) || !copied.add(filename.toLowerCase()))
					continue;
				ResourcePath source = pack.getResource("materials", filename);
				if (!source.exists())
					continue;
				try (InputStream in = source.toInputStream()) {
					Files.copy(in, new File(materials, filename).toPath(), StandardCopyOption.REPLACE_EXISTING);
				}
			}
		}
	}

	private void collectNamed(ResourcePath path, String nameField, LinkedHashMap<String, JsonObject> named, JsonArray unnamed) {
		JsonArray array = readArray(path);
		if (array == null)
			return;
		for (JsonElement element : array) {
			if (!element.isJsonObject()) {
				unnamed.add(element);
				continue;
			}
			JsonObject object = element.getAsJsonObject();
			String name = stringField(object, nameField);
			if (name == null)
				unnamed.add(object);
			else
				named.put(name, object);
		}
	}

	private void appendArray(JsonArray combined, ResourcePath path) {
		JsonArray array = readArray(path);
		if (array == null)
			return;
		for (JsonElement element : array)
			combined.add(element);
	}

	@Nullable
	private JsonArray readArray(ResourcePath path) {
		if (!path.exists())
			return null;
		JsonArray array = readJsonArray(path);
		if (array == null)
			log.warn("Skipping invalid pack JSON {}", path);
		return array;
	}

	@Nullable
	private JsonArray readJsonArray(ResourcePath path) {
		try {
			JsonElement element = path.loadJson(gson, JsonElement.class);
			if (element != null && element.isJsonArray())
				return element.getAsJsonArray();
			log.warn("Skipping pack JSON that is not an array {}", path);
			return null;
		} catch (Exception ex) {
			log.warn("Skipping invalid pack JSON {}", path, ex);
			return null;
		}
	}

	private JsonArray filterDisabled(String category, JsonArray combined, List<String> disabled) {
		Set<String> disabledIds = disabled == null ? Set.of() : Set.copyOf(disabled);
		JsonArray filtered = new JsonArray();
		Map<String, Integer> occurrences = new HashMap<>();
		for (JsonElement element : combined) {
			if (!element.isJsonObject()) {
				filtered.add(element);
				continue;
			}
			String id = identity(category, element.getAsJsonObject(), occurrences);
			if (id != null && disabledIds.contains(id))
				continue;
			filtered.add(element);
		}
		return filtered;
	}

	private void writeJson(File overlay, String fileName, JsonArray array) throws IOException {
		File file = new File(overlay, fileName);
		Files.writeString(file.toPath(), gson.toJson(array));
		if (readJsonArray(ResourcePath.path(file)) == null) {
			file.delete();
			throw new IOException("Wrote invalid overlay JSON: " + file);
		}
	}

	private void validateOverlayJson(File overlay) throws IOException {
		String[] files = {
			"materials.json",
			"environments.json",
			"lights.json",
			"water_types.json",
			"sky_presets.json",
			"tile_overrides.json",
			"model_overrides.json",
		};
		for (String fileName : files) {
			File file = new File(overlay, fileName);
			if (file.isFile() && readJsonArray(ResourcePath.path(file)) == null) {
				file.delete();
				throw new IOException("Overlay JSON failed syntax check: " + file);
			}
		}
	}

	private DefaultResourcePack defaultPack() {
		for (AbstractResourcePack pack : resourcePackManager.getInstalledPacks()) {
			if (pack instanceof DefaultResourcePack)
				return (DefaultResourcePack) pack;
		}
		return new DefaultResourcePack();
	}

	private List<Map<String, String>> listNamed(ResourcePath path, String field) {
		List<Map<String, String>> items = new ArrayList<>();
		for (JsonObject object : readObjects(path)) {
			String name = stringField(object, field);
			if (name != null)
				items.add(item(name, name));
		}
		return items;
	}

	private List<Map<String, String>> listEnvironments(ResourcePath path) {
		List<Map<String, String>> items = new ArrayList<>();
		Map<String, Integer> occurrences = new HashMap<>();
		for (JsonObject object : readObjects(path)) {
			String id = identity(ENVIRONMENTS, object, occurrences);
			String key = stringField(object, "key");
			String area = stringField(object, "area");
			items.add(item(id, key != null ? key : area != null ? area : id));
		}
		return items;
	}

	private List<Map<String, String>> listLights(ResourcePath path) {
		List<Map<String, String>> items = new ArrayList<>();
		Map<String, Integer> occurrences = new HashMap<>();
		for (JsonObject object : readObjects(path)) {
			String id = identity(LIGHTS, object, occurrences);
			String description = stringField(object, "description");
			String label = description == null ? id : description;
			String worldX = numberField(object, "worldX");
			String worldY = numberField(object, "worldY");
			if (!worldX.isEmpty() && !worldY.isEmpty())
				label = label + " (" + worldX + ", " + worldY + ")";
			items.add(item(id, label));
		}
		return items;
	}

	private List<Map<String, String>> listNamedOrDescribed(ResourcePath path) {
		List<Map<String, String>> items = new ArrayList<>();
		Map<String, Integer> occurrences = new HashMap<>();
		for (JsonObject object : readObjects(path)) {
			String id = identity(TILE_OVERRIDES, object, occurrences);
			String label = stringField(object, "name");
			if (label == null)
				label = stringField(object, "description");
			items.add(item(id, label == null ? id : label));
		}
		return items;
	}

	private List<Map<String, String>> listDescribed(ResourcePath path) {
		List<Map<String, String>> items = new ArrayList<>();
		Map<String, Integer> occurrences = new HashMap<>();
		for (JsonObject object : readObjects(path)) {
			String id = identity(MODEL_OVERRIDES, object, occurrences);
			String label = stringField(object, "description");
			items.add(item(id, label == null ? id : label));
		}
		return items;
	}

	private List<JsonObject> readObjects(ResourcePath path) {
		if (!path.exists())
			return List.of();
		JsonArray array = readJsonArray(path);
		if (array == null)
			return List.of();
		List<JsonObject> objects = new ArrayList<>();
		for (JsonElement element : array) {
			if (element != null && element.isJsonObject())
				objects.add(element.getAsJsonObject());
		}
		return objects;
	}

	static String identity(String category, JsonObject object, Map<String, Integer> occurrences) {
		String base;
		switch (category) {
			case ENVIRONMENTS:
				base = stringField(object, "key");
				if (base == null)
					base = stringField(object, "area");
				if (base == null)
					base = "environment";
				break;
			case LIGHTS:
				base = stringField(object, "description");
				if (base == null)
					base = "light";
				base = base + "|" + numberField(object, "worldX") + "|" + numberField(object, "worldY") + "|" + numberField(object, "plane");
				break;
			case TILE_OVERRIDES:
				base = stringField(object, "name");
				if (base == null)
					base = stringField(object, "description");
				if (base == null)
					base = "tile";
				break;
			case MODEL_OVERRIDES:
				base = stringField(object, "description");
				if (base == null)
					base = "model";
				break;
			default:
				base = stringField(object, "name");
				return base;
		}
		int count = occurrences.getOrDefault(base, 0) + 1;
		occurrences.put(base, count);
		return count == 1 ? base : base + "#" + count;
	}

	private static Map<String, String> item(String id, String label) {
		Map<String, String> item = new LinkedHashMap<>();
		item.put("id", id);
		item.put("label", label);
		return item;
	}

	private static Map<String, String> ignore(String path, String reason) {
		Map<String, String> entry = new LinkedHashMap<>();
		entry.put("path", path);
		entry.put("reason", reason);
		return entry;
	}

	private static String stringField(JsonObject object, String field) {
		JsonElement value = object.get(field);
		if (value == null || !value.isJsonPrimitive())
			return null;
		String text = value.getAsString();
		return text.isEmpty() ? null : text;
	}

	private static String numberField(JsonObject object, String field) {
		JsonElement value = object.get(field);
		if (value == null || !value.isJsonPrimitive())
			return "";
		return value.getAsString();
	}

	private static String stripExtension(String filename) {
		int dot = filename.lastIndexOf('.');
		if (dot <= 0)
			return null;
		String ext = filename.substring(dot + 1).toLowerCase();
		if (!ext.equals("png") && !ext.equals("jpg"))
			return null;
		return filename.substring(0, dot);
	}

	private static void deleteTree(File file) {
		if (file == null || !file.exists())
			return;
		File[] children = file.listFiles();
		if (children != null) {
			for (File child : children)
				deleteTree(child);
		}
		file.delete();
	}

	public static final class BuildResult {
		public final String overlay;
		public final List<Map<String, String>> ignored;
		public final Set<String> disabledMaterials;

		BuildResult(String overlay, List<Map<String, String>> ignored, Set<String> disabledMaterials) {
			this.overlay = overlay;
			this.ignored = ignored;
			this.disabledMaterials = disabledMaterials;
		}
	}
}
