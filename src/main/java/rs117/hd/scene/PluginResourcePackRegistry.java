package rs117.hd.scene;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;
import javax.inject.Inject;
import javax.inject.Singleton;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.RuneLite;
import rs117.hd.utils.ResourcePath;

/**
 * Overlay folders other plugins prepared through the API. 117 HD only reads the
 * finished files, then falls back to its classic built-in assets. Each sender
 * keeps its own overlay; when several provide the same file, the latest wins.
 */
@Slf4j
@Singleton
public class PluginResourcePackRegistry {
	/** Posted on the EventBus after the overlay folders change. */
	public static final class PluginResourcePacksChanged {}

	@Inject
	private Gson gson;

	private static final class Overlay {
		@Nullable
		final File directory;
		final Set<String> disabledMaterials;
		final boolean tzhaarReskin;

		Overlay(@Nullable File directory, Set<String> disabledMaterials, boolean tzhaarReskin) {
			this.directory = directory;
			this.disabledMaterials = disabledMaterials;
			this.tzhaarReskin = tzhaarReskin;
		}

		boolean isEmpty() {
			return directory == null && disabledMaterials.isEmpty() && !tzhaarReskin;
		}
	}

	private static final String[] JSON_FILES = {
		"materials.json",
		"environments.json",
		"lights.json",
		"water_types.json",
		"sky_presets.json",
		"tile_overrides.json",
		"model_overrides.json",
	};

	private final Map<String, Overlay> overlays = new LinkedHashMap<>();
	private Map<String, String> fingerprints = Map.of();
	private Set<String> changed = Set.of();

	/**
	 * Stores the sender's overlay, replacing any it set earlier. An empty overlay
	 * path clears that sender. Returns whether the combined overlay state changed.
	 */
	public synchronized boolean setOverlay(String sender, @Nullable String overlay, boolean tzhaarReskin, Set<String> disabledMaterials) {
		File directory = null;
		if (overlay != null && !overlay.isEmpty()) {
			File file = new File(overlay);
			if (file.isDirectory() && isInsideRuneliteDir(file)) {
				directory = file;
				validateOverlayJson(file);
			} else if (file.isDirectory())
				log.warn("Ignoring resource pack overlay outside {}: {}", RuneLite.RUNELITE_DIR, file);
		}
		Set<String> disabled = disabledMaterials == null ? Set.of() : Set.copyOf(disabledMaterials);
		Overlay next = new Overlay(directory, disabled, tzhaarReskin);
		Overlay previous = overlays.get(sender);
		if (next.isEmpty()) {
			if (previous == null)
				return false;
			overlays.remove(sender);
			return refreshChanged();
		}
		// The overlay folder is rebuilt in place, so the same path can still mean new files.
		overlays.remove(sender);
		overlays.put(sender, next);
		return refreshChanged();
	}

	/** Clears one sender's overlay, or every overlay when {@code sender} is null. */
	public synchronized boolean clear(@Nullable String sender) {
		if (sender == null) {
			if (overlays.isEmpty())
				return false;
			overlays.clear();
			return refreshChanged();
		}
		if (overlays.remove(sender) == null)
			return false;
		return refreshChanged();
	}

	public synchronized void clear() {
		clear(null);
	}

	/** Whether the last overlay update changed this file, texture set, or flag. */
	public synchronized boolean changed(String key) {
		return changed.contains(key);
	}

	public synchronized ResourcePath resolveJson(String fileName, ResourcePath classic) {
		Overlay[] current = overlays.values().toArray(new Overlay[0]);
		for (int i = current.length - 1; i >= 0; i--) {
			File directory = current[i].directory;
			if (directory == null)
				continue;
			ResourcePath path = ResourcePath.path(directory, fileName);
			if (path.exists() && isJsonArray(path))
				return path;
		}
		return classic;
	}

	@Nullable
	public synchronized ResourcePath texture(String filename, String extension) {
		Overlay[] current = overlays.values().toArray(new Overlay[0]);
		for (int i = current.length - 1; i >= 0; i--) {
			File directory = current[i].directory;
			if (directory == null)
				continue;
			ResourcePath path = ResourcePath.path(directory, "materials", filename + "." + extension);
			if (path.exists())
				return path;
		}
		return null;
	}

	public synchronized boolean isMaterialDisabled(String filename) {
		for (Overlay overlay : overlays.values()) {
			if (overlay.disabledMaterials.contains(filename))
				return true;
		}
		return false;
	}

	public synchronized boolean isTzhaarReskin() {
		for (Overlay overlay : overlays.values()) {
			if (overlay.tzhaarReskin)
				return true;
		}
		return false;
	}

	public synchronized boolean hasOverlay() {
		for (Overlay overlay : overlays.values()) {
			if (overlay.directory != null)
				return true;
		}
		return false;
	}

	public synchronized boolean hasOverlay(String sender) {
		return overlays.containsKey(sender);
	}

	private boolean refreshChanged() {
		Map<String, String> next = new LinkedHashMap<>();
		for (String fileName : JSON_FILES)
			next.put(fileName, fingerprintJson(fileName));
		next.put("materials", fingerprintMaterials());
		next.put("disabledMaterials", disabledFingerprint());
		next.put("tzhaarReskin", Boolean.toString(isTzhaarReskin()));

		Set<String> diff = new LinkedHashSet<>();
		for (var entry : next.entrySet()) {
			if (!entry.getValue().equals(fingerprints.get(entry.getKey())))
				diff.add(entry.getKey());
		}
		for (String key : fingerprints.keySet()) {
			if (!next.containsKey(key))
				diff.add(key);
		}
		fingerprints = next;
		changed = Set.copyOf(diff);
		return !changed.isEmpty();
	}

	private void validateOverlayJson(File directory) {
		for (String fileName : JSON_FILES) {
			File file = new File(directory, fileName);
			if (file.isFile() && !isJsonArray(ResourcePath.path(file)))
				log.warn("Ignoring invalid overlay JSON {}", file);
		}
	}

	private boolean isJsonArray(ResourcePath path) {
		try {
			JsonElement element = path.loadJson(gson, JsonElement.class);
			return element != null && element.isJsonArray();
		} catch (Exception ex) {
			log.warn("Skipping invalid overlay JSON {}", path, ex);
			return false;
		}
	}

	public static boolean isInsideRuneliteDir(File file) {
		try {
			return file.getCanonicalFile().toPath().startsWith(RuneLite.RUNELITE_DIR.getCanonicalFile().toPath());
		} catch (IOException ex) {
			return false;
		}
	}

	private String fingerprintJson(String fileName) {
		Overlay[] current = overlays.values().toArray(new Overlay[0]);
		for (int i = current.length - 1; i >= 0; i--) {
			File directory = current[i].directory;
			if (directory == null)
				continue;
			File file = new File(directory, fileName);
			if (file.isFile())
				return hashFile(file);
		}
		return "classic";
	}

	private String fingerprintMaterials() {
		Map<String, String> files = new LinkedHashMap<>();
		for (Overlay overlay : overlays.values()) {
			if (overlay.directory == null)
				continue;
			File materials = new File(overlay.directory, "materials");
			File[] listed = materials.listFiles(File::isFile);
			if (listed == null)
				continue;
			for (File file : listed)
				files.put(file.getName().toLowerCase(), hashFile(file));
		}
		StringBuilder text = new StringBuilder();
		files.keySet().stream().sorted().forEach(name -> text.append(name).append('=').append(files.get(name)).append(';'));
		return text.toString();
	}

	private String disabledFingerprint() {
		Set<String> ids = new LinkedHashSet<>();
		for (Overlay overlay : overlays.values())
			ids.addAll(overlay.disabledMaterials);
		return ids.toString();
	}

	private static String hashFile(File file) {
		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			digest.update(Files.readAllBytes(file.toPath()));
			byte[] hash = digest.digest();
			StringBuilder text = new StringBuilder(hash.length * 2);
			for (byte value : hash)
				text.append(String.format("%02x", value));
			return text.toString();
		} catch (IOException | NoSuchAlgorithmException ex) {
			return file.getAbsolutePath() + ":" + file.length() + ":" + file.lastModified();
		}
	}
}
