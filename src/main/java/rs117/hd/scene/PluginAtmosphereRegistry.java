package rs117.hd.scene;

import java.awt.Color;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import javax.annotation.Nullable;
import javax.inject.Singleton;
import lombok.RequiredArgsConstructor;
import rs117.hd.scene.environments.Environment;
import rs117.hd.utils.ColorUtils;

/**
 * Fog and dimmed light which other plugins asked for through the API, such as for weather. Fog can only add to an
 * area's own, and light can only be dimmed. Written from any thread, and read by the client thread when the
 * environment changes.
 */
@Singleton
public class PluginAtmosphereRegistry {
	static final float MAX_FADE = 60;

	@RequiredArgsConstructor
	static final class Fog {
		final float depth;
		// Linear RGB, or null to keep the area's color
		@Nullable
		final float[] color;
		// The same at night, or null for the area's own night sky
		@Nullable
		final float[] nightColor;
		final float groundFogOpacity;
		// How much of the sky it covers, from 0 to 1
		final float skyCover;
	}

	@RequiredArgsConstructor
	static final class Light {
		// Multipliers from 0 to 1
		final float directional;
		final float ambient;
	}

	private final Map<String, Fog> fogs = new ConcurrentHashMap<>();
	private final Map<String, Light> lights = new ConcurrentHashMap<>();
	private final AtomicInteger changes = new AtomicInteger();
	// Seconds the latest change should fade over, or -1 for the usual length
	private volatile float fade = -1;

	/**
	 * Sets an owner's fog, replacing any it set before, or with a depth of -1 clears it. The change fades over the
	 * given seconds, or with -1 over the usual length.
	 */
	public void setFog(
		String owner,
		float depth,
		@Nullable Color color,
		@Nullable Color nightColor,
		float groundFogOpacity,
		float skyCover,
		float fadeSeconds
	) {
		checkFade(fadeSeconds);
		if (depth == -1) {
			if (fogs.remove(owner) != null)
				changed(fadeSeconds);
			return;
		}
		if (!(depth >= 0) || Float.isInfinite(depth))
			throw new IllegalArgumentException("Expected \"depth\" to be at least 0, or -1 to clear");
		checkFraction("groundFog", groundFogOpacity);
		checkFraction("skyCover", skyCover);
		fogs.put(owner, new Fog(
			depth,
			color == null ? null : ColorUtils.rgb(color),
			nightColor == null ? null : ColorUtils.rgb(nightColor),
			groundFogOpacity,
			skyCover
		));
		changed(fadeSeconds);
	}

	/**
	 * Sets how much an owner dims the directional and ambient light, from 0 (dark) to 1 (unchanged), replacing any
	 * dimming it set before. Both at 1 clears it. The change fades over the given seconds, or with -1 over the usual
	 * length.
	 */
	public void setLight(String owner, float directional, float ambient, float fadeSeconds) {
		checkFade(fadeSeconds);
		checkFraction("directional", directional);
		checkFraction("ambient", ambient);
		if (directional == 1 && ambient == 1) {
			if (lights.remove(owner) != null)
				changed(fadeSeconds);
			return;
		}
		lights.put(owner, new Light(directional, ambient));
		changed(fadeSeconds);
	}

	public void clear(String owner) {
		boolean removed = fogs.remove(owner) != null;
		removed |= lights.remove(owner) != null;
		if (removed)
			changed(-1);
	}

	public void clear() {
		fogs.clear();
		lights.clear();
		changed(-1);
	}

	/**
	 * Counts changes, so the environment can fade to the new atmosphere when it changes.
	 */
	public int getChanges() {
		return changes.get();
	}

	/**
	 * Seconds the latest change asked to fade over, or -1 for the usual length.
	 */
	public float getFade() {
		return fade;
	}

	/**
	 * The combined fog: the deepest, with the colors of the deepest fog which has one, and the most ground fog and sky
	 * cover. Ties go to the owner ID which sorts first, so the result doesn't depend on the order fog was set in.
	 */
	@Nullable
	Fog getFog() {
		if (fogs.isEmpty())
			return null;
		float depth = -1;
		float groundFogOpacity = 0;
		float skyCover = 0;
		float colorDepth = -1;
		String colorOwner = null;
		float[] color = null;
		float[] nightColor = null;
		for (var entry : fogs.entrySet()) {
			Fog fog = entry.getValue();
			depth = Math.max(depth, fog.depth);
			groundFogOpacity = Math.max(groundFogOpacity, fog.groundFogOpacity);
			skyCover = Math.max(skyCover, fog.skyCover);
			if (fog.color != null && (fog.depth > colorDepth || fog.depth == colorDepth && entry.getKey().compareTo(colorOwner) < 0)) {
				colorDepth = fog.depth;
				colorOwner = entry.getKey();
				color = fog.color;
				nightColor = fog.nightColor;
			}
		}
		return depth < 0 ? null : new Fog(depth, color, nightColor, groundFogOpacity, skyCover);
	}

	/**
	 * The combined dimming: the darkest of each kind of light.
	 */
	Light getLight() {
		float directional = 1;
		float ambient = 1;
		for (Light light : lights.values()) {
			directional = Math.min(directional, light.directional);
			ambient = Math.min(ambient, light.ambient);
		}
		return new Light(directional, ambient);
	}

	/**
	 * Adds plugin fog and dimming to the environment a transition is heading for, after the area's own values were
	 * copied into it. Fog depth and ground fog are only ever raised, and only when fog is enabled. The sky is covered
	 * either way. A fog color fades in from the start of the transition, and keeps its color while fading out.
	 */
	public void applyTo(Environment from, Environment to, boolean fogEnabled) {
		Light light = getLight();
		to.pluginDirectionalScale = light.directional;
		to.pluginAmbientScale = light.ambient;

		Fog fog = getFog();
		to.pluginSkyCover = fog == null ? 0 : fog.skyCover;
		if (!fogEnabled)
			fog = null;
		if (fog != null) {
			to.fogDepth = Math.max(to.fogDepth, fog.depth);
			to.groundFogOpacity = Math.max(to.groundFogOpacity, fog.groundFogOpacity);
		}
		if (fog == null || fog.color == null) {
			to.pluginFogAmount = 0;
			System.arraycopy(from.getPluginFogColor(), 0, to.getPluginFogColor(), 0, 3);
			System.arraycopy(from.getPluginFogNightColor(), 0, to.getPluginFogNightColor(), 0, 3);
			to.pluginFogNightAmount = from.pluginFogNightAmount;
			return;
		}
		to.pluginFogAmount = 1;
		System.arraycopy(fog.color, 0, to.getPluginFogColor(), 0, 3);
		to.pluginFogNightAmount = fog.nightColor == null ? 0 : 1;
		if (fog.nightColor != null)
			System.arraycopy(fog.nightColor, 0, to.getPluginFogNightColor(), 0, 3);
		if (from.pluginFogAmount == 0) {
			System.arraycopy(to.getPluginFogColor(), 0, from.getPluginFogColor(), 0, 3);
			System.arraycopy(to.getPluginFogNightColor(), 0, from.getPluginFogNightColor(), 0, 3);
			from.pluginFogNightAmount = to.pluginFogNightAmount;
		}
	}

	/**
	 * How much of the sky's horizon colored plugin fog hides, from 0 to 1. The usual haze for a fog depth barely tints
	 * the horizon, so this is thicker: a depth of 30 matches 117 HD's own hazy areas. Meant to be interpolated as is,
	 * since fading a density instead does most of the visible change early on.
	 */
	public static float getHaze(Environment env) {
		return env.pluginFogAmount * Math.min(.9999f, 1 - (float) Math.exp(-env.fogDepth / 10));
	}

	/**
	 * Adds plugin haze to the sky's own, tinting the fog color in place, and returns the resulting haze density.
	 * The plugin's color always covers as much of the horizon as its haze, however thick the sky's own haze is.
	 */
	public static float addHaze(float[] fogColor, float density, float[] hazeColor, float haze) {
		if (haze <= 0)
			return density;
		float ownHaze = 1 - (float) Math.exp(-density);
		float tint = haze / Math.max(ownHaze, haze);
		for (int i = 0; i < fogColor.length; i++)
			fogColor[i] += (hazeColor[i] - fogColor[i]) * tint;
		return Math.max(density, (float) -Math.log(1 - haze));
	}

	private void changed(float fadeSeconds) {
		fade = fadeSeconds;
		changes.incrementAndGet();
	}

	private static void checkFade(float fadeSeconds) {
		if (!(fadeSeconds == -1 || fadeSeconds >= 0 && fadeSeconds <= MAX_FADE))
			throw new IllegalArgumentException("Expected \"fade\" to be from 0 to " + (int) MAX_FADE + " seconds");
	}

	private static void checkFraction(String key, float value) {
		if (!(value >= 0 && value <= 1))
			throw new IllegalArgumentException("Expected \"" + key + "\" to be from 0 to 1");
	}
}
