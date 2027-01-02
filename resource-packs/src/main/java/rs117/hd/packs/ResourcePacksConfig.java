package rs117.hd.packs;

import net.runelite.client.config.Config;
import net.runelite.client.config.ConfigGroup;
import net.runelite.client.config.ConfigItem;
import net.runelite.client.config.ConfigSection;

@ConfigGroup(ResourcePacksConfig.CONFIG_GROUP)
public interface ResourcePacksConfig extends Config {
	String CONFIG_GROUP = "hdresourcepacks";

	@ConfigSection(
		name = "Resource Packs",
		description = "Manage and configure resource packs for textures, environments, and other visual enhancements.",
		position = 0
	)
	String resourcePackSettings = "resourcePackSettings";

	String KEY_ENABLE_RESOURCE_PACKS = "enableResourcePacks";
	@ConfigItem(
		keyName = KEY_ENABLE_RESOURCE_PACKS,
		name = "Enable resource packs",
		description =
			"Enable custom resource packs. When disabled, only 117 HD's default pack will be loaded.<br>" +
			"The resource pack sidebar will also be hidden when disabled.",
		position = 1,
		section = resourcePackSettings
	)
	default boolean enableResourcePacks() {
		return true;
	}

	String KEY_COMPACT_VIEW = "compactView";
	@ConfigItem(
		keyName = KEY_COMPACT_VIEW,
		name = "Compact pack view",
		description = "Display resource packs in a more compact format, hiding author and description information.",
		position = 2,
		section = resourcePackSettings
	)
	default boolean compactView() {
		return true;
	}

	String KEY_RESOURCE_PACK_STATE = "resourcePackState";
	@ConfigItem(keyName = KEY_RESOURCE_PACK_STATE, hidden = true, name = "", description = "")
	default String resourcePackState() {
		return null;
	}
}
