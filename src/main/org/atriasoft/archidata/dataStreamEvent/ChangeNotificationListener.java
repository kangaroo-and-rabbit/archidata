package org.atriasoft.archidata.dataStreamEvent;

/**
 * Functional interface for listening to database change events.
 * Implementations receive notifications when MongoDB collections are modified.
 *
 * <p>
 * A listener runs on the worker thread of the collection, with the read lock of the {@link ChangeNotificationManager}
 * held; so does a client filter ({@code ListenerRegistrationBuilder.filter(...)}). From there, a call to a method that
 * changes the manager, which needs its write lock, throws an {@link IllegalStateException} naming the method instead
 * of waiting for its own thread forever: every {@code start(...)}, {@code stop()}, {@code watchCollection(...)},
 * {@code watch(name).start()}, {@code unwatchCollection(...)}, {@code watchAllCollections()},
 * {@code unwatchAllCollections()}, every {@code registerListener(...)}, {@code createListenerBuilder(...).register()},
 * both {@code unregisterListener(...)} and {@code clearAllListeners()}. A listener may call the methods that take no
 * lock: {@code getInstance()}, {@code isRunning()}, {@code isWatching(...)}, {@code getWatchedCollections()},
 * {@code getListenerCount()}, {@code getWorkerStatuses()}, {@code getCollectionModes()},
 * {@code getTotalEventsProcessed()}, {@code getDefaultFullDocumentMode()}, {@code setDefaultFullDocumentMode(...)},
 * and {@code watch(name)} or {@code createListenerBuilder(...)} to build (not to start or register).
 * </p>
 *
 * <p>
 * To change the manager from a listener, hand the call to another thread and return: the call runs once the listener
 * returned. A listener that waits for that other thread is not detected: the call waits for the listener, which waits
 * for the call, and both stay blocked.
 * </p>
 */
@FunctionalInterface
public interface ChangeNotificationListener {
	/**
	 * Called when a change is detected via MongoDB Change Stream
	 *
	 * @param event The change event containing operation details
	 */
	void onNotification(ChangeEvent event);
}
