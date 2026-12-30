package rs117.hd.api;

import com.google.inject.Guice;
import java.awt.Color;
import java.lang.ref.WeakReference;
import java.lang.reflect.Array;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import net.runelite.api.Model;
import net.runelite.client.RuneLite;
import net.runelite.client.eventbus.EventBus;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.PluginMessage;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import rs117.hd.model.PluginModelRegistry;
import rs117.hd.scene.PluginAtmosphereRegistry;
import rs117.hd.scene.PluginResourcePackRegistry;
import rs117.hd.utils.ResourcePath;
import rs117.hd.scene.environments.Environment;
import rs117.hd.utils.ColorUtils;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class HdApiTest {
	/**
	 * Adds test-only behavior: "throw" makes any command throw, "later" leaves ping's result pending until the test
	 * completes it, and pingIsAsync makes ping count as asynchronous.
	 */
	public static class TestHdApi extends HdApi {
		final List<CompletableFuture<Map<String, Object>>> pending = new CopyOnWriteArrayList<>();
		boolean pingIsAsync;

		@Override
		boolean isAsync(Command command) {
			return command == Command.ping ? pingIsAsync : super.isAsync(command);
		}

		@Override
		CompletableFuture<Map<String, Object>> execute(String sender, Command command, Map<String, Object> data) {
			if (data.containsKey("throw"))
				throw new IllegalStateException("thrown on purpose");
			if (command == Command.ping && data.containsKey("later")) {
				var future = new CompletableFuture<Map<String, Object>>();
				pending.add(future);
				return future;
			}
			return super.execute(sender, command, data);
		}
	}

	/**
	 * Records what 117 HD sends to other plugins, and its subscription changes.
	 */
	public static class Inbox {
		final List<PluginMessage> messages = new CopyOnWriteArrayList<>();
		final List<HdApi.HdSubscriptionChanged> subscriptionChanges = new CopyOnWriteArrayList<>();
		final List<HdApi.HdEvent> events = new CopyOnWriteArrayList<>();

		@Subscribe
		public void onPluginMessage(PluginMessage message) {
			if (message.getNamespace().startsWith(HdApi.NAMESPACE + ":" + HdApi.SELF + ":"))
				messages.add(message);
		}

		@Subscribe
		public void onHdSubscriptionChanged(HdApi.HdSubscriptionChanged event) {
			subscriptionChanges.add(event);
		}

		@Subscribe
		public void onHdEvent(HdApi.HdEvent event) {
			events.add(event);
		}

		PluginMessage only() {
			assertEquals("Expected exactly one message, got " + messages, 1, messages.size());
			return messages.get(0);
		}
	}

	private final List<Throwable> busErrors = new CopyOnWriteArrayList<>();
	private EventBus eventBus;
	private TestHdApi api;
	private PluginModelRegistry registry;
	private PluginAtmosphereRegistry fogRegistry;
	private PluginResourcePackRegistry packRegistry;
	private Inbox inbox;

	@Before
	public void setUp() {
		eventBus = new EventBus(busErrors::add);
		var injector = Guice.createInjector(binder -> binder.bind(EventBus.class).toInstance(eventBus));
		api = injector.getInstance(TestHdApi.class);
		registry = injector.getInstance(PluginModelRegistry.class);
		fogRegistry = injector.getInstance(PluginAtmosphereRegistry.class);
		packRegistry = injector.getInstance(PluginResourcePackRegistry.class);
		inbox = new Inbox();
		eventBus.register(inbox);
		api.startUp();
		inbox.messages.clear();
	}

	@After
	public void tearDown() {
		api.shutDown();
		assertTrue("The EventBus swallowed exceptions: " + busErrors, busErrors.isEmpty());
	}

	private void post(String namespace, String name) {
		post(namespace, name, Map.of());
	}

	private void post(String namespace, String name, Map<String, Object> data) {
		eventBus.post(new PluginMessage(namespace, name, data));
	}

	private static String from(String sender) {
		return HdApi.NAMESPACE + ":" + sender;
	}

	private static String to(String target) {
		return HdApi.NAMESPACE + ":" + HdApi.SELF + ":" + target;
	}

	private static Model model() {
		Model model = mock(Model.class);
		when(model.getVertexNormalsX()).thenReturn(new int[0]);
		return model;
	}

	private static Environment area(float fogDepth, float groundFogOpacity) {
		Environment area = Environment.DEFAULT.copy();
		area.fogDepth = fogDepth;
		area.groundFogOpacity = groundFogOpacity;
		return area;
	}

	/**
	 * The environment a transition into the area heads for, with plugin fog added.
	 */
	private Environment withFog(Environment area) {
		Environment to = area.copy();
		fogRegistry.applyTo(area.copy(), to, true);
		return to;
	}

	@Test
	public void startupAndShutdownAreSentToEveryone() {
		api.shutDown();
		api.startUp();
		assertEquals(2, inbox.messages.size());
		assertEquals(to("*"), inbox.messages.get(0).getNamespace());
		assertEquals("event:shutdown", inbox.messages.get(0).getName());
		assertEquals(to("*"), inbox.messages.get(1).getNamespace());
		assertEquals("event:startup", inbox.messages.get(1).getName());
	}

	@Test
	public void synchronousCommandIsAnsweredBeforePostReturns() {
		post(from("a"), "command:ping:1");
		var reply = inbox.only();
		assertEquals(to("a"), reply.getNamespace());
		assertEquals("result:ping:1", reply.getName());
	}

	@Test
	public void messageIdMayContainColons() {
		post(from("a"), "command:ping:x:y");
		assertEquals("result:ping:x:y", inbox.only().getName());
	}

	@Test
	public void synchronousResultNeedsNoMessageId() {
		post(from("a"), "command:ping");
		assertEquals("result:ping", inbox.only().getName());
	}

	@Test
	public void commandsWithoutResultAreOnlyAnsweredOnFailure() {
		post(from("a"), "command:setObjectId:1", Map.of("models", new Model[0], "objectId", 1));
		post(from("a"), "command:reset:2");
		assertTrue(inbox.messages.isEmpty());
	}

	@Test
	public void asynchronousCommandWithResultNeedsMessageId() {
		api.pingIsAsync = true;
		post(from("a"), "command:ping", Map.of("later", true));
		assertEquals("error:protocol", inbox.only().getName());
		assertTrue("The command shouldn't have run", api.pending.isEmpty());

		inbox.messages.clear();
		post(from("a") + ":*", "command:ping");
		assertTrue(inbox.messages.isEmpty());

		post(from("a"), "command:ping:1", Map.of("later", true));
		assertTrue(inbox.messages.isEmpty());
		api.pending.get(0).complete(Map.of());
		assertEquals("result:ping:1", inbox.only().getName());
	}

	@Test
	public void asynchronousCommandIsAnsweredWhenItCompletes() {
		post(from("a"), "command:ping:1", Map.of("later", true));
		assertTrue(inbox.messages.isEmpty());
		assertEquals(1, api.pending.size());

		api.pending.get(0).complete(Map.of("value", 42));
		var reply = inbox.only();
		assertEquals(to("a"), reply.getNamespace());
		assertEquals("result:ping:1", reply.getName());
		assertEquals(42, reply.getData().get("value"));
	}

	@Test
	public void asynchronousCommandsAreAnsweredSeparately() {
		post(from("a"), "command:ping:1", Map.of("later", true));
		post(from("b"), "command:ping:2", Map.of("later", true));
		api.pending.get(1).complete(Map.of());
		api.pending.get(0).complete(Map.of());
		assertEquals(2, inbox.messages.size());
		assertEquals(to("b"), inbox.messages.get(0).getNamespace());
		assertEquals("result:ping:2", inbox.messages.get(0).getName());
		assertEquals(to("a"), inbox.messages.get(1).getNamespace());
		assertEquals("result:ping:1", inbox.messages.get(1).getName());
	}

	@Test
	public void asynchronousCommandCompletedOnAnotherThreadIsAnswered() throws InterruptedException {
		post(from("a"), "command:ping:1", Map.of("later", true));
		var thread = new Thread(() -> api.pending.get(0).complete(Map.of()));
		thread.start();
		thread.join();
		assertEquals("result:ping:1", inbox.only().getName());
	}

	@Test
	public void asynchronousFailureIsAnsweredWithAnException() {
		post(from("a"), "command:ping:1", Map.of("later", true));
		api.pending.get(0).completeExceptionally(new IllegalStateException("failed later"));
		var reply = inbox.only();
		assertEquals("error:exception:1", reply.getName());
		assertTrue(((String) reply.getData().get("message")).contains("failed later"));
	}

	@Test
	public void throwingCommandIsAnsweredWithAnExceptionEvenWithoutMessageId() {
		post(from("a"), "command:setObjectId", Map.of("models", new Model[0], "objectId", 1, "throw", true));
		var reply = inbox.only();
		assertEquals(to("a"), reply.getNamespace());
		assertEquals("error:exception", reply.getName());
		assertTrue(((String) reply.getData().get("message")).contains("thrown on purpose"));
	}

	@Test
	public void malformedMessagesAreAnsweredWithProtocolErrors() {
		String[] names = { "", "command", "command:", "nonsense:ping", "command:nonsense", "subscribe:nonsense", "event:nonsense", "result:ping" };
		for (String name : names) {
			inbox.messages.clear();
			post(from("a"), name);
			var reply = inbox.only();
			assertEquals(name, to("a"), reply.getNamespace());
			assertTrue(name, reply.getName().startsWith("error:protocol"));
			assertNotNull(name, reply.getData().get("message"));
		}
	}

	@Test
	public void errorKeepsTheMessageId() {
		post(from("a"), "command:nonsense:7");
		assertEquals("error:protocol:7", inbox.only().getName());
	}

	@Test
	public void missingSenderIsReportedToEveryone() {
		post(HdApi.NAMESPACE + ":", "command:ping");
		var reply = inbox.only();
		assertEquals(to("*"), reply.getNamespace());
		assertEquals("error:protocol", reply.getName());
	}

	@Test
	public void messagesToEveryoneAreHandledButNeverAnsweredWithErrors() {
		post(from("a") + ":*", "command:ping:1");
		assertEquals("result:ping:1", inbox.only().getName());

		inbox.messages.clear();
		for (String name : new String[] { "", "nonsense:ping", "command:nonsense", "subscribe:nonsense", "event:nonsense", "result:ping" })
			post(from("a") + ":*", name);
		post(HdApi.NAMESPACE + "::*", "command:ping");
		assertTrue(inbox.messages.toString(), inbox.messages.isEmpty());
	}

	@Test
	public void messagesForOthersAndOwnMessagesAreIgnored() {
		post(from("a") + ":b", "command:ping:1");
		post(from("a") + ":117hd:extra", "command:ping:1");
		post("117hd:v2.0:a", "command:ping:1");
		post("other", "command:ping:1");
		assertTrue(inbox.messages.isEmpty());

		// Looks like 117 HD's own message, so the inbox records it, but it isn't answered
		post(to("a"), "command:ping:1");
		assertEquals("command:ping:1", inbox.only().getName());

		inbox.messages.clear();

		post(from("a") + ":117hd", "command:ping:1");
		assertEquals("result:ping:1", inbox.only().getName());
	}

	@Test
	public void pluginsCanMessageEachOtherThroughTheApiNamespace() {
		List<PluginMessage> received = new CopyOnWriteArrayList<>();
		var subscriber = eventBus.register(PluginMessage.class, message -> {
			if (message.getNamespace().equals(from("a") + ":b") || message.getNamespace().equals(from("a") + ":*"))
				received.add(message);
		}, 0);
		post(from("a") + ":b", "event:hello", Map.of("value", 1));
		post(from("a") + ":c", "event:hello");
		post(from("a") + ":*", "event:hello");
		eventBus.unregister(subscriber);

		assertEquals(2, received.size());
		assertEquals(1, received.get(0).getData().get("value"));
		assertTrue(inbox.messages.isEmpty());
	}

	@Test
	public void subscriptionsAreTrackedPerSender() {
		post(from("a"), "subscribe:startup");
		post(from("a"), "subscribe:startup");
		post(from("b"), "subscribe:startup");
		assertTrue(api.hasSubscriberFor(HdApi.Event.startup));
		assertFalse(api.hasSubscriberFor(HdApi.Event.shutdown));

		api.sendEvent(HdApi.Event.startup, Map.of("value", 1));
		assertEquals(2, inbox.messages.size());
		for (var message : inbox.messages) {
			assertEquals("event:startup", message.getName());
			assertEquals(1, message.getData().get("value"));
		}
		assertTrue(inbox.messages.stream().anyMatch(m -> m.getNamespace().equals(to("a"))));
		assertTrue(inbox.messages.stream().anyMatch(m -> m.getNamespace().equals(to("b"))));

		post(from("a"), "unsubscribe:startup");
		assertTrue(api.hasSubscriberFor(HdApi.Event.startup));
		inbox.messages.clear();
		api.sendEvent(HdApi.Event.startup, Map.of());
		assertEquals(to("b"), inbox.only().getNamespace());

		post(from("b"), "unsubscribe:startup");
		post(from("b"), "unsubscribe:startup");
		assertFalse(api.hasSubscriberFor(HdApi.Event.startup));
	}

	@Test
	public void subscriptionChangesArePostedOnlyForRealChanges() {
		post(from("a"), "subscribe:startup");
		post(from("a"), "subscribe:startup");
		post(from("b"), "subscribe:startup");
		post(from("a"), "unsubscribe:startup");
		post(from("b"), "unsubscribe:startup");
		post(from("b"), "unsubscribe:startup");
		List<Set<String>> expected = List.of(Set.of("a"), Set.of("a", "b"), Set.of("b"), Set.of());
		assertEquals(expected.size(), inbox.subscriptionChanges.size());
		for (int i = 0; i < expected.size(); i++) {
			assertSame(HdApi.Event.startup, inbox.subscriptionChanges.get(i).event);
			assertEquals(expected.get(i), inbox.subscriptionChanges.get(i).subscribers);
		}
	}

	@Test
	public void eventsFromOtherPluginsArePostedInternally() {
		post(from("a"), "event:startup", Map.of("value", 1));
		post(from("b") + ":*", "event:shutdown");
		assertTrue(inbox.messages.isEmpty());
		assertEquals(2, inbox.events.size());
		assertEquals("a", inbox.events.get(0).senderId);
		assertSame(HdApi.Event.startup, inbox.events.get(0).event);
		assertEquals(1, inbox.events.get(0).data.get("value"));
		assertEquals("b", inbox.events.get(1).senderId);
		assertSame(HdApi.Event.shutdown, inbox.events.get(1).event);

		post(from("a"), "event:nonsense");
		assertEquals("error:protocol", inbox.only().getName());
		assertEquals(2, inbox.events.size());
	}

	@Test
	public void setObjectIdAssignsAndClears() {
		Model a = model();
		Model b = model();
		post(from("a"), "command:setObjectId", Map.of("models", new Model[] { a, b, null }, "objectId", 123));
		assertTrue(inbox.messages.isEmpty());
		assertEquals(123, registry.getObjectId(a));
		assertEquals(123, registry.getObjectId(b));
		assertEquals(-1, registry.getObjectId(model()));

		post(from("a"), "command:setObjectId", Map.of("models", new Model[] { a }, "objectId", -1));
		assertEquals(-1, registry.getObjectId(a));
		assertEquals(123, registry.getObjectId(b));
	}

	@Test
	public void setObjectIdRejectsBadArguments() {
		List<Map<String, Object>> cases = List.of(
			Map.of(),
			Map.of("models", new Model[0]),
			Map.of("objectId", 1),
			Map.of("models", model(), "objectId", 1),
			Map.of("models", new Model[0], "objectId", "1"),
			Map.of("models", new Model[0], "objectId", 1, "uvModel", new Model[0])
		);
		for (var data : cases) {
			inbox.messages.clear();
			post(from("a"), "command:setObjectId:1", data);
			var reply = inbox.only();
			assertEquals(data.toString(), "error:protocol:1", reply.getName());
			assertTrue(((String) reply.getData().get("message")).startsWith("setObjectId: "));
		}
	}

	@Test
	public void sendersCanOnlyClearTheirOwnModels() {
		Model a = model();
		post(from("a"), "command:setObjectId", Map.of("models", new Model[] { a }, "objectId", 1));
		post(from("b"), "command:setObjectId", Map.of("models", new Model[] { a }, "objectId", -1));
		assertEquals(1, registry.getObjectId(a));

		// The last assignment wins, and is then the new owner's to clear
		post(from("b"), "command:setObjectId", Map.of("models", new Model[] { a }, "objectId", 2));
		assertEquals(2, registry.getObjectId(a));
		post(from("a"), "command:setObjectId", Map.of("models", new Model[] { a }, "objectId", -1));
		assertEquals(2, registry.getObjectId(a));
		post(from("b"), "command:setObjectId", Map.of("models", new Model[] { a }, "objectId", -1));
		assertEquals(-1, registry.getObjectId(a));
	}

	@Test
	public void setUnlitMarksAndClears() {
		Model a = model();
		Model b = model();
		post(from("a"), "command:setUnlit", Map.of("models", new Model[] { a, b, null }, "unlit", true));
		assertTrue(inbox.messages.isEmpty());
		assertTrue(registry.isUnlit(a));
		assertTrue(registry.isUnlit(b));
		assertFalse(registry.isUnlit(model()));
		assertEquals(-1, registry.getObjectId(a));
		assertSame(a, registry.getUvModel(a));
		assertNull(registry.getNormals(a));

		post(from("b"), "command:setUnlit", Map.of("models", new Model[] { a }, "unlit", false));
		assertTrue("Only the sender's own can be cleared", registry.isUnlit(a));
		post(from("a"), "command:setUnlit", Map.of("models", new Model[] { a }, "unlit", false));
		assertFalse(registry.isUnlit(a));
		assertTrue(registry.isUnlit(b));
		post(from("a"), "command:reset");
		assertFalse(registry.isUnlit(b));
	}

	@Test
	public void setUnlitAndSetObjectIdReplaceEachOther() {
		Model a = model();
		post(from("a"), "command:setObjectId", Map.of("models", new Model[] { a }, "objectId", 1));
		assertFalse(registry.isUnlit(a));
		post(from("a"), "command:setUnlit", Map.of("models", new Model[] { a }, "unlit", true));
		assertTrue(registry.isUnlit(a));
		assertEquals(-1, registry.getObjectId(a));
		post(from("a"), "command:setObjectId", Map.of("models", new Model[] { a }, "objectId", 2));
		assertFalse(registry.isUnlit(a));
		assertEquals(2, registry.getObjectId(a));
	}

	@Test
	public void setUnlitRejectsBadArguments() {
		List<Map<String, Object>> cases = List.of(
			Map.of(),
			Map.of("models", new Model[0]),
			Map.of("unlit", true),
			Map.of("models", model(), "unlit", true),
			Map.of("models", new Model[0], "unlit", "true")
		);
		for (var data : cases) {
			inbox.messages.clear();
			post(from("a"), "command:setUnlit:1", data);
			var reply = inbox.only();
			assertEquals(data.toString(), "error:protocol:1", reply.getName());
			assertTrue(((String) reply.getData().get("message")).startsWith("setUnlit: "));
		}
	}

	@Test
	public void uvModelIsOnlyUsedWhenItMatches() {
		Model posed = model();
		Model rest = model();
		Model other = model();
		when(posed.getVerticesCount()).thenReturn(3);
		when(posed.getFaceCount()).thenReturn(1);
		when(rest.getVerticesCount()).thenReturn(3);
		when(rest.getFaceCount()).thenReturn(1);
		when(other.getVerticesCount()).thenReturn(4);
		when(other.getFaceCount()).thenReturn(2);
		post(from("a"), "command:setObjectId", Map.of("models", new Model[] { posed, other }, "objectId", 1, "uvModel", rest));
		assertSame(rest, registry.getUvModel(posed));
		assertSame(other, registry.getUvModel(other));
		Model unregistered = model();
		assertSame(unregistered, registry.getUvModel(unregistered));
	}

	@Test
	public void smoothNormalsAreWorkedOutForModelsWithoutNormals() {
		Model model = mock(Model.class);
		when(model.getVerticesCount()).thenReturn(3);
		when(model.getFaceCount()).thenReturn(1);
		when(model.getVerticesX()).thenReturn(new float[] { 0, 0, 128 });
		when(model.getVerticesY()).thenReturn(new float[] { 0, 0, 0 });
		when(model.getVerticesZ()).thenReturn(new float[] { 0, 128, 0 });
		when(model.getFaceIndices1()).thenReturn(new int[] { 0 });
		when(model.getFaceIndices2()).thenReturn(new int[] { 1 });
		when(model.getFaceIndices3()).thenReturn(new int[] { 2 });
		post(from("a"), "command:setObjectId", Map.of("models", new Model[] { model }, "objectId", 1));

		int[][] normals = registry.getNormals(model);
		assertNotNull(normals);
		assertArrayEquals(new int[] { 0, 0, 0 }, normals[0]);
		assertArrayEquals(new int[] { 2048, 2048, 2048 }, normals[1]);
		assertArrayEquals(new int[] { 0, 0, 0 }, normals[2]);

		Model withNormals = model();
		post(from("a"), "command:setObjectId", Map.of("models", new Model[] { withNormals }, "objectId", 1));
		assertNull(registry.getNormals(withNormals));
	}

	@Test
	public void setFogRaisesTheAreasFogAndClears() {
		Color grey = new Color(0x9AA0A8);
		post(from("a"), "command:setFog", Map.of("depth", 30, "color", grey, "groundFog", 0.5));
		assertTrue(inbox.messages.isEmpty());
		Environment fogged = withFog(area(10, .2f));
		assertEquals(30, fogged.fogDepth, 0);
		assertEquals(.5f, fogged.groundFogOpacity, 0);
		assertEquals(1, fogged.pluginFogAmount, 0);
		assertArrayEquals(ColorUtils.rgb(grey), fogged.getPluginFogColor(), 0);

		post(from("a"), "command:setFog", Map.of("depth", -1));
		Environment cleared = withFog(area(10, .2f));
		assertEquals(10, cleared.fogDepth, 0);
		assertEquals(.2f, cleared.groundFogOpacity, 0);
		assertEquals(0, cleared.pluginFogAmount, 0);
	}

	@Test
	public void setFogNeverLowersTheAreasFog() {
		post(from("a"), "command:setFog", Map.of("depth", 20.5f, "groundFog", 0.3));
		Environment fogged = withFog(area(50, .85f));
		assertEquals(50, fogged.fogDepth, 0);
		assertEquals(.85f, fogged.groundFogOpacity, 0);
	}

	@Test
	public void setFogWithoutColorKeepsTheAreasColor() {
		post(from("a"), "command:setFog", Map.of("depth", 30));
		Environment fogged = withFog(area(10, 0));
		assertEquals(30, fogged.fogDepth, 0);
		assertEquals(0, fogged.pluginFogAmount, 0);
	}

	@Test
	public void setFogCanBringItsOwnNightColor() {
		Color day = new Color(0x8A9099);
		Color night = new Color(0x222426);
		post(from("a"), "command:setFog", Map.of("depth", 30, "color", day, "nightColor", night));
		assertTrue(inbox.messages.isEmpty());
		Environment from = area(0, 0);
		Environment to = from.copy();
		fogRegistry.applyTo(from, to, true);
		assertArrayEquals(ColorUtils.rgb(day), to.getPluginFogColor(), 0);
		assertArrayEquals(ColorUtils.rgb(night), to.getPluginFogNightColor(), 0);
		assertEquals(1, to.pluginFogNightAmount, 0);
		// Fading in from none starts from the new color, like by day
		assertArrayEquals(ColorUtils.rgb(night), from.getPluginFogNightColor(), 0);
		assertEquals(1, from.pluginFogNightAmount, 0);

		// Fading out keeps it
		post(from("a"), "command:setFog", Map.of("depth", -1));
		Environment cleared = area(0, 0);
		fogRegistry.applyTo(to.copy(), cleared, true);
		assertEquals(0, cleared.pluginFogAmount, 0);
		assertArrayEquals(ColorUtils.rgb(night), cleared.getPluginFogNightColor(), 0);
		assertEquals(1, cleared.pluginFogNightAmount, 0);
	}

	@Test
	public void fogWithoutANightColorTakesTheAreas() {
		post(from("a"), "command:setFog", Map.of("depth", 30, "color", Color.RED));
		assertEquals(0, withFog(area(0, 0)).pluginFogNightAmount, 0);

		// Both colors come from the same fog
		post(from("b"), "command:setFog", Map.of("depth", 20, "color", Color.BLUE, "nightColor", Color.GREEN));
		assertEquals(0, withFog(area(0, 0)).pluginFogNightAmount, 0);
		post(from("b"), "command:setFog", Map.of("depth", 40, "color", Color.BLUE, "nightColor", Color.GREEN));
		assertEquals(1, withFog(area(0, 0)).pluginFogNightAmount, 0);
		assertArrayEquals(ColorUtils.rgb(Color.GREEN), withFog(area(0, 0)).getPluginFogNightColor(), 0);
	}

	@Test
	public void setFogOnlyCoversTheSkyWhenAsked() {
		post(from("a"), "command:setFog", Map.of("depth", 30, "color", Color.RED));
		assertEquals(0, withFog(area(10, 0)).pluginSkyCover, 0);
		post(from("a"), "command:setFog", Map.of("depth", 30, "color", Color.RED, "skyCover", 0.6));
		assertTrue(inbox.messages.isEmpty());
		assertEquals(.6f, withFog(area(10, 0)).pluginSkyCover, 0);

		// The most cover wins, also from shallower fog
		post(from("b"), "command:setFog", Map.of("depth", 5, "skyCover", 0.9f));
		assertEquals(.9f, withFog(area(10, 0)).pluginSkyCover, 0);
		post(from("b"), "command:reset");
		assertEquals(.6f, withFog(area(10, 0)).pluginSkyCover, 0);

		// The sky is there with fog turned off too
		Environment to = area(10, 0);
		fogRegistry.applyTo(area(10, 0), to, false);
		assertEquals(.6f, to.pluginSkyCover, 0);
		assertEquals(10, to.fogDepth, 0);

		post(from("a"), "command:setFog", Map.of("depth", -1));
		assertEquals(0, withFog(area(10, 0)).pluginSkyCover, 0);
	}

	@Test
	public void skyCoverFadesWithTheRest() {
		post(from("a"), "command:setFog", Map.of("depth", 30, "skyCover", 0.8));
		Environment from = area(0, 0);
		Environment to = withFog(area(0, 0));
		assertEquals(.4f, area(0, 0).interpolate(from, to, .5f).pluginSkyCover, 1e-6f);
	}

	@Test
	public void setFogRejectsImpossibleSkyCover() {
		for (Object cover : new Object[] { -0.1, 1.1, Float.NaN, "1" }) {
			inbox.messages.clear();
			post(from("a"), "command:setFog:1", Map.of("depth", 30, "skyCover", cover));
			assertEquals("error:protocol:1", inbox.only().getName());
		}
		assertEquals(0, withFog(area(0, 0)).pluginSkyCover, 0);
	}

	@Test
	public void pluginFogIsLeftOutWhenNotEnabled() {
		post(from("a"), "command:setFog", Map.of("depth", 30, "color", Color.RED, "groundFog", 1));
		Environment area = area(10, .2f);
		Environment to = area.copy();
		fogRegistry.applyTo(area.copy(), to, false);
		assertEquals(10, to.fogDepth, 0);
		assertEquals(.2f, to.groundFogOpacity, 0);
		assertEquals(0, to.pluginFogAmount, 0);
	}

	@Test
	public void deepestFogWinsAndSendersOnlyClearTheirOwn() {
		post(from("a"), "command:setFog", Map.of("depth", 20, "color", Color.RED, "groundFog", 0.7));
		post(from("b"), "command:setFog", Map.of("depth", 40));
		post(from("c"), "command:setFog", Map.of("depth", 10, "color", Color.BLUE));
		Environment fogged = withFog(area(0, 0));
		assertEquals(40, fogged.fogDepth, 0);
		assertEquals(.7f, fogged.groundFogOpacity, 0);
		// The deepest fog with a color sets the color
		assertArrayEquals(ColorUtils.rgb(Color.RED), fogged.getPluginFogColor(), 0);

		post(from("c"), "command:setFog", Map.of("depth", 30, "color", Color.BLUE));
		assertArrayEquals(ColorUtils.rgb(Color.BLUE), withFog(area(0, 0)).getPluginFogColor(), 0);

		post(from("a"), "command:setFog", Map.of("depth", -1));
		post(from("b"), "command:reset");
		fogged = withFog(area(0, 0));
		assertEquals(30, fogged.fogDepth, 0);
		assertEquals(0, fogged.groundFogOpacity, 0);
	}

	@Test
	public void equallyDeepFogTakesTheColorOfTheSenderWhichSortsFirst() {
		post(from("z"), "command:setFog", Map.of("depth", 20, "color", Color.BLUE));
		post(from("a"), "command:setFog", Map.of("depth", 20, "color", Color.RED));
		assertArrayEquals(ColorUtils.rgb(Color.RED), withFog(area(0, 0)).getPluginFogColor(), 0);
	}

	@Test
	public void fogColorFadesInFromItselfAndOutKeepingIt() {
		post(from("a"), "command:setFog", Map.of("depth", 30, "color", Color.RED));
		// Fading in from no plugin fog starts from the new color, so it doesn't pass through black
		Environment from = area(0, 0);
		Environment to = from.copy();
		fogRegistry.applyTo(from, to, true);
		assertArrayEquals(ColorUtils.rgb(Color.RED), from.getPluginFogColor(), 0);
		assertEquals(0, from.pluginFogAmount, 0);

		// Fading out keeps the color, so only the amount changes
		post(from("a"), "command:setFog", Map.of("depth", -1));
		Environment fadeFrom = to.copy();
		Environment fadeTo = area(0, 0);
		fogRegistry.applyTo(fadeFrom, fadeTo, true);
		assertEquals(0, fadeTo.pluginFogAmount, 0);
		assertArrayEquals(ColorUtils.rgb(Color.RED), fadeTo.getPluginFogColor(), 0);
	}

	@Test
	public void fogChangesAreCounted() {
		int changes = fogRegistry.getChanges();
		post(from("a"), "command:setFog", Map.of("depth", 30));
		assertEquals(changes + 1, fogRegistry.getChanges());
		post(from("b"), "command:setFog", Map.of("depth", -1));
		post(from("b"), "command:reset");
		assertEquals("Clearing fog which isn't there changes nothing", changes + 1, fogRegistry.getChanges());
		post(from("a"), "command:reset");
		assertEquals(changes + 2, fogRegistry.getChanges());
	}

	@Test
	public void fogChangesAskForTheirFadeLength() {
		post(from("a"), "command:setFog", Map.of("depth", 30));
		assertEquals("Without a fade, the usual length", -1, fogRegistry.getFade(), 0);
		post(from("a"), "command:setFog", Map.of("depth", 30, "fade", 10));
		assertEquals(10, fogRegistry.getFade(), 0);
		post(from("a"), "command:setFog", Map.of("depth", -1, "fade", 2.5));
		assertEquals(2.5f, fogRegistry.getFade(), 0);
		post(from("a"), "command:setFog", Map.of("depth", 30, "fade", 0));
		assertEquals(0, fogRegistry.getFade(), 0);
		post(from("a"), "command:reset");
		assertEquals(-1, fogRegistry.getFade(), 0);

		// Clearing fog which isn't there changes nothing, so asks for no fade either
		post(from("b"), "command:setFog", Map.of("depth", 30, "fade", 10));
		post(from("a"), "command:setFog", Map.of("depth", -1, "fade", 5));
		assertEquals(10, fogRegistry.getFade(), 0);
		// A rejected change asks for nothing
		post(from("b"), "command:setFog", Map.of("depth", -2, "fade", 5));
		assertEquals(10, fogRegistry.getFade(), 0);
	}

	@Test
	public void setLightDimsAndClears() {
		post(from("a"), "command:setLight", Map.of("directional", 0.4, "ambient", 0.7f, "fade", 10));
		assertTrue(inbox.messages.isEmpty());
		Environment dimmed = withFog(area(0, 0));
		assertEquals(.4f, dimmed.pluginDirectionalScale, 1e-6f);
		assertEquals(.7f, dimmed.pluginAmbientScale, 1e-6f);
		assertEquals(10, fogRegistry.getFade(), 0);

		post(from("a"), "command:setLight", Map.of("ambient", 0.5));
		dimmed = withFog(area(0, 0));
		assertEquals("Left out means unchanged", 1, dimmed.pluginDirectionalScale, 0);
		assertEquals(.5f, dimmed.pluginAmbientScale, 0);

		post(from("a"), "command:setLight", Map.of("fade", 5));
		Environment cleared = withFog(area(0, 0));
		assertEquals(1, cleared.pluginDirectionalScale, 0);
		assertEquals(1, cleared.pluginAmbientScale, 0);
		assertEquals(5, fogRegistry.getFade(), 0);
	}

	@Test
	public void darkestLightWinsAndAppliesWithoutFog() {
		post(from("a"), "command:setLight", Map.of("directional", 0.3, "ambient", 0.9));
		post(from("b"), "command:setLight", Map.of("directional", 0.6, "ambient", 0.5));
		post(from("c"), "command:setLight", Map.of("directional", 0.95, "ambient", 0.8));
		post(from("d"), "command:setLight", Map.of("directional", 0.9, "ambient", 0.95));
		Environment area = area(10, 0);
		Environment to = area.copy();
		fogRegistry.applyTo(area.copy(), to, false);
		assertEquals(.3f, to.pluginDirectionalScale, 1e-6f);
		assertEquals(.5f, to.pluginAmbientScale, 1e-6f);
		assertEquals(10, to.fogDepth, 0);

		post(from("a"), "command:reset");
		Environment dimmed = withFog(area(0, 0));
		assertEquals(.6f, dimmed.pluginDirectionalScale, 1e-6f);
		assertEquals(.5f, dimmed.pluginAmbientScale, 1e-6f);
	}

	@Test
	public void dimmingFadesWithTheEnvironment() {
		post(from("a"), "command:setLight", Map.of("directional", 0.2, "ambient", 0.6));
		Environment from = area(0, 0);
		Environment to = from.copy();
		fogRegistry.applyTo(from, to, true);
		Environment halfway = from.copy().interpolate(from, to, .5f);
		assertEquals(.6f, halfway.pluginDirectionalScale, 1e-6f);
		assertEquals(.8f, halfway.pluginAmbientScale, 1e-6f);
	}

	@Test
	public void setLightRejectsBadArguments() {
		List<Map<String, Object>> cases = List.of(
			Map.of("directional", -0.1),
			Map.of("directional", 1.1),
			Map.of("ambient", Float.NaN),
			Map.of("ambient", "0.5"),
			Map.of("directional", 0.5, "fade", 61),
			Map.of("directional", 1, "ambient", 1, "fade", -2)
		);
		for (var data : cases) {
			inbox.messages.clear();
			post(from("a"), "command:setLight:1", data);
			var reply = inbox.only();
			assertEquals(data.toString(), "error:protocol:1", reply.getName());
			assertTrue(((String) reply.getData().get("message")).startsWith("setLight: "));
		}
		assertEquals(1, withFog(area(0, 0)).pluginAmbientScale, 0);
	}

	@Test
	public void onlyColoredFogAddsHaze() {
		Environment area = area(6.5f, 0);
		assertEquals(0, PluginAtmosphereRegistry.getHaze(withFog(area)), 0);
		post(from("a"), "command:setFog", Map.of("depth", 30));
		assertEquals("No color to show", 0, PluginAtmosphereRegistry.getHaze(withFog(area)), 0);
		post(from("a"), "command:setFog", Map.of("depth", 30, "color", Color.GRAY));
		assertEquals(.95f, PluginAtmosphereRegistry.getHaze(withFog(area)), .001f);
		// Never entirely opaque, since that would take an infinite density
		post(from("a"), "command:setFog", Map.of("depth", 1000, "color", Color.GRAY));
		float density = PluginAtmosphereRegistry.addHaze(new float[3], 0, new float[3], PluginAtmosphereRegistry.getHaze(withFog(area)));
		assertTrue("Density " + density, density < 10);
	}

	@Test
	public void hazeTintsTheHorizonEvenlyAsItFades() {
		float[] black = { 0, 0, 0 };
		float[] white = { 1, 1, 1 };
		for (float ownDensity : new float[] { 0, .065f, 3 }) {
			for (float haze = 0; haze < .96f; haze += .05f) {
				float[] fog = black.clone();
				float density = PluginAtmosphereRegistry.addHaze(fog, ownDensity, white, haze);
				assertTrue("Never thins the sky's own haze", density >= ownDensity);
				// What's seen at the horizon, where the shader hides 1 - exp(-density) of the sky
				float seen = fog[0] * (1 - (float) Math.exp(-density));
				assertEquals("Haze " + haze + " over " + ownDensity, haze, seen, .01f);
			}
		}
	}

	@Test
	public void setFogRejectsBadArguments() {
		List<Map<String, Object>> cases = List.of(
			Map.of(),
			Map.of("depth", "30"),
			Map.of("depth", -2),
			Map.of("depth", Float.NaN),
			Map.of("depth", Double.POSITIVE_INFINITY),
			Map.of("depth", 30, "groundFog", 1.5),
			Map.of("depth", 30, "groundFog", -0.1),
			Map.of("depth", 30, "groundFog", "0.5"),
			Map.of("depth", 30, "color", "grey"),
			Map.of("depth", 30, "fade", -0.5),
			Map.of("depth", 30, "fade", 61),
			Map.of("depth", 30, "fade", Float.NaN),
			Map.of("depth", 30, "fade", "10"),
			Map.of("depth", -1, "fade", 61),
			Map.of("depth", 30, "color", 0x9AA0A8)
		);
		for (var data : cases) {
			inbox.messages.clear();
			post(from("a"), "command:setFog:1", data);
			var reply = inbox.only();
			assertEquals(data.toString(), "error:protocol:1", reply.getName());
			assertTrue(((String) reply.getData().get("message")).startsWith("setFog: "));
		}
		assertEquals(0, withFog(area(0, 0)).fogDepth, 0);
	}

	@Test
	public void resetClearsOnlyTheSendersState() {
		Model a = model();
		Model b = model();
		post(from("a"), "subscribe:startup");
		post(from("b"), "subscribe:shutdown");
		post(from("a"), "command:setObjectId", Map.of("models", new Model[] { a }, "objectId", 1));
		post(from("b"), "command:setObjectId", Map.of("models", new Model[] { b }, "objectId", 2));
		post(from("a"), "command:setFog", Map.of("depth", 40));
		post(from("b"), "command:setFog", Map.of("depth", 20));
		post(from("a"), "command:setLight", Map.of("ambient", 0.2));
		post(from("b"), "command:setLight", Map.of("ambient", 0.6));

		post(from("a"), "command:reset");
		assertTrue(inbox.messages.isEmpty());
		assertFalse(api.hasSubscriberFor(HdApi.Event.startup));
		assertTrue(api.hasSubscriberFor(HdApi.Event.shutdown));
		assertEquals(-1, registry.getObjectId(a));
		assertEquals(2, registry.getObjectId(b));
		assertEquals(20, withFog(area(0, 0)).fogDepth, 0);
		assertEquals(.6f, withFog(area(0, 0)).pluginAmbientScale, 1e-6f);
	}

	@Test
	public void modelsAPluginNeverClearsCanStillBeCollected() throws InterruptedException {
		var forgotten = new WeakReference<>(registerUnreferencedModel());
		for (int i = 0; i < 50 && forgotten.get() != null; i++) {
			System.gc();
			Thread.sleep(10);
		}
		assertNull("The registry kept a model alive which its plugin forgot to clear", forgotten.get());
	}

	private Model registerUnreferencedModel() {
		// Mockito keeps the last mock it was called on, so these are plain proxies
		Model model = plainModel();
		Model rest = plainModel();
		post(from("a"), "command:setObjectId", Map.of("models", new Model[] { model }, "objectId", 1, "uvModel", rest));
		assertEquals(1, registry.getObjectId(model));
		return model;
	}

	/**
	 * A model whose methods return zero, false or null, made without Mockito.
	 */
	static Model plainModel() {
		return (Model) Proxy.newProxyInstance(Model.class.getClassLoader(), new Class<?>[] { Model.class }, (proxy, method, args) -> {
			switch (method.getName()) {
				case "equals":
					return proxy == args[0];
				case "hashCode":
					return System.identityHashCode(proxy);
				case "toString":
					return "Model@" + Integer.toHexString(System.identityHashCode(proxy));
			}
			Class<?> type = method.getReturnType();
			if (type == boolean.class)
				return false;
			if (type.isPrimitive() && type != void.class)
				return Array.get(Array.newInstance(type, 1), 0);
			return null;
		});
	}

	@Test
	public void stateLeftByAMessageHandledDuringShutdownIsClearedOnStart() {
		Model a = model();
		api.shutDown();
		// As if another thread was still handling these when 117 HD shut down
		api.onPluginMessage(new PluginMessage(from("a"), "subscribe:startup", Map.of()));
		api.onPluginMessage(new PluginMessage(from("a"), "command:setObjectId", Map.of("models", new Model[] { a }, "objectId", 1)));
		api.onPluginMessage(new PluginMessage(from("a"), "command:setFog", Map.of("depth", 40, "fade", 10)));
		api.onPluginMessage(new PluginMessage(from("a"), "command:setLight", Map.of("ambient", 0.5)));
		assertTrue(api.hasSubscriberFor(HdApi.Event.startup));

		api.startUp();
		assertFalse(api.hasSubscriberFor(HdApi.Event.startup));
		assertEquals(-1, registry.getObjectId(a));
		assertEquals(0, withFog(area(0, 0)).fogDepth, 0);
		assertEquals(1, withFog(area(0, 0)).pluginAmbientScale, 0);
		assertEquals(-1, fogRegistry.getFade(), 0);
	}

	@Test
	public void shutDownClearsEverythingAndStopsListening() {
		Model a = model();
		post(from("a"), "subscribe:startup");
		post(from("a"), "command:setObjectId", Map.of("models", new Model[] { a }, "objectId", 1));
		post(from("a"), "command:setFog", Map.of("depth", 40));

		api.shutDown();
		assertFalse(api.hasSubscriberFor(HdApi.Event.startup));
		assertEquals(-1, registry.getObjectId(a));
		assertEquals(0, withFog(area(0, 0)).fogDepth, 0);

		inbox.messages.clear();
		post(from("a"), "command:ping:1");
		assertTrue(inbox.messages.isEmpty());
		api.startUp();
	}

	@Test
	public void setResourcePacksAppliesOverlaysAndTzhaar() throws Exception {
		Path pack = overlayDir("hd-pack");

		post(from("resource-packs"), "command:setResourcePacks", Map.of(
			"overlay", pack.toAbsolutePath().toString(),
			"tzhaarReskin", true
		));
		assertTrue(inbox.messages.isEmpty());
		assertTrue(packRegistry.isTzhaarReskin());
		assertTrue(packRegistry.hasOverlay());
	}

	@Test
	public void setResourcePacksRejectsBadArguments() {
		post(from("a"), "command:setResourcePacks:1", Map.of("tzhaarReskin", "yes"));
		assertEquals("error:protocol:1", inbox.only().getName());
		assertTrue(((String) inbox.only().getData().get("message")).startsWith("setResourcePacks: "));

		inbox.messages.clear();
		post(from("a"), "command:setResourcePacks:2", Map.of("disabledMaterials", "GRASS"));
		assertEquals("error:protocol:2", inbox.only().getName());
	}

	@Test
	public void resetClearsOnlyTheSendersResourcePacks() throws Exception {
		Path pack = overlayDir("hd-pack");

		post(from("a"), "command:setResourcePacks", Map.of(
			"overlay", pack.toAbsolutePath().toString(),
			"tzhaarReskin", true
		));
		post(from("b"), "command:reset");
		assertTrue(packRegistry.isTzhaarReskin());
		assertTrue(packRegistry.hasOverlay());

		post(from("a"), "command:reset");
		assertFalse(packRegistry.isTzhaarReskin());
		assertFalse(packRegistry.hasOverlay());
	}

	@Test
	public void resetWithoutPacksDoesNotReloadPacks() throws Exception {
		AtomicInteger changes = watchPackChanges();
		post(from("weather"), "command:reset");
		Thread.sleep(150);
		assertEquals(0, changes.get());

		Path pack = overlayDir("hd-pack");
		post(from("a"), "command:setResourcePacks", Map.of("overlay", pack.toAbsolutePath().toString()));
		waitForPackChanges(changes, 1);
		post(from("weather"), "command:reset");
		Thread.sleep(150);
		assertEquals(1, changes.get());
		assertTrue(packRegistry.hasOverlay());
	}

	@Test
	public void setResourcePacksKeepsEachSendersOverlay() throws Exception {
		Path first = overlayDir("hd-pack-a");
		Path second = overlayDir("hd-pack-b");
		Files.createDirectories(first.resolve("materials"));
		Files.createDirectories(second.resolve("materials"));
		Files.write(first.resolve("materials").resolve("grass_1.png"), new byte[] { 1 });
		Files.write(second.resolve("materials").resolve("dirt_1.png"), new byte[] { 2 });

		post(from("a"), "command:setResourcePacks", Map.of("overlay", first.toAbsolutePath().toString()));
		post(from("b"), "command:setResourcePacks", Map.of("overlay", second.toAbsolutePath().toString()));
		assertNotNull(packRegistry.texture("grass_1", "png"));
		assertNotNull(packRegistry.texture("dirt_1", "png"));

		post(from("b"), "command:reset");
		assertNotNull(packRegistry.texture("grass_1", "png"));
		assertNull(packRegistry.texture("dirt_1", "png"));
		assertTrue(packRegistry.hasOverlay("a"));
		assertFalse(packRegistry.hasOverlay("b"));
	}

	@Test
	public void setResourcePacksReloadsWhenTheSameOverlayIsSentAgain() throws Exception {
		AtomicInteger changes = watchPackChanges();
		Path pack = overlayDir("hd-pack");
		Files.write(pack.resolve("lights.json"), "[]".getBytes());

		post(from("a"), "command:setResourcePacks", Map.of("overlay", pack.toAbsolutePath().toString()));
		waitForPackChanges(changes, 1);

		post(from("a"), "command:setResourcePacks", Map.of("overlay", pack.toAbsolutePath().toString()));
		Thread.sleep(150);
		assertEquals(1, changes.get());

		Files.write(pack.resolve("lights.json"), "[{\"description\":\"test\"}]".getBytes());
		post(from("a"), "command:setResourcePacks", Map.of("overlay", pack.toAbsolutePath().toString()));
		waitForPackChanges(changes, 2);
		assertTrue(packRegistry.changed("lights.json"));
		assertFalse(packRegistry.changed("tile_overrides.json"));
	}

	@Test
	public void resolveJsonFallsBackWhenOverlayJsonHasAMissingComma() throws Exception {
		Path overlay = overlayDir("hd-pack");
		Path classic = Files.createTempFile("classic-environments", ".json");
		classic.toFile().deleteOnExit();
		Files.write(
			overlay.resolve("environments.json"),
			("[\n  { \"area\": \"VARROCK\" \"fogDepth\": 20 },\n  { \"area\": \"FALADOR\", \"fogDepth\": 30 }\n]").getBytes()
		);
		Files.write(classic, "[{\"area\":\"OVERWORLD\"}]".getBytes());

		post(from("a"), "command:setResourcePacks", Map.of("overlay", overlay.toAbsolutePath().toString()));
		ResourcePath classicPath = ResourcePath.path(classic.toFile());
		assertEquals(classicPath, packRegistry.resolveJson("environments.json", classicPath));
	}

	@Test
	public void setResourcePacksRejectsOverlayOutsideRuneliteDir() throws Exception {
		Path pack = Files.createTempDirectory("hd-pack-outside");
		pack.toFile().deleteOnExit();

		post(from("a"), "command:setResourcePacks:1", Map.of("overlay", pack.toAbsolutePath().toString()));
		assertEquals("error:protocol:1", inbox.only().getName());
		assertFalse(packRegistry.hasOverlay());
	}

	private static Path overlayDir(String prefix) throws Exception {
		Path root = RuneLite.RUNELITE_DIR.toPath().resolve("hdresourcepacks-test");
		Files.createDirectories(root);
		Path dir = Files.createTempDirectory(root, prefix);
		dir.toFile().deleteOnExit();
		return dir;
	}

	private AtomicInteger watchPackChanges() {
		AtomicInteger changes = new AtomicInteger();
		eventBus.register(new Object() {
			@Subscribe
			public void onPluginResourcePacksChanged(PluginResourcePackRegistry.PluginResourcePacksChanged event) {
				changes.incrementAndGet();
			}
		});
		return changes;
	}

	private static void waitForPackChanges(AtomicInteger changes, int expected) throws InterruptedException {
		long deadline = System.currentTimeMillis() + 2000;
		while (changes.get() < expected && System.currentTimeMillis() < deadline)
			Thread.sleep(20);
		assertEquals(expected, changes.get());
	}
}
