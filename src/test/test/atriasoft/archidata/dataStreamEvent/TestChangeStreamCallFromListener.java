package test.atriasoft.archidata.dataStreamEvent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.atriasoft.archidata.dataStreamEvent.ChangeEvent;
import org.atriasoft.archidata.dataStreamEvent.ChangeNotificationListener;
import org.atriasoft.archidata.dataStreamEvent.ChangeNotificationManager;
import org.atriasoft.archidata.dataStreamEvent.WorkerStatus;
import org.atriasoft.archidata.db.DbConfig;
import org.bson.BsonObjectId;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Timeout;

import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.changestream.FullDocument;
import com.mongodb.client.model.changestream.OperationType;

import test.atriasoft.archidata.ConfigureDb;

/**
 * A listener, or a client filter, that calls a method changing the manager gets an {@link IllegalStateException}
 * naming the method, and its worker goes on.
 *
 * <p>
 * The listeners run on the worker thread with the manager's read lock held, and every method that changes the manager
 * takes its write lock: a {@code ReentrantReadWriteLock} does not turn the one into the other, so such a call used to
 * wait for its own thread forever, and the worker of the collection with it.
 * </p>
 *
 * <p>
 * The timeouts fail a test that hangs (a regression brings the deadlock back) instead of blocking the build: the one of
 * the class covers the tests, the lifecycle methods have their own.
 * </p>
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
public class TestChangeStreamCallFromListener {
	private static final String COLLECTION_PREFIX = "TestChangeStreamCallFromListener_";
	private static final long WAIT_SECONDS = 10;
	private static final AtomicInteger RUN = new AtomicInteger();

	private static MongoDatabase database;
	private static ChangeNotificationManager manager;

	// The class-level timeout does not cover the lifecycle methods: each one has its own, so a start() or a stop() that
	// hangs fails the class instead of blocking the build
	@BeforeAll
	@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	public static void configureDatabase() throws Exception {
		ConfigureDb.configure();
		manager = ChangeNotificationManager.getInstance();
		if (manager.isRunning()) {
			manager.stop();
		}
		database = ConfigureDb.da.getInterface().getDatabase();
		manager.start(database, FullDocument.UPDATE_LOOKUP);
	}

	@AfterAll
	@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	public static void cleanupDatabase() throws Exception {
		if (manager != null && manager.isRunning()) {
			manager.stop();
		}
		ConfigureDb.clear();
	}

	@AfterEach
	@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	public void clearListeners() {
		manager.clearAllListeners();
	}

	/** A call the test makes from a listener, which may throw anything. */
	@FunctionalInterface
	private interface Call {
		void run() throws Exception;
	}

	/** A call, and the method the exception must name when the call is refused. */
	private record NamedCall(
			String method,
			Call call) {}

	private static ObjectId insert(final String collection) {
		final ObjectId id = new ObjectId();
		database.getCollection(collection).insertOne(new Document("_id", id));
		return id;
	}

	/** Every way to change the manager, each one called by its label. */
	@SuppressWarnings("removal")
	private static Map<String, NamedCall> changingCalls(final String watched, final String other) {
		final ChangeNotificationListener noop = event -> {};
		final String start = "ChangeNotificationManager.start()";
		final String register = "ChangeNotificationManager.registerListener()";
		final String builder = "ListenerRegistrationBuilder.register()";
		final String unregister = "ChangeNotificationManager.unregisterListener()";
		final Map<String, NamedCall> calls = new LinkedHashMap<>();
		calls.put("start(database)", new NamedCall(start, () -> manager.start(database)));
		calls.put("start(database, mode)",
				new NamedCall(start, () -> manager.start(database, FullDocument.UPDATE_LOOKUP)));
		calls.put("start()", new NamedCall(start, () -> manager.start()));
		calls.put("start(dbConfig)", new NamedCall(start, () -> manager.start(new DbConfig())));
		calls.put("start(dbConfig, mode)",
				new NamedCall(start, () -> manager.start(new DbConfig(), FullDocument.UPDATE_LOOKUP)));
		calls.put("stop()", new NamedCall("ChangeNotificationManager.stop()", () -> manager.stop()));
		calls.put("watchCollection(other)",
				new NamedCall("ChangeNotificationManager.watchCollection()", () -> manager.watchCollection(other)));
		calls.put("watchCollection()",
				new NamedCall("ChangeNotificationManager.watchCollection()", () -> manager.watchCollection()));
		calls.put("watch(other).start()",
				new NamedCall("CollectionWatchBuilder.start()", () -> manager.watch(other).onlyInserts().start()));
		calls.put("unwatchCollection(watched)", new NamedCall("ChangeNotificationManager.unwatchCollection()",
				() -> manager.unwatchCollection(watched)));
		calls.put("watchAllCollections()",
				new NamedCall("ChangeNotificationManager.watchAllCollections()", () -> manager.watchAllCollections()));
		calls.put("unwatchAllCollections()", new NamedCall("ChangeNotificationManager.unwatchAllCollections()",
				() -> manager.unwatchAllCollections()));
		calls.put("registerListener(listener)", new NamedCall(register, () -> manager.registerListener(noop)));
		calls.put("registerListener(listener, mode)",
				new NamedCall(register, () -> manager.registerListener(noop, FullDocument.DEFAULT)));
		calls.put("registerListener(listener, other)",
				new NamedCall(register, () -> manager.registerListener(noop, other)));
		calls.put("registerListener(listener, other, mode)",
				new NamedCall(register, () -> manager.registerListener(noop, other, FullDocument.DEFAULT)));
		calls.put("registerListener(listener, Set)",
				new NamedCall(register, () -> manager.registerListener(noop, Set.of(other))));
		calls.put("registerListener(listener, empty Set)",
				new NamedCall(register, () -> manager.registerListener(noop, Set.<String> of())));
		calls.put("registerListener(listener, Set, mode)",
				new NamedCall(register, () -> manager.registerListener(noop, Set.of(other), FullDocument.DEFAULT)));
		calls.put("createListenerBuilder(listener).register()",
				new NamedCall(builder, () -> manager.createListenerBuilder(noop).register()));
		calls.put("createListenerBuilder(listener, other).register()",
				new NamedCall(builder, () -> manager.createListenerBuilder(noop, other).register()));
		calls.put("createListenerBuilder(listener, Set).register()",
				new NamedCall(builder, () -> manager.createListenerBuilder(noop, Set.of(other)).register()));
		calls.put("unregisterListener(listener)", new NamedCall(unregister, () -> manager.unregisterListener(noop)));
		calls.put("unregisterListener(listener, watched)",
				new NamedCall(unregister, () -> manager.unregisterListener(noop, watched)));
		calls.put("clearAllListeners()",
				new NamedCall("ChangeNotificationManager.clearAllListeners()", () -> manager.clearAllListeners()));
		return calls;
	}

	/** The calls a listener may make: they take no lock. */
	private static Map<String, Call> safeCalls(final String watched) {
		final ChangeNotificationListener noop = event -> {};
		final Map<String, Call> calls = new LinkedHashMap<>();
		calls.put("getInstance()", () -> ChangeNotificationManager.getInstance());
		calls.put("isRunning()", () -> manager.isRunning());
		calls.put("isWatching(watched)", () -> manager.isWatching(watched));
		calls.put("getWatchedCollections()", () -> manager.getWatchedCollections());
		calls.put("getListenerCount()", () -> manager.getListenerCount());
		calls.put("getWorkerStatuses()", () -> manager.getWorkerStatuses());
		calls.put("getCollectionModes()", () -> manager.getCollectionModes());
		calls.put("getTotalEventsProcessed()", () -> manager.getTotalEventsProcessed());
		calls.put("getDefaultFullDocumentMode()", () -> manager.getDefaultFullDocumentMode());
		calls.put("setDefaultFullDocumentMode(same)",
				() -> manager.setDefaultFullDocumentMode(manager.getDefaultFullDocumentMode()));
		calls.put("watch(watched) without start()", () -> manager.watch(watched).onlyInserts());
		calls.put("createListenerBuilder(listener) without register()",
				() -> manager.createListenerBuilder(noop, watched).filterOperation(OperationType.INSERT));
		return calls;
	}

	/** Runs each call, and keeps what it threw (null when it returned). */
	private static Map<String, Throwable> runAll(final Map<String, Call> calls) {
		final Map<String, Throwable> outcomes = new LinkedHashMap<>();
		for (final Map.Entry<String, Call> entry : calls.entrySet()) {
			Throwable thrown = null;
			try {
				entry.getValue().run();
			} catch (final Exception | Error ex) {
				thrown = ex;
			}
			outcomes.put(entry.getKey(), thrown);
		}
		return outcomes;
	}

	@RepeatedTest(3)
	public void aListenerThatChangesTheManagerGetsAnExceptionAndItsWorkerGoesOn() throws Exception {
		final int run = RUN.incrementAndGet();
		final String watched = COLLECTION_PREFIX + run;
		final String other = COLLECTION_PREFIX + "other_" + run;
		final Map<String, NamedCall> changing = changingCalls(watched, other);
		final Map<String, Call> changingByLabel = new LinkedHashMap<>();
		for (final Map.Entry<String, NamedCall> entry : changing.entrySet()) {
			changingByLabel.put(entry.getKey(), entry.getValue().call());
		}
		final Map<String, Call> safe = safeCalls(watched);
		final AtomicReference<Map<String, Throwable>> changingOutcomes = new AtomicReference<>();
		final AtomicReference<Map<String, Throwable>> safeOutcomes = new AtomicReference<>();
		final CountDownLatch called = new CountDownLatch(1);
		final List<ObjectId> received = new ArrayList<>();
		final Map<ObjectId, CountDownLatch> notified = new ConcurrentHashMap<>();
		final ObjectId first = new ObjectId();
		final BsonObjectId firstKey = new BsonObjectId(first);
		final ChangeNotificationListener listener = (final ChangeEvent event) -> {
			if (firstKey.equals(event.getOid())) {
				changingOutcomes.set(runAll(changingByLabel));
				safeOutcomes.set(runAll(safe));
				called.countDown();
			}
			if (event.getOid() instanceof final BsonObjectId id) {
				synchronized (received) {
					received.add(id.getValue());
				}
				notified.computeIfAbsent(id.getValue(), key -> new CountDownLatch(1)).countDown();
			}
		};
		manager.registerListener(listener, watched);
		try {
			final int listeners = manager.getListenerCount();
			database.getCollection(watched).insertOne(new Document("_id", first));
			Assertions.assertTrue(called.await(WAIT_SECONDS, TimeUnit.SECONDS),
					"the listener did not return: a call made from it waits for its own thread");

			for (final Map.Entry<String, NamedCall> entry : changing.entrySet()) {
				final Throwable thrown = changingOutcomes.get().get(entry.getKey());
				Assertions.assertTrue(thrown instanceof IllegalStateException,
						entry.getKey() + " called from a listener must throw an IllegalStateException, got " + thrown);
				Assertions.assertTrue(thrown.getMessage().startsWith(entry.getValue().method() + " cannot be called"),
						entry.getKey() + ": the message names the method, got: " + thrown.getMessage());
				Assertions.assertTrue(thrown.getMessage().contains("listener"), entry.getKey()
						+ ": the message says it is called from a listener, got: " + thrown.getMessage());
			}
			for (final Map.Entry<String, Throwable> entry : safeOutcomes.get().entrySet()) {
				Assertions.assertNull(entry.getValue(), entry.getKey() + " may be called from a listener");
			}

			// Nothing was changed
			Assertions.assertTrue(manager.isRunning(), "the manager still runs");
			Assertions.assertTrue(manager.isWatching(watched), "the collection is still watched");
			Assertions.assertFalse(manager.isWatching(other), "the other collection is not watched");
			Assertions.assertEquals(listeners, manager.getListenerCount(), "no listener added or removed");

			// The worker goes on with the next event
			final ObjectId next = insert(watched);
			Assertions.assertTrue(
					notified.computeIfAbsent(next, key -> new CountDownLatch(1)).await(WAIT_SECONDS, TimeUnit.SECONDS),
					"the next event never reached the listener");
			synchronized (received) {
				Assertions.assertEquals(List.of(first, next), received, "each event once, in order");
			}
			Assertions.assertEquals(WorkerStatus.RUNNING, manager.getWorkerStatuses().get(watched));
		} finally {
			manager.unwatchCollection(watched);
		}
	}

	@RepeatedTest(3)
	public void aClientFilterThatChangesTheManagerGetsAnExceptionAndItsWorkerGoesOn() throws Exception {
		final String watched = COLLECTION_PREFIX + "filter_" + RUN.incrementAndGet();
		final AtomicReference<Throwable> thrown = new AtomicReference<>();
		final CountDownLatch filtered = new CountDownLatch(1);
		final Map<ObjectId, CountDownLatch> notified = new ConcurrentHashMap<>();
		manager.createListenerBuilder(event -> {
			if (event.getOid() instanceof final BsonObjectId id) {
				notified.computeIfAbsent(id.getValue(), key -> new CountDownLatch(1)).countDown();
			}
		}, watched).filter(event -> {
			if (filtered.getCount() > 0) {
				try {
					manager.unwatchCollection(watched);
				} catch (final RuntimeException ex) {
					thrown.set(ex);
				}
				filtered.countDown();
			}
			return true;
		}).register();
		try {
			final ObjectId first = insert(watched);
			Assertions.assertTrue(filtered.await(WAIT_SECONDS, TimeUnit.SECONDS),
					"the client filter did not return: a call made from it waits for its own thread");
			Assertions.assertTrue(thrown.get() instanceof IllegalStateException,
					"unwatchCollection() called from a client filter must throw, got " + thrown.get());
			Assertions.assertTrue(
					thrown.get().getMessage()
							.startsWith("ChangeNotificationManager.unwatchCollection() cannot be called"),
					thrown.get().getMessage());
			Assertions.assertTrue(
					notified.computeIfAbsent(first, key -> new CountDownLatch(1)).await(WAIT_SECONDS, TimeUnit.SECONDS),
					"the filter returned true: the listener gets the event");
			final ObjectId next = insert(watched);
			Assertions.assertTrue(
					notified.computeIfAbsent(next, key -> new CountDownLatch(1)).await(WAIT_SECONDS, TimeUnit.SECONDS),
					"the worker goes on with the next event");
		} finally {
			manager.unwatchCollection(watched);
		}
	}
}
