package rs117.hd.resourcepacks.impl;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.util.List;
import javax.annotation.Nullable;
import rs117.hd.HdPlugin;
import rs117.hd.resourcepacks.AbstractResourcePack;
import rs117.hd.utils.ResourcePath;

/**
 * Built-in 117 HD assets in their classic locations. Pack metadata lives with the
 * resource packs plugin so the HD tree does not need a resource-pack directory.
 */
public class DefaultResourcePack extends AbstractResourcePack {
	private static final ResourcePath TEXTURES = ResourcePath.path(HdPlugin.class.getClassLoader(), "rs117/hd/scene/textures");
	private static final ResourcePath ENVIRONMENTS = ResourcePath.path(HdPlugin.class.getClassLoader(), "rs117/hd/scene/environments.json");
	private static final ResourcePath MATERIALS_JSON = ResourcePath.path(HdPlugin.class.getClassLoader(), "rs117/hd/scene/materials.json");
	private static final ResourcePath LIGHTS = ResourcePath.path(HdPlugin.class.getClassLoader(), "rs117/hd/scene/lights.json");
	private static final ResourcePath WATER_TYPES = ResourcePath.path(HdPlugin.class.getClassLoader(), "rs117/hd/scene/water_types.json");
	private static final ResourcePath SKY_PRESETS = ResourcePath.path(HdPlugin.class.getClassLoader(), "rs117/hd/scene/sky_presets.json");
	private static final ResourcePath TILE_OVERRIDES = ResourcePath.path(HdPlugin.class.getClassLoader(), "rs117/hd/scene/tile_overrides.json");
	private static final ResourcePath MODEL_OVERRIDES = ResourcePath.path(HdPlugin.class.getClassLoader(), "rs117/hd/scene/model_overrides.json");
	private static final ResourcePath METADATA = new PackMetadataPath("rs117/hd/packs");

	public DefaultResourcePack() {
		super(METADATA);
	}

	@Override
	public ResourcePath getResource(String... parts) {
		if (parts.length == 0)
			return METADATA;
		if ("materials".equals(parts[0])) {
			if (parts.length == 1)
				return TEXTURES;
			String[] rest = new String[parts.length - 1];
			System.arraycopy(parts, 1, rest, 0, rest.length);
			return TEXTURES.resolve(rest);
		}
		if ("environments".equals(parts[0]))
			return parts.length == 1 ? ENVIRONMENTS : ENVIRONMENTS;
		if (parts.length == 1) {
			switch (parts[0]) {
				case "materials.json":
					return MATERIALS_JSON;
				case "environments.json":
					return ENVIRONMENTS;
				case "lights.json":
					return LIGHTS;
				case "water_types.json":
					return WATER_TYPES;
				case "sky_presets.json":
					return SKY_PRESETS;
				case "tile_overrides.json":
					return TILE_OVERRIDES;
				case "model_overrides.json":
					return MODEL_OVERRIDES;
			}
		}
		return METADATA.resolve(parts);
	}

	@Override
	public List<ResourcePath> listJsonFiles(String directory) {
		if (!directory.equals("environments"))
			return List.of();
		return ENVIRONMENTS.exists() ? List.of(ENVIRONMENTS) : List.of();
	}

	@Override
	public boolean hasCategoryContent(String directory) {
		if ("materials".equals(directory))
			return TEXTURES.exists() || MATERIALS_JSON.exists();
		if ("environments".equals(directory))
			return ENVIRONMENTS.exists();
		if ("lights".equals(directory))
			return LIGHTS.exists();
		if ("waterTypes".equals(directory))
			return WATER_TYPES.exists();
		if ("skyPresets".equals(directory))
			return SKY_PRESETS.exists();
		if ("tileOverrides".equals(directory))
			return TILE_OVERRIDES.exists();
		if ("modelOverrides".equals(directory))
			return MODEL_OVERRIDES.exists();
		return super.hasCategoryContent(directory);
	}

	@Override
	protected boolean hasPackContent() {
		return true;
	}

	/**
	 * Loads pack.properties and icon.png from this plugin's classpath. Development
	 * mode redirects {@link ResourcePath#path(ClassLoader, String...)} to 117 HD's
	 * source resources, which do not contain this metadata.
	 */
	private static final class PackMetadataPath extends ResourcePath {
		private PackMetadataPath(String... parts) {
			super(null, parts);
		}

		@Override
		public ResourcePath resolve(String... parts) {
			return new PackMetadataPath(normalize(path, parts));
		}

		@Nullable
		private URL toResource() {
			assert path != null;
			return DefaultResourcePack.class.getClassLoader().getResource(path);
		}

		@Override
		public boolean exists() {
			return toResource() != null;
		}

		@Override
		public InputStream toInputStream() throws IOException {
			URL url = toResource();
			if (url == null)
				throw new IOException("Unable to load resource: " + this);
			return url.openStream();
		}

		@Override
		public boolean isFileSystemResource() {
			return false;
		}
	}
}
