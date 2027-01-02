package rs117.hd.packs;

import com.google.inject.Provides;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.inject.Inject;
import javax.inject.Singleton;
import javax.swing.SwingUtilities;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.EventBus;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.ConfigChanged;
import net.runelite.client.events.PluginMessage;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;
import rs117.hd.gui.HdSidebar;
import rs117.hd.resourcepacks.AbstractResourcePack;
import rs117.hd.resourcepacks.PackEventType;
import rs117.hd.resourcepacks.PackOverlayBuilder;
import rs117.hd.resourcepacks.ResourcePackManager;
import rs117.hd.resourcepacks.ResourcePackUpdate;
import rs117.hd.resourcepacks.impl.DefaultResourcePack;

@Slf4j
@Singleton
@PluginDescriptor(
	name = "117 HD Resource Packs",
	description = "Install and switch 117 HD resource packs",
	tags = { "117", "hd", "resource", "packs", "textures" }
)
public class ResourcePacksPlugin extends Plugin {
	static final String API_NAMESPACE = "117hd:v1.0";
	static final String API_ID = "resource-packs";
	static final String HD_ID = "117hd";
	public static final String REPOSITORY_URL = "https://github.com/117HD/RLHD";
	public static final String RESOURCE_PACKS_MANIFEST_URL = "https://raw.githubusercontent.com/117HD/resource-packs/manifest/manifest.json";

	@Inject
	private EventBus eventBus;

	@Inject
	private ResourcePacksConfig config;

	@Inject
	private ResourcePackManager resourcePackManager;

	@Inject
	private ConfigManager configManager;

	@Inject
	private PackOverlayBuilder overlayBuilder;

	private HdSidebar sidebar;
	private ExecutorService packExecutor;
	private volatile boolean stopped;

	@Getter
	private volatile boolean hdRunning;

	@Getter
	private volatile Map<String, Object> shippedAssets = Map.of();

	@Getter
	private volatile List<Map<String, String>> ignoredPacks = List.of();

	@Provides
	ResourcePacksConfig provideConfig(ConfigManager configManager) {
		return configManager.getConfig(ResourcePacksConfig.class);
	}

	@Override
	protected void startUp() {
		stopped = false;
		packExecutor = Executors.newSingleThreadExecutor(runnable -> {
			Thread thread = new Thread(runnable, "117hd-resource-pack-overlay");
			thread.setDaemon(true);
			return thread;
		});
		migrateLegacyConfig();
		initializeSidebar();
		send(HD_ID, "subscribe:startup", Map.of());
		send(HD_ID, "command:ping:1", Map.of());
		packExecutor.execute(() -> {
			resourcePackManager.startUp();
			shippedAssets = overlayBuilder.listShippedAssets();
			pushPacksToHdNow();
		});
	}

	@Override
	protected void shutDown() {
		stopped = true;
		ExecutorService executor = packExecutor;
		packExecutor = null;
		if (executor != null)
			executor.shutdownNow();
		send(HD_ID, "command:setResourcePacks", Map.of("overlay", "", "tzhaarReskin", false));
		send(HD_ID, "command:reset", Map.of());
		destroySidebar();
		resourcePackManager.shutDown();
		hdRunning = false;
	}

	private void migrateLegacyConfig() {
		copyLegacyConfig(ResourcePacksConfig.KEY_ENABLE_RESOURCE_PACKS);
		copyLegacyConfig(ResourcePacksConfig.KEY_COMPACT_VIEW);
		copyLegacyConfig(ResourcePacksConfig.KEY_RESOURCE_PACK_STATE);
	}

	private void copyLegacyConfig(String key) {
		if (configManager.getConfiguration(ResourcePacksConfig.CONFIG_GROUP, key) != null)
			return;
		String previous = configManager.getConfiguration("hd", key);
		if (previous != null)
			configManager.setConfiguration(ResourcePacksConfig.CONFIG_GROUP, key, previous);
	}

	@Subscribe
	public void onPluginMessage(PluginMessage message) {
		if (!message.getNamespace().startsWith(API_NAMESPACE + ":" + HD_ID + ":"))
			return;

		String target = message.getNamespace().substring((API_NAMESPACE + ":" + HD_ID + ":").length());
		if (!target.equals(API_ID) && !target.equals("*"))
			return;

		if ("event:startup".equals(message.getName())) {
			hdRunning = true;
			pushPacksToHd();
			refreshUi();
		} else if ("event:shutdown".equals(message.getName())) {
			hdRunning = false;
			log.debug("117 HD shut down");
			refreshUi();
		} else if (message.getName().startsWith("result:ping")) {
			hdRunning = true;
			refreshUi();
		} else if (message.getName().startsWith("error:")) {
			log.warn("117 HD API error: {}", message.getData());
		}
	}

	@Subscribe
	public void onResourcePackUpdate(ResourcePackUpdate event) {
		if (event.stateIs(PackEventType.UI_CHANGED))
			return;
		pushPacksToHd();
	}

	@Subscribe
	public void onConfigChanged(ConfigChanged event) {
		if (!event.getGroup().equals(ResourcePacksConfig.CONFIG_GROUP))
			return;

		if (event.getKey().equals(ResourcePacksConfig.KEY_ENABLE_RESOURCE_PACKS)) {
			destroySidebar();
			initializeSidebar();
			ExecutorService executor = packExecutor;
			if (executor == null) {
				resourcePackManager.shutDown();
				resourcePackManager.startUp();
				pushPacksToHdNow();
			} else {
				executor.execute(() -> {
					resourcePackManager.shutDown();
					resourcePackManager.startUp();
					pushPacksToHdNow();
				});
			}
		} else if (event.getKey().equals(ResourcePacksConfig.KEY_COMPACT_VIEW)) {
			eventBus.post(new ResourcePackUpdate(PackEventType.UI_CHANGED));
		}
	}

	private void pushPacksToHd() {
		ExecutorService executor = packExecutor;
		if (stopped || executor == null) {
			pushPacksToHdNow();
			return;
		}
		executor.execute(this::pushPacksToHdNow);
	}

	private void pushPacksToHdNow() {
		if (stopped)
			return;
		boolean tzhaarReskin = false;
		if (config.enableResourcePacks()) {
			for (AbstractResourcePack pack : resourcePackManager.getEnabledPacks()) {
				if (pack instanceof DefaultResourcePack)
					continue;
				if (pack.getManifest().isTzhaarReskin() || "tzhaar_reskin".equals(pack.getManifest().getInternalName()))
					tzhaarReskin = true;
			}
		}

		String overlay = "";
		try {
			PackOverlayBuilder.BuildResult result = overlayBuilder.build(config.enableResourcePacks());
			ignoredPacks = result.ignored;
			overlay = result.overlay == null ? "" : result.overlay;
			send(HD_ID, "command:setResourcePacks", Map.of(
				"overlay", overlay,
				"tzhaarReskin", tzhaarReskin,
				"disabledMaterials", List.copyOf(result.disabledMaterials)
			));
		} catch (Exception ex) {
			log.warn("Failed to build resource pack overlay", ex);
			ignoredPacks = List.of(Map.of("path", overlay, "reason", ex.getMessage() == null ? "overlay failed" : ex.getMessage()));
			send(HD_ID, "command:setResourcePacks", Map.of("overlay", "", "tzhaarReskin", false));
		}
		refreshUi();
	}

	private void refreshUi() {
		eventBus.post(new ResourcePackUpdate(PackEventType.UI_CHANGED));
	}

	private void send(String target, String name, Map<String, Object> data) {
		eventBus.post(new PluginMessage(API_NAMESPACE + ":" + API_ID + ":" + target, name, data));
	}

	private void initializeSidebar() {
		if (!config.enableResourcePacks())
			return;
		SwingUtilities.invokeLater(() -> sidebar = injector.getInstance(HdSidebar.class));
	}

	private void destroySidebar() {
		SwingUtilities.invokeLater(() -> {
			if (sidebar != null)
				sidebar.destroy();
			sidebar = null;
		});
	}
}
