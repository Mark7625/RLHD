package rs117.hd.api;

import com.google.common.collect.HashMultimap;
import com.google.common.collect.SetMultimap;
import java.awt.Color;
import java.io.File;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.annotation.Nullable;
import javax.inject.Inject;
import javax.inject.Singleton;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.Model;
import net.runelite.client.RuneLite;
import net.runelite.client.eventbus.EventBus;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.PluginMessage;
import rs117.hd.model.PluginModelRegistry;
import rs117.hd.scene.PluginAtmosphereRegistry;
import rs117.hd.scene.PluginResourcePackRegistry;

/**
 * Lets other plugins talk to 117 HD through {@link PluginMessage}s on RuneLite's {@link EventBus}:
 * - namespace: "117hd:v1.0:<sender-id>[:<target-id>]", where a missing target means 117 HD, and "*" everyone
 * - name: "<type>:<name>[:<message-id>]"
 * - data: the message's parameters
 * Plugins can message each other in the same format, with their own IDs as targets. Those messages reach their
 * targets directly on the {@link EventBus}, and 117 HD ignores them.
 * <p>
 * Replies are sent to "117hd:v1.0:117hd:<sender-id>". A command which returns a value is answered with
 * "result:<command>[:<message-id>]", before the message's post returns for synchronous commands, or once the value is
 * ready for asynchronous ones, which therefore require a message ID. Failures are always answered, as
 * "error:<error>[:<message-id>]" with a "message" entry, since the {@link EventBus} swallows exceptions.
 * Messages sent to everyone are never answered with errors.
 * Messages are handled on whichever thread posts them, and results of asynchronous commands are sent from whichever
 * thread completes them.
 * <p>
 * Events: "startup" and "shutdown" are sent to everyone. Other events are sent to plugins which subscribed with
 * "subscribe:<event>", until they send "unsubscribe:<event>" or "command:reset". Subscribing twice has no effect.
 * Events other plugins send to 117 HD are posted on the {@link EventBus} as {@link HdEvent}s.
 * <p>
 * Commands:
 * - ping: no parameters. Synchronous, answered with an empty result. Lets a plugin check that 117 HD is running with
 *   this version of the API.
 * - setObjectId: "models" is a {@link Model}[], "objectId" the object ID whose model override they should be drawn
 *   with, or -1 to clear the sender's own assignments. The optional "uvModel" is the same model at rest, with the
 *   same vertices and faces, to generate UVs from. Synchronous, no result. See {@link PluginModelRegistry}.
 * - setUnlit: "models" is a {@link Model}[], "unlit" a {@link Boolean}: true to draw them in exactly their own colors,
 *   without lighting or shadows, or false to clear the sender's own assignments. Replaces any object ID assigned to
 *   them, and the other way around. Synchronous, no result. See {@link PluginModelRegistry}.
 * - setFog: "depth" is a {@link Number}, the fog depth to raise the area's own to, in the same units as 117 HD's
 *   environments, or -1 to clear the sender's fog. These are optional:
 *   "color" is a {@link Color} to tint the fog with.
 *   "nightColor" is a {@link Color} which "color" turns into at night, with the day-night cycle on. Without it, that's the
 *   color of the area's own night sky.
 *   "groundFog" is a {@link Number} from 0 to 1, the ground fog opacity to raise the area's own to.
 *   "skyCover" is a {@link Number} from 0 to 1, how much of the sky the fog covers with the day-night cycle on, such as
 *   for clouds, hiding the stars, sun and moon behind it.
 *   "fade" is a {@link Number} of seconds from 0 to 60 to fade evenly over, or else it fades like a change of area.
 *   Apart from the sky cover, fog only shows in the Dynamic fog depth mode. When several plugins set fog, the deepest
 *   wins, and the most ground fog and sky cover. Synchronous, no result. See {@link PluginAtmosphereRegistry}.
 * - setLight: the optional "directional" and "ambient" are {@link Number}s from 0 to 1 which dim the sun and moon's
 *   light and the ambient light, 1 (the default) leaving it unchanged; both at 1 clears the sender's dimming. Applies
 *   with or without the day-night cycle, after night adaptation, and fades like setFog, over the optional "fade".
 *   When several plugins dim the light, the darkest wins. Synchronous, no result.
 * - setResourcePacks: the optional "overlay" {@link String} is a folder of already merged pack files inside
 *   {@code .runelite}. 117 HD reads those files first, then its classic built-in assets. The optional "tzhaarReskin" {@link Boolean} turns the
 *   TzHaar city reskin on. The optional "disabledMaterials" {@link List} of {@link String}s skips those texture
 *   names so vanilla textures can show through. Replaces any overlay the sender set earlier. Other senders keep
 *   theirs; when several provide the same file, the latest wins. Synchronous, no result. Reloading the overlay
 *   files happens afterwards, off the sender's thread.
 * - reset: clears everything the sender has set up: its subscriptions, the models it assigned object IDs or made
 *   unlit, its fog, its dimming and its resource packs. Pack files are reloaded only when that sender actually
 *   had an overlay. Synchronous, no result.
 */
@Slf4j
@Singleton
public class HdApi {
	static final String NAMESPACE = "117hd:v1.0";
	static final String SELF = "117hd";
	static final String EVERYONE = "*";

	public enum Type {
		subscribe,
		unsubscribe,
		event,
		command,
		result,
		error,
	}

	public enum Event {
		startup,
		shutdown,
	}

	@RequiredArgsConstructor
	public enum Command {
		ping(false, true),
		setObjectId(false, false),
		setUnlit(false, false),
		setFog(false, false),
		setLight(false, false),
		setResourcePacks(false, false),
		reset(false, false),
		;

		public final boolean isAsync;
		public final boolean expectsResult;
	}

	public enum Error {
		protocol,
		exception,
	}

	/**
	 * Posted on the {@link EventBus} whenever an event's subscribers change, so that whatever produces a heavy event
	 * only does the work while someone is listening. Posted on the thread which made the change, in order.
	 */
	@RequiredArgsConstructor
	public static final class HdSubscriptionChanged {
		public final Event event;
		// A copy of the event's subscriber IDs after the change
		public final Set<String> subscribers;
	}

	/**
	 * Posted on the {@link EventBus} when another plugin sends 117 HD an event, on the sender's thread.
	 */
	@RequiredArgsConstructor
	public static final class HdEvent {
		public final String senderId;
		public final Event event;
		public final Map<String, Object> data;
	}

	@Inject
	private EventBus eventBus;

	@Inject
	private PluginModelRegistry pluginModels;

	@Inject
	private PluginAtmosphereRegistry pluginAtmosphere;

	@Inject
	private PluginResourcePackRegistry resourcePacks;

	private final SetMultimap<Event, String> subscribers = HashMultimap.create();
	@Nullable
	private ExecutorService packReloadExecutor;

	public void startUp() {
		// A message handled on another thread during the last shutdown may have left state behind
		clear();
		if (packReloadExecutor != null)
			packReloadExecutor.shutdownNow();
		packReloadExecutor = Executors.newSingleThreadExecutor(runnable -> {
			Thread thread = new Thread(runnable, "117hd-resource-packs");
			thread.setDaemon(true);
			return thread;
		});
		eventBus.register(this);
		send(EVERYONE, Type.event, Event.startup.name(), null, Map.of());
	}

	public void shutDown() {
		send(EVERYONE, Type.event, Event.shutdown.name(), null, Map.of());
		eventBus.unregister(this);
		ExecutorService executor = packReloadExecutor;
		packReloadExecutor = null;
		if (executor != null)
			executor.shutdownNow();
		clear();
	}

	private void clear() {
		synchronized (subscribers) {
			subscribers.clear();
		}
		pluginModels.clear();
		pluginAtmosphere.clear();
		resourcePacks.clear();
	}

	public boolean hasSubscriberFor(Event event) {
		synchronized (subscribers) {
			return subscribers.containsKey(event);
		}
	}

	/**
	 * Sends an event to each plugin subscribed to it.
	 */
	public void sendEvent(Event event, Map<String, Object> data) {
		String[] targets;
		synchronized (subscribers) {
			targets = subscribers.get(event).toArray(new String[0]);
		}
		for (String target : targets)
			send(target, Type.event, event.name(), null, data);
	}

	@Subscribe
	public void onPluginMessage(PluginMessage message) {
		if (!message.getNamespace().startsWith(NAMESPACE + ":"))
			return;

		String[] namespace = message.getNamespace().substring(NAMESPACE.length() + 1).split(":", -1);
		String sender = namespace[0];
		String target = namespace.length > 1 ? namespace[1] : SELF;
		if (sender.equals(SELF) || namespace.length > 2 || !target.equals(SELF) && !target.equals(EVERYONE))
			return; // Our own messages, or meant for someone else
		boolean toEveryone = target.equals(EVERYONE);

		String[] name = message.getName().split(":", 3);
		String typeName = name[0];
		String messageName = name.length > 1 ? name[1] : "";
		String messageId = name.length > 2 ? name[2] : null;
		if (sender.isEmpty()) {
			// There's no one to reply to
			if (!toEveryone)
				fail(EVERYONE, Error.protocol, messageId, "The namespace lacks a sender ID: \"" + NAMESPACE + ":<sender-id>\"");
			return;
		}
		if (messageName.isEmpty()) {
			if (!toEveryone)
				fail(sender, Error.protocol, messageId, "Expected a name like \"<type>:<name>[:<message-id>]\"");
			return;
		}

		Type type = parse(Type.class, typeName);
		if (type == null) {
			if (!toEveryone)
				fail(sender, Error.protocol, messageId, "Unknown message type \"" + typeName + "\", expected one of " + Arrays.toString(Type.values()));
			return;
		}

		switch (type) {
			case subscribe:
			case unsubscribe:
			case event:
				Event event = parse(Event.class, messageName);
				if (event == null) {
					if (!toEveryone)
						fail(sender, Error.protocol, messageId, "Unknown event \"" + messageName + "\", expected one of " + Arrays.toString(Event.values()));
					return;
				}
				if (type == Type.event) {
					eventBus.post(new HdEvent(sender, event, message.getData()));
				} else {
					setSubscribed(sender, event, type == Type.subscribe);
				}
				break;
			case command:
				Command command = parse(Command.class, messageName);
				if (command == null) {
					if (!toEveryone)
						fail(sender, Error.protocol, messageId, "Unknown command \"" + messageName + "\", expected one of " + Arrays.toString(Command.values()));
					return;
				}
				if (isAsync(command) && command.expectsResult && messageId == null) {
					if (!toEveryone)
						fail(sender, Error.protocol, null, "The asynchronous command needs a message ID for its result: \"command:" + command + ":<message-id>\"");
					return;
				}
				run(sender, command, messageId, message.getData());
				break;
			default:
				// 117 HD doesn't send commands to other plugins, so expects no results or errors
				if (!toEveryone)
					fail(sender, Error.protocol, messageId, "Unexpected message type \"" + typeName + "\"");
				break;
		}
	}

	private void setSubscribed(String sender, Event event, boolean subscribe) {
		// Posted while holding the lock, so that changes made on different threads are seen in the order they happened.
		// Handlers may call back into the API on the same thread, but mustn't wait on other threads which might.
		synchronized (subscribers) {
			boolean changed = subscribe ? subscribers.put(event, sender) : subscribers.remove(event, sender);
			if (changed)
				eventBus.post(new HdSubscriptionChanged(event, Set.copyOf(subscribers.get(event))));
		}
	}

	/**
	 * Runs a command and answers once it completes. Arguments which don't fit the command are reported as protocol
	 * errors, and other exceptions as exceptions.
	 */
	private void run(String sender, Command command, @Nullable String messageId, Map<String, Object> data) {
		CompletableFuture<Map<String, Object>> result;
		try {
			result = execute(sender, command, data);
		} catch (Exception ex) {
			result = CompletableFuture.failedFuture(ex);
		}

		result.whenComplete((value, ex) -> {
			if (ex instanceof CompletionException && ex.getCause() != null)
				ex = ex.getCause();
			if (ex instanceof IllegalArgumentException) {
				fail(sender, Error.protocol, messageId, command + ": " + ex.getMessage());
			} else if (ex != null) {
				log.debug("API command {} from {} failed", command, sender, ex);
				fail(sender, Error.exception, messageId, command + ": " + ex);
			} else if (command.expectsResult) {
				send(sender, Type.result, command.name(), messageId, value == null ? Map.of() : value);
			}
		});
	}

	/**
	 * Whether the command's result may only be ready after its message's post returns.
	 */
	boolean isAsync(Command command) {
		return command.isAsync;
	}

	/**
	 * Carries out a command. The result may complete later, on any thread.
	 */
	CompletableFuture<Map<String, Object>> execute(String sender, Command command, Map<String, Object> data) {
		switch (command) {
			case ping:
				break;
			case setObjectId:
				pluginModels.setObjectId(
					sender,
					argument(data, "models", Model[].class, false),
					argument(data, "objectId", Integer.class, false),
					argument(data, "uvModel", Model.class, true)
				);
				break;
			case setUnlit:
				pluginModels.setUnlit(
					sender,
					argument(data, "models", Model[].class, false),
					argument(data, "unlit", Boolean.class, false)
				);
				break;
			case setFog: {
				Number groundFog = argument(data, "groundFog", Number.class, true);
				Number skyCover = argument(data, "skyCover", Number.class, true);
				Number fade = argument(data, "fade", Number.class, true);
				pluginAtmosphere.setFog(
					sender,
					argument(data, "depth", Number.class, false).floatValue(),
					argument(data, "color", Color.class, true),
					argument(data, "nightColor", Color.class, true),
					groundFog == null ? 0 : groundFog.floatValue(),
					skyCover == null ? 0 : skyCover.floatValue(),
					fade == null ? -1 : fade.floatValue()
				);
				break;
			}
			case setLight: {
				Number directional = argument(data, "directional", Number.class, true);
				Number ambient = argument(data, "ambient", Number.class, true);
				Number fade = argument(data, "fade", Number.class, true);
				pluginAtmosphere.setLight(
					sender,
					directional == null ? 1 : directional.floatValue(),
					ambient == null ? 1 : ambient.floatValue(),
					fade == null ? -1 : fade.floatValue()
				);
				break;
			}
			case setResourcePacks: {
				Boolean tzhaarReskin = argument(data, "tzhaarReskin", Boolean.class, true);
				String overlay = argument(data, "overlay", String.class, true);
				if (overlay != null && !overlay.isEmpty() && !PluginResourcePackRegistry.isInsideRuneliteDir(new File(overlay)))
					throw new IllegalArgumentException("setResourcePacks: overlay must be inside " + RuneLite.RUNELITE_DIR);
				if (resourcePacks.setOverlay(
					sender,
					overlay,
					tzhaarReskin != null && tzhaarReskin,
					parseDisabledMaterials(data.get("disabledMaterials"))
				))
					postPacksChanged();
				break;
			}
			case reset:
				for (Event event : Event.values())
					setSubscribed(sender, event, false);
				pluginModels.clear(sender);
				pluginAtmosphere.clear(sender);
				if (resourcePacks.clear(sender))
					postPacksChanged();
				break;
		}
		return CompletableFuture.completedFuture(Map.of());
	}

	private void postPacksChanged() {
		ExecutorService executor = packReloadExecutor;
		if (executor == null) {
			eventBus.post(new PluginResourcePackRegistry.PluginResourcePacksChanged());
			return;
		}
		executor.execute(() -> eventBus.post(new PluginResourcePackRegistry.PluginResourcePacksChanged()));
	}

	@SuppressWarnings("unchecked")
	private static Set<String> parseDisabledMaterials(Object value) {
		if (value == null)
			return Set.of();
		if (!(value instanceof List))
			throw new IllegalArgumentException("Expected \"disabledMaterials\" to be a List");
		Set<String> ids = new LinkedHashSet<>();
		for (Object id : (List<Object>) value) {
			if (!(id instanceof String) || ((String) id).isEmpty())
				throw new IllegalArgumentException("Expected \"disabledMaterials\" IDs to be Strings");
			ids.add((String) id);
		}
		return ids;
	}

	private static <T> T argument(Map<String, Object> data, String key, Class<T> type, boolean optional) {
		Object value = data.get(key);
		if (value == null && optional)
			return null;
		if (!type.isInstance(value))
			throw new IllegalArgumentException("Expected \"" + key + "\" to be a " + type.getSimpleName());
		return type.cast(value);
	}

	@Nullable
	private static <T extends Enum<T>> T parse(Class<T> type, String name) {
		try {
			return Enum.valueOf(type, name);
		} catch (IllegalArgumentException ex) {
			return null;
		}
	}

	private void fail(String target, Error error, @Nullable String messageId, String message) {
		log.debug("API error for {}: {}: {}", target, error, message);
		send(target, Type.error, error.name(), messageId, Map.of("message", message));
	}

	private void send(String target, Type type, String name, @Nullable String messageId, Map<String, Object> data) {
		String fullName = type + ":" + name + (messageId == null ? "" : ":" + messageId);
		eventBus.post(new PluginMessage(NAMESPACE + ":" + SELF + ":" + target, fullName, data));
	}
}
