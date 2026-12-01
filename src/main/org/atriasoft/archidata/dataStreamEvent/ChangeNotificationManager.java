package org.atriasoft.archidata.dataStreamEvent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Predicate;

import org.atriasoft.archidata.db.DbConfig;
import org.atriasoft.archidata.exception.DataAccessException;
import org.bson.conversions.Bson;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoNamespace;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.changestream.FullDocument;

/**
 * Singleton manager for MongoDB Change Stream notifications. This is the main
 * entry point for working with MongoDB change streams in ArchiData.
 *
 * <p>
 * The manager handles:
 * </p>
 * <ul>
 * <li>Lifecycle management (starting and stopping the change stream
 * system)</li>
 * <li>Worker thread pool management (one worker per watched collection)</li>
 * <li>Listener registration and event distribution</li>
 * <li>A single FullDocument mode, chosen by {@code start()}, for every collection
 * (the per-listener and per-watch modes are ignored and deprecated)</li>
 * <li>Both server-side (aggregation pipeline) and client-side (predicate)
 * filtering</li>
 * <li>Global listeners (all collections) and collection-specific listeners</li>
 * </ul>
 *
 * <p>
 * Basic usage example:
 * </p>
 *
 * <pre>
 * ChangeNotificationManager manager = ChangeNotificationManager.getInstance();
 * manager.start(mongoDatabase);
 *
 * // Register a listener for the "users" collection
 * manager.createListenerBuilder(event -&gt; {
 * 	System.out.println("User changed: " + event.getOid());
 * }, "users").register();
 *
 * // Register a global listener (all collections)
 * manager.registerListener(event -&gt; {
 * 	System.out.println("Database changed: " + event.getCollectionName());
 * });
 *
 * // Clean shutdown
 * manager.stop();
 * </pre>
 *
 * <p>
 * {@code start(database)} uses the DEFAULT FullDocument mode, which provides full
 * documents for INSERT operations and update descriptions for UPDATE operations.
 * Pass {@code FullDocument.UPDATE_LOOKUP} to {@code start(database, mode)} to also
 * get the full document on UPDATE. This mode is global: there is one worker per
 * collection, so a listener cannot ask for another mode.
 * </p>
 *
 * <p>
 * Thread Safety: This class is thread-safe and uses ReentrantReadWriteLock to
 * protect internal state. Multiple threads can safely register listeners and
 * receive events concurrently.
 * </p>
 *
 * <p>
 * Which lock each step holds (the fields repeat it). The write lock: every change of the state (the workers, the
 * listeners, the pipelines, the resume tokens, {@code database}, {@code executorService}, {@code ownedMongoClient},
 * {@code running} and the run number), by {@code start}, {@code stop}, the (un)registration and (un)watch methods and
 * {@code clearAllListeners}; except a {@code stop()} that gave up waiting for a listener (see {@link #stop()}): it
 * clears that state with the read lock and {@code forcedStop} held, which shut every other change out all the same
 * (only the listeners it leaves behind run along, and their worker, removed, dispatches nothing more).
 * {@code globalFullDocumentMode} is written by {@code start} and {@code stop} under those locks, and without any lock
 * by {@code setDefaultFullDocumentMode}.
 * The read lock: {@code notifyChange}, on the thread of the worker that delivers an event, holds it while the
 * listeners and the client filters run on that thread; {@code start} ({@code readState()}) and {@code stop} or the
 * stop of a change of mode ({@code askToStop()}) take it without queuing ({@code tryLock()}) for a few reads and for
 * the request to the workers to stop; the forced stop above takes it the same way. Only a listener or a client filter
 * thus calls a public method with the read lock held. A {@code ReentrantReadWriteLock} cannot turn a read hold into a
 * write hold, so a method that takes the write lock, called there, would wait for its own thread forever: it throws an
 * {@link IllegalStateException} instead (the thread holds the read lock, {@code getReadHoldCount() > 0}). The methods
 * a listener may call are the ones that take no lock (see {@link ChangeNotificationListener}).
 * Before it releases the read lock, {@code notifyChange} moves the worker's dispatched position (the token a stop
 * saves) to the event it has just dispatched.
 * The lock is not fair: a writer waiting at the head of its queue also holds back the readers that come after it. So
 * no method waits for the write lock without bound: {@code stop()} interrupts the listeners still running 5 s after
 * its call and stops the manager without the ones that ignore the interrupt 5 s later (see {@link #stop()}); every
 * other method that changes the manager takes the lock once per call, gives up after 10 s with an
 * {@link IllegalStateException} that names the collections whose listeners are running, and changes nothing; except
 * a {@code start(...)} with another mode, which stops the manager first as {@code stop()} does, and says so in its
 * exception when that stop left a listener behind. A listener that does not return thus holds back the dispatch of the
 * other collections only while such a call waits.
 * The accessors ({@code isRunning}, {@code isWatching}, {@code getWatchedCollections},
 * {@code getWorkerStatuses}, {@code getCollectionModes}, {@code getListenerCount},
 * {@code getTotalEventsProcessed}) take no lock: they read a volatile field, an atomic counter or a
 * concurrent collection, so each of those reads is safe but two of them are not a consistent snapshot.
 * {@code globalFullDocumentMode}, volatile, is written without the lock by {@code setDefaultFullDocumentMode}, and
 * read without it by {@code getDefaultFullDocumentMode} (so {@code getCollectionModes} too). One plain field, not
 * volatile, is read without the lock: {@code database}, by {@code watchAllCollections}.
 * A {@code start(...)} that changes the mode stops the manager before it takes the write lock (a listener that does
 * not return is interrupted instead of making it give up). It reads, in one hold of the read lock taken without
 * queuing ({@code tryLock()}), whether the manager runs, its mode and the number of its run. Those reads are a hint,
 * not a consistent snapshot: a forced stop clears the state under the read lock too, and
 * {@code setDefaultFullDocumentMode} writes the mode without any lock, so they may change during the read. Nothing is
 * done on that hint without a check under a lock: the stop it decides applies to the run read only, and the start
 * checks again under the write lock. The request to the workers to stop (under the read lock) and the clearing of the state
 * (under the write lock, or under the read lock and {@code forcedStop} on a forced stop) each check, with the lock held,
 * that the run is still the current one, and do nothing otherwise. A new run begins only with the write lock held, so
 * none can begin between that check and the change it guards; two clearings of the same run are serialized (write
 * lock, or {@code forcedStop}) and the second finds it ended. Then {@code start(...)} reads the state again from the
 * top, and checks it once more under the write lock before it starts.
 * </p>
 *
 * <p>
 * Lifecycle guarantees: a change stream begins when its worker opens it on the server, not when the
 * listener is registered. So {@code start(...)}, {@code registerListener(...)}, {@code register()} of a
 * listener builder and {@code watchCollection(...)} return only once the streams of the collections
 * they watch are open (at most 10 s, a warning is logged beyond):
 * a write made after they return is notified. The {@code stop()} that stops the manager returns only once its workers
 * have ended (it waits 10 s at most for the listeners, then at least 1 s for the other workers, and an error names the
 * ones still running; closing an owned client comes on top). A {@code stop()} that finds the run stopped by another
 * call, a {@code stop()} running at the same time included, returns as soon as it sees it, without waiting for the
 * workers of that other call; and a caller whose thread is interrupted does not wait for its own. An event read by a
 * stopped worker is never
 * dispatched, so {@code stop()} then {@code start()} is safe. {@code unwatchCollection(...)} saves the position of
 * the worker: the token of the last event dispatched to the listeners, or of the stream when it was last idle (the
 * read lock makes the dispatch of an event and the move of that position one step for a stop). When the collection
 * is watched again, its new worker resumes from it, so an event the stopped worker read but did not dispatch is
 * dispatched once, by the new worker. Except for a worker started without a saved token, until it dispatches an
 * event or sees its stream idle (a {@code getMore} with no change, at most the server's await time after the stream
 * opened, 1 s by default): it has no position, nothing is saved, and the next worker starts when its own stream
 * opens, so such an event and the writes made before that are not notified. A position the server no longer has
 * (unwatched for longer than the oplog window, error 286) is forgotten: the new worker logs a WARN saying the events
 * written since are lost for that collection, and starts from the time its stream re-opens.
 * </p>
 *
 * @see ChangeEvent
 * @see ChangeNotificationListener
 * @see ChangeStreamWorker
 * @see ListenerRegistrationBuilder
 * @see CollectionWatchBuilder
 */
public class ChangeNotificationManager {
	private static final Logger LOGGER = LoggerFactory.getLogger(ChangeNotificationManager.class);
	private static final ChangeNotificationManager INSTANCE = new ChangeNotificationManager();
	/** Longest wait, in {@code start(...)} or a registration, for the change streams to be open. */
	static final long STREAM_OPEN_TIMEOUT_MS = 10_000;
	/**
	 * Longest wait, in {@code stop()}, for the listeners running and the workers to end before the workers are
	 * interrupted, from the call of {@code stop()}.
	 */
	static final long STOP_TIMEOUT_MS = 5_000;
	/**
	 * Longest wait, in {@code stop()}, for the listeners running and the workers to end once interrupted; beyond it, a
	 * listener still running is left behind (see {@link #stop()}).
	 */
	static final long STOP_AFTER_INTERRUPT_TIMEOUT_MS = 5_000;
	/**
	 * Longest wait, in a call that changes the manager other than {@code stop()}, for the listeners running to return:
	 * beyond it the call throws an {@link IllegalStateException} and changes nothing.
	 */
	static final long LOCK_TIMEOUT_MS = 10_000;
	/**
	 * Least time {@code stop()} gives the workers to end once it has cleared the state of the manager: when it gets there
	 * at its last deadline (a listener left behind), a healthy worker may still be closing its stream.
	 */
	private static final long WORKERS_END_GRACE_MS = 1_000;
	/** Pause between two attempts to take a lock without queuing for it. */
	private static final long RETRY_NANOS = TimeUnit.MILLISECONDS.toNanos(1);
	/** Run number that means: no run (the manager never started, or no longer runs the run asked). */
	private static final long NO_RUN = 0;
	/** Run number that {@code stop()} passes to {@code stopInternal()}: the run current when it is called. */
	private static final long ANY_RUN = -1;

	// Names of the methods that change the manager, as the exception thrown when a listener calls one says them
	private static final String START = "ChangeNotificationManager.start()";
	private static final String STOP = "ChangeNotificationManager.stop()";
	private static final String WATCH_COLLECTION = "ChangeNotificationManager.watchCollection()";
	private static final String WATCH_BUILDER_START = "CollectionWatchBuilder.start()";
	private static final String UNWATCH_COLLECTION = "ChangeNotificationManager.unwatchCollection()";
	private static final String WATCH_ALL_COLLECTIONS = "ChangeNotificationManager.watchAllCollections()";
	private static final String UNWATCH_ALL_COLLECTIONS = "ChangeNotificationManager.unwatchAllCollections()";
	private static final String REGISTER_LISTENER = "ChangeNotificationManager.registerListener()";
	/** Name of {@link ListenerRegistrationBuilder#register()}, which passes it to the manager. */
	static final String BUILDER_REGISTER = "ListenerRegistrationBuilder.register()";
	private static final String UNREGISTER_LISTENER = "ChangeNotificationManager.unregisterListener()";
	private static final String CLEAR_ALL_LISTENERS = "ChangeNotificationManager.clearAllListeners()";

	// Thread pool for Change Stream workers.
	// Guarded by `lock` (write side): written by start(), read by stop() and, through
	// startWorkerForCollection(), by the methods that hold the write lock. Plain field: stop() shuts the pool down
	// but does not reset the field, the pool of the previous start stays referenced until the next start().
	private ExecutorService executorService;

	// Workers (one per collection).
	// Changed (put, remove, clear) only with `lock` held on its write side (on its read side with `forcedStop` by a stop
	// that gave up waiting for a listener, like every field below cleared by stop()); read without lock by isWatching(),
	// getWatchedCollections(), getWorkerStatuses() and getCollectionModes() (the ConcurrentHashMap makes each read
	// safe), and with the read lock by notifyChange(), which compares the worker of the event with the registered one.
	private final Map<String, ChangeStreamWorker> workers = new ConcurrentHashMap<>();
	// Resume token of the collections whose worker was stopped: a new worker of the collection resumes from it.
	// Guarded by `lock` (write side): written by stopWorkerForCollection() and stop(), removed by
	// startWorkerForCollection(), which hands it to the new worker: from then on the worker owns the position, and
	// its stop saves it again, or nothing when the worker forgot it (a position the server refused, error 260 or
	// 286), so a refused token never comes back to a later worker.
	// The token saved is the worker's position (the last event notifyChange() dispatched, recorded under the read
	// lock, or the stream's position when it was last idle), not the last event it read: an event read and not
	// dispatched is dispatched by the next worker. A worker with no position yet saves nothing (see getResumeToken()).
	private final Map<String, org.bson.BsonDocument> resumeTokens = new ConcurrentHashMap<>();

	// Server-side filtering pipelines by collection.
	// Guarded by `lock` (write side): written by watchCollectionInternal() and unwatchCollection(), read by
	// startAllWorkers() and startWorkerForCollection(). stop() does not clear it: the pipelines survive a restart.
	private final Map<String, List<Bson>> collectionPipelines = new ConcurrentHashMap<>();

	// Listeners by collection with their requested mode and client filter.
	// Changed only with `lock` held on its write side (registration, unregistration, clearAllListeners(), stop());
	// iterated by notifyChange() with the read lock held, and read without lock by getListenerCount().
	private final Map<String, Set<ListenerRegistration>> collectionListeners = new ConcurrentHashMap<>();

	// Global listeners (all collections). Same rules as collectionListeners.
	private final Set<ListenerRegistration> globalListeners = ConcurrentHashMap.newKeySet();

	// MongoDB database reference.
	// Guarded by `lock` (write side): written by start() and stop(), read by startWorkerForCollection().
	// Plain field, also read WITHOUT the lock by watchAllCollections().
	private MongoDatabase database;
	// MongoDB client reference (for proper cleanup).
	// Guarded by `lock` (write side): set by start(), taken and reset to null by stop(); no other access.
	private MongoClient ownedMongoClient;

	// Global FullDocument mode set at startup (applies to all collections).
	// Written with the write lock held by start() and stop() (a forced stop: read lock and `forcedStop`), and WITHOUT
	// lock by setDefaultFullDocumentMode(); read
	// with the lock held by start() (readState() takes the read side) and startWorkerForCollection(), and WITHOUT lock
	// by getDefaultFullDocumentMode() (so by getCollectionModes()): volatile.
	private volatile FullDocument globalFullDocumentMode = FullDocument.UPDATE_LOOKUP;

	// Lifecycle.
	// Written with the write lock held by start() and stop() (a forced stop: read lock and `forcedStop`); volatile
	// because isRunning() reads it without lock.
	private volatile boolean running = false;
	// Number of the current run, from a start() to the stop() that ends it. Incremented by start() with the write lock
	// held, before it creates the workers of the run; read with the lock held (either side). A stop applies to the run
	// it read only: start() decides the stop of a change of mode before it takes the write lock (see stopInternal()).
	// The lock orders it; an AtomicLong only makes the increment atomic on its own, which SpotBugs checks.
	private final AtomicLong generation = new AtomicLong(NO_RUN);
	// Guards the fields above that say so. Write side: every change of state, except the clearing of a stop() that gave
	// up waiting for a listener. Read side: notifyChange(), on the worker threads; readState() and askToStop(), which
	// take it without queuing for a few reads and the request to the workers to stop; and that forced stop, which clears
	// the state under it with `forcedStop` held (see stop()). Non-fair: a writer waiting at the head of the queue also holds back new
	// readers (but not tryLock()), which is why every writer waits for a bounded time.
	private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
	// Workers whose notifyChange() dispatches an event (past its first check, read lock held): added and removed by
	// notifyChange() on the worker thread, read without lock to name the collections whose listeners hold the lock.
	private final Set<ChangeStreamWorker> dispatching = ConcurrentHashMap.newKeySet();
	// Serializes the stops that gave up waiting for a listener: they hold the read lock only, which does not exclude
	// one another.
	private final Object forcedStop = new Object();

	// Statistics.
	// Incremented by notifyChange() on the thread of the worker that delivers the event, with the read lock held;
	// read by getTotalEventsProcessed(). Atomic, so it needs no lock. Never reset, not even by stop().
	private final AtomicLong totalEventsProcessed = new AtomicLong(0);

	/**
	 * Private constructor to enforce singleton pattern.
	 */
	private ChangeNotificationManager() {
		// Singleton
	}

	/**
	 * Gets the singleton instance of the ChangeNotificationManager.
	 *
	 * @return The singleton instance
	 */
	public static ChangeNotificationManager getInstance() {
		return INSTANCE;
	}

	// ========== Lifecycle ==========

	/**
	 * Starts the Change Notification Manager and initializes the worker thread
	 * pool. After starting, workers will be created for all registered listeners.
	 *
	 * <p>
	 * This method must be called before the manager can process change events. It uses the
	 * {@code FullDocument.DEFAULT} mode, see {@link #start(MongoDatabase, FullDocument)}.
	 * </p>
	 *
	 * @param database The MongoDB database instance to watch for changes
	 * @throws IllegalArgumentException if database is null
	 * @throws IllegalStateException as {@link #start(MongoDatabase, FullDocument)}
	 */
	public void start(final MongoDatabase database) {
		start(database, FullDocument.DEFAULT);
	}

	/**
	 * Starts the Change Notification Manager with specified MongoDB database and mode.
	 * This method initializes the worker thread pool and starts the executor pool.
	 * The specified mode will be used globally for all collections.
	 *
	 * <p>
	 * When the manager is already running with the same mode, nothing happens (logged at DEBUG). When it runs
	 * with another mode, it is stopped first, exactly as by {@link #stop()} and without waiting for the lock before
	 * (the listeners still running are interrupted 5 s after the call, and left behind 5 s later if they ignore it),
	 * then restarted with the new mode: every listener, resume token and owned client is dropped. When listeners are
	 * already registered, it returns once the change streams of their collections are open (at most 10 s).
	 * </p>
	 *
	 * <p>
	 * Concurrent calls: the stop of a change of mode applies to the run this call read only; when another call stopped
	 * that run meanwhile, it stops nothing and reads the state again. Two {@code start(...)} with different modes called
	 * at the same time each start the manager at most once, and the mode of the last one to start wins: a
	 * {@code start(...)} with another mode may stop, listeners included, the run another caller has just started, as two
	 * calls made one after the other would.
	 * </p>
	 *
	 * @param database The MongoDB database instance to watch for changes
	 * @param mode The FullDocument mode to use for all collections
	 * @throws IllegalArgumentException if database or mode is null
	 * @throws IllegalStateException if called from a listener or a client filter (see
	 *             {@link ChangeNotificationListener}); when no mode change is needed and the listeners running do not
	 *             return within 10 s (nothing is changed then, see the class documentation); or when, after the stop of
	 *             a change of mode (its own, or one another call made first), it cannot take the lock to start again:
	 *             at once (about 10 s after the call) when listeners left behind by a stop still hold it, after 10 s
	 *             more otherwise. The message then says the state of the manager when it is thrown: stopped, its
	 *             listeners and positions forgotten, naming the collections of the listeners left behind; or started
	 *             again meanwhile by another call
	 */
	public void start(final MongoDatabase database, final FullDocument mode) {
		if (database == null) {
			throw new IllegalArgumentException("Database cannot be null");
		}
		if (mode == null) {
			throw new IllegalArgumentException("FullDocument mode cannot be null");
		}
		startInternal(database, mode, null);
	}

	/**
	 * Starts the manager on a database, owning {@code ownedClient} when it is not null.
	 *
	 * @return true when the manager was started (it then owns {@code ownedClient}), false when it was already
	 *         running with that mode (the caller keeps {@code ownedClient})
	 */
	private boolean startInternal(
			final MongoDatabase database,
			final FullDocument mode,
			final MongoClient ownedClient) {
		// Before the change of mode below, which stops the manager without taking the write lock first: called from a
		// listener, that stop would wait for the listener's own thread
		refuseInListener(START);
		// Set once this call has gone through the stop of a change of mode: from then on, a failure to start leaves the
		// manager stopped, and its exception says so
		boolean stopTried = false;
		boolean stoppedByThisCall = false;
		List<ChangeStreamWorker> started = null;
		while (started == null) {
			final RunState seen = readState();
			if (seen.running() && !mode.equals(seen.mode())) {
				// A change of mode stops the run first, exactly as stop() does and before taking the write lock: a
				// listener still running is interrupted instead of making this call give up. The stop applies to the
				// run read here only: when another call ended it meanwhile (and maybe started a new one), it does
				// nothing, and the state is read again
				LOGGER.info("ChangeNotificationManager is running with mode {} but requested mode is {}. Restarting"
						+ " with new mode.", seen.mode(), mode);
				stopTried = true;
				if (stopInternal(seen.generation())) {
					stoppedByThisCall = true;
				}
				continue;
			}
			if (stopTried) {
				lockToRestart(mode, stoppedByThisCall);
			} else {
				lockForChange(START);
			}
			try {
				if (!this.running) {
					this.database = database;
					this.ownedMongoClient = ownedClient;
					this.globalFullDocumentMode = mode;
					this.executorService = Executors.newCachedThreadPool();
					// Before the workers of the run are created
					this.generation.incrementAndGet();
					this.running = true;

					// Start workers for all registered collections
					started = startAllWorkers();

					LOGGER.info("ChangeNotificationManager started with mode: {}", mode);
				} else if (this.globalFullDocumentMode.equals(mode)) {
					LOGGER.debug("ChangeNotificationManager is already running with mode {}", mode);
					return false;
				}
				// Otherwise the mode changed since it was read: read the state again, and stop that run
			} finally {
				this.lock.writeLock().unlock();
			}
		}
		// Outside the lock: a worker that already delivers events takes the read lock
		awaitStreamsOpen(started);
		return true;
	}

	/** What {@code start(...)} reads before it takes the write lock, in one hold of the read lock. */
	private record RunState(
			boolean running,
			FullDocument mode,
			long generation) {}

	/** Reads whether the manager runs, its mode and its run, in one hold of the read lock (taken without queuing). */
	private RunState readState() {
		lockReadNow();
		try {
			return new RunState(this.running, this.globalFullDocumentMode, this.generation.get());
		} finally {
			this.lock.readLock().unlock();
		}
	}

	/**
	 * Takes the read lock without queuing behind the writers that wait for it (they may wait for a listener that does
	 * not return): {@code tryLock()} is refused only while another thread holds the write lock, which a call of the
	 * manager does for the few milliseconds of a change of state, never while it waits for something, so the loop ends.
	 * The interrupt flag of the caller is cleared while it retries ({@code parkNanos} does not park with the flag set)
	 * and set again before it returns.
	 */
	private void lockReadNow() {
		boolean interrupted = false;
		try {
			while (!this.lock.readLock().tryLock()) {
				if (Thread.interrupted()) {
					interrupted = true;
				}
				LockSupport.parkNanos(RETRY_NANOS);
			}
		} finally {
			if (interrupted) {
				Thread.currentThread().interrupt();
			}
		}
	}

	/**
	 * Takes the write lock for a {@code start(...)} that went through the stop of a change of mode. The decision is
	 * taken from the state at the time: when the lock is not free, the manager is stopped and listeners still run, those
	 * listeners were left behind by a stop (they ignored its interrupt) and hold the read lock: waiting
	 * {@link #LOCK_TIMEOUT_MS} for them would be for nothing, so it fails at once. Otherwise it waits as any call does.
	 *
	 * @param mode the mode requested
	 * @param stoppedByThisCall whether this call stopped the run, or found it stopped by another call
	 * @throws IllegalStateException saying the state of the manager when it is thrown, when the lock cannot be taken
	 */
	private void lockToRestart(final FullDocument mode, final boolean stoppedByThisCall) {
		if (this.lock.writeLock().tryLock()) {
			return;
		}
		if (!this.running) {
			final List<String> leftBehind = dispatchingCollections();
			if (!leftBehind.isEmpty()) {
				throw new IllegalStateException(
						restartFailedPrefix(mode, stoppedByThisCall) + leftBehindMessage(leftBehind));
			}
		}
		try {
			lockForChange(START);
		} catch (final IllegalStateException e) {
			throw restartFailed(mode, stoppedByThisCall, e);
		}
	}

	/**
	 * The exception of a {@code start(...)} that went through the stop of a change of mode, then waited
	 * {@link #LOCK_TIMEOUT_MS} for the lock in vain. The message says the state of the manager when it is thrown.
	 */
	private IllegalStateException restartFailed(
			final FullDocument mode,
			final boolean stoppedByThisCall,
			final Exception cause) {
		final List<String> listeners = dispatchingCollections();
		final String state;
		if (this.running) {
			state = "another call started it again meanwhile, with mode " + this.globalFullDocumentMode
					+ ", and the change stream listeners of " + listeners + " did not return within " + LOCK_TIMEOUT_MS
					+ " ms. The manager runs; the listeners and resume positions it had before the stop are forgotten";
		} else if (!listeners.isEmpty()) {
			state = leftBehindMessage(listeners);
		} else {
			state = "the listeners that held it did not return within " + LOCK_TIMEOUT_MS
					+ " ms. The manager is now stopped, its listeners and resume positions are forgotten. Call start()"
					+ " again, and register the listeners again";
		}
		return new IllegalStateException(restartFailedPrefix(mode, stoppedByThisCall) + state, cause);
	}

	private static String restartFailedPrefix(final FullDocument mode, final boolean stoppedByThisCall) {
		return stoppedByThisCall
				? START + " stopped the manager to restart it with mode " + mode
						+ ", then could not take its lock to start it again: "
				: START + " was about to stop the manager to restart it with mode " + mode
						+ ", found it stopped by another call, then could not take its lock to start it: ";
	}

	private static String leftBehindMessage(final List<String> leftBehind) {
		return "the change stream listeners of " + leftBehind + ", left behind by a stop because they ignored its"
				+ " interrupt, still run and hold it. The manager is now stopped, its listeners and resume positions are"
				+ " forgotten. Call start() again, and register the listeners again, once those listeners have returned";
	}

	/**
	 * Starts the Change Notification Manager with default configuration from environment.
	 * Uses DbConfig from environment variables and DEFAULT FullDocument mode.
	 *
	 * @throws DataAccessException if database configuration fails
	 * @throws IllegalStateException as {@link #start(DbConfig, FullDocument)}
	 */
	public void start() throws DataAccessException {
		start(new DbConfig());
	}

	/**
	 * Starts the Change Notification Manager with specified DbConfig.
	 * Uses DEFAULT FullDocument mode.
	 *
	 * @param dbConfig The database configuration to use
	 * @throws DataAccessException if database connection fails
	 * @throws IllegalArgumentException if dbConfig is null
	 * @throws IllegalStateException as {@link #start(DbConfig, FullDocument)}
	 */
	public void start(final DbConfig dbConfig) throws DataAccessException {
		start(dbConfig, FullDocument.DEFAULT);
	}

	/**
	 * Starts the Change Notification Manager with specified DbConfig and mode.
	 * Creates a MongoClient from the provided configuration, owned by the manager until {@link #stop()}. If the
	 * manager is already running with the same mode, that new client is closed and the manager keeps its own;
	 * with another mode, the manager is stopped and restarted as in {@link #start(MongoDatabase, FullDocument)}.
	 *
	 * @param dbConfig The database configuration to use
	 * @param mode The FullDocument mode to use for all collections
	 * @throws DataAccessException if database connection fails
	 * @throws IllegalArgumentException if dbConfig or mode is null
	 * @throws IllegalStateException if called from a listener or a client filter (see
	 *             {@link ChangeNotificationListener}), before any client is created; or in the cases of
	 *             {@link #start(MongoDatabase, FullDocument)} (the new client is closed then): without a mode change,
	 *             the listeners running do not return within 10 s (nothing else is changed), or a listener left
	 *             behind by the stop of a mode change holds the lock (the manager is stopped)
	 */
	public void start(final DbConfig dbConfig, final FullDocument mode) throws DataAccessException {
		if (dbConfig == null) {
			throw new IllegalArgumentException("DbConfig cannot be null");
		}
		if (mode == null) {
			throw new IllegalArgumentException("FullDocument mode cannot be null");
		}
		// Before the client is created, and outside the catch below, which would report it as a connection failure
		refuseInListener(START);

		MongoClient mongoClient = null;
		boolean owned = false;
		try {
			final MongoDatabase databaseTmp;
			try {
				mongoClient = createMongoClient(dbConfig);
				databaseTmp = mongoClient.getDatabase(dbConfig.getDbName());
			} catch (final Exception e) {
				throw new DataAccessException("Failed to connect to MongoDB: " + e.getMessage());
			}
			// The client is handed over under the lock: a running manager keeps the client it owns. Outside the catch
			// above: a manager whose listeners hold its lock is not a failure to connect
			owned = startInternal(databaseTmp, mode, mongoClient);
		} finally {
			if (!owned && mongoClient != null) {
				mongoClient.close();
			}
		}
	}

	/**
	 * Creates a MongoClient from the provided DbConfig.
	 * Uses the same connection URL format as DbIoMongo for consistency.
	 *
	 * @param dbConfig The database configuration
	 * @return A configured MongoClient instance
	 */
	private MongoClient createMongoClient(final DbConfig dbConfig) {
		// Build URL like DbIoMongo does, with proper authentication
		final String url = dbConfig.getUrl();
		final ConnectionString connectionString = new ConnectionString(url);
		final MongoClientSettings clientSettings = MongoClientSettings.builder().applyConnectionString(connectionString)
				.build();
		return MongoClients.create(clientSettings);
	}

	/**
	 * Stops the Change Notification Manager and shuts down all worker threads.
	 * This method gracefully stops all change stream workers and waits for them to
	 * complete.
	 *
	 * <p>
	 * The shutdown process, timed from the call:
	 * </p>
	 * <ol>
	 * <li>Asks every worker to stop: from then on, an event a worker reads is not dispatched</li>
	 * <li>Waits for the listeners running to return (they hold the lock), then clears the workers, listeners and
	 * resume tokens, and waits for every worker to end: a worker ends when its current {@code getMore} returns (at
	 * most the server's await time, 1 s by default)</li>
	 * <li>Interrupts the workers still running 5 s after the call (a listener that does not return, blocked in an
	 * interruptible call; a worker in a {@code getMore}), and waits until 10 s after the call: a listener still running
	 * then is left behind (one error names its collection). The other workers get at least 1 s more to end once the
	 * state is cleared, then one more error names the ones still running</li>
	 * <li>Closes the MongoClient the manager owns</li>
	 * </ol>
	 *
	 * <p>
	 * It waits 10 s at most for the listeners, whatever they do, and the run current at its call is always stopped when
	 * it returns (a call of the manager holds the lock only for the few milliseconds of a change of state: at the 10 s
	 * mark the stop takes it as soon as it is free). That is not a bound on the whole call: up to 1 s more for the
	 * workers to end, and the time to close an owned client, come on top. A run started meanwhile by another call,
	 * after another {@code stop()} ended this one, is not stopped. A caller whose thread is interrupted (before or during
	 * the call) still gets the manager stopped, but does not wait for the workers to end: they are interrupted, and end
	 * on their own; the interrupt flag stays set. A listener interrupted by the stop gets the
	 * interrupt flag of its thread (or an {@link InterruptedException} in a wait); once it returns, the event is
	 * dispatched to no further listener, and its position is not recorded. A listener that ignores the interrupt
	 * (an uninterruptible I/O, a loop on the wait) is left behind 10 s after the call: the manager is stopped
	 * without it (an error names its collection), it dispatches nothing more once it returns, but until it returns
	 * it keeps the manager's lock: every other call that changes the manager, a new {@code start(...)} included,
	 * gives up after 10 s with an {@link IllegalStateException}. In every case the stop forgets the resume tokens:
	 * the event that was being dispatched is not delivered again, and a later start begins when its streams open.
	 * </p>
	 *
	 * <p>
	 * After stopping, the manager can be restarted by calling start() again: the workers of the stopped
	 * manager have ended (except one left behind in a listener, see above), and none of them dispatches an event to
	 * the listeners of the new start. If the manager is not running, this method logs a warning and returns without
	 * action. If another call stops the run first (a {@code stop()} running at the same time, or the stop of a
	 * {@code start(...)} that changes the mode), this one logs at DEBUG and returns as soon as it sees it, without
	 * waiting for the workers of that other call.
	 * </p>
	 *
	 * <p>
	 * A listener cannot stop the manager: the stop would wait for the listener's own worker to end. Called from a
	 * listener or a client filter, it throws an {@link IllegalStateException} (see {@link ChangeNotificationListener}).
	 * </p>
	 *
	 * @throws IllegalStateException if called from a listener or a client filter (it never throws for a listener that
	 *             does not return)
	 */
	public void stop() {
		refuseInListener(STOP);
		// The listeners left behind, if any, are named by the error stopInternal() logs
		stopInternal(ANY_RUN);
	}

	/**
	 * The body of {@link #stop()}, after the listener check, and the stop of a {@code start(...)} that changes the mode.
	 * Stops one run of the manager: the one numbered {@code expected}, or the one current at the call for
	 * {@link #ANY_RUN}. Each step that acts on the run checks, with a lock held, that it is still the current one: a run
	 * that another call ended meanwhile, and the run that call may have started after it, are left alone.
	 *
	 * @param expected the run to stop, or {@link #ANY_RUN}
	 * @return true when this call stopped the run; false when it was not running (any more): another call stopped it
	 */
	private boolean stopInternal(final long expected) {
		final long begin = System.nanoTime();
		final long interruptAt = begin + TimeUnit.MILLISECONDS.toNanos(STOP_TIMEOUT_MS);
		final long giveUpAt = interruptAt + TimeUnit.MILLISECONDS.toNanos(STOP_AFTER_INTERRUPT_TIMEOUT_MS);
		final Set<ChangeStreamWorker> stopping = new LinkedHashSet<>();
		// Asked before the write lock: a worker drops the events it reads from now on (notifyChange() checks it), so
		// the readers that keep the lock from the stop are the listeners already running
		final long run = askToStop(stopping, expected);
		if (run == NO_RUN) {
			if (expected == ANY_RUN) {
				LOGGER.warn("ChangeNotificationManager is not running");
			} else {
				logStoppedByAnotherCall(expected);
			}
			return false;
		}
		boolean interrupted = false;
		boolean locked = tryLockWriteUntil(interruptAt);
		if (!locked) {
			// A worker started meanwhile in the same run, by a call that got the lock first, is asked too
			if (askToStop(stopping, run) == NO_RUN) {
				// Another call ended the run meanwhile; it waits for its listeners itself
				logStoppedByAnotherCall(run);
				return false;
			}
			LOGGER.warn(
					"ChangeNotificationManager.stop() has waited {} ms for the change stream listeners of {} to"
							+ " return, interrupting the workers of {}",
					STOP_TIMEOUT_MS, dispatchingCollections(), runningCollections(stopping));
			interruptAll(stopping);
			interrupted = true;
			locked = tryLockWriteUntil(giveUpAt);
		}
		final Set<ChangeStreamWorker> leftBehind = new HashSet<>();
		final Stopped stopped;
		if (locked) {
			try {
				stopped = stopState(stopping, run);
			} finally {
				this.lock.writeLock().unlock();
			}
		} else {
			stopped = stopWithoutWaiting(stopping, leftBehind, run);
		}
		if (stopped == null) {
			logStoppedByAnotherCall(run);
			return false;
		}
		// Outside the lock: a stopping worker may be waiting for the read lock to dispatch an event (which
		// notifyChange then drops). The next start() does not touch anything this run still uses. The workers left
		// behind are not waited for: the error of stopWithoutWaiting() names them. The others get a real delay to end
		// even when the stop got here at its last deadline: a healthy worker may still be closing its stream
		final Set<ChangeStreamWorker> awaited = new LinkedHashSet<>(stopping);
		awaited.removeAll(leftBehind);
		final long workersEndAt = Math.max(giveUpAt,
				System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WORKERS_END_GRACE_MS));
		awaitWorkersEnd(stopped.executor(), awaited, interrupted, interruptAt, workersEndAt);

		// Close owned MongoClient if we created one, once its workers no longer use it
		if (stopped.client() != null) {
			stopped.client().close();
		}

		LOGGER.info("ChangeNotificationManager stopped in {} ms",
				TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin));
		return true;
	}

	/**
	 * The log of a stop that finds the run it was to stop already ended by another call, for {@code stop()} and for the
	 * stop of a change of mode alike: DEBUG, since the other call logs the stop, and the manager may run a newer run.
	 */
	private static void logStoppedByAnotherCall(final long run) {
		LOGGER.debug(
				"ChangeNotificationManager: the run {} to stop was stopped by another call meanwhile; nothing left to"
						+ " stop (the manager may run a newer run)",
				run);
	}

	/**
	 * Clears the state of the manager once {@code stop()} gave up waiting for the write lock: listeners that ignored
	 * the interrupt hold the read lock. Takes whichever lock is free first, without queuing: {@code tryLock()} does not
	 * wait behind the writers queued (calls that wait for those listeners too), and the read lock shuts every other
	 * change of the manager out as the write lock would: only the listeners left behind run along, and their worker,
	 * removed here, dispatches nothing more. Both are refused only while another thread holds the write lock, and a
	 * call of the manager holds it for the few milliseconds of a change of state, never while waiting for anything:
	 * the loop tries again until one of them is free, so the stop never gives up and never leaves a half-stopped
	 * manager. The interrupt flag of the caller is cleared while it retries ({@code parkNanos} does not park with the
	 * flag set) and set again before it returns.
	 *
	 * @param stopping the workers asked to stop
	 * @param leftBehind receives the workers whose listener still runs, left behind
	 * @param run the run to stop
	 * @return what remains to close, null when that run is no longer the current one (another call stopped it)
	 */
	private Stopped stopWithoutWaiting(
			final Set<ChangeStreamWorker> stopping,
			final Set<ChangeStreamWorker> leftBehind,
			final long run) {
		boolean interrupted = false;
		try {
			while (true) {
				if (this.lock.writeLock().tryLock()) {
					// The listeners returned at the last moment
					try {
						return stopState(stopping, run);
					} finally {
						this.lock.writeLock().unlock();
					}
				}
				if (this.lock.readLock().tryLock()) {
					try {
						return stopStateForced(stopping, leftBehind, run);
					} finally {
						this.lock.readLock().unlock();
					}
				}
				if (Thread.interrupted()) {
					interrupted = true;
				}
				LockSupport.parkNanos(RETRY_NANOS);
			}
		} finally {
			if (interrupted) {
				Thread.currentThread().interrupt();
			}
		}
	}

	/**
	 * {@link #stopState} with the read lock held: the listeners still running are left behind. Called by
	 * {@link #stopWithoutWaiting}.
	 */
	private Stopped stopStateForced(
			final Set<ChangeStreamWorker> stopping,
			final Set<ChangeStreamWorker> leftBehind,
			final long run) {
		synchronized (this.forcedStop) {
			final Stopped stopped = stopState(stopping, run);
			if (stopped != null) {
				leftBehind.addAll(this.dispatching);
				// Empty when the listeners returned between the tryLock() and here: the stop is then an ordinary one
				if (!leftBehind.isEmpty()) {
					LOGGER.error(
							"ChangeNotificationManager.stop() gave up waiting for the change stream listeners of {}, {} ms"
									+ " after their interrupt: they ignore it. The manager is stopped without them; they"
									+ " keep their thread and dispatch nothing more once they return, but until then every"
									+ " call that changes the manager, start() included, gives up after {} ms",
							collectionsOf(leftBehind), STOP_AFTER_INTERRUPT_TIMEOUT_MS, LOCK_TIMEOUT_MS);
				}
			}
			return stopped;
		}
	}

	private static List<String> collectionsOf(final Set<ChangeStreamWorker> workers) {
		final List<String> collections = new ArrayList<>();
		for (final ChangeStreamWorker worker : workers) {
			collections.add(worker.getCollectionName());
		}
		Collections.sort(collections);
		return collections;
	}

	/** What {@link #stop()} still closes once the state of the manager is cleared. */
	private record Stopped(
			ExecutorService executor,
			MongoClient client) {}

	/**
	 * Clears the state of a running manager: stops its workers, forgets its workers, listeners and resume tokens. Called
	 * by {@link #stop()} with the write lock held, or with the read lock and {@code forcedStop} held when listeners
	 * ignored the interrupt: the read lock shuts the other changes of the manager out all the same, and those listeners,
	 * whose worker is removed here, call no further listener ({@code notifyChange()} checks it before each one).
	 *
	 * @param stopping receives the workers stopped
	 * @param run the run to stop
	 * @return what remains to close, null when that run is no longer the current one (another call stopped it, and
	 *         maybe started a new run: that one is left alone)
	 */
	private Stopped stopState(final Set<ChangeStreamWorker> stopping, final long run) {
		if (!this.running || this.generation.get() != run) {
			return null;
		}
		this.running = false;

		// Stop all workers. The positions stopWorkerForCollection() saves are dropped below: a stop forgets them
		stopping.addAll(this.workers.values());
		for (final String collectionName : new HashSet<>(this.workers.keySet())) {
			stopWorkerForCollection(collectionName);
		}
		final ExecutorService executor = this.executorService;

		// Clear all state
		this.workers.clear();
		this.collectionListeners.clear();
		this.globalListeners.clear();
		this.resumeTokens.clear();
		this.database = null;

		final MongoClient client = this.ownedMongoClient;
		this.ownedMongoClient = null;

		// Reset global mode to UPDATE_LOOKUP for next test
		this.globalFullDocumentMode = FullDocument.UPDATE_LOOKUP;
		return new Stopped(executor, client);
	}

	/**
	 * Asks the workers of a run to stop, if it is still the current one, and adds them to {@code stopping}. Under the
	 * read lock, taken without queuing (the listeners running may keep the writers waiting): no run begins while it is
	 * held, so the workers asked all belong to the run checked.
	 *
	 * @param stopping receives the workers asked
	 * @param expected the run to stop, or {@link #ANY_RUN} for the current one
	 * @return the run asked to stop, {@link #NO_RUN} when the manager does not run it (any more)
	 */
	private long askToStop(final Set<ChangeStreamWorker> stopping, final long expected) {
		lockReadNow();
		try {
			final long current = this.generation.get();
			if (!this.running || (expected != ANY_RUN && current != expected)) {
				return NO_RUN;
			}
			for (final ChangeStreamWorker worker : this.workers.values()) {
				stopping.add(worker);
				worker.stop();
			}
			return current;
		} finally {
			this.lock.readLock().unlock();
		}
	}

	private static void interruptAll(final Set<ChangeStreamWorker> stopping) {
		for (final ChangeStreamWorker worker : stopping) {
			worker.interrupt();
		}
	}

	/** The collections whose worker dispatches an event now: their listeners hold the read lock. */
	private List<String> dispatchingCollections() {
		final List<String> collections = new ArrayList<>();
		for (final ChangeStreamWorker worker : this.dispatching) {
			collections.add(worker.getCollectionName());
		}
		Collections.sort(collections);
		return collections;
	}

	private static List<String> runningCollections(final Set<ChangeStreamWorker> stopping) {
		final List<String> collections = new ArrayList<>();
		for (final ChangeStreamWorker worker : stopping) {
			if (!worker.hasEnded()) {
				collections.add(worker.getCollectionName());
			}
		}
		return collections;
	}

	/**
	 * Waits for the workers of a stopped manager to end, interrupts the ones still running at {@code interruptAt}
	 * unless {@code stop()} already did, and reports the ones still running at {@code giveUpAt}.
	 */
	private static void awaitWorkersEnd(
			final ExecutorService executor,
			final Set<ChangeStreamWorker> stopping,
			final boolean interrupted,
			final long interruptAt,
			final long giveUpAt) {
		executor.shutdown();
		try {
			List<String> running = workersStillRunning(stopping, interrupted ? giveUpAt : interruptAt);
			if (!running.isEmpty() && !interrupted) {
				LOGGER.warn("{} change stream worker(s) still running {} ms after stop(), interrupting them: {}",
						running.size(), STOP_TIMEOUT_MS, running);
				interruptAll(stopping);
				running = workersStillRunning(stopping, giveUpAt);
			}
			if (!running.isEmpty()) {
				LOGGER.error(
						"{} change stream worker(s) still running after stop() and an interrupt (they dispatch no more"
								+ " event but keep their thread, and their connection or the listener they run): {}",
						running.size(), running);
			}
		} catch (final InterruptedException e) {
			interruptAll(stopping);
			Thread.currentThread().interrupt();
		}
	}

	/**
	 * Waits, until {@code deadline} ({@link System#nanoTime()}) at most, for the workers to end.
	 *
	 * @return the collections whose worker is still running
	 */
	private static List<String> workersStillRunning(final Set<ChangeStreamWorker> workers, final long deadline)
			throws InterruptedException {
		final List<String> running = new ArrayList<>();
		for (final ChangeStreamWorker worker : workers) {
			if (!worker.awaitEnd(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) {
				running.add(worker.getCollectionName());
			}
		}
		return running;
	}

	/**
	 * Waits, at most {@link #STREAM_OPEN_TIMEOUT_MS} in all, until the change streams of the workers are open,
	 * and warns about the ones that are not: a write made before such a stream opens is not notified. Must be
	 * called without holding the lock.
	 */
	private static void awaitStreamsOpen(final List<ChangeStreamWorker> workers) {
		if (workers.isEmpty()) {
			return;
		}
		final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(STREAM_OPEN_TIMEOUT_MS);
		try {
			for (final ChangeStreamWorker worker : workers) {
				final boolean open = worker.awaitStreamOpen(Math.max(0, deadline - System.nanoTime()),
						TimeUnit.NANOSECONDS);
				if (!open && !worker.isStopRequested()) {
					LOGGER.warn(
							"Change stream of collection {} not open (it failed, or is still opening after {} ms): a write"
									+ " made before it opens is not notified",
							worker.getCollectionName(), STREAM_OPEN_TIMEOUT_MS);
				}
			}
		} catch (final InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	/**
	 * Checks if the Change Notification Manager is currently running.
	 *
	 * @return true if the manager is started and processing events, false
	 *         otherwise
	 */
	public boolean isRunning() {
		return this.running;
	}

	/**
	 * Check if a collection is being watched
	 *
	 * @param collectionName The collection name
	 * @return true if the collection has an active worker
	 */
	public boolean isWatching(final String collectionName) {
		return this.workers.containsKey(collectionName);
	}

	// ========== Collection Watch Configuration ==========

	/**
	 * Starts watching one or more collections for changes. Workers will be created
	 * for the specified collections if the manager is running.
	 *
	 * <p>
	 * Note: You still need to register listeners to actually receive events. This
	 * method only starts the workers. When the manager is running, it returns once their change
	 * streams are open (at most 10 s in all: they open in parallel).
	 * </p>
	 *
	 * <p>
	 * The call is all or nothing: every name is checked before any worker is created, and the lock is taken once for all
	 * of them, so an invalid name or a lock not obtained in time leaves every collection of the call unwatched.
	 * </p>
	 *
	 * @param collectionNames One or more collection names to watch
	 * @throws NullPointerException if a name is null, before any collection is watched
	 * @throws IllegalArgumentException if a name is not a valid collection name (empty), before any collection is
	 *             watched
	 * @throws IllegalStateException if called from a listener or a client filter (see
	 *             {@link ChangeNotificationListener}), or when the listeners running do not return within 10 s (no
	 *             collection is watched then)
	 */
	public void watchCollection(final String... collectionNames) {
		refuseInListener(WATCH_COLLECTION);
		watchCollectionInternal(WATCH_COLLECTION, List.of(collectionNames), null);
	}

	/**
	 * Stops watching a collection. The worker for this collection will be stopped
	 * and removed.
	 *
	 * <p>
	 * Listeners registered for this collection will remain registered but will not
	 * receive events until the collection is watched again.
	 * </p>
	 *
	 * @param collectionName The collection name to stop watching
	 * @throws IllegalStateException if called from a listener or a client filter (see
	 *             {@link ChangeNotificationListener}), or when the listeners running do not return within 10 s (nothing is
	 *             changed then)
	 */
	public void unwatchCollection(final String collectionName) {
		lockForChange(UNWATCH_COLLECTION);
		try {
			stopWorkerForCollection(collectionName);
			this.collectionPipelines.remove(collectionName);
			LOGGER.info("Unwatched collection: {}", collectionName);
		} finally {
			this.lock.writeLock().unlock();
		}
	}

	/**
	 * Starts watching all non-system collections in the database. System
	 * collections (those starting with "system.") are automatically excluded.
	 *
	 * <p>
	 * This is a convenience method that discovers all collections in the database
	 * and starts watching them. Use with caution in databases with many
	 * collections.
	 * </p>
	 *
	 * @throws IllegalStateException if the manager is not started, or if called from a listener or a client filter
	 *             (see {@link ChangeNotificationListener}), or when the listeners running do not return within 10 s (no
	 *             collection is watched then: the call is all or nothing)
	 */
	public void watchAllCollections() {
		// Before the collections are listed
		refuseInListener(WATCH_ALL_COLLECTIONS);
		if (this.database == null) {
			throw new IllegalStateException("Manager not started - call start() first");
		}

		// Listed outside the lock (a request to the server), watched with one hold of the lock
		final List<String> collections = new ArrayList<>();
		for (final String collectionName : this.database.listCollectionNames()) {
			if (!collectionName.startsWith("system.")) {
				collections.add(collectionName);
			}
		}
		watchCollectionInternal(WATCH_ALL_COLLECTIONS, collections, null);
	}

	/**
	 * Stops watching all collections. All workers will be stopped and removed.
	 *
	 * <p>
	 * Listeners will remain registered but will not receive events until
	 * collections are watched again.
	 * </p>
	 *
	 * @throws IllegalStateException if called from a listener or a client filter (see
	 *             {@link ChangeNotificationListener}), or when the listeners running do not return within 10 s (nothing is
	 *             changed then)
	 */
	public void unwatchAllCollections() {
		lockForChange(UNWATCH_ALL_COLLECTIONS);
		try {
			final Set<String> collections = new HashSet<>(this.workers.keySet());
			for (final String collectionName : collections) {
				unwatchCollection(collectionName);
			}
		} finally {
			this.lock.writeLock().unlock();
		}
	}

	/**
	 * Gets the set of all currently watched collection names.
	 *
	 * @return An unmodifiable set of collection names that have active workers
	 */
	public Set<String> getWatchedCollections() {
		return Collections.unmodifiableSet(this.workers.keySet());
	}

	/**
	 * Creates a builder for advanced collection watch configuration with
	 * server-side filtering.
	 *
	 * <p>
	 * Use this method when you need server-side filtering via aggregation
	 * pipelines. For client-side filtering, use createListenerBuilder() instead.
	 * </p>
	 *
	 * <p>
	 * Example:
	 * </p>
	 *
	 * <pre>
	 * manager.watch("users").fullDocument(FullDocument.UPDATE_LOOKUP).onlyUpdates().whenFieldUpdated("email")
	 * 		.start();
	 * </pre>
	 *
	 * @param collectionName The collection name to watch
	 * @return A CollectionWatchBuilder for fluent configuration
	 * @see CollectionWatchBuilder
	 */
	public CollectionWatchBuilder watch(final String collectionName) {
		return new CollectionWatchBuilder(this, collectionName);
	}

	// ========== Listener Registration ==========

	/**
	 * Register a global listener (all collections)
	 *
	 * @param listener The listener
	 * @throws IllegalStateException if called from a listener or a client filter (see
	 *             {@link ChangeNotificationListener}), or when the listeners running do not return within 10 s (nothing
	 *             is changed then), like every {@code registerListener(...)}
	 */
	public void registerListener(final ChangeNotificationListener listener) {
		registerListenerInternal(REGISTER_LISTENER, listener, null, null, null);
	}

	/**
	 * Register a global listener with specific mode: <b>the mode is ignored</b>.
	 *
	 * <p>
	 * The FullDocument mode is global, chosen by {@link #start(MongoDatabase, FullDocument)}. A
	 * mode given here is ignored (a warning is logged).
	 * </p>
	 *
	 * @param listener The listener
	 * @param mode FullDocument mode (ignored)
	 * @deprecated the mode is ignored (removed with the next minor version); use {@link #registerListener(ChangeNotificationListener)} and
	 *             choose the mode once with {@link #start(MongoDatabase, FullDocument)}.
	 */
	@Deprecated(since = "0.51.0", forRemoval = true)
	public void registerListener(final ChangeNotificationListener listener, final FullDocument mode) {
		registerListenerInternal(REGISTER_LISTENER, listener, null, mode, null);
	}

	/**
	 * Creates a builder for registering a global listener with filtering options.
	 * The listener must call {@code .register()} on the returned builder to
	 * complete registration.
	 *
	 * @param listener The listener
	 * @return Builder for filter configuration
	 */
	public ListenerRegistrationBuilder createListenerBuilder(final ChangeNotificationListener listener) {
		return new ListenerRegistrationBuilder(this, listener, null);
	}

	/**
	 * Register a listener for a specific collection
	 *
	 * @param listener The listener
	 * @param collectionName Collection name
	 * @throws IllegalStateException if called from a listener or a client filter (see
	 *             {@link ChangeNotificationListener}), or when the listeners running do not return within 10 s (nothing
	 *             is changed then)
	 */
	public void registerListener(final ChangeNotificationListener listener, final String collectionName) {
		registerListenerInternal(REGISTER_LISTENER, listener, Set.of(collectionName), null, null);
	}

	/**
	 * Register a listener for a specific collection with mode: <b>the mode is ignored</b>.
	 *
	 * <p>
	 * The FullDocument mode is global, chosen by {@link #start(MongoDatabase, FullDocument)}. A
	 * mode given here is ignored (a warning is logged).
	 * </p>
	 *
	 * @param listener The listener
	 * @param collectionName Collection name
	 * @param mode FullDocument mode (ignored)
	 * @deprecated the mode is ignored (removed with the next minor version); use {@link #registerListener(ChangeNotificationListener, String)}
	 *             and choose the mode once with {@link #start(MongoDatabase, FullDocument)}.
	 */
	@Deprecated(since = "0.51.0", forRemoval = true)
	public void registerListener(
			final ChangeNotificationListener listener,
			final String collectionName,
			final FullDocument mode) {
		registerListenerInternal(REGISTER_LISTENER, listener, Set.of(collectionName), mode, null);
	}

	/**
	 * Creates a builder for registering a listener for a specific collection with
	 * filtering options. The listener must call {@code .register()} on the
	 * returned builder to complete registration.
	 *
	 * @param listener The listener
	 * @param collectionName Collection name
	 * @return Builder for filter configuration
	 */
	public ListenerRegistrationBuilder createListenerBuilder(
			final ChangeNotificationListener listener,
			final String collectionName) {
		return new ListenerRegistrationBuilder(this, listener, Set.of(collectionName));
	}

	/**
	 * Register a listener for multiple collections
	 *
	 * @param listener The listener
	 * @param collectionNames Collection names
	 * @throws IllegalStateException if called from a listener or a client filter (see
	 *             {@link ChangeNotificationListener}), or when the listeners running do not return within 10 s (nothing
	 *             is changed then)
	 */
	public void registerListener(final ChangeNotificationListener listener, final Set<String> collectionNames) {
		registerCollectionListener(listener, collectionNames, null);
	}

	/**
	 * Register a listener for multiple collections with mode: <b>the mode is ignored</b>.
	 *
	 * <p>
	 * The FullDocument mode is global, chosen by {@link #start(MongoDatabase, FullDocument)}. A
	 * mode given here is ignored (a warning is logged).
	 * </p>
	 *
	 * @param listener The listener
	 * @param collectionNames Collection names
	 * @param mode FullDocument mode (ignored)
	 * @deprecated the mode is ignored (removed with the next minor version); use {@link #registerListener(ChangeNotificationListener, Set)}
	 *             and choose the mode once with {@link #start(MongoDatabase, FullDocument)}.
	 */
	@Deprecated(since = "0.51.0", forRemoval = true)
	public void registerListener(
			final ChangeNotificationListener listener,
			final Set<String> collectionNames,
			final FullDocument mode) {
		registerCollectionListener(listener, collectionNames, mode);
	}

	/**
	 * Registers a listener on the given collections. An empty set registers nothing (it does NOT make the
	 * listener global, unlike {@link #registerListenerInternal}).
	 */
	private void registerCollectionListener(
			final ChangeNotificationListener listener,
			final Set<String> collectionNames,
			final FullDocument mode) {
		// Refused from a listener whatever the set, like the other registerListener(...)
		refuseInListener(REGISTER_LISTENER);
		if (collectionNames == null || collectionNames.isEmpty()) {
			LOGGER.warn("Listener registered on an empty set of collections: nothing registered");
			return;
		}
		registerListenerInternal(REGISTER_LISTENER, listener, collectionNames, mode, null);
	}

	/**
	 * Logs a warning when a caller passes a FullDocument mode for a listener or a watch: per-listener modes
	 * are not supported (one worker per collection), only the mode given to {@code start()} counts. The
	 * warning is logged as soon as a mode is passed, before or after {@code start()}.
	 *
	 * @param mode the requested mode, {@code null} when none was requested
	 */
	private static void warnIgnoredMode(final FullDocument mode) {
		if (mode != null) {
			LOGGER.warn("FullDocument mode {} requested for a listener or a watch is IGNORED: only the mode passed to"
					+ " start() counts", mode);
		}
	}

	/**
	 * Creates a builder for registering a listener for multiple collections with
	 * filtering options. The listener must call {@code .register()} on the
	 * returned builder to complete registration.
	 *
	 * @param listener The listener
	 * @param collectionNames Collection names
	 * @return Builder for filter configuration
	 */
	public ListenerRegistrationBuilder createListenerBuilder(
			final ChangeNotificationListener listener,
			final Set<String> collectionNames) {
		return new ListenerRegistrationBuilder(this, listener, collectionNames);
	}

	/**
	 * Internal registration with all parameters (called by builder). The mode is ignored (a warning
	 * is logged as soon as one is passed).
	 *
	 * @param method the public method called, named by the exception thrown when it is called from a listener
	 */
	void registerListenerInternal(
			final String method,
			final ChangeNotificationListener listener,
			final Set<String> collectionNames,
			final FullDocument mode,
			final Predicate<ChangeEvent> clientFilter) {
		refuseInListener(method);
		warnIgnoredMode(mode);
		final List<ChangeStreamWorker> toAwait = new ArrayList<>();
		lockForChange(method);
		try {
			final ListenerRegistration registration = new ListenerRegistration(listener, clientFilter);

			if (collectionNames == null || collectionNames.isEmpty()) {
				// Global listener
				this.globalListeners.add(registration);
				LOGGER.info("Registered global listener with filter: {}", clientFilter != null);
			} else {
				// Collection-specific listener
				for (final String collectionName : collectionNames) {
					this.collectionListeners.computeIfAbsent(collectionName, k -> ConcurrentHashMap.newKeySet())
							.add(registration);

					// Auto-watch if manager is running and no worker exists
					if (this.running) {
						final ChangeStreamWorker worker = startWorkerForCollection(collectionName);
						if (worker != null) {
							toAwait.add(worker);
						}
					}
				}

				LOGGER.info("Registered listener for collections: {} with filter: {}", collectionNames,
						clientFilter != null);
			}
		} finally {
			this.lock.writeLock().unlock();
		}
		// A write made once the registration returns must reach the listener: wait for the streams to be open
		awaitStreamsOpen(toAwait);
	}

	/**
	 * Unregister a listener from all collections
	 *
	 * @param listener The listener to remove
	 * @throws IllegalStateException if called from a listener or a client filter (see
	 *             {@link ChangeNotificationListener}), or when the listeners running do not return within 10 s (nothing is
	 *             changed then)
	 */
	public void unregisterListener(final ChangeNotificationListener listener) {
		lockForChange(UNREGISTER_LISTENER);
		try {
			// Remove from global listeners
			this.globalListeners.removeIf(reg -> reg.getListener().equals(listener));

			// Remove from collection listeners
			for (final Set<ListenerRegistration> listeners : this.collectionListeners.values()) {
				listeners.removeIf(reg -> reg.getListener().equals(listener));
			}

			LOGGER.info("Unregistered listener");
		} finally {
			this.lock.writeLock().unlock();
		}
	}

	/**
	 * Unregister a listener from a specific collection
	 *
	 * @param listener The listener
	 * @param collectionName Collection name
	 * @throws IllegalStateException if called from a listener or a client filter (see
	 *             {@link ChangeNotificationListener}), or when the listeners running do not return within 10 s (nothing is
	 *             changed then)
	 */
	public void unregisterListener(final ChangeNotificationListener listener, final String collectionName) {
		lockForChange(UNREGISTER_LISTENER);
		try {
			final Set<ListenerRegistration> listeners = this.collectionListeners.get(collectionName);
			if (listeners != null) {
				listeners.removeIf(reg -> reg.getListener().equals(listener));
			}
			LOGGER.info("Unregistered listener from collection: {}", collectionName);
		} finally {
			this.lock.writeLock().unlock();
		}
	}

	/**
	 * Gets the total number of registered listeners (global and
	 * collection-specific).
	 *
	 * @return The count of all registered listeners
	 */
	public int getListenerCount() {
		int count = this.globalListeners.size();
		for (final Set<ListenerRegistration> listeners : this.collectionListeners.values()) {
			count += listeners.size();
		}
		return count;
	}

	// ========== Configuration ==========

	/**
	 * Sets the global FullDocument mode used by the workers started afterwards.
	 *
	 * <p>
	 * Running workers are not reconfigured: only the collections watched later use
	 * the new mode. {@code start(..., mode)} overwrites this value. Prefer passing
	 * the mode to {@link #start(MongoDatabase, FullDocument)}.
	 * </p>
	 *
	 * @param mode The default FullDocument mode (typically DEFAULT or
	 *            UPDATE_LOOKUP)
	 */
	public void setDefaultFullDocumentMode(final FullDocument mode) {
		this.globalFullDocumentMode = mode;
	}

	/**
	 * Gets the default FullDocument mode.
	 *
	 * @return The default mode
	 */
	public FullDocument getDefaultFullDocumentMode() {
		return this.globalFullDocumentMode;
	}

	// ========== Monitoring ==========

	/**
	 * Gets the status of all worker threads. This is useful for monitoring the
	 * health of the change stream system.
	 *
	 * @return An unmodifiable map of collection names to their worker statuses
	 *         (STARTING, RUNNING, RECONNECTING, ERROR, STOPPED)
	 */
	public Map<String, WorkerStatus> getWorkerStatuses() {
		final Map<String, WorkerStatus> statuses = new HashMap<>();
		for (final Map.Entry<String, ChangeStreamWorker> entry : this.workers.entrySet()) {
			statuses.put(entry.getKey(), entry.getValue().getStatus());
		}
		return Collections.unmodifiableMap(statuses);
	}

	/**
	 * Gets the effective FullDocument mode for each watched collection. It is the
	 * global mode (see {@link #getDefaultFullDocumentMode()}): the modes requested
	 * by the listeners are ignored.
	 *
	 * @return An unmodifiable map of collection names to their effective
	 *         FullDocument modes
	 */
	public Map<String, FullDocument> getCollectionModes() {
		final Map<String, FullDocument> modes = new HashMap<>();
		for (final String collectionName : this.workers.keySet()) {
			modes.put(collectionName, getDefaultFullDocumentMode());
		}
		return Collections.unmodifiableMap(modes);
	}

	/**
	 * Gets the total number of change events processed by all workers since the
	 * class was loaded: the counter is never reset, {@link #stop()} and a new
	 * {@code start(...)} included. An event read by a worker that was stopped is not counted.
	 *
	 * @return The total event count
	 */
	public long getTotalEventsProcessed() {
		return this.totalEventsProcessed.get();
	}

	/**
	 * Removes every listener, the global ones and the collection-specific ones, and nothing else. It is the way
	 * to reset the listeners between two tests.
	 *
	 * <p>
	 * The workers keep running, and so do the watched collections, their server-side pipelines and their resume
	 * tokens: a listener registered afterwards receives the events of the collections already watched, and no
	 * event is read again. To stop the workers too, use {@link #stop()}, which also forgets the listeners.
	 * </p>
	 *
	 * @throws IllegalStateException if called from a listener or a client filter (see
	 *             {@link ChangeNotificationListener}), or when the listeners running do not return within 10 s (nothing is
	 *             changed then)
	 */
	public void clearAllListeners() {
		refuseInListener(CLEAR_ALL_LISTENERS);
		LOGGER.info("Clearing all listeners...");
		lockForChange(CLEAR_ALL_LISTENERS);
		try {
			// Clear all listeners but keep workers running
			// This prevents re-reading events when new listeners are added
			this.globalListeners.clear();
			this.collectionListeners.clear();
		} finally {
			this.lock.writeLock().unlock();
		}
		LOGGER.info("All listeners cleared (workers kept running)");
	}

	// ========== Internal Methods ==========

	/**
	 * Refuses a call that changes the manager when the calling thread runs a listener or a client filter. Only
	 * {@code notifyChange()} takes the read lock, around them, so a read hold on this thread means it is inside one.
	 * A {@code ReentrantReadWriteLock} does not turn a read hold into a write hold: the call would wait for the read lock
	 * of its own thread to be released, forever, with the worker of the collection.
	 *
	 * @param method the public method called, named by the exception
	 * @throws IllegalStateException when the calling thread holds the read lock
	 */
	private void refuseInListener(final String method) {
		if (this.lock.getReadHoldCount() > 0) {
			throw new IllegalStateException(method + " cannot be called from a change stream listener or client filter:"
					+ " they run on the worker thread with the manager's read lock held, and this call needs its write"
					+ " lock, it would wait for its own thread forever. Hand the call to another thread and return, without"
					+ " waiting for that thread");
		}
	}

	/**
	 * Takes the write lock for a change of the manager, after {@link #refuseInListener(String)}, waiting at most
	 * {@link #LOCK_TIMEOUT_MS} for the listeners running to return. A thread that already holds the write lock takes it
	 * again (the lock is reentrant). The wait is bounded because the lock is not fair: while a writer waits at the head
	 * of its queue, no new reader gets in, so a listener that does not return would hold back the dispatch of every
	 * collection for as long as the call waits. An interrupt does not end the wait; the interrupt flag is set again
	 * once it is over.
	 *
	 * @param method the public method called, named by the exception
	 * @throws IllegalStateException when the calling thread runs a listener or a client filter, or when the write
	 *             lock cannot be taken in time (nothing is changed then)
	 */
	private void lockForChange(final String method) {
		refuseInListener(method);
		if (!tryLockWriteUntil(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(LOCK_TIMEOUT_MS))) {
			throw new IllegalStateException(method + " gave up after waiting " + LOCK_TIMEOUT_MS
					+ " ms for the change stream listeners running to return, nothing was changed. Listeners running: "
					+ dispatchingCollections() + ". A listener that does not return keeps the manager locked: hand"
					+ " long work to another thread; stop() still stops the manager");
		}
	}

	/**
	 * Waits for the write lock until {@code deadline} ({@link System#nanoTime()}) at most. An interrupt does not end
	 * the wait: the interrupt flag is set again before returning.
	 *
	 * @return true when the calling thread holds the write lock
	 */
	private boolean tryLockWriteUntil(final long deadline) {
		boolean interrupted = false;
		try {
			while (true) {
				try {
					return this.lock.writeLock().tryLock(Math.max(0, deadline - System.nanoTime()),
							TimeUnit.NANOSECONDS);
				} catch (final InterruptedException e) {
					// tryLock() throws at once while the flag is set: the flag is cleared by the throw, set again at
					// the end
					interrupted = true;
				}
			}
		} finally {
			if (interrupted) {
				Thread.currentThread().interrupt();
			}
		}
	}

	/**
	 * Called by ChangeStreamWorker when an event arrives. An event read by a worker that is no longer the
	 * worker of its collection (stopped by {@code stop()} or {@code unwatchCollection()}) is dropped: it must
	 * not reach the listeners of a later start. It is not lost either, once the worker has a position: the position
	 * the manager saved when it stopped that worker is before the event, so the next worker of the collection
	 * dispatches it (see {@link ChangeStreamWorker#getResumeToken()} for the worker that has no position yet).
	 *
	 * <p>
	 * An exception thrown by a client filter or by a listener is logged and skips that listener only. Once every
	 * listener returned, and before the read lock is released, the token of the event becomes the
	 * worker's dispatched position ({@link ChangeStreamWorker#getResumeToken()}): a stop, which takes the write lock,
	 * sees the event either not dispatched at all or dispatched in full.
	 * </p>
	 *
	 * <p>
	 * Once {@code stop()} has asked the worker to stop, an event that reaches this method is not dispatched, and an
	 * event being dispatched when {@code stop()} interrupts the worker (the interrupt flag is set when a listener
	 * returns) or removes it without the write lock (a listener ignored the interrupt) reaches no further listener and
	 * does not become the dispatched position. A stop forgets the positions anyway.
	 * </p>
	 */
	void notifyChange(final ChangeStreamWorker source, final ChangeEvent event) {
		this.lock.readLock().lock();
		try {
			if (this.workers.get(source.getCollectionName()) != source || source.isStopRequested()) {
				LOGGER.debug("Event of collection {} read by a stopped worker: not dispatched",
						source.getCollectionName());
				return;
			}
			this.dispatching.add(source);
			try {
				dispatch(source, event);
			} finally {
				this.dispatching.remove(source);
			}
		} finally {
			this.lock.readLock().unlock();
		}
	}

	/**
	 * Dispatches an event to the listeners, then records it as the worker's position, unless the worker is
	 * abandoned before (see {@link #isAbandoned(ChangeStreamWorker)}). Called by {@link #notifyChange} with the read
	 * lock held.
	 */
	private void dispatch(final ChangeStreamWorker source, final ChangeEvent event) {
		this.totalEventsProcessed.incrementAndGet();

		final String collectionName = event.getCollectionName();
		LOGGER.debug("ChangeNotificationManager received event: collection={}, operation={}, oid={}", collectionName,
				event.getOperationType(), event.getOid());

		// 1. Notify global listeners. The client filter runs inside the try: a filter that throws must not
		// leave notifyChange(), the worker would then re-open its stream after this event, never dispatched to
		// the listeners after this one
		for (final ListenerRegistration reg : this.globalListeners) {
			if (isAbandoned(source)) {
				return;
			}
			try {
				if (reg.acceptEvent(event)) {
					reg.getListener().onNotification(event);
				}
			} catch (final Exception e) {
				LOGGER.error("Error in the client filter or the global listener", e);
			}
		}

		// 2. Notify collection-specific listeners
		final Set<ListenerRegistration> listeners = this.collectionListeners.get(collectionName);
		if (listeners != null) {
			for (final ListenerRegistration reg : listeners) {
				if (isAbandoned(source)) {
					return;
				}
				try {
					if (reg.acceptEvent(event)) {
						reg.getListener().onNotification(event);
					}
				} catch (final Exception e) {
					LOGGER.error("Error in the client filter or the collection listener for {}", collectionName, e);
				}
			}
		}
		if (isAbandoned(source)) {
			return;
		}
		// Still under the read lock: a stop of this worker saves this token, or the one before, never the
		// token of an event read and not dispatched
		source.eventDispatched(event.getResumeToken());
	}

	/**
	 * Tells whether the event a worker dispatches must reach no further listener: {@code stop()} interrupted the worker
	 * (a listener returned with the interrupt flag of the worker thread set, or the flag was set before the dispatch),
	 * or removed it while a listener held the read lock (a stop that gave up waiting for it). A worker that is only
	 * asked to stop dispatches the event in full: {@code stop()} waits {@link #STOP_TIMEOUT_MS} for its listeners before
	 * it interrupts them. {@code unwatchCollection()} removes a worker with the write lock only, so never during a
	 * dispatch.
	 */
	private boolean isAbandoned(final ChangeStreamWorker source) {
		if (!source.isStopRequested()) {
			return false;
		}
		if (Thread.currentThread().isInterrupted() || this.workers.get(source.getCollectionName()) != source) {
			LOGGER.warn("Event of collection {} not dispatched to the listeners left: the manager is stopping",
					source.getCollectionName());
			return true;
		}
		return false;
	}

	/**
	 * Gets the effective FullDocument mode for a collection.
	 *
	 * <p>
	 * The mode is global: this method returns the same mode for every collection, whatever the name.
	 * It is the mode given to {@link #start(MongoDatabase, FullDocument)}, or the one set by
	 * {@link #setDefaultFullDocumentMode(FullDocument)} since.
	 * </p>
	 *
	 * @param collectionName The collection name (never read)
	 * @return The global FullDocument mode
	 * @deprecated the name is never read: use {@link #getDefaultFullDocumentMode()}.
	 */
	@Deprecated(since = "0.55.0", forRemoval = true)
	public FullDocument computeEffectiveMode(final String collectionName) {
		return this.globalFullDocumentMode;
	}

	private List<ChangeStreamWorker> startAllWorkers() {
		// Get all collections that need watching
		final Set<String> collectionsToWatch = new HashSet<>(this.collectionListeners.keySet());

		// Collections from explicit watch() calls
		collectionsToWatch.addAll(this.collectionPipelines.keySet());

		final List<ChangeStreamWorker> started = new ArrayList<>();
		for (final String collectionName : collectionsToWatch) {
			final ChangeStreamWorker worker = startWorkerForCollection(collectionName);
			if (worker != null) {
				started.add(worker);
			}
		}
		return started;
	}

	private void stopWorkerForCollection(final String collectionName) {
		final ChangeStreamWorker worker = this.workers.remove(collectionName);
		if (worker != null) {
			// Save the dispatched position before stopping. With the write lock held, no notifyChange() of this
			// worker is half way: an event it has read and not dispatched comes after this token
			final org.bson.BsonDocument token = worker.getResumeToken();
			if (token != null) {
				this.resumeTokens.put(collectionName, token);
				LOGGER.debug("Saved resume token for collection: {}", collectionName);
			}
			worker.stop();
		}
	}

	/**
	 * Starts the worker of a collection unless it has one. Called with the write lock held.
	 *
	 * @return the worker of the collection (the one already running, or the new one), null without database
	 */
	private ChangeStreamWorker startWorkerForCollection(final String collectionName) {
		final ChangeStreamWorker existing = this.workers.get(collectionName);
		if (existing != null) {
			return existing; // Already running
		}

		if (this.database == null) {
			LOGGER.warn("Cannot start worker - database not set");
			return null;
		}

		final MongoCollection<org.bson.Document> collection = this.database.getCollection(collectionName);
		final FullDocument mode = getDefaultFullDocumentMode();
		final List<Bson> pipeline = this.collectionPipelines.get(collectionName);

		final ChangeStreamWorker worker = new ChangeStreamWorker(collectionName, collection, this, mode, pipeline);

		// If we have a saved resume token for this collection, hand it to the new worker (see resumeTokens)
		final org.bson.BsonDocument savedResumeToken = this.resumeTokens.remove(collectionName);
		if (savedResumeToken != null) {
			worker.setResumeToken(savedResumeToken);
			LOGGER.info("Using saved resume token for collection: {}", collectionName);
		}

		this.workers.put(collectionName, worker);
		this.executorService.submit(worker);

		LOGGER.info("Started ChangeStreamWorker for collection: {} with mode: {}", collectionName, mode);
		return worker;
	}

	/**
	 * Watches collections with one hold of the write lock, all or nothing: every name is checked first, and when the
	 * lock cannot be taken in time, none of them is watched; otherwise all are, and their streams open in parallel (at
	 * most {@link #STREAM_OPEN_TIMEOUT_MS} in all).
	 *
	 * @param method the public method called, named by the exceptions
	 * @param collectionNames the collections to watch
	 * @param pipeline the server-side pipeline stored for each of them, or null to keep the stored one
	 */
	private void watchCollectionInternal(
			final String method,
			final List<String> collectionNames,
			final List<Bson> pipeline) {
		// Every name checked before any worker is created (the driver checks it again in getCollection()): an invalid
		// one leaves every collection of the call unwatched
		for (final String collectionName : collectionNames) {
			MongoNamespace.checkCollectionNameValidity(collectionName);
		}
		final List<ChangeStreamWorker> started = new ArrayList<>();
		lockForChange(method);
		try {
			for (final String collectionName : collectionNames) {
				if (pipeline != null) {
					this.collectionPipelines.put(collectionName, pipeline);
				}

				if (this.running) {
					final ChangeStreamWorker worker = startWorkerForCollection(collectionName);
					if (worker != null) {
						started.add(worker);
					}
				}

				LOGGER.info("Watching collection: {}", collectionName);
			}
		} finally {
			this.lock.writeLock().unlock();
		}
		awaitStreamsOpen(started);
	}

	/**
	 * Called by CollectionWatchBuilder
	 */
	void startWatchingCollection(final String collectionName, final FullDocument mode, final List<Bson> pipeline) {
		// mode parameter is ignored as we use global mode
		refuseInListener(WATCH_BUILDER_START);
		warnIgnoredMode(mode);
		watchCollectionInternal(WATCH_BUILDER_START, List.of(collectionName), pipeline);
	}

	// ========== Inner Classes ==========

	/**
	 * Internal class to hold listener with its client filter
	 */
	static class ListenerRegistration {
		private final ChangeNotificationListener listener;
		private final Predicate<ChangeEvent> clientFilter;

		public ListenerRegistration(final ChangeNotificationListener listener,
				final Predicate<ChangeEvent> clientFilter) {
			this.listener = listener;
			this.clientFilter = clientFilter;
		}

		public ChangeNotificationListener getListener() {
			return this.listener;
		}

		public Predicate<ChangeEvent> getClientFilter() {
			return this.clientFilter;
		}

		public boolean hasClientFilter() {
			return this.clientFilter != null;
		}

		public boolean acceptEvent(final ChangeEvent event) {
			return this.clientFilter == null || this.clientFilter.test(event);
		}

		@Override
		public boolean equals(final Object o) {
			if (this == o) {
				return true;
			}
			if (o == null || getClass() != o.getClass()) {
				return false;
			}
			final ListenerRegistration that = (ListenerRegistration) o;
			return Objects.equals(this.listener, that.listener) && Objects.equals(this.clientFilter, that.clientFilter);
		}

		@Override
		public int hashCode() {
			return Objects.hash(this.listener, this.clientFilter);
		}
	}
}
