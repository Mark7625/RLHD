package rs117.hd.api;

import com.google.inject.Guice;
import java.awt.Color;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import net.runelite.api.Model;
import net.runelite.client.eventbus.EventBus;
import net.runelite.client.events.PluginMessage;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import rs117.hd.model.PluginModelRegistry;
import rs117.hd.scene.PluginAtmosphereRegistry;
import rs117.hd.scene.environments.Environment;
import rs117.hd.utils.ColorUtils;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static rs117.hd.api.HdApiTest.plainModel;

/**
 * The API used from many threads at once, as other plugins may post from their own threads, and render threads read
 * the model registry while the client thread changes it.
 */
public class HdApiThreadingTest {
	private static final int THREADS = 8;

	private final List<Throwable> busErrors = new CopyOnWriteArrayList<>();
	private EventBus eventBus;
	private HdApiTest.TestHdApi api;
	private PluginModelRegistry registry;
	private PluginAtmosphereRegistry fogRegistry;
	private HdApiTest.Inbox inbox;
	private ExecutorService executor;

	@Before
	public void setUp() {
		eventBus = new EventBus(busErrors::add);
		var injector = Guice.createInjector(binder -> binder.bind(EventBus.class).toInstance(eventBus));
		api = injector.getInstance(HdApiTest.TestHdApi.class);
		registry = injector.getInstance(PluginModelRegistry.class);
		fogRegistry = injector.getInstance(PluginAtmosphereRegistry.class);
		inbox = new HdApiTest.Inbox();
		eventBus.register(inbox);
		api.startUp();
		inbox.messages.clear();
		executor = Executors.newFixedThreadPool(THREADS);
	}

	@After
	public void tearDown() throws InterruptedException {
		executor.shutdownNow();
		assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
		api.shutDown();
		assertTrue("The EventBus swallowed exceptions: " + busErrors, busErrors.isEmpty());
	}

	private interface Task {
		void run(int thread) throws Exception;
	}

	/**
	 * Runs the task on every thread, all starting together, and rethrows the first failure.
	 */
	private void runConcurrently(Task task) throws Exception {
		var start = new CyclicBarrier(THREADS);
		List<Future<?>> futures = new ArrayList<>();
		for (int t = 0; t < THREADS; t++) {
			int thread = t;
			futures.add(executor.submit(() -> {
				start.await();
				task.run(thread);
				return null;
			}));
		}
		for (var future : futures)
			future.get(30, TimeUnit.SECONDS);
	}

	private void post(String sender, String name, Map<String, Object> data) {
		eventBus.post(new PluginMessage(HdApi.NAMESPACE + ":" + sender, name, data));
	}

	private static String to(String target) {
		return HdApi.NAMESPACE + ":" + HdApi.SELF + ":" + target;
	}

	/**
	 * The environment a transition into an area without fog heads for, with plugin fog added.
	 */
	private Environment withFog() {
		Environment area = Environment.DEFAULT.copy();
		area.fogDepth = 0;
		area.groundFogOpacity = 0;
		Environment to = area.copy();
		fogRegistry.applyTo(area.copy(), to, true);
		return to;
	}

	@Test
	public void concurrentCommandsAreEachAnsweredOnceToTheirSender() throws Exception {
		int perThread = 300;
		runConcurrently(thread -> {
			for (int i = 0; i < perThread; i++)
				post("p" + thread, "command:ping:" + i, Map.of());
		});

		assertEquals(THREADS * perThread, inbox.messages.size());
		Set<String> answered = new HashSet<>();
		for (var message : inbox.messages) {
			assertTrue(message.getName().startsWith("result:ping:"));
			assertTrue("Answered twice: " + message, answered.add(message.getNamespace() + " " + message.getName()));
		}
		for (int t = 0; t < THREADS; t++) {
			for (int i = 0; i < perThread; i++)
				assertTrue(answered.contains(to("p" + t) + " result:ping:" + i));
		}
	}

	@Test
	public void concurrentSubscriptionChangesAreSeenInTheOrderTheyHappened() throws Exception {
		int perThread = 500;
		Map<String, Boolean> finalState = new ConcurrentHashMap<>();
		runConcurrently(thread -> {
			var random = new Random(thread);
			String sender = "p" + thread;
			boolean subscribed = false;
			for (int i = 0; i < perThread; i++) {
				subscribed = random.nextBoolean();
				post(sender, (subscribed ? "subscribe" : "unsubscribe") + ":startup", Map.of());
			}
			finalState.put(sender, subscribed);
		});

		// Replaying the notices in order must change one subscriber at a time and end at the final state
		Set<String> replayed = new HashSet<>();
		for (var change : inbox.subscriptionChanges) {
			assertSame(HdApi.Event.startup, change.event);
			Set<String> difference = new HashSet<>(change.subscribers);
			difference.addAll(replayed);
			Set<String> common = new HashSet<>(change.subscribers);
			common.retainAll(replayed);
			difference.removeAll(common);
			assertEquals("Notices out of order: " + replayed + " then " + change.subscribers, 1, difference.size());
			replayed = change.subscribers;
		}
		Set<String> expected = new HashSet<>();
		finalState.forEach((sender, subscribed) -> {
			if (subscribed)
				expected.add(sender);
		});
		assertEquals(expected, replayed);
		assertEquals(!expected.isEmpty(), api.hasSubscriberFor(HdApi.Event.startup));
	}

	@Test
	public void subscriptionNoticesMayCallBackIntoTheApi() throws Exception {
		List<Boolean> seen = new CopyOnWriteArrayList<>();
		var subscriber = eventBus.register(
			HdApi.HdSubscriptionChanged.class,
			change -> {
				seen.add(api.hasSubscriberFor(change.event));
				api.sendEvent(change.event, Map.of());
			},
			0
		);
		runConcurrently(thread -> {
			for (int i = 0; i < 100; i++) {
				post("p" + thread, "subscribe:shutdown", Map.of());
				post("p" + thread, "unsubscribe:shutdown", Map.of());
			}
		});
		eventBus.unregister(subscriber);
		assertEquals(THREADS * 200, seen.size());
		assertFalse(api.hasSubscriberFor(HdApi.Event.shutdown));
	}

	@Test
	public void asynchronousResultsCompletedOnManyThreadsAreEachSentOnce() throws Exception {
		int count = 2000;
		for (int i = 0; i < count; i++)
			post("p" + i % 5, "command:ping:" + i, Map.of("later", true));
		assertTrue(inbox.messages.isEmpty());
		assertEquals(count, api.pending.size());

		// Every thread races to complete every result, in its own order, some with failures
		runConcurrently(thread -> {
			List<Integer> order = new ArrayList<>();
			for (int i = 0; i < count; i++)
				order.add(i);
			Collections.shuffle(order, new Random(thread));
			for (int i : order) {
				var future = api.pending.get(i);
				if (i % 10 == 0) {
					future.completeExceptionally(new IllegalStateException("failed " + i));
				} else {
					future.complete(Map.of("value", i));
				}
			}
		});

		assertEquals(count, inbox.messages.size());
		Map<String, PluginMessage> byId = new HashMap<>();
		for (var message : inbox.messages) {
			String id = message.getName().substring(message.getName().lastIndexOf(':') + 1);
			assertEquals("Answered twice: " + id, null, byId.put(id, message));
		}
		for (int i = 0; i < count; i++) {
			var message = byId.get(String.valueOf(i));
			assertEquals(to("p" + i % 5), message.getNamespace());
			if (i % 10 == 0) {
				assertEquals("error:exception:" + i, message.getName());
			} else {
				assertEquals("result:ping:" + i, message.getName());
				assertEquals(i, message.getData().get("value"));
			}
		}
	}

	@Test
	public void asynchronousResultsCanCompleteWhileCommandsArrive() throws Exception {
		int perThread = 300;
		runConcurrently(thread -> {
			for (int i = 0; i < perThread; i++) {
				if (thread % 2 == 0) {
					post("p" + thread, "command:ping:" + i, Map.of("later", true));
				} else {
					// Complete whatever has been posted so far
					for (var future : api.pending)
						future.complete(Map.of());
				}
			}
		});
		for (var future : api.pending)
			future.complete(Map.of());

		int posted = (THREADS + 1) / 2 * perThread;
		assertEquals(posted, api.pending.size());
		assertEquals(posted, inbox.messages.size());
		Set<String> answered = new HashSet<>();
		for (var message : inbox.messages)
			assertTrue("Answered twice: " + message, answered.add(message.getNamespace() + " " + message.getName()));
	}

	@Test
	public void renderThreadsReadWhileTheRegistryChanges() throws Exception {
		Model[][] models = new Model[THREADS / 2][];
		for (int t = 0; t < models.length; t++) {
			models[t] = new Model[50];
			for (int i = 0; i < models[t].length; i++)
				models[t][i] = plainModel();
		}

		var writers = new AtomicInteger(models.length);
		runConcurrently(thread -> {
			if (thread < models.length) {
				// Writers: each sender assigns and clears its own models, and ends with them assigned
				for (int i = 0; i < 300; i++) {
					post("p" + thread, "command:setObjectId", Map.of("models", models[thread], "objectId", i % 2 == 0 ? thread : -1));
					post("p" + thread, "command:setUnlit", Map.of("models", models[thread], "unlit", i % 3 == 0));
				}
				post("p" + thread, "command:setObjectId", Map.of("models", models[thread], "objectId", thread));
				writers.decrementAndGet();
			} else {
				// Readers, like the renderers: every answer must be either unassigned or the owner's ID
				do {
					for (int t = 0; t < models.length; t++) {
						for (Model model : models[t]) {
							int id = registry.getObjectId(model);
							assertTrue("Read " + id + " for a model only ever assigned " + t, id == -1 || id == t);
							registry.isUnlit(model);
							registry.getUvModel(model);
							registry.getNormals(model);
						}
					}
				} while (writers.get() > 0);
			}
		});

		for (int t = 0; t < models.length; t++) {
			for (Model model : models[t])
				assertEquals(t, registry.getObjectId(model));
		}
		assertTrue(inbox.messages.isEmpty());
	}

	@Test
	public void theClientThreadReadsFogWhileSendersChangeIt() throws Exception {
		int writerCount = THREADS / 2;
		int changesBefore = fogRegistry.getChanges();
		var writers = new AtomicInteger(writerCount);
		runConcurrently(thread -> {
			if (thread < writerCount) {
				// Writers: each sender sets and clears its own fog, and ends with it set
				String sender = "p" + thread;
				for (int i = 0; i < 300; i++)
					post(sender, "command:setFog", Map.of("depth", i % 2 == 0 ? thread + 1 : -1, "color", new Color(thread)));
				post(sender, "command:setFog", Map.of("depth", thread + 1, "color", new Color(thread), "groundFog", thread / 10.0));
				writers.decrementAndGet();
			} else {
				// Readers, like the client thread: only depths some sender set, and a color only with its sender's fog
				do {
					Environment fogged = withFog();
					assertTrue("Read depth " + fogged.fogDepth, fogged.fogDepth >= 0 && fogged.fogDepth <= writerCount);
					assertTrue(fogged.pluginFogAmount == 0 || fogged.pluginFogAmount == 1);
					if (fogged.pluginFogAmount == 1) {
						int depth = (int) fogged.fogDepth;
						assertTrue("Read depth " + fogged.fogDepth, depth >= 1 && depth == fogged.fogDepth);
					}
				} while (writers.get() > 0);
			}
		});

		// Every change was counted, so none can be missed by the environment
		assertEquals(changesBefore + writerCount * 301, fogRegistry.getChanges());
		Environment fogged = withFog();
		assertEquals(writerCount, fogged.fogDepth, 0);
		assertEquals((writerCount - 1) / 10f, fogged.groundFogOpacity, 1e-6f);
		assertArrayEquals(ColorUtils.rgb(new Color(writerCount - 1)), fogged.getPluginFogColor(), 0);
		assertTrue(inbox.messages.isEmpty());
	}

	@Test
	public void resetOnlyAffectsItsSenderWhileOthersAreBusy() throws Exception {
		Model[] kept = new Model[100];
		for (int i = 0; i < kept.length; i++)
			kept[i] = plainModel();
		post("keeper", "command:setObjectId", Map.of("models", kept, "objectId", 7));
		post("keeper", "command:setFog", Map.of("depth", 7));

		runConcurrently(thread -> {
			String sender = "p" + thread;
			for (int i = 0; i < 200; i++) {
				Model own = plainModel();
				post(sender, "command:setObjectId", Map.of("models", new Model[] { own }, "objectId", thread));
				post(sender, "subscribe:startup", Map.of());
				post(sender, "command:setFog", Map.of("depth", 100 + thread));
				post(sender, "command:setLight", Map.of("ambient", 0));
				post(sender, "command:reset", Map.of());
				assertEquals(-1, registry.getObjectId(own));
			}
		});

		for (Model model : kept)
			assertEquals(7, registry.getObjectId(model));
		assertEquals(7, withFog().fogDepth, 0);
		assertEquals(1, withFog().pluginAmbientScale, 0);
		assertFalse(api.hasSubscriberFor(HdApi.Event.startup));
		assertTrue(inbox.messages.isEmpty());
	}

	@Test
	public void restartingWhileMessagesArriveCausesNoErrors() throws Exception {
		var sending = new AtomicBoolean(true);
		runConcurrently(thread -> {
			if (thread == 0) {
				for (int i = 0; i < 50; i++) {
					api.shutDown();
					api.startUp();
				}
				sending.set(false);
				return;
			}
			String sender = "p" + thread;
			int i = 0;
			while (sending.get()) {
				post(sender, "subscribe:startup", Map.of());
				post(sender, "command:setObjectId", Map.of("models", new Model[] { plainModel() }, "objectId", 1));
				post(sender, "command:setFog", Map.of("depth", 30));
				post(sender, "command:setLight", Map.of("directional", 0.5));
				post(sender, "command:ping:" + i++, Map.of());
				post(sender, "command:reset", Map.of());
			}
		});

		// Whatever was left over is gone after the next restart, and the API still answers
		api.shutDown();
		api.startUp();
		assertFalse(api.hasSubscriberFor(HdApi.Event.startup));
		assertEquals(0, withFog().fogDepth, 0);
		inbox.messages.clear();
		post("p0", "command:ping:done", Map.of());
		assertEquals("result:ping:done", inbox.only().getName());
	}
}
