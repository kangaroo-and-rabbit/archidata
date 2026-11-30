package org.atriasoft.archidata.dataStreamEvent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Predicate;

import org.atriasoft.archidata.db.DbConfig;
import org.atriasoft.archidata.exception.DataAccessException;
import org.bson.conversions.Bson;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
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
 * Which state the lock guards (the fields repeat it): every change of the state, the workers, the
 * listeners, the pipelines, the resume tokens, {@code database}, {@code executorService} and
 * {@code ownedMongoClient} is made with the write lock held, by {@code start}, {@code stop}, the
 * (un)registration and (un)watch methods, {@code clearAllListeners}. {@code globalFullDocumentMode} is
 * written with the write lock held by {@code start} and {@code stop}, and without it by
 * {@code setDefaultFullDocumentMode}.
 * The read lock is taken only by {@code notifyChange}, on the thread of
 * the worker that delivers an event: the listeners and the client filters run on that thread with the read lock held.
 * A {@code ReentrantReadWriteLock} cannot turn a read hold into a write hold, so a method that takes the write lock,
 * called there, would wait for its own thread forever: it throws an {@link IllegalStateException} instead (the thread
 * holds the read lock, {@code getReadHoldCount() > 0}). The methods a listener may call are the ones that take no lock
 * (see {@link ChangeNotificationListener}).
 * Before it releases the read lock, {@code notifyChange} moves the worker's dispatched position (the token a stop
 * saves) to the event it has just dispatched.
 * The accessors ({@code isRunning}, {@code isWatching}, {@code getWatchedCollections},
 * {@code getWorkerStatuses}, {@code getCollectionModes}, {@code getListenerCount},
 * {@code getTotalEventsProcessed}) take no lock: they read a volatile field, an atomic counter or a
 * concurrent collection, so each of those reads is safe but two of them are not a consistent snapshot.
 * Two plain fields, neither volatile, are accessed without the lock: {@code watchAllCollections} reads
 * {@code database}; {@code setDefaultFullDocumentMode} writes {@code globalFullDocumentMode}, and
 * {@code getDefaultFullDocumentMode} (so {@code getCollectionModes}
 * too) read it.
 * </p>
 *
 * <p>
 * Lifecycle guarantees: a change stream begins when its worker opens it on the server, not when the
 * listener is registered. So {@code start(...)}, {@code registerListener(...)}, {@code register()} of a
 * listener builder and {@code watchCollection(...)} return only once the streams of the collections
 * they watch are open (at most 10 s, a warning is logged beyond):
 * a write made after they return is notified. {@code stop()} returns only once its workers have ended
 * (bounded, an error names the workers still running), and an event read by a stopped worker is never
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
	/** Longest wait, in {@code stop()}, for the workers to end before they are interrupted. */
	static final long STOP_TIMEOUT_MS = 5_000;
	/** Longest wait, in {@code stop()}, for the workers to end once interrupted. */
	static final long STOP_AFTER_INTERRUPT_TIMEOUT_MS = 5_000;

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
	// Changed (put, remove, clear) only with `lock` held on its write side; read without lock by isWatching(),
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
	// Plain field. Written with the write lock held by start() and stop(), and WITHOUT lock by
	// setDefaultFullDocumentMode(); read with the write lock held by start() and startWorkerForCollection(), and
	// WITHOUT lock by getDefaultFullDocumentMode() (so by getCollectionModes()).
	private FullDocument globalFullDocumentMode = FullDocument.UPDATE_LOOKUP;

	// Lifecycle.
	// Written with the write lock held by start() and stop(); volatile because isRunning() reads it without lock.
	private volatile boolean running = false;
	// Guards the fields above that say so. Write side: every change of state. Read side: notifyChange() only.
	private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();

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
	 * with another mode, {@link #stop()} is called first and the manager is restarted with the new mode: every
	 * listener, resume token and owned client is dropped. When listeners are already registered, it returns
	 * once the change streams of their collections are open (at most 10 s).
	 * </p>
	 *
	 * @param database The MongoDB database instance to watch for changes
	 * @param mode The FullDocument mode to use for all collections
	 * @throws IllegalArgumentException if database or mode is null
	 * @throws IllegalStateException if called from a listener or a client filter (see
	 *             {@link ChangeNotificationListener})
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
		final List<ChangeStreamWorker> started;
		lockForChange(START);
		try {
			while (this.running) {
				// Check if we're trying to start with a different mode
				if (this.globalFullDocumentMode.equals(mode)) {
					LOGGER.debug("ChangeNotificationManager is already running with mode {}", mode);
					return false;
				}
				LOGGER.info(
						"ChangeNotificationManager is running with mode {} but requested mode is {}. Restarting with new mode.",
						this.globalFullDocumentMode, mode);
				// Need to stop and restart with new mode
				this.lock.writeLock().unlock();
				try {
					stop();
				} finally {
					this.lock.writeLock().lock();
				}
			}

			this.database = database;
			this.ownedMongoClient = ownedClient;
			this.globalFullDocumentMode = mode;
			this.executorService = Executors.newCachedThreadPool();
			this.running = true;

			// Start workers for all registered collections
			started = startAllWorkers();

			LOGGER.info("ChangeNotificationManager started with mode: {}", mode);
		} finally {
			this.lock.writeLock().unlock();
		}
		// Outside the lock: a worker that already delivers events takes the read lock
		awaitStreamsOpen(started);
		return true;
	}

	/**
	 * Starts the Change Notification Manager with default configuration from environment.
	 * Uses DbConfig from environment variables and DEFAULT FullDocument mode.
	 *
	 * @throws DataAccessException if database configuration fails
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
	 *             {@link ChangeNotificationListener}), before any client is created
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
			mongoClient = createMongoClient(dbConfig);
			final MongoDatabase databaseTmp = mongoClient.getDatabase(dbConfig.getDbName());
			// The client is handed over under the lock: a running manager keeps the client it owns
			owned = startInternal(databaseTmp, mode, mongoClient);
		} catch (final Exception e) {
			throw new DataAccessException("Failed to connect to MongoDB: " + e.getMessage());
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
	 * The shutdown process:
	 * </p>
	 * <ol>
	 * <li>Signals all workers to stop and clears the workers, listeners and resume tokens: an event a
	 * stopping worker still reads is not dispatched</li>
	 * <li>Waits for every worker to end: a worker ends when its current {@code getMore} returns (at most
	 * the server's await time, 1 s by default)</li>
	 * <li>Interrupts the workers still running after 5 s (a slow listener), waits
	 * 5 s more, and logs an error naming the workers that are still
	 * running</li>
	 * <li>Closes the MongoClient the manager owns</li>
	 * </ol>
	 *
	 * <p>
	 * After stopping, the manager can be restarted by calling start() again: the workers of the stopped
	 * manager have ended, and none of them dispatches an event to the listeners of the new start. If
	 * the manager is not running, this method logs a warning and returns without
	 * action.
	 * </p>
	 *
	 * <p>
	 * A listener cannot stop the manager: the stop would wait for the listener's own worker to end. Called from a
	 * listener or a client filter, it throws an {@link IllegalStateException} (see {@link ChangeNotificationListener}).
	 * </p>
	 *
	 * @throws IllegalStateException if called from a listener or a client filter
	 */
	public void stop() {
		final List<ChangeStreamWorker> stopping;
		final ExecutorService executor;
		final MongoClient client;
		lockForChange(STOP);
		try {
			if (!this.running) {
				LOGGER.warn("ChangeNotificationManager is not running");
				return;
			}

			this.running = false;

			// Stop all workers and save their tokens
			stopping = new ArrayList<>(this.workers.values());
			for (final String collectionName : new HashSet<>(this.workers.keySet())) {
				stopWorkerForCollection(collectionName);
			}
			executor = this.executorService;

			// Clear all state
			this.workers.clear();
			this.collectionListeners.clear();
			this.globalListeners.clear();
			this.resumeTokens.clear();
			this.database = null;

			client = this.ownedMongoClient;
			this.ownedMongoClient = null;

			// Reset global mode to UPDATE_LOOKUP for next test
			this.globalFullDocumentMode = FullDocument.UPDATE_LOOKUP;
		} finally {
			this.lock.writeLock().unlock();
		}
		// Outside the lock: a stopping worker may be waiting for the read lock to dispatch an event (which
		// notifyChange then drops). The next start() does not touch anything this generation still uses.
		awaitWorkersEnd(executor, stopping);

		// Close owned MongoClient if we created one, once its workers no longer use it
		if (client != null) {
			client.close();
		}

		LOGGER.info("ChangeNotificationManager stopped");
	}

	/**
	 * Waits for the workers of a stopped manager to end, interrupts the ones still running after
	 * {@link #STOP_TIMEOUT_MS} and reports the ones that survive the interrupt.
	 */
	private static void awaitWorkersEnd(final ExecutorService executor, final List<ChangeStreamWorker> stopping) {
		final long start = System.nanoTime();
		executor.shutdown();
		try {
			List<String> running = workersStillRunning(stopping, STOP_TIMEOUT_MS);
			if (!running.isEmpty()) {
				LOGGER.warn("{} change stream worker(s) still running {} ms after stop(), interrupting them: {}",
						running.size(), STOP_TIMEOUT_MS, running);
				executor.shutdownNow();
				running = workersStillRunning(stopping, STOP_AFTER_INTERRUPT_TIMEOUT_MS);
				if (!running.isEmpty()) {
					LOGGER.error(
							"{} change stream worker(s) still running after stop() and an interrupt (they dispatch no more"
									+ " event but keep their thread and connection): {}",
							running.size(), running);
				}
			}
		} catch (final InterruptedException e) {
			executor.shutdownNow();
			Thread.currentThread().interrupt();
		}
		LOGGER.info("Change stream workers stopped in {} ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
	}

	/**
	 * Waits at most {@code timeoutMs} in all for the workers to end.
	 *
	 * @return the collections whose worker is still running
	 */
	private static List<String> workersStillRunning(final List<ChangeStreamWorker> workers, final long timeoutMs)
			throws InterruptedException {
		final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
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
	 * streams are open (at most 10 s).
	 * </p>
	 *
	 * @param collectionNames One or more collection names to watch
	 * @throws IllegalStateException if called from a listener or a client filter (see
	 *             {@link ChangeNotificationListener})
	 */
	public void watchCollection(final String... collectionNames) {
		refuseInListener(WATCH_COLLECTION);
		for (final String name : collectionNames) {
			watchCollectionInternal(WATCH_COLLECTION, name, null);
		}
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
	 *             {@link ChangeNotificationListener})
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
	 *             (see {@link ChangeNotificationListener})
	 */
	public void watchAllCollections() {
		// Before the collections are listed: watchCollection() would refuse each of them
		refuseInListener(WATCH_ALL_COLLECTIONS);
		if (this.database == null) {
			throw new IllegalStateException("Manager not started - call start() first");
		}

		for (final String collectionName : this.database.listCollectionNames()) {
			if (!collectionName.startsWith("system.")) {
				watchCollection(collectionName);
			}
		}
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
	 *             {@link ChangeNotificationListener})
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
	 *             {@link ChangeNotificationListener}), like every {@code registerListener(...)}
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
	 *             {@link ChangeNotificationListener})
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
	 *             {@link ChangeNotificationListener})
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
	 *             {@link ChangeNotificationListener})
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
	 * Takes the write lock for a change of the manager, after {@link #refuseInListener(String)}. A thread that already
	 * holds the write lock takes it again (the lock is reentrant).
	 *
	 * @param method the public method called, named by the exception
	 * @throws IllegalStateException when the calling thread runs a listener or a client filter
	 */
	private void lockForChange(final String method) {
		refuseInListener(method);
		this.lock.writeLock().lock();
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
	 */
	void notifyChange(final ChangeStreamWorker source, final ChangeEvent event) {
		this.lock.readLock().lock();
		try {
			if (this.workers.get(source.getCollectionName()) != source) {
				LOGGER.debug("Event of collection {} read by a stopped worker: not dispatched",
						source.getCollectionName());
				return;
			}
			this.totalEventsProcessed.incrementAndGet();

			final String collectionName = event.getCollectionName();
			LOGGER.debug("ChangeNotificationManager received event: collection={}, operation={}, oid={}",
					collectionName, event.getOperationType(), event.getOid());

			// 1. Notify global listeners. The client filter runs inside the try: a filter that throws must not
			// leave notifyChange(), the worker would then re-open its stream after this event, never dispatched to
			// the listeners after this one
			for (final ListenerRegistration reg : this.globalListeners) {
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
					try {
						if (reg.acceptEvent(event)) {
							reg.getListener().onNotification(event);
						}
					} catch (final Exception e) {
						LOGGER.error("Error in the client filter or the collection listener for {}", collectionName, e);
					}
				}
			}
			// Still under the read lock: a stop of this worker saves this token, or the one before, never the
			// token of an event read and not dispatched
			source.eventDispatched(event.getResumeToken());
		} finally {
			this.lock.readLock().unlock();
		}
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

	private void watchCollectionInternal(final String method, final String collectionName, final List<Bson> pipeline) {
		ChangeStreamWorker worker = null;
		lockForChange(method);
		try {
			if (pipeline != null) {
				this.collectionPipelines.put(collectionName, pipeline);
			}

			if (this.running) {
				worker = startWorkerForCollection(collectionName);
			}

			LOGGER.info("Watching collection: {}", collectionName);
		} finally {
			this.lock.writeLock().unlock();
		}
		if (worker != null) {
			awaitStreamsOpen(List.of(worker));
		}
	}

	/**
	 * Called by CollectionWatchBuilder
	 */
	void startWatchingCollection(final String collectionName, final FullDocument mode, final List<Bson> pipeline) {
		// mode parameter is ignored as we use global mode
		refuseInListener(WATCH_BUILDER_START);
		warnIgnoredMode(mode);
		watchCollectionInternal(WATCH_BUILDER_START, collectionName, pipeline);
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
