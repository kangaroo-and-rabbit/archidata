package org.atriasoft.archidata.index;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Date;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.atriasoft.archidata.annotation.AnnotationTools;
import org.atriasoft.archidata.checker.DataAccessConnectionContext;
import org.atriasoft.archidata.exception.DataAccessException;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.mongodb.MongoCommandException;
import com.mongodb.MongoException;
import com.mongodb.MongoExecutionTimeoutException;
import com.mongodb.MongoNodeIsRecoveringException;
import com.mongodb.MongoNotPrimaryException;
import com.mongodb.MongoServerException;
import com.mongodb.MongoWriteConcernException;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.ReplaceOptions;
import com.mongodb.client.model.ReturnDocument;

/**
 * Brings the MongoDB indexes in line with what the code declares.
 *
 * <p>At startup, for every registered entity: the declared indexes (see {@link IndexRegistry}) are
 * compared with the indexes the database actually holds, and the difference is applied — missing
 * indexes are created, redefined ones are replaced, and indexes that are no longer declared are
 * dropped, so the database matches the code rather than accumulating the leftovers of every past
 * version.
 *
 * <pre>{@code
 * final IndexEngine indexes = new IndexEngine();
 * indexes.addClass(User.class, Media.class);
 * indexes.synchronize();
 * }</pre>
 *
 * <p><b>Independent of the migrations.</b> The engine never reads the migration state, so a server
 * that receives a duplicated database and never runs the migrations can still bring its indexes up
 * to date. The only thing it needs is the list of entities, which comes from the code.
 *
 * <p><b>What it never touches.</b> The {@code _id_} index — MongoDB creates it with the collection
 * and refuses to drop it — and every collection that is not registered. A server embedding only a
 * part of the model can therefore synchronize without disturbing the collections it ignores.
 *
 * <p><b>Foreign indexes.</b> By default an index that the code does not declare is dropped, which
 * is what makes the database strictly conform to the code. It also means an index created by hand
 * — including a text or geospatial index, which this engine cannot declare — is removed. Use
 * {@link #setDropUnmanaged(boolean)} to keep them instead: only the indexes named {@code kar_*}
 * are then managed.
 *
 * <p><b>Same keys, other name or options.</b> MongoDB refuses a creation while an equivalent index
 * exists under another name or with another TTL delay. Creations come first, so when MongoDB refuses
 * one (error 85), obsolete indexes may be dropped right before a new attempt, one at a time, but only
 * when the engine is sure that this removes the conflict: every index on the same keys and collation
 * must be an index this run drops anyway, on the same partial filter as the declaration. In doubt
 * nothing is dropped and MongoDB's error stands. If anything fails after a drop, what was dropped is
 * rebuilt. Between the drop and the end of the build, the collection does not hold the index: that
 * window is the build, which can be long on a large collection.
 *
 * <p><b>Failure.</b> By default the first index that cannot be applied stops the synchronization
 * and propagates: a unique index that duplicated data rejects is a problem to fix, not to log and
 * forget while the server starts anyway. When the failing creation came after the drop of the
 * index it replaces, the message says that old index is gone and the new one could not be built.
 */
public final class IndexEngine {
	private static final Logger LOGGER = LoggerFactory.getLogger(IndexEngine.class);

	/** Default collection caching what has already been synchronized. */
	public static final String DEFAULT_CACHE_COLLECTION = "KAR_index";
	/** The index MongoDB maintains itself: never dropped, never replaced. */
	public static final String ID_INDEX_NAME = "_id_";
	/** Identifier of the lock document inside the cache collection. */
	private static final String LOCK_ID = "__lock";
	/** How long a synchronization may hold the lock before another instance takes it over. */
	private static final long LOCK_TTL_MILLIS = 120_000L;
	/** Below this age, a cache entry written by another fingerprint means two versions are fighting. */
	private static final long FLAPPING_WINDOW_MILLIS = 600_000L;

	private final String cacheCollectionName;
	/** Registered entities, grouped by target collection: several classes may share a collection. */
	private final Map<String, List<Class<?>>> classesByCollection = new LinkedHashMap<>();
	private final String instanceId = UUID.randomUUID().toString();
	private boolean dropUnmanaged = true;
	private boolean failFast = true;
	private boolean useCache = true;
	private boolean forceCheck = false;

	/** Create an engine using the default cache collection ({@value #DEFAULT_CACHE_COLLECTION}). */
	public IndexEngine() {
		this(DEFAULT_CACHE_COLLECTION);
	}

	/**
	 * Create an engine caching its state in a specific collection.
	 * @param cacheCollectionName the collection storing the synchronization state
	 */
	public IndexEngine(final String cacheCollectionName) {
		if (cacheCollectionName == null || cacheCollectionName.isEmpty()) {
			throw new IllegalArgumentException("cacheCollectionName must not be empty");
		}
		this.cacheCollectionName = cacheCollectionName;
	}

	/**
	 * Register the entities whose indexes are managed.
	 * @param classes the model classes
	 * @throws DataAccessException if a collection name cannot be resolved from the class annotations
	 */
	public void addClass(final Class<?>... classes) throws DataAccessException {
		for (final Class<?> clazz : classes) {
			final String collectionName = AnnotationTools.getTableName(clazz, null);
			if (this.cacheCollectionName.equals(collectionName)) {
				LOGGER.warn("Reject the index cache collection '{}' from the managed collections", collectionName);
				continue;
			}
			final List<Class<?>> stored = this.classesByCollection.computeIfAbsent(collectionName,
					key -> new ArrayList<>());
			if (!stored.contains(clazz)) {
				stored.add(clazz);
			}
		}
	}

	/**
	 * Collections whose indexes are managed by this engine.
	 * @return the registered collection names
	 */
	public List<String> getCollections() {
		return List.copyOf(this.classesByCollection.keySet());
	}

	/**
	 * Drop the indexes the code does not declare.
	 * @param value {@code true} (default) to keep the database strictly conform to the code,
	 *        {@code false} to only manage the {@code kar_*} indexes
	 */
	public void setDropUnmanaged(final boolean value) {
		this.dropUnmanaged = value;
	}

	/**
	 * Stop at the first index that cannot be applied.
	 * @param value {@code true} (default) to propagate the failure, {@code false} to log it and
	 *        report it in the {@link IndexReport}
	 */
	public void setFailFast(final boolean value) {
		this.failFast = value;
	}

	/**
	 * Use the cache collection to skip the collections already known to be in sync.
	 * @param value {@code true} (default) to use the cache
	 */
	public void setUseCache(final boolean value) {
		this.useCache = value;
	}

	/**
	 * Ignore the cache for the next synchronization, and check every collection against the
	 * database. Useful after an index was changed by hand.
	 * @param value {@code true} to force a full check
	 */
	public void setForceCheck(final boolean value) {
		this.forceCheck = value;
	}

	/**
	 * Compute what a synchronization would do, without modifying anything. Always reads the real
	 * state of the database, cache or not: a plan that trusts a cache could not be reviewed.
	 *
	 * @return the plan
	 * @throws IOException if the database connection fails
	 * @throws DataAccessException if a declaration is invalid
	 */
	public IndexPlan plan() throws IOException, DataAccessException {
		try (DataAccessConnectionContext ctx = new DataAccessConnectionContext()) {
			final MongoDatabase db = ctx.get().getInterface().getDatabase();
			final List<IndexAction> actions = new ArrayList<>();
			for (final String collectionName : this.classesByCollection.keySet()) {
				actions.addAll(planCollection(db, collectionName, resolveWanted(collectionName)));
			}
			return new IndexPlan(actions);
		}
	}

	/**
	 * Bring the database in line with the declarations.
	 *
	 * @return what was applied
	 * @throws IOException if the database connection fails
	 * @throws DataAccessException if a declaration is invalid, or if an index cannot be applied
	 *         while the engine fails fast
	 */
	public IndexReport synchronize() throws IOException, DataAccessException {
		try (DataAccessConnectionContext ctx = new DataAccessConnectionContext()) {
			final MongoDatabase db = ctx.get().getInterface().getDatabase();
			final MongoCollection<Document> cache = db.getCollection(this.cacheCollectionName);
			final boolean locked = this.useCache && acquireLock(cache);
			if (this.useCache && !locked) {
				LOGGER.warn("Index synchronization: another instance holds the lock, skipping this run");
				return new IndexReport(Map.of(), Map.of(), Map.of(), getCollections());
			}
			try {
				return synchronizeAll(db, cache);
			} finally {
				if (locked) {
					releaseLock(cache);
				}
			}
		}
	}

	private IndexReport synchronizeAll(final MongoDatabase db, final MongoCollection<Document> cache)
			throws DataAccessException {
		final Map<String, List<String>> created = new LinkedHashMap<>();
		final Map<String, List<String>> dropped = new LinkedHashMap<>();
		final Map<String, String> failures = new LinkedHashMap<>();
		final List<String> skipped = new ArrayList<>();

		for (final String collectionName : this.classesByCollection.keySet()) {
			final List<IndexSpec> wanted = resolveWanted(collectionName);
			final String fingerprint = fingerprintOf(wanted);
			if (this.useCache && !this.forceCheck && isCachedInSync(cache, collectionName, fingerprint)) {
				skipped.add(collectionName);
				continue;
			}
			final List<IndexAction> actions = planCollection(db, collectionName, wanted);
			applyActions(db, collectionName, actions, created, dropped, failures);
			if (this.useCache && !failures.containsKey(collectionName)) {
				writeCache(cache, collectionName, fingerprint, wanted);
			}
		}
		final IndexReport report = new IndexReport(created, dropped, failures, skipped);
		LOGGER.info("Index synchronization: {}", report);
		return report;
	}

	// ========== Declarations ==========

	/** Every index wanted on a collection, merged across the classes that share it. */
	private List<IndexSpec> resolveWanted(final String collectionName) throws DataAccessException {
		final Map<String, IndexSpec> byName = new LinkedHashMap<>();
		for (final Class<?> clazz : this.classesByCollection.get(collectionName)) {
			for (final IndexSpec spec : IndexRegistry.resolve(clazz)) {
				final IndexSpec previous = byName.putIfAbsent(spec.getName(), spec);
				if (previous != null && !previous.equals(spec)) {
					throw new DataAccessException("Two entities mapped on '" + collectionName
							+ "' declare a different index under the name '" + spec.getName() + "'");
				}
			}
		}
		return List.copyOf(byName.values());
	}

	// ========== Diff ==========

	/** Compare the wanted indexes of one collection with the ones the database holds. */
	private List<IndexAction> planCollection(
			final MongoDatabase db,
			final String collectionName,
			final List<IndexSpec> wanted) {
		final Map<String, Document> existing = readExistingIndexes(db, collectionName);
		final List<IndexAction> actions = new ArrayList<>();
		final Set<String> wantedNames = new LinkedHashSet<>();

		for (final IndexSpec spec : wanted) {
			final String name = spec.getName();
			wantedNames.add(name);
			final Document current = existing.get(name);
			if (current == null) {
				actions.add(new IndexAction(collectionName, IndexAction.Kind.CREATE, name, spec, "missing"));
			} else if (sameDefinition(spec, current)) {
				actions.add(new IndexAction(collectionName, IndexAction.Kind.KEEP, name, spec, null));
			} else {
				// MongoDB cannot alter an index in place: it has to go and come back.
				actions.add(
						new IndexAction(collectionName, IndexAction.Kind.REPLACE, name, spec, "definition changed"));
			}
		}
		for (final Map.Entry<String, Document> entry : existing.entrySet()) {
			final String name = entry.getKey();
			if (wantedNames.contains(name) || ID_INDEX_NAME.equals(name)) {
				continue;
			}
			final boolean managed = name.startsWith(IndexSpec.MANAGED_PREFIX);
			if (managed || this.dropUnmanaged) {
				String reason = managed ? "not declared any more" : "not declared by the code";
				final IndexSpec successor = successorOf(entry.getValue(), actions, defaultCollationOf(existing));
				if (successor != null) {
					reason += ", replaced by " + successor.getName() + " on the same keys";
				}
				actions.add(new IndexAction(collectionName, IndexAction.Kind.DROP, name, null, reason));
			} else {
				actions.add(new IndexAction(collectionName, IndexAction.Kind.PRESERVE, name, null,
						"not managed by the code"));
			}
		}
		return actions;
	}

	/**
	 * The declared index about to be created that MongoDB would take for the same index as an
	 * existing one that is not declared (see {@link #equivalent}): the existing one is what stands
	 * in its way.
	 */
	private static IndexSpec successorOf(
			final Document existing,
			final List<IndexAction> actions,
			final Object defaultCollation) {
		for (final IndexAction action : actions) {
			if ((action.kind() == IndexAction.Kind.CREATE || action.kind() == IndexAction.Kind.REPLACE)
					&& equivalent(action.spec(), existing, defaultCollation)) {
				return action.spec();
			}
		}
		return null;
	}

	/** Existing indexes of a collection, by name. An unknown collection simply has none. */
	private static Map<String, Document> readExistingIndexes(final MongoDatabase db, final String collectionName) {
		final Map<String, Document> out = new LinkedHashMap<>();
		try {
			for (final Document index : db.getCollection(collectionName).listIndexes()) {
				final String name = index.getString("name");
				if (name != null) {
					out.put(name, index);
				}
			}
		} catch (final MongoException ex) {
			// The collection does not exist yet: nothing is indexed, everything will be created.
			LOGGER.debug("No index readable on '{}': {}", collectionName, ex.getMessage());
		}
		return out;
	}

	/** Tells whether an existing index is on exactly the keys of a declaration: same fields, order and directions. */
	static boolean sameKeys(final IndexSpec spec, final Document existing) {
		final Document wantedKeys = spec.toKeysDocument();
		final Object rawKeys = existing.get("key");
		if (!(rawKeys instanceof final Document currentKeys)) {
			return false;
		}
		if (currentKeys.size() != wantedKeys.size()) {
			return false;
		}
		final Iterator<Map.Entry<String, Object>> wantedIterator = wantedKeys.entrySet().iterator();
		final Iterator<Map.Entry<String, Object>> currentIterator = currentKeys.entrySet().iterator();
		while (wantedIterator.hasNext()) {
			final Map.Entry<String, Object> wantedEntry = wantedIterator.next();
			final Map.Entry<String, Object> currentEntry = currentIterator.next();
			if (!wantedEntry.getKey().equals(currentEntry.getKey())) {
				return false;
			}
			if (!(currentEntry.getValue() instanceof final Number currentOrder)
					|| ((Number) wantedEntry.getValue()).intValue() != currentOrder.intValue()) {
				return false;
			}
		}
		return true;
	}

	/** Tells whether an existing index matches a declaration, options included. */
	static boolean sameDefinition(final IndexSpec spec, final Document existing) {
		if (!sameKeys(spec, existing)) {
			return false;
		}
		if (spec.isUnique() != booleanOf(existing, "unique") || spec.isSparse() != booleanOf(existing, "sparse")) {
			return false;
		}
		final Object ttl = existing.get("expireAfterSeconds");
		final long currentTtl = ttl instanceof final Number number ? number.longValue() : -1;
		if (spec.getExpireAfterSeconds() != currentTtl) {
			return false;
		}
		return samePartialFilter(spec, existing);
	}

	private static boolean samePartialFilter(final IndexSpec spec, final Document existing) {
		final Object partial = existing.get("partialFilterExpression");
		if (spec.getPartialFilter().isEmpty()) {
			return partial == null;
		}
		return partial instanceof final Document currentPartial
				&& currentPartial.equals(Document.parse(spec.getPartialFilter()));
	}

	/**
	 * Collation every index of the collection takes when none is given: the one of the {@code _id_}
	 * index, which always follows the collection. {@code null} when the collection has no default.
	 */
	private static Object defaultCollationOf(final Map<String, Document> existing) {
		final Document id = existing.get(ID_INDEX_NAME);
		return id == null ? null : id.get("collation");
	}

	/**
	 * Tells whether MongoDB would take an existing index for the same index as a declaration, so that
	 * it refuses to hold both: same keys (order and directions), same partial filter, same collation
	 * (a declaration has none, so it takes the default one of the collection). The name and the other
	 * options do not matter: they are what a change of declaration modifies, and what MongoDB
	 * refuses to see differ (another name, another TTL delay). MongoDB reads the filters as
	 * expressions, so two filters written differently may be the same index to it and different here:
	 * that blind spot is why a drop made for this rule is checked afterwards.
	 */
	static boolean equivalent(final IndexSpec spec, final Document existing, final Object defaultCollation) {
		return sameKeys(spec, existing) && samePartialFilter(spec, existing)
				&& Objects.equals(existing.get("collation"), defaultCollation);
	}

	private static boolean booleanOf(final Document document, final String key) {
		final Object value = document.get(key);
		return value instanceof final Boolean casted && casted.booleanValue();
	}

	// ========== Apply ==========

	/**
	 * MongoDB error code of a creation refused because an equivalent index exists (another name, or
	 * other options such as a TTL delay). Code 86 ({@code IndexKeySpecsConflict}) is not a conflict of
	 * this kind: it says an index of the same <em>name</em> has other keys, which the plan already
	 * handles by replacing the index under that name.
	 */
	private static final int ERROR_INDEX_OPTIONS_CONFLICT = 85;

	/** What one creation did to the indexes around it, for the failure message. */
	static final class Attempt {
		/** Indexes dropped for this creation and not back: gone if the creation fails. */
		final List<String> dropped = new ArrayList<>();
		/** What happened to the indexes that were dropped and that an error made the engine put back. */
		String note = "";
		/** Obsolete indexes left in place because the index meant to replace them could not be built. */
		final List<String> kept = new ArrayList<>();
		/** Set when the engine cannot tell what the collection holds after an error. */
		boolean stateUnknown = false;
	}

	/** The writes of an attempt that makes room for an index, apart so that a test can make them fail. */
	interface IndexWriter {
		/**
		 * Create a declared index.
		 * @param spec the declaration
		 */
		void create(IndexSpec spec);

		/**
		 * Drop an index.
		 * @param name the index name
		 */
		void drop(String name);

		/**
		 * Create an index again from the definition {@code listIndexes} gave.
		 * @param definition the {@code listIndexes} document of the index
		 */
		void restore(Document definition);
	}

	/** The writer used on a real collection. */
	static IndexWriter writerOf(final MongoDatabase db, final MongoCollection<Document> collection) {
		return new IndexWriter() {
			@Override
			public void create(final IndexSpec spec) {
				createIndex(collection, spec);
			}

			@Override
			public void drop(final String name) {
				collection.dropIndex(name);
			}

			@Override
			public void restore(final Document definition) {
				final Document copy = new Document(definition);
				copy.remove("ns");
				db.runCommand(new Document("createIndexes", collection.getNamespace().getCollectionName())
						.append("indexes", List.of(copy)));
			}
		};
	}

	private void applyActions(
			final MongoDatabase db,
			final String collectionName,
			final List<IndexAction> actions,
			final Map<String, List<String>> created,
			final Map<String, List<String>> dropped,
			final Map<String, String> failures) throws DataAccessException {
		final MongoCollection<Document> collection = db.getCollection(collectionName);
		final IndexWriter writer = writerOf(db, collection);
		// The obsolete indexes still to drop. An entry leaves this map when it is dropped early (it stood in
		// the way of a declared index) or kept (the index meant to replace it could not be built).
		final Map<String, IndexAction> pendingDrops = new LinkedHashMap<>();
		for (final IndexAction action : actions) {
			if (action.kind() == IndexAction.Kind.DROP) {
				pendingDrops.put(action.indexName(), action);
			}
		}
		// REPLACE and CREATE in declaration order, in one pass. The obsolete drops come last, so a
		// crash before them leaves obsolete indexes (slow writes) rather than missing ones. The exception
		// is an obsolete index that MongoDB does not let coexist with the declared one (see
		// createOrMakeRoom): it is dropped right before that creation, and not before.
		for (final IndexAction action : actions) {
			if (action.kind() != IndexAction.Kind.REPLACE && action.kind() != IndexAction.Kind.CREATE) {
				// KEEP and PRESERVE need nothing; the DROP are applied below.
				continue;
			}
			final Attempt attempt = new Attempt();
			try {
				if (action.kind() == IndexAction.Kind.REPLACE) {
					collection.dropIndex(action.indexName());
					attempt.dropped.add(action.indexName());
				}
				createOrMakeRoom(db, collection, action.spec(), pendingDrops, attempt, writer);
				record(created, collectionName, action.indexName());
				LOGGER.info("Index {}: {}.{}", action.kind() == IndexAction.Kind.REPLACE ? "replaced" : "created",
						collectionName, action.indexName());
			} catch (final MongoException ex) {
				recordAll(dropped, collectionName, attempt.dropped);
				keepObsoleteIndexesOfFailedCreation(db, collectionName, action, pendingDrops, attempt);
				handleFailure(collectionName, action, ex, failures, attempt);
				continue;
			}
			recordAll(dropped, collectionName, attempt.dropped);
		}
		for (final IndexAction action : pendingDrops.values()) {
			try {
				collection.dropIndex(action.indexName());
				record(dropped, collectionName, action.indexName());
				LOGGER.info("Index dropped: {}.{} ({})", collectionName, action.indexName(), action.detail());
			} catch (final MongoException ex) {
				handleFailure(collectionName, action, ex, failures, new Attempt());
			}
		}
	}

	/**
	 * The existing indexes that may be dropped to let a declared index be created after MongoDB
	 * refused it (error 85), or an empty list when the engine is not sure that dropping them removes
	 * the conflict.
	 *
	 * <p>MongoDB refuses on an index with the same keys and the same collation as the declared one.
	 * The engine reads the filters as text, MongoDB as expressions (<code>{a: 1}</code> and
	 * <code>{a: {$eq: 1}}</code> are one index to it), so a filter that differs here may not differ there.
	 * All the indexes on those keys and that collation are therefore looked at, whatever their filter:
	 * if one of them cannot go (a foreign index kept, a declared index, {@code _id_}), or goes but is on
	 * another filter, the engine cannot say what MongoDB refuses on, and nothing is dropped. Otherwise
	 * every one of them is an obsolete index with the declared filter: dropping them all removes the
	 * conflict.
	 */
	static List<Document> indexesSafeToDrop(
			final IndexSpec spec,
			final Map<String, Document> existing,
			final Set<String> pendingDrops) {
		final Object defaultCollation = defaultCollationOf(existing);
		final List<Document> onTheKeys = new ArrayList<>();
		for (final Document index : existing.values()) {
			if (sameKeys(spec, index) && Objects.equals(index.get("collation"), defaultCollation)) {
				onTheKeys.add(index);
			}
		}
		for (final Document index : onTheKeys) {
			if (!pendingDrops.contains(index.getString("name")) || !equivalent(spec, index, defaultCollation)) {
				return List.of();
			}
		}
		return onTheKeys;
	}

	/**
	 * Create an index. MongoDB refuses to hold two equivalent indexes (error 85): the same keys
	 * under another name, or a TTL index that only changes its delay. Whether a change of
	 * {@code unique} or {@code sparse} is accepted next to the old index depends on the server
	 * version, so the refusal itself is what is trusted: nothing is dropped unless MongoDB refuses.
	 *
	 * <p>On such a refusal, {@link #indexesSafeToDrop} tells what may go; if it is empty, MongoDB's error
	 * stands. Otherwise the indexes are dropped one at a time, each followed by a new attempt. If anything
	 * fails after the first drop (the new creation, another drop, any exception), what was dropped is
	 * rebuilt from the definition {@code listIndexes} gave, and the failure says what worked; the
	 * original exception is rethrown, with the exception of each failed rebuild added as suppressed.
	 * An {@link Error} gets the same rebuild (best effort) before it propagates; it is not recorded in
	 * the report.
	 */
	static void createOrMakeRoom(
			final MongoDatabase db,
			final MongoCollection<Document> collection,
			final IndexSpec spec,
			final Map<String, IndexAction> pendingDrops,
			final Attempt attempt,
			final IndexWriter writer) {
		final String collectionName = collection.getNamespace().getCollectionName();
		try {
			writer.create(spec);
			return;
		} catch (final MongoCommandException ex) {
			if (!isIndexConflict(ex)) {
				throw ex;
			}
			final List<Document> inTheWay = indexesSafeToDrop(spec, readExistingIndexes(db, collectionName),
					pendingDrops.keySet());
			if (inTheWay.isEmpty()) {
				LOGGER.debug("{}.{}: MongoDB refuses on an index the engine may not drop or cannot be sure of:"
						+ " nothing is dropped", collectionName, spec.getName());
				throw ex;
			}
			dropOneByOneUntilCreated(spec, inTheWay, pendingDrops, attempt, writer, collectionName, ex);
		}
	}

	private static void dropOneByOneUntilCreated(
			final IndexSpec spec,
			final List<Document> inTheWay,
			final Map<String, IndexAction> pendingDrops,
			final Attempt attempt,
			final IndexWriter writer,
			final String collectionName,
			final MongoCommandException refusal) {
		final Map<String, IndexAction> droppedActions = new LinkedHashMap<>();
		final List<Document> attempted = new ArrayList<>();
		try {
			for (final Document index : inTheWay) {
				final String name = index.getString("name");
				// Listed before the drop: if the drop fails without telling, the index is rebuilt too (it
				// is then still there, and creating an identical index again changes nothing).
				attempted.add(index);
				writer.drop(name);
				droppedActions.put(name, pendingDrops.remove(name));
				attempt.dropped.add(name);
				LOGGER.info("Index dropped: {}.{} (stood in the way of {})", collectionName, name, spec.getName());
				try {
					writer.create(spec);
					return;
				} catch (final MongoCommandException ex) {
					if (!isIndexConflict(ex)) {
						throw ex;
					}
				}
			}
		} catch (final RuntimeException | Error ex) {
			// An Error (out of memory...) is not swallowed: the rebuild is attempted, best effort, and it goes on.
			restore(attempted, droppedActions, pendingDrops, attempt, writer, collectionName, spec, ex);
			throw ex;
		}
		// Every one of them is gone and MongoDB still refuses: not expected, put them back.
		restore(attempted, droppedActions, pendingDrops, attempt, writer, collectionName, spec, refusal);
		throw refusal;
	}

	/**
	 * Put back indexes that were dropped for a creation that did not happen, as {@code listIndexes}
	 * described them (name, keys and every option, collation included), and write down in the attempt
	 * what happened. A rebuilt index is a pending drop again, as before the attempt. The exception of
	 * a rebuild that fails is logged and added as suppressed to {@code cause}.
	 *
	 * <p>The interrupt flag is cleared during the rebuild and set again after it: when the creation was
	 * interrupted, the driver has set the flag of the thread again, and every call made with it set
	 * fails at connection checkout, which would leave neither index.
	 */
	private static void restore(
			final List<Document> attempted,
			final Map<String, IndexAction> droppedActions,
			final Map<String, IndexAction> pendingDrops,
			final Attempt attempt,
			final IndexWriter writer,
			final String collectionName,
			final IndexSpec spec,
			final Throwable cause) {
		final boolean interrupted = Thread.interrupted();
		try {
			restoreAll(attempted, droppedActions, pendingDrops, attempt, writer, collectionName, spec, cause);
		} finally {
			if (interrupted) {
				Thread.currentThread().interrupt();
			}
		}
	}

	private static void restoreAll(
			final List<Document> attempted,
			final Map<String, IndexAction> droppedActions,
			final Map<String, IndexAction> pendingDrops,
			final Attempt attempt,
			final IndexWriter writer,
			final String collectionName,
			final IndexSpec spec,
			final Throwable cause) {
		final List<String> rebuilt = new ArrayList<>();
		final List<String> lost = new ArrayList<>();
		for (final Document index : attempted) {
			final String name = index.getString("name");
			try {
				writer.restore(index);
				rebuilt.add(name);
				attempt.dropped.remove(name);
				if (droppedActions.containsKey(name)) {
					pendingDrops.put(name, droppedActions.get(name));
				}
				LOGGER.warn("Index rebuilt: {}.{}, the creation of {} failed after it was dropped", collectionName,
						name, spec.getName());
			} catch (final RuntimeException ex) {
				lost.add(name + " (" + ex.getMessage() + ")");
				if (!isDefinite(ex)) {
					attempt.stateUnknown = true;
				}
				LOGGER.error("Index {}.{} was dropped and could not be rebuilt", collectionName, name, ex);
				cause.addSuppressed(ex);
			}
		}
		final StringBuilder note = new StringBuilder(" --");
		if (!rebuilt.isEmpty()) {
			note.append(" the index ").append(rebuilt).append(" dropped to make room for ").append(spec.getName())
					.append(" was rebuilt as it was (from its listIndexes definition, over the data as it is now).");
		}
		if (!lost.isEmpty()) {
			note.append(" The index ").append(lost).append(" dropped to make room for ").append(spec.getName())
					.append(" COULD NOT be rebuilt.");
		}
		if (!isDefinite(cause)) {
			attempt.stateUnknown = true;
		}
		attempt.note = note.toString();
	}

	/**
	 * Server codes after which the outcome of a command is not known: not primary (10107, 13435, 10058),
	 * node recovering and shutdown (11600, 11602, 13436, 189, 91) and {@code MaxTimeMSExpired} (50).
	 */
	private static final Set<Integer> INDETERMINATE_CODES = Set.of(10107, 13435, 10058, 11600, 11602, 13436, 189, 91,
			50);

	/**
	 * A declared index that could not be built does not take with it the obsolete index it was to
	 * replace: that one, if still there, remains the only one on its keys. It stays (it is not
	 * dropped at the end of the run, which only matters when the engine does not fail fast), the
	 * failure names it, and the next run plans the replacement again.
	 */
	private static void keepObsoleteIndexesOfFailedCreation(
			final MongoDatabase db,
			final String collectionName,
			final IndexAction failed,
			final Map<String, IndexAction> pendingDrops,
			final Attempt attempt) {
		if (pendingDrops.isEmpty()) {
			return;
		}
		final Map<String, Document> existing = readExistingIndexes(db, collectionName);
		final Object defaultCollation = defaultCollationOf(existing);
		for (final Document index : existing.values()) {
			final String name = index.getString("name");
			if (pendingDrops.containsKey(name) && equivalent(failed.spec(), index, defaultCollation)) {
				pendingDrops.remove(name);
				attempt.kept.add(name);
				LOGGER.warn("Index kept: {}.{}, its replacement {} could not be built", collectionName, name,
						failed.indexName());
			}
		}
	}

	private static boolean isIndexConflict(final MongoCommandException ex) {
		return ex.getErrorCode() == ERROR_INDEX_OPTIONS_CONFLICT;
	}

	/**
	 * Tells whether an error says for sure that the command did not do its work. Only an answer of the
	 * server that refuses the command does ({@link MongoServerException}, such as a duplicate key).
	 * Everything else is unknown: a lost connection, an interruption, a timeout of the server
	 * ({@link MongoExecutionTimeoutException} is not a {@link MongoServerException}), a write concern
	 * error (the write may have been applied), and the answers that say the node's state changed, where
	 * a build may go on or end elsewhere. Those are recognised with the driver's own classification:
	 * {@link MongoNotPrimaryException} and {@link MongoNodeIsRecoveringException} (the driver's types for
	 * the not-primary and node-recovering codes), the error labels {@code RetryableError} and
	 * {@code SystemOverloadedError} (what the driver labels as retryable), and, for an answer that
	 * reached us as a plain command error, the state change and shutdown codes of the driver's
	 * server discovery specification plus {@code MaxTimeMSExpired} (50).
	 */
	static boolean isDefinite(final Throwable ex) {
		if (!(ex instanceof MongoServerException) || ex instanceof MongoWriteConcernException
				|| ex instanceof MongoNotPrimaryException || ex instanceof MongoNodeIsRecoveringException) {
			return false;
		}
		final MongoServerException server = (MongoServerException) ex;
		return !server.hasErrorLabel(MongoException.RETRYABLE_ERROR_LABEL)
				&& !server.hasErrorLabel(MongoException.SYSTEM_OVERLOADED_ERROR_LABEL)
				&& !INDETERMINATE_CODES.contains(server.getCode());
	}

	/**
	 * The message of a failure, saying what became of the indexes dropped for the creation.
	 *
	 * @param collectionName the collection
	 * @param action the failed action
	 * @param ex the failure
	 * @param attempt what the attempt dropped and put back
	 * @return the message
	 */
	static String failureMessage(
			final String collectionName,
			final IndexAction action,
			final MongoException ex,
			final Attempt attempt) {
		String message = action.kind() + " " + collectionName + "." + action.indexName() + ": " + ex.getMessage();
		message += attempt.note;
		if (!attempt.kept.isEmpty()) {
			message += " -- the obsolete index " + attempt.kept + " was kept (not dropped at the end of the run):"
					+ " it is still the index on those keys.";
		}
		final boolean known = isDefinite(ex) && !attempt.stateUnknown;
		if (!attempt.dropped.isEmpty()) {
			message += " -- the index " + attempt.dropped + " of the collection '" + collectionName
					+ "' was dropped to make room for " + action.indexName();
			message += known
					? " and the new index could not be built: the collection does not hold it any more. Fix the"
							+ " cause, the next synchronization creates the new index."
					: " and the creation failed (" + ex.getClass().getSimpleName() + ") without telling whether the"
							+ " new index exists: the state of the collection is unknown, the next start plans from what"
							+ " it finds.";
		} else if (!known) {
			message += " -- the engine cannot tell what the collection holds now (" + ex.getClass().getSimpleName()
					+ "): the state of its indexes is unknown, the next start plans from what it finds.";
		}
		return message;
	}

	private void handleFailure(
			final String collectionName,
			final IndexAction action,
			final MongoException ex,
			final Map<String, String> failures,
			final Attempt attempt) throws DataAccessException {
		final String message = failureMessage(collectionName, action, ex, attempt);
		if (this.failFast) {
			throw new DataAccessException("Index synchronization failed on " + message, ex);
		}
		LOGGER.error("Index synchronization failed on {}", message);
		// One entry per collection: a second failure on it is appended, not written over the first.
		failures.merge(collectionName, message, (first, second) -> first + " | " + second);
	}

	private static void createIndex(final MongoCollection<Document> collection, final IndexSpec spec) {
		final IndexOptions options = new IndexOptions().name(spec.getName());
		if (spec.isUnique()) {
			options.unique(true);
		}
		if (spec.isSparse()) {
			options.sparse(true);
		}
		if (spec.getExpireAfterSeconds() >= 0) {
			options.expireAfter(spec.getExpireAfterSeconds(), TimeUnit.SECONDS);
		}
		if (!spec.getPartialFilter().isEmpty()) {
			options.partialFilterExpression(Document.parse(spec.getPartialFilter()));
		}
		collection.createIndex(spec.toKeysDocument(), options);
	}

	private static void record(final Map<String, List<String>> target, final String collectionName, final String name) {
		target.computeIfAbsent(collectionName, key -> new ArrayList<>()).add(name);
	}

	private static void recordAll(
			final Map<String, List<String>> target,
			final String collectionName,
			final List<String> names) {
		for (final String name : names) {
			record(target, collectionName, name);
		}
	}

	// ========== Cache ==========

	/** Canonical fingerprint of what the code wants on a collection, engine options included. */
	private String fingerprintOf(final List<IndexSpec> specs) {
		final List<String> signatures = new ArrayList<>(specs.size());
		for (final IndexSpec spec : specs) {
			signatures.add(spec.getName() + "=" + spec.definitionSignature());
		}
		// Sorted: the declaration order must not change the fingerprint.
		signatures.sort(null);
		// The option belongs to the fingerprint: turning the strict mode on must invalidate a
		// cache written while foreign indexes were tolerated.
		signatures.add("dropUnmanaged=" + this.dropUnmanaged);
		try {
			final MessageDigest digest = MessageDigest.getInstance("SHA-256");
			final byte[] hash = digest.digest(String.join("\n", signatures).getBytes(StandardCharsets.UTF_8));
			final StringBuilder out = new StringBuilder(hash.length * 2);
			for (final byte value : hash) {
				out.append(String.format("%02x", value));
			}
			return out.toString();
		} catch (final NoSuchAlgorithmException ex) {
			throw new IllegalStateException("SHA-256 is not available", ex);
		}
	}

	/**
	 * Tells whether the cache proves the collection is already in sync — and warns when another
	 * instance recently synchronized the same collection with a different fingerprint, which means
	 * two versions of the code are undoing each other's indexes at every restart.
	 */
	private boolean isCachedInSync(
			final MongoCollection<Document> cache,
			final String collectionName,
			final String fingerprint) {
		final Document entry = cache.find(new Document("_id", collectionName)).first();
		if (entry == null) {
			return false;
		}
		if (fingerprint.equals(entry.getString("fingerprint"))) {
			return true;
		}
		final Date syncedAt = entry.getDate("syncedAt");
		if (syncedAt != null && System.currentTimeMillis() - syncedAt.getTime() < FLAPPING_WINDOW_MILLIS) {
			LOGGER.warn(
					"Index cache: '{}' was synchronized {} ms ago with a different declaration. Two versions of the "
							+ "code are likely fighting over the same indexes, rebuilding them at every restart.",
					collectionName, System.currentTimeMillis() - syncedAt.getTime());
		}
		return false;
	}

	private void writeCache(
			final MongoCollection<Document> cache,
			final String collectionName,
			final String fingerprint,
			final List<IndexSpec> specs) {
		final List<String> names = new ArrayList<>(specs.size());
		for (final IndexSpec spec : specs) {
			names.add(spec.getName());
		}
		cache.replaceOne(new Document("_id", collectionName), new Document("_id", collectionName)//
				.append("fingerprint", fingerprint)//
				.append("indexes", names)//
				.append("syncedAt", new Date())//
				.append("owner", this.instanceId), //
				new ReplaceOptions().upsert(true));
	}

	// ========== Lock ==========

	/**
	 * Take the synchronization lock, so two instances starting together do not drop and recreate
	 * the same indexes concurrently. Returns {@code false} when someone else holds it.
	 */
	private boolean acquireLock(final MongoCollection<Document> cache) {
		final Date now = new Date();
		final Date until = new Date(now.getTime() + LOCK_TTL_MILLIS);
		final Document filter = new Document("_id", LOCK_ID).append("$or", List.of(//
				new Document("lockedUntil", new Document("$exists", false)), //
				new Document("lockedUntil", new Document("$lt", now))));
		final Document update = new Document("$set",
				new Document("lockedUntil", until).append("owner", this.instanceId));
		try {
			final Document result = cache.findOneAndUpdate(filter, update,
					new FindOneAndUpdateOptions().upsert(true).returnDocument(ReturnDocument.AFTER));
			return result != null;
		} catch (final MongoException ex) {
			// Duplicate key: the lock document exists and the filter did not match it, so it is
			// held by someone else whose lease has not expired.
			LOGGER.debug("Index lock not acquired: {}", ex.getMessage());
			return false;
		}
	}

	private void releaseLock(final MongoCollection<Document> cache) {
		try {
			cache.updateOne(new Document("_id", LOCK_ID).append("owner", this.instanceId),
					new Document("$unset", new Document("lockedUntil", "")));
		} catch (final MongoException ex) {
			// The lease expires on its own: a failed release only delays the next run.
			LOGGER.warn("Index lock not released: {}", ex.getMessage());
		}
	}
}
