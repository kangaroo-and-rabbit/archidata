package test.atriasoft.archidata.dataStreamEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import org.atriasoft.archidata.dataStreamEvent.ChangeEvent;
import org.atriasoft.archidata.dataStreamEvent.ChangeNotificationManager;
import org.bson.BsonObjectId;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.changestream.FullDocument;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.UnsynchronizedAppenderBase;
import ch.qos.logback.core.read.ListAppender;
import test.atriasoft.archidata.ConfigureDb;

/**
 * A listener that does not return no longer blocks the manager for good: {@code stop()} interrupts it 5 s after its
 * call and stops the manager without it 5 s later, and every other call that changes the manager gives up after 10 s
 * with an {@link IllegalStateException}, which also frees the dispatch of the other collections.
 *
 * <p>
 * The listeners run with the manager's read lock held and the lock is not fair: a writer waiting at the head of its
 * queue holds back every new reader, so one stuck listener and one call waiting for the write lock used to stall the
 * dispatch of every collection, and {@code stop()} waited for the lock forever.
 * </p>
 *
 * <p>
 * The timeouts fail a test that hangs (a regression) instead of blocking the build: the one of the class covers the
 * tests, which wait real delays of the manager (10 s at most each), and the lifecycle methods have their own, for the
 * {@code start()} and {@code stop()} they call.
 * </p>
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
public class TestChangeStreamStuckListener {
	private static final String COLLECTION_PREFIX = "TestChangeStreamStuckListener_";
	private static final long WAIT_SECONDS = 10;
	/** ChangeNotificationManager.STOP_TIMEOUT_MS: stop() interrupts the workers this long after its call. */
	private static final long STOP_TIMEOUT_MS = 5_000;
	/** STOP_TIMEOUT_MS + STOP_AFTER_INTERRUPT_TIMEOUT_MS: stop() leaves the listeners behind this long after its call. */
	private static final long STOP_GIVE_UP_MS = 10_000;
	/** ChangeNotificationManager.LOCK_TIMEOUT_MS: the other calls give up this long after their call. */
	private static final long LOCK_TIMEOUT_MS = 10_000;
	/** Slack for the scheduling of a loaded machine, on top of a bound of the manager. */
	private static final long MARGIN_MS = 3_000;
	/** A lower bound is checked with this much less, for the rounding of the clocks. */
	private static final long EARLY_MS = 100;
	private static final AtomicInteger RUN = new AtomicInteger();

	private static MongoDatabase database;
	private static ChangeNotificationManager manager;

	private final Logger managerLogger = (Logger) LoggerFactory.getLogger(ChangeNotificationManager.class);
	private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
	/** Released after each test, so that no listener of a test stays blocked. */
	private final CountDownLatch release = new CountDownLatch(1);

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
	}

	@AfterAll
	@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	public static void cleanupDatabase() throws Exception {
		if (manager != null && manager.isRunning()) {
			manager.stop();
		}
		ConfigureDb.clear();
	}

	@BeforeEach
	@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	public void startManager() {
		this.appender.start();
		this.managerLogger.addAppender(this.appender);
		manager.start(database, FullDocument.UPDATE_LOOKUP);
	}

	@AfterEach
	@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	public void stopManager() {
		this.release.countDown();
		this.managerLogger.detachAppender(this.appender);
		this.appender.stop();
		if (manager.isRunning()) {
			manager.stop();
		}
	}

	private static String newCollection(final String name) {
		return COLLECTION_PREFIX + name + "_" + RUN.incrementAndGet();
	}

	private static ObjectId insert(final String collection) {
		final ObjectId id = new ObjectId();
		database.getCollection(collection).insertOne(new Document("_id", id));
		return id;
	}

	private static ObjectId idOf(final ChangeEvent event) {
		return event.getOid() instanceof final BsonObjectId id ? id.getValue() : null;
	}

	private static long millisSince(final long start) {
		return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
	}

	/** The messages logged by the manager at {@code level} that contain {@code text}. */
	private List<String> logged(final Level level, final String text) {
		final List<String> messages = new ArrayList<>();
		synchronized (this.appender) {
			for (final ILoggingEvent event : this.appender.list) {
				if (event.getLevel() == level && event.getFormattedMessage().contains(text)) {
					messages.add(event.getFormattedMessage());
				}
			}
		}
		return messages;
	}

	/**
	 * Waits until a thread is parked in {@code ReentrantReadWriteLock.WriteLock.tryLock(timeout)}: it parks only once
	 * queued for the lock, and leaves only with the lock or at its timeout.
	 */
	private static void awaitWaitingForWriteLock(final Thread thread) {
		final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
		while (System.nanoTime() < deadline) {
			if (thread.getState() == Thread.State.TIMED_WAITING) {
				for (final StackTraceElement element : thread.getStackTrace()) {
					if (ReentrantReadWriteLock.WriteLock.class.getName().equals(element.getClassName())
							&& "tryLock".equals(element.getMethodName())) {
						return;
					}
				}
			}
			LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
		}
		Assertions.fail("the thread " + thread.getName() + " never waited for the write lock");
	}

	/** Waits until the worker thread of a collection waits for the manager's read lock in {@code notifyChange()}. */
	private static void awaitWorkerWaitingForReadLock(final String collection) {
		final String threadName = "ChangeStreamWorker_" + collection;
		final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
		while (System.nanoTime() < deadline) {
			for (final Map.Entry<Thread, StackTraceElement[]> entry : Thread.getAllStackTraces().entrySet()) {
				if (threadName.equals(entry.getKey().getName()) && waitsForReadLockInNotifyChange(entry.getValue())) {
					return;
				}
			}
			LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
		}
		Assertions.fail("the worker of " + collection + " never waited for the read lock to dispatch an event");
	}

	private static boolean waitsForReadLockInNotifyChange(final StackTraceElement[] stack) {
		for (int index = 0; index + 1 < stack.length; index++) {
			if (ReentrantReadWriteLock.ReadLock.class.getName().equals(stack[index].getClassName())
					&& "lock".equals(stack[index].getMethodName())
					&& ChangeNotificationManager.class.getName().equals(stack[index + 1].getClassName())
					&& "notifyChange".equals(stack[index + 1].getMethodName())) {
				return true;
			}
		}
		return false;
	}

	/**
	 * A listener blocked in an interruptible wait: {@code stop()} waits 5 s for it, interrupts it, and returns once its
	 * worker has ended, without leaving it behind. The event reaches no listener after it, and a new start does not
	 * deliver it again.
	 */
	@RepeatedTest(2)
	public void stopInterruptsAListenerThatDoesNotReturn() throws Exception {
		final String collection = newCollection("interruptible");
		final BlockingQueue<ObjectId> recorded = new LinkedBlockingQueue<>();
		final CountDownLatch entered = new CountDownLatch(1);
		final CountDownLatch returned = new CountDownLatch(1);
		final AtomicBoolean interrupted = new AtomicBoolean();
		// Registered first, on the collection: it opens the stream. The global listeners get the event before it
		manager.registerListener(event -> recorded.add(idOf(event)), Set.of(collection));
		manager.registerListener(event -> {
			if (!collection.equals(event.getCollectionName())) {
				return;
			}
			entered.countDown();
			try {
				this.release.await(5 * WAIT_SECONDS, TimeUnit.SECONDS);
			} catch (final InterruptedException e) {
				interrupted.set(true);
				Thread.currentThread().interrupt();
			} finally {
				returned.countDown();
			}
		});

		insert(collection);
		Assertions.assertTrue(entered.await(WAIT_SECONDS, TimeUnit.SECONDS), "the listener never got the event");

		final long start = System.nanoTime();
		manager.stop();
		final long elapsed = millisSince(start);

		Assertions.assertEquals(0, returned.getCount(), "stop() returned while the listener still runs");
		Assertions.assertTrue(interrupted.get(), "the listener was not interrupted");
		Assertions.assertTrue(elapsed >= STOP_TIMEOUT_MS - EARLY_MS,
				"stop() did not wait for the listener before interrupting it: " + elapsed + " ms");
		Assertions.assertTrue(elapsed < STOP_GIVE_UP_MS - 1_000,
				"stop() took " + elapsed + " ms, as long as for a listener that ignores the interrupt");
		Assertions.assertFalse(manager.isRunning());
		Assertions.assertTrue(logged(Level.ERROR, "gave up").isEmpty(), "stop() left the listener behind");
		Assertions.assertTrue(recorded.isEmpty(), "the event reached the listener after the interrupted one");

		// The stop forgets the positions: a new start does not deliver the event again
		manager.start(database, FullDocument.UPDATE_LOOKUP);
		final BlockingQueue<ObjectId> afterRestart = new LinkedBlockingQueue<>();
		manager.registerListener(event -> afterRestart.add(idOf(event)), Set.of(collection));
		final ObjectId next = insert(collection);
		Assertions.assertEquals(next, afterRestart.poll(WAIT_SECONDS, TimeUnit.SECONDS),
				"the first event received after the restart is not the next one written");
	}

	/**
	 * A listener of collection A that does not return, while other threads call methods that change the manager: each
	 * call gives up after 10 s with an exception naming the method and A, and changes nothing. While they wait, the
	 * dispatch of collection B is held back (the lock is not fair); it goes on as soon as they give up.
	 */
	@Test
	public void aStuckListenerMakesTheOtherCallsGiveUpAndFreesTheOtherCollections() throws Exception {
		final String stuck = newCollection("stuck");
		final String other = newCollection("other");
		final String never = newCollection("never");
		final BlockingQueue<ObjectId> otherEvents = new LinkedBlockingQueue<>();
		final CountDownLatch entered = new CountDownLatch(1);
		final AtomicBoolean first = new AtomicBoolean(true);
		manager.registerListener(event -> otherEvents.add(idOf(event)), Set.of(other));
		manager.registerListener(event -> {
			if (!first.getAndSet(false)) {
				return;
			}
			entered.countDown();
			try {
				this.release.await(5 * WAIT_SECONDS, TimeUnit.SECONDS);
			} catch (final InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}, Set.of(stuck));
		final int listenerCount = manager.getListenerCount();
		// watchCollection() of several collections takes the lock once: all are watched
		final String watchedFirst = newCollection("watchedFirst");
		final String watchedSecond = newCollection("watchedSecond");
		manager.watchCollection(watchedFirst, watchedSecond);
		Assertions.assertTrue(manager.isWatching(watchedFirst) && manager.isWatching(watchedSecond));
		final String neverFirst = newCollection("neverFirst");
		final String neverSecond = newCollection("neverSecond");

		insert(stuck);
		Assertions.assertTrue(entered.await(WAIT_SECONDS, TimeUnit.SECONDS), "the listener never got the event");
		// No call waits for the write lock: the other collection is delivered
		final ObjectId before = insert(other);
		Assertions.assertEquals(before, otherEvents.poll(WAIT_SECONDS, TimeUnit.SECONDS),
				"the other collection is held back by the stuck listener alone");

		final Map<String, Runnable> calls = Map.of( //
				"ChangeNotificationManager.registerListener()",
				() -> manager.registerListener(event -> {}, Set.of(never)), //
				"ChangeNotificationManager.unwatchCollection()", () -> manager.unwatchCollection(stuck), //
				"ChangeNotificationManager.clearAllListeners()", () -> manager.clearAllListeners(), //
				"ChangeNotificationManager.start()", () -> manager.start(database, FullDocument.UPDATE_LOOKUP), //
				// One delay for the whole call, not one per collection, and all or nothing
				"ChangeNotificationManager.watchCollection()", () -> manager.watchCollection(neverFirst, neverSecond));
		final Map<String, Throwable> thrown = new ConcurrentHashMap<>();
		final Map<String, Long> gaveUpAfter = new ConcurrentHashMap<>();
		final AtomicLong lastEnd = new AtomicLong(Long.MIN_VALUE);
		final List<Thread> callers = new ArrayList<>();
		for (final Map.Entry<String, Runnable> call : calls.entrySet()) {
			final Thread caller = new Thread(() -> {
				final long start = System.nanoTime();
				try {
					call.getValue().run();
				} catch (final Throwable e) {
					thrown.put(call.getKey(), e);
				} finally {
					gaveUpAfter.put(call.getKey(), millisSince(start));
					lastEnd.accumulateAndGet(System.nanoTime(), Math::max);
				}
			}, "caller " + call.getKey());
			callers.add(caller);
			caller.start();
		}
		for (final Thread caller : callers) {
			awaitWaitingForWriteLock(caller);
		}
		// The calls wait for the write lock: the dispatch of the other collection waits behind them
		final ObjectId during = insert(other);
		awaitWorkerWaitingForReadLock(other);

		final ObjectId received = otherEvents.poll(LOCK_TIMEOUT_MS + MARGIN_MS, TimeUnit.MILLISECONDS);
		final long receivedAt = System.nanoTime();
		for (final Thread caller : callers) {
			caller.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
			Assertions.assertFalse(caller.isAlive(), caller.getName() + " still waits after the lock timeout");
		}
		Assertions.assertEquals(during, received, "the other collection was not delivered once the calls gave up");
		Assertions.assertTrue(TimeUnit.NANOSECONDS.toMillis(receivedAt - lastEnd.get()) < MARGIN_MS,
				"the other collection was delivered long after the calls gave up");

		for (final String method : calls.keySet()) {
			final Throwable exception = thrown.get(method);
			Assertions.assertInstanceOf(IllegalStateException.class, exception, method + " did not give up");
			Assertions.assertTrue(exception.getMessage().startsWith(method + " gave up"), exception.getMessage());
			Assertions.assertTrue(exception.getMessage().contains(stuck),
					"the exception does not name the collection of the stuck listener: " + exception.getMessage());
			final long elapsed = gaveUpAfter.get(method);
			Assertions.assertTrue(elapsed >= LOCK_TIMEOUT_MS - EARLY_MS && elapsed < LOCK_TIMEOUT_MS + MARGIN_MS,
					method + " gave up after " + elapsed + " ms");
		}
		Assertions.assertTrue(manager.isRunning());
		Assertions.assertTrue(manager.isWatching(stuck), "the refused unwatchCollection() unwatched");
		Assertions.assertFalse(manager.isWatching(never), "the refused registerListener() watches");
		Assertions.assertFalse(manager.isWatching(neverFirst) || manager.isWatching(neverSecond),
				"the refused watchCollection() watches one of its collections");
		Assertions.assertEquals(listenerCount, manager.getListenerCount(), "a refused call changed the listeners");

		// Once the listener returns, the calls work again
		this.release.countDown();
		final long start = System.nanoTime();
		manager.unwatchCollection(stuck);
		Assertions.assertTrue(millisSince(start) < WAIT_SECONDS * 1_000, "unwatchCollection() still waits");
		Assertions.assertFalse(manager.isWatching(stuck));
	}

	/** A listener of {@code collection} that ignores the interrupt, blocked on the first event of it. */
	private final class DeafListener {
		private final String collection;
		private final BlockingQueue<ObjectId> recorded = new LinkedBlockingQueue<>();
		private final CountDownLatch entered = new CountDownLatch(1);
		private final CountDownLatch returned = new CountDownLatch(1);
		private final AtomicInteger interrupts = new AtomicInteger();
		private final AtomicReference<Thread> workerThread = new AtomicReference<>();

		/**
		 * Registers a recording listener on the collection (it opens the stream), then the deaf one as a global
		 * listener: the global listeners get the event first, so the recording one tells whether the event went on.
		 */
		DeafListener(final String collection) {
			this.collection = collection;
			manager.registerListener(event -> this.recorded.add(idOf(event)), Set.of(collection));
			manager.registerListener(this::onNotification);
		}

		private void onNotification(final ChangeEvent event) {
			if (!this.collection.equals(event.getCollectionName()) || this.entered.getCount() == 0) {
				return;
			}
			this.workerThread.set(Thread.currentThread());
			this.entered.countDown();
			final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5 * WAIT_SECONDS);
			try {
				while (System.nanoTime() < deadline) {
					try {
						if (TestChangeStreamStuckListener.this.release.await(deadline - System.nanoTime(),
								TimeUnit.NANOSECONDS)) {
							return;
						}
					} catch (final InterruptedException e) {
						// Ignored on purpose: the flag stays cleared
						this.interrupts.incrementAndGet();
					}
				}
			} finally {
				this.returned.countDown();
			}
		}

		/** Writes in the collection and waits until the listener is blocked on that event. */
		void block() throws InterruptedException {
			insert(this.collection);
			Assertions.assertTrue(this.entered.await(WAIT_SECONDS, TimeUnit.SECONDS),
					"the listener never got the event");
		}

		/** Releases the listener and waits until its worker has ended: the dispatch of its event is over. */
		void releaseAndAwaitEnd() throws InterruptedException {
			TestChangeStreamStuckListener.this.release.countDown();
			Assertions.assertTrue(this.returned.await(WAIT_SECONDS, TimeUnit.SECONDS), "the listener did not return");
			this.workerThread.get().join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
			Assertions.assertFalse(this.workerThread.get().isAlive(), "the worker left behind did not end");
		}
	}

	/** Starts the manager again and checks that only the events written from then on are delivered. */
	private static void assertRestartDeliversOnlyNewEvents(final String collection) throws InterruptedException {
		final long restart = System.nanoTime();
		manager.start(database, FullDocument.UPDATE_LOOKUP);
		final BlockingQueue<ObjectId> afterRestart = new LinkedBlockingQueue<>();
		manager.registerListener(event -> afterRestart.add(idOf(event)), Set.of(collection));
		Assertions.assertTrue(millisSince(restart) < WAIT_SECONDS * 1_000, "the restart waited for the lock");
		final ObjectId next = insert(collection);
		Assertions.assertEquals(next, afterRestart.poll(WAIT_SECONDS, TimeUnit.SECONDS),
				"the first event received after the restart is not the next one written");
	}

	/**
	 * A listener that ignores the interrupt: {@code stop()} stops the manager without it 10 s after its call and logs
	 * one error naming its collection. Once released, it reaches no further listener; the manager starts again.
	 */
	@Test
	public void stopLeavesBehindAListenerThatIgnoresTheInterrupt() throws Exception {
		final String collection = newCollection("deaf");
		final DeafListener deaf = new DeafListener(collection);
		deaf.block();

		final long start = System.nanoTime();
		manager.stop();
		final long elapsed = millisSince(start);

		Assertions.assertTrue(elapsed >= STOP_GIVE_UP_MS - EARLY_MS && elapsed < STOP_GIVE_UP_MS + MARGIN_MS,
				"stop() returned after " + elapsed + " ms");
		Assertions.assertFalse(manager.isRunning());
		Assertions.assertEquals(1, deaf.returned.getCount(), "the listener returned: it was not left behind");
		Assertions.assertTrue(deaf.interrupts.get() >= 1, "the listener was not interrupted");
		final List<String> errors = logged(Level.ERROR, collection);
		Assertions.assertEquals(1, errors.size(), "not one error for the listener left behind: " + errors);
		Assertions.assertTrue(errors.get(0).contains("gave up waiting"), errors.get(0));

		// Released, the listener returns; its worker ends without dispatching the event to the next listener
		deaf.releaseAndAwaitEnd();
		Assertions.assertTrue(deaf.recorded.isEmpty(), "the event of the worker left behind reached a listener");

		assertRestartDeliversOnlyNewEvents(collection);
	}

	/**
	 * {@code start(...)} with another mode stops the manager first: a listener that ignores the interrupt is left
	 * behind, and still holds the lock. The start then fails at once, 10 s after its call, with a message that says the
	 * manager is stopped and its listeners forgotten, and names the collection of that listener.
	 */
	@Test
	public void aModeChangeThatLeavesAListenerBehindSaysTheManagerIsStopped() throws Exception {
		final String collection = newCollection("deafRestart");
		final DeafListener deaf = new DeafListener(collection);
		deaf.block();

		final long start = System.nanoTime();
		final IllegalStateException exception = Assertions.assertThrows(IllegalStateException.class,
				() -> manager.start(database, FullDocument.DEFAULT));
		final long elapsed = millisSince(start);

		Assertions.assertTrue(elapsed >= STOP_GIVE_UP_MS - EARLY_MS && elapsed < STOP_GIVE_UP_MS + MARGIN_MS,
				"start() failed after " + elapsed + " ms: it waited for the listener left behind again");
		final String message = exception.getMessage();
		Assertions.assertTrue(message.startsWith("ChangeNotificationManager.start() stopped the manager"), message);
		Assertions.assertTrue(message.contains(collection), message);
		Assertions.assertTrue(message.contains("now stopped") && message.contains("forgotten"), message);
		Assertions.assertFalse(manager.isRunning());
		Assertions.assertEquals(0, manager.getListenerCount(), "the listeners are not forgotten");

		deaf.releaseAndAwaitEnd();
		Assertions.assertTrue(deaf.recorded.isEmpty(), "the event of the worker left behind reached a listener");
		assertRestartDeliversOnlyNewEvents(collection);
	}

	/**
	 * {@code watchCollection()} checks every name before it watches any collection: an empty name in the middle of the
	 * list leaves the valid name before it unwatched.
	 */
	@Test
	public void watchCollectionChecksEveryNameFirst() {
		final String before = newCollection("checkedBefore");
		final String after = newCollection("checkedAfter");
		Assertions.assertThrows(IllegalArgumentException.class, () -> manager.watchCollection(before, "", after));
		Assertions.assertFalse(manager.isWatching(before) || manager.isWatching(after),
				"a collection of the refused call is watched");
	}

	/**
	 * The stop of a change of mode applies to the run {@code start()} read only. A start reads the run (mode
	 * UPDATE_LOOKUP) and is held, by a log appender, in the log it writes right after that read and before its stop.
	 * Meanwhile another call changes the mode (a stop, then a new run) and a listener is registered in the new run.
	 * Released, the held start finds its run ended and stops nothing; it reads the state again, finds the mode it asks
	 * for, and returns: the listener of the new run is kept and gets its events.
	 */
	@Test
	public void aModeChangeStopsOnlyTheRunItRead() throws Exception {
		final String collection = newCollection("newRun");
		final String starterName = "starter of " + collection;
		final CountDownLatch held = new CountDownLatch(1);
		final CountDownLatch resume = new CountDownLatch(1);
		// Unsynchronized: an AppenderBase would hold back the logs of the other threads while it holds the start
		final UnsynchronizedAppenderBase<ILoggingEvent> holder = new UnsynchronizedAppenderBase<>() {
			@Override
			protected void append(final ILoggingEvent event) {
				if (!starterName.equals(Thread.currentThread().getName()) || held.getCount() == 0
						|| !event.getFormattedMessage().contains("Restarting with new mode")) {
					return;
				}
				held.countDown();
				try {
					resume.await(5 * WAIT_SECONDS, TimeUnit.SECONDS);
				} catch (final InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}
		};
		final AtomicReference<Throwable> failure = new AtomicReference<>();
		final Thread starter = new Thread(() -> {
			try {
				manager.start(database, FullDocument.DEFAULT);
			} catch (final Throwable e) {
				failure.set(e);
			}
		}, starterName);
		holder.start();
		this.managerLogger.addAppender(holder);
		try {
			starter.start();
			Assertions.assertTrue(held.await(WAIT_SECONDS, TimeUnit.SECONDS), "the start never read the run to stop");

			// Another call changes the mode first, then a listener is registered in the new run
			manager.start(database, FullDocument.DEFAULT);
			final BlockingQueue<ObjectId> received = new LinkedBlockingQueue<>();
			manager.registerListener(event -> received.add(idOf(event)), Set.of(collection));
			final int listenerCount = manager.getListenerCount();
			Assertions.assertTrue(listenerCount > 0);

			resume.countDown();
			starter.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
			Assertions.assertFalse(starter.isAlive(), "the held start did not return");
			Assertions.assertNull(failure.get(), "the held start failed: " + failure.get());
			Assertions.assertTrue(manager.isRunning());
			Assertions.assertEquals(FullDocument.DEFAULT, manager.getDefaultFullDocumentMode());
			Assertions.assertEquals(listenerCount, manager.getListenerCount(), "the held start stopped the new run");
			final ObjectId next = insert(collection);
			Assertions.assertEquals(next, received.poll(WAIT_SECONDS, TimeUnit.SECONDS),
					"the listener of the new run does not get the event written");
		} finally {
			// Released and joined here too: a starter left running when the test fails early could start the manager
			// again during the stop of @AfterEach (join() of a thread never started returns at once)
			resume.countDown();
			starter.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
			this.managerLogger.detachAppender(holder);
			holder.stop();
		}
	}
}
