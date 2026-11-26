package test.atriasoft.archidata.index;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.TimeZone;
import java.util.stream.Collectors;

import org.atriasoft.archidata.exception.DataAccessException;
import org.atriasoft.archidata.index.IndexAction;
import org.atriasoft.archidata.index.IndexEngine;
import org.atriasoft.archidata.index.IndexPlan;
import org.atriasoft.archidata.index.IndexRegistry;
import org.atriasoft.archidata.index.IndexReport;
import org.atriasoft.archidata.index.IndexSpec;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.IndexOptions;

import test.atriasoft.archidata.ConfigureDb;
import test.atriasoft.archidata.index.model.IndexModelEngine;
import test.atriasoft.archidata.index.model.IndexModelEngineChanged;
import test.atriasoft.archidata.index.model.IndexModelRedeclared;

/**
 * Tests of the index synchronization against a real database: the diff, what it applies, and what
 * it refuses to touch.
 */
public class TestIndexEngine {

	private static final String COLLECTION = "IndexEngineTable";

	@BeforeAll
	public static void configureWebServer() throws Exception {
		TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
		ConfigureDb.configure();
	}

	@AfterAll
	public static void removeDataBase() throws IOException {
		ConfigureDb.clear();
	}

	@BeforeEach
	public void cleanState() {
		IndexRegistry.clear();
		collection().drop();
		ConfigureDb.da.getInterface().getDatabase().getCollection(IndexEngine.DEFAULT_CACHE_COLLECTION).drop();
	}

	private static MongoCollection<Document> collection() {
		return ConfigureDb.da.getInterface().getDatabase().getCollection(COLLECTION);
	}

	/** Names of the indexes the database really holds. */
	private static Set<String> realIndexNames() {
		final List<String> names = new ArrayList<>();
		for (final Document index : collection().listIndexes()) {
			names.add(index.getString("name"));
		}
		return Set.copyOf(names);
	}

	private static Document realIndex(final String name) {
		for (final Document index : collection().listIndexes()) {
			if (name.equals(index.getString("name"))) {
				return index;
			}
		}
		return null;
	}

	private static IndexEngine engine(final Class<?>... classes) throws DataAccessException {
		final IndexEngine engine = new IndexEngine();
		engine.addClass(classes);
		return engine;
	}

	private static Set<String> namesOf(final IndexPlan plan, final IndexAction.Kind kind) {
		return plan.of(kind).stream().map(IndexAction::indexName).collect(Collectors.toSet());
	}

	// ========== plan ==========

	@Test
	public void testPlanOnAnEmptyDatabaseCreatesEverything() throws Exception {
		final IndexPlan plan = engine(IndexModelEngine.class).plan();

		Assertions.assertFalse(plan.isUpToDate());
		Assertions.assertEquals(Set.of("kar_companyId_1_createdOn_-1", "kar_reference_1_" + hashOfReference()),
				namesOf(plan, IndexAction.Kind.CREATE));
		// A plan changes nothing.
		Assertions.assertTrue(realIndexNames().isEmpty() || realIndexNames().equals(Set.of("_id_")));
	}

	/** The unique index on 'reference' carries options, so its name embeds a hash. */
	private static String hashOfReference() throws Exception {
		final String name = IndexSpec.asc("reference").unique().getName();
		return name.substring(name.lastIndexOf('_') + 1);
	}

	@Test
	public void testPlanIsUpToDateAfterASynchronization() throws Exception {
		final IndexEngine engine = engine(IndexModelEngine.class);
		engine.synchronize();

		final IndexPlan plan = engine.plan();
		Assertions.assertTrue(plan.isUpToDate(), plan.describe());
		Assertions.assertEquals(2, plan.of(IndexAction.Kind.KEEP).size());
	}

	// ========== synchronize ==========

	@Test
	public void testSynchronizeCreatesTheDeclaredIndexes() throws Exception {
		final IndexReport report = engine(IndexModelEngine.class).synchronize();

		Assertions.assertTrue(report.isSuccess());
		Assertions.assertEquals(2, report.createdCount());
		final Set<String> real = realIndexNames();
		Assertions.assertTrue(real.contains("_id_"));
		Assertions.assertTrue(real.contains("kar_companyId_1_createdOn_-1"), real.toString());
		// The options really landed in the database.
		final Document unique = realIndex(IndexSpec.asc("reference").unique().getName());
		Assertions.assertNotNull(unique);
		Assertions.assertEquals(Boolean.TRUE, unique.getBoolean("unique"));
		Assertions.assertEquals(new Document("reference", 1), unique.get("key"));
	}

	@Test
	public void testSynchronizeIsIdempotent() throws Exception {
		final IndexEngine engine = engine(IndexModelEngine.class);
		engine.synchronize();
		engine.setForceCheck(true);

		final IndexReport second = engine.synchronize();

		Assertions.assertEquals(0, second.createdCount());
		Assertions.assertEquals(0, second.droppedCount());
	}

	@Test
	public void testUndeclaredIndexIsDropped() throws Exception {
		engine(IndexModelEngine.class).synchronize();
		// The declaration changes: another entity mapped on the same collection declares only 'label'.
		final IndexEngine changed = engine(IndexModelEngineChanged.class);

		final IndexReport report = changed.synchronize();

		Assertions.assertEquals(1, report.createdCount());
		Assertions.assertEquals(2, report.droppedCount());
		Assertions.assertEquals(Set.of("_id_", "kar_label_1"), realIndexNames());
	}

	@Test
	public void testIdIndexIsNeverTouched() throws Exception {
		collection().insertOne(new Document("label", "keep the collection alive"));
		engine(IndexModelEngineChanged.class).synchronize();

		Assertions.assertTrue(realIndexNames().contains("_id_"));
		// Even a plan never proposes to touch it.
		final IndexPlan plan = engine(IndexModelEngineChanged.class).plan();
		Assertions.assertTrue(plan.actions().stream().noneMatch(action -> "_id_".equals(action.indexName())));
	}

	@Test
	public void testHandMadeIndexIsDroppedByDefault() throws Exception {
		collection().createIndex(new Document("label", 1), new com.mongodb.client.model.IndexOptions().name("by_hand"));
		Assertions.assertTrue(realIndexNames().contains("by_hand"));

		engine(IndexModelEngine.class).synchronize();

		// Strict by default: the database matches the code, nothing else.
		Assertions.assertFalse(realIndexNames().contains("by_hand"));
	}

	@Test
	public void testHandMadeIndexIsKeptWhenNotStrict() throws Exception {
		collection().createIndex(new Document("label", 1), new com.mongodb.client.model.IndexOptions().name("by_hand"));
		final IndexEngine engine = engine(IndexModelEngine.class);
		engine.setDropUnmanaged(false);

		final IndexPlan plan = engine.plan();
		engine.synchronize();

		Assertions.assertEquals(Set.of("by_hand"), namesOf(plan, IndexAction.Kind.PRESERVE));
		Assertions.assertTrue(realIndexNames().contains("by_hand"));
	}

	@Test
	public void testRedefinedIndexIsReplaced() throws Exception {
		// An index carrying the managed name, but with the wrong definition (as an older version
		// of the code would have left it).
		collection().createIndex(new Document("companyId", 1).append("createdOn", 1),
				new com.mongodb.client.model.IndexOptions().name("kar_companyId_1_createdOn_-1"));

		final IndexEngine engine = engine(IndexModelEngine.class);
		final IndexPlan plan = engine.plan();
		final IndexReport report = engine.synchronize();

		Assertions.assertEquals(Set.of("kar_companyId_1_createdOn_-1"), namesOf(plan, IndexAction.Kind.REPLACE));
		Assertions.assertTrue(report.isSuccess());
		final Document replaced = realIndex("kar_companyId_1_createdOn_-1");
		Assertions.assertEquals(new Document("companyId", 1).append("createdOn", -1), replaced.get("key"));
	}

	@Test
	public void testUnmanagedCollectionIsNeverTouched() throws Exception {
		final MongoCollection<Document> other = ConfigureDb.da.getInterface().getDatabase()
				.getCollection("IndexEngineUnmanaged");
		other.drop();
		other.createIndex(new Document("whatever", 1), new com.mongodb.client.model.IndexOptions().name("untouched"));

		engine(IndexModelEngine.class).synchronize();

		final List<String> names = new ArrayList<>();
		for (final Document index : other.listIndexes()) {
			names.add(index.getString("name"));
		}
		Assertions.assertTrue(names.contains("untouched"));
		other.drop();
	}

	// ========== failures ==========

	@Test
	public void testUniqueIndexOnDuplicatedDataFailsFast() throws Exception {
		collection().insertOne(new Document("reference", "same"));
		collection().insertOne(new Document("reference", "same"));

		final DataAccessException ex = Assertions.assertThrows(DataAccessException.class,
				() -> engine(IndexModelEngine.class).synchronize());
		Assertions.assertTrue(ex.getMessage().contains("IndexEngineTable"), ex.getMessage());
	}

	@Test
	public void testFailureIsReportedWhenNotFailingFast() throws Exception {
		collection().insertOne(new Document("reference", "same"));
		collection().insertOne(new Document("reference", "same"));
		final IndexEngine engine = engine(IndexModelEngine.class);
		engine.setFailFast(false);

		final IndexReport report = engine.synchronize();

		Assertions.assertFalse(report.isSuccess());
		Assertions.assertEquals(1, report.failures().size());
		// The other index of the collection was still created.
		Assertions.assertTrue(realIndexNames().contains("kar_companyId_1_createdOn_-1"));
	}

	// ========== an index conflicting with a declared one on the same keys ==========

	/** Synchronize {@link IndexModelRedeclared} with exactly these declarations (a new version of the code). */
	private static IndexReport synchronizeDeclared(final IndexSpec... specs) throws Exception {
		return synchronizeDeclared(true, true, specs);
	}

	private static IndexReport synchronizeDeclared(
			final boolean failFast,
			final boolean dropUnmanaged,
			final IndexSpec... specs) throws Exception {
		IndexRegistry.clear();
		IndexRegistry.declare(IndexModelRedeclared.class, specs);
		final IndexEngine engine = engine(IndexModelRedeclared.class);
		engine.setFailFast(failFast);
		engine.setDropUnmanaged(dropUnmanaged);
		return engine.synchronize();
	}

	@Test
	public void testChangedOptionsOnTheSameKeysReplaceTheIndex() throws Exception {
		synchronizeDeclared(IndexSpec.asc("reference"));
		Assertions.assertEquals(Set.of("_id_", "kar_reference_1"), realIndexNames());

		// 'reference' becomes unique: same keys, other options, so another generated name.
		final IndexSpec unique = IndexSpec.asc("reference").unique();
		final IndexReport report = synchronizeDeclared(unique);

		Assertions.assertTrue(report.isSuccess(), report.toString());
		Assertions.assertEquals(Set.of("_id_", unique.getName()), realIndexNames());
		Assertions.assertEquals(Boolean.TRUE, realIndex(unique.getName()).getBoolean("unique"));
		Assertions.assertEquals(List.of("kar_reference_1"), report.dropped().get(COLLECTION));
		Assertions.assertEquals(List.of(unique.getName()), report.created().get(COLLECTION));
	}

	@Test
	public void testRenamedIndexOnTheSameKeysReplacesTheIndex() throws Exception {
		synchronizeDeclared(IndexSpec.asc("label").name("first"));
		Assertions.assertEquals(Set.of("_id_", "kar_first"), realIndexNames());

		final IndexReport report = synchronizeDeclared(IndexSpec.asc("label").name("second"));

		Assertions.assertTrue(report.isSuccess(), report.toString());
		Assertions.assertEquals(Set.of("_id_", "kar_second"), realIndexNames());
	}

	@Test
	public void testRenamedAndChangedOptionsReplaceTheIndex() throws Exception {
		synchronizeDeclared(IndexSpec.asc("label").name("first"));

		final IndexReport report = synchronizeDeclared(IndexSpec.asc("label").name("second").sparse());

		Assertions.assertTrue(report.isSuccess(), report.toString());
		Assertions.assertEquals(Set.of("_id_", "kar_second"), realIndexNames());
		Assertions.assertEquals(Boolean.TRUE, realIndex("kar_second").getBoolean("sparse"));
	}

	@Test
	public void testTtlChangeOnTheSameKeysReplacesTheIndex() throws Exception {
		synchronizeDeclared(IndexSpec.asc("createdOn").expireAfterSeconds(60));
		final IndexSpec longer = IndexSpec.asc("createdOn").expireAfterSeconds(3600);

		final IndexReport report = synchronizeDeclared(longer);

		Assertions.assertTrue(report.isSuccess(), report.toString());
		Assertions.assertEquals(Set.of("_id_", longer.getName()), realIndexNames());
		Assertions.assertEquals(3600, ((Number) realIndex(longer.getName()).get("expireAfterSeconds")).intValue());
	}

	@Test
	public void testPlanTellsWhichIndexIsReplaced() throws Exception {
		synchronizeDeclared(IndexSpec.asc("label").name("first"));
		IndexRegistry.clear();
		IndexRegistry.declare(IndexModelRedeclared.class, IndexSpec.asc("label").name("second"));

		final IndexPlan plan = engine(IndexModelRedeclared.class).plan();

		Assertions.assertEquals(Set.of("kar_first"), namesOf(plan, IndexAction.Kind.DROP));
		Assertions.assertEquals(Set.of("kar_second"), namesOf(plan, IndexAction.Kind.CREATE));
		final String detail = plan.of(IndexAction.Kind.DROP).get(0).detail();
		Assertions.assertTrue(detail.contains("kar_second"), detail);
		// The plan never touches the database.
		Assertions.assertEquals(Set.of("_id_", "kar_first"), realIndexNames());
	}

	@Test
	public void testHandMadeIndexOnADeclaredKeyIsReplacedByDefault() throws Exception {
		collection().createIndex(new Document("label", 1), new com.mongodb.client.model.IndexOptions().name("by_hand"));
		final IndexSpec plain = IndexSpec.asc("label");

		final IndexReport report = synchronizeDeclared(plain);

		Assertions.assertTrue(report.isSuccess(), report.toString());
		Assertions.assertEquals(Set.of("_id_", plain.getName()), realIndexNames());
	}

	/**
	 * When MongoDB started to collect the statistics of an index, which is when it was built: it changes if
	 * the index is dropped and created again, even under the same name and definition.
	 */
	private static Date builtAt(final String name) {
		for (final Document stat : collection().aggregate(List.of(new Document("$indexStats", new Document())))) {
			if (name.equals(stat.getString("name"))) {
				return stat.get("accesses", Document.class).getDate("since");
			}
		}
		return null;
	}

	/** Plant an index by hand, as an operator or an older version of the code would have. */
	private static void plant(final Document keys, final String name) {
		collection().createIndex(keys, new IndexOptions().name(name));
	}

	/** A managed index, no more declared, that is unique with a partial filter on 'label'. */
	private static IndexSpec obsoleteUniquePartial() {
		return IndexSpec.asc("label").unique().partialFilter("{\"reference\": \"x\"}");
	}

	@Test
	public void testForeignIndexBlocksAndAnObsoleteIndexOnAnotherPartialFilterIsLeftAlone() throws Exception {
		final IndexSpec obsolete = obsoleteUniquePartial();
		synchronizeDeclared(true, false, obsolete);
		plant(new Document("label", 1), "by_hand");
		final IndexSpec plain = IndexSpec.asc("label");
		final Date before = builtAt(obsolete.getName());

		// 'by_hand' (kept, not strict) is what MongoDB refuses on: the unrelated unique index must not pay for it.
		final DataAccessException ex = Assertions.assertThrows(DataAccessException.class,
				() -> synchronizeDeclared(true, false, plain));

		Assertions.assertFalse(ex.getMessage().contains("was dropped"), ex.getMessage());
		Assertions.assertEquals(before, builtAt(obsolete.getName()), "the obsolete index was dropped and built again");
		Assertions.assertEquals(Set.of("_id_", "by_hand", obsolete.getName()), realIndexNames());
	}

	@Test
	public void testForeignIndexBlocksAndAnEquivalentObsoleteIndexIsLeftAlone() throws Exception {
		final IndexSpec obsolete = IndexSpec.asc("label").unique();
		synchronizeDeclared(true, false, obsolete);
		plant(new Document("label", 1), "by_hand");
		final IndexSpec plain = IndexSpec.asc("label");
		final Date before = builtAt(obsolete.getName());

		// The obsolete index is on the same keys, but dropping it cannot remove the foreign index that blocks.
		final DataAccessException ex = Assertions.assertThrows(DataAccessException.class,
				() -> synchronizeDeclared(true, false, plain));

		Assertions.assertFalse(ex.getMessage().contains("was dropped"), ex.getMessage());
		Assertions.assertEquals(before, builtAt(obsolete.getName()), "the obsolete index was dropped and built again");
		Assertions.assertEquals(Set.of("_id_", "by_hand", obsolete.getName()), realIndexNames());
	}

	@Test
	public void testDeclaredIndexBlocksAndAnEquivalentObsoleteIndexIsLeftAlone() throws Exception {
		// Two entities on the collection: one declares 'label', the other declares it again under another name.
		IndexRegistry.clear();
		IndexRegistry.declare(IndexModelRedeclared.class, IndexSpec.asc("label").unique());
		engine(IndexModelEngineChanged.class, IndexModelRedeclared.class).synchronize();
		Assertions.assertTrue(realIndexNames().contains("kar_label_1"), realIndexNames().toString());
		IndexRegistry.clear();
		IndexRegistry.declare(IndexModelRedeclared.class, IndexSpec.asc("label").name("second"));
		final String obsoleteName = IndexSpec.asc("label").unique().getName();
		final Date before = builtAt(obsoleteName);

		// 'kar_label_1' is declared and kept: it is what refuses 'kar_second', and it must stay.
		final DataAccessException ex = Assertions.assertThrows(DataAccessException.class,
				() -> engine(IndexModelEngineChanged.class, IndexModelRedeclared.class).synchronize());

		Assertions.assertFalse(ex.getMessage().contains("was dropped"), ex.getMessage());
		Assertions.assertEquals(before, builtAt(obsoleteName), "the obsolete index was dropped and built again");
		Assertions.assertTrue(realIndexNames().contains("kar_label_1"));
		Assertions.assertTrue(realIndexNames().contains(IndexSpec.asc("label").unique().getName()));
	}

	@Test
	public void testObsoleteIndexOnAnotherPartialFilterIsNotDroppedEarly() throws Exception {
		final IndexSpec obsolete = obsoleteUniquePartial();
		synchronizeDeclared(obsolete);
		collection().insertOne(new Document("reference", "same"));
		collection().insertOne(new Document("reference", "same"));

		// 'kar_label_1' is created next to the obsolete index (MongoDB accepts both); the second declaration fails.
		final DataAccessException ex = Assertions.assertThrows(DataAccessException.class,
				() -> synchronizeDeclared(IndexSpec.asc("label"), IndexSpec.asc("reference").unique()));

		Assertions.assertFalse(ex.getMessage().contains("was dropped"), ex.getMessage());
		Assertions.assertEquals(Set.of("_id_", "kar_label_1", obsolete.getName()), realIndexNames());
	}

	@Test
	public void testNothingIsDroppedWhenAnIndexOnTheKeysIsWrittenAnotherWay() throws Exception {
		// MongoDB sees 'by_hand' and the declaration as the same index (a partial filter written another way),
		// the engine does not: it cannot tell which index MongoDB refuses on, so it drops nothing.
		final IndexSpec obsolete = IndexSpec.asc("label").unique().partialFilter("{\"reference\": \"x\"}");
		synchronizeDeclared(true, false, obsolete);
		collection().createIndex(new Document("label", 1), new IndexOptions().name("by_hand")
				.partialFilterExpression(new Document("reference", new Document("$eq", "x"))));
		final IndexSpec declared = IndexSpec.asc("label").partialFilter("{\"reference\": \"x\"}");
		final Date before = builtAt(obsolete.getName());

		final DataAccessException ex = Assertions.assertThrows(DataAccessException.class,
				() -> synchronizeDeclared(true, false, declared));

		// MongoDB's own refusal, with nothing added by a drop or a rebuild.
		Assertions.assertTrue(ex.getMessage().contains("IndexOptionsConflict"), ex.getMessage());
		Assertions.assertFalse(ex.getMessage().contains("was dropped"), ex.getMessage());
		Assertions.assertFalse(ex.getMessage().contains("ebuilt"), ex.getMessage());
		Assertions.assertEquals(Set.of("_id_", "by_hand", obsolete.getName()), realIndexNames());
		Assertions.assertEquals(before, builtAt(obsolete.getName()), "the unique index was dropped and built again");
	}

	@Test
	public void testNothingIsDroppedWhenAnotherObsoleteIndexOnTheKeysHasAnotherPartialFilter() throws Exception {
		// Two obsolete indexes on 'createdOn': a TTL one that MongoDB will refuse next to the declared TTL, and a
		// plain one on another partial filter, which may or may not be the one in the way: in doubt, nothing goes.
		final IndexSpec ttl = IndexSpec.asc("createdOn").expireAfterSeconds(60);
		final IndexSpec partial = IndexSpec.asc("createdOn").unique().partialFilter("{\"reference\": \"x\"}");
		synchronizeDeclared(ttl, partial);
		final Date before = builtAt(ttl.getName());

		final DataAccessException ex = Assertions.assertThrows(DataAccessException.class,
				() -> synchronizeDeclared(IndexSpec.asc("createdOn").expireAfterSeconds(3600)));

		Assertions.assertTrue(ex.getMessage().contains("IndexOptionsConflict"), ex.getMessage());
		Assertions.assertEquals(Set.of("_id_", ttl.getName(), partial.getName()), realIndexNames());
		Assertions.assertEquals(before, builtAt(ttl.getName()), "the TTL index was dropped and built again");
	}

	@Test
	public void testPlanDoesNotCallAnIndexOnAnotherPartialFilterReplaced() throws Exception {
		synchronizeDeclared(obsoleteUniquePartial());
		IndexRegistry.clear();
		IndexRegistry.declare(IndexModelRedeclared.class, IndexSpec.asc("label"));

		final IndexPlan plan = engine(IndexModelRedeclared.class).plan();

		final String detail = plan.of(IndexAction.Kind.DROP).get(0).detail();
		Assertions.assertFalse(detail.contains("replaced by"), detail);
	}

	/**
	 * The old index is unique and sparse (documents without 'reference' are not indexed), the new one is
	 * unique and not sparse: two documents without the field make the new one impossible to build.
	 */
	private static void insertTwoDocumentsWithoutReference() {
		collection().insertOne(new Document("label", "a"));
		collection().insertOne(new Document("label", "b"));
	}

	@Test
	public void testBuildFailingOnDuplicatesLeavesTheOldIndexWhenMongoDbAcceptsBoth() throws Exception {
		final IndexSpec old = IndexSpec.asc("reference").name("first").unique().sparse();
		final IndexSpec wanted = IndexSpec.asc("reference").name("second").unique();
		synchronizeDeclared(old);
		insertTwoDocumentsWithoutReference();

		final DataAccessException ex = Assertions.assertThrows(DataAccessException.class,
				() -> synchronizeDeclared(wanted));

		Assertions.assertNotNull(ex.getCause(), "the cause of MongoDB must be kept");
		Assertions.assertTrue(ex.getMessage().contains("kar_second"), ex.getMessage());
		// MongoDB took the two indexes side by side: nothing was dropped, so nothing is said to be.
		Assertions.assertFalse(ex.getMessage().contains("was dropped"), ex.getMessage());
		Assertions.assertEquals(Set.of("_id_", "kar_first"), realIndexNames());
	}

	/** An index under the managed name of a unique declaration, but not unique: replaced in place, dropped first. */
	private static IndexSpec plantNonUniqueIndexUnderTheUniqueName() {
		final IndexSpec unique = IndexSpec.asc("reference").unique();
		collection().createIndex(new Document("reference", 1),
				new com.mongodb.client.model.IndexOptions().name(unique.getName()));
		collection().insertOne(new Document("reference", "same"));
		collection().insertOne(new Document("reference", "same"));
		return unique;
	}

	@Test
	public void testFailureAfterTheDropSaysTheOldIndexIsGone() throws Exception {
		final IndexSpec unique = plantNonUniqueIndexUnderTheUniqueName();

		final DataAccessException ex = Assertions.assertThrows(DataAccessException.class,
				() -> synchronizeDeclared(unique));

		Assertions.assertTrue(ex.getMessage().contains("was dropped"), ex.getMessage());
		Assertions.assertTrue(ex.getMessage().contains(unique.getName()), ex.getMessage());
		Assertions.assertTrue(ex.getMessage().contains("could not be built"), ex.getMessage());
		Assertions.assertTrue(ex.getMessage().contains("does not hold it any more"), ex.getMessage());
		Assertions.assertFalse(ex.getMessage().contains("unknown"), ex.getMessage());
		Assertions.assertNotNull(ex.getCause(), "the cause of MongoDB must be kept");
		// The state is told, not hidden: the old index is gone and the new one does not exist.
		Assertions.assertEquals(Set.of("_id_"), realIndexNames());
	}

	@Test
	public void testFailureAfterTheDropIsReportedWhenNotFailingFast() throws Exception {
		final IndexSpec unique = plantNonUniqueIndexUnderTheUniqueName();

		final IndexReport report = synchronizeDeclared(false, true, unique);

		Assertions.assertFalse(report.isSuccess());
		Assertions.assertTrue(report.failures().get(COLLECTION).contains("was dropped"));
		Assertions.assertEquals(List.of(unique.getName()), report.dropped().get(COLLECTION));
		Assertions.assertNull(report.created().get(COLLECTION));
		// Not cached as in sync: the next run tries again.
		Assertions.assertTrue(synchronizeDeclared(false, true, unique).skippedCollections().isEmpty());
	}

	/** The report is keyed by collection: a second failure on a collection is added to the first, not written over it. */
	@Test
	public void testTwoFailuresOnTheSameCollectionAreBothInTheReport() throws Exception {
		final IndexSpec uniqueReference = IndexSpec.asc("reference").unique();
		final IndexSpec uniqueLabel = IndexSpec.asc("label").unique();
		collection().insertOne(new Document("reference", "same").append("label", "same"));
		collection().insertOne(new Document("reference", "same").append("label", "same"));

		final IndexReport report = synchronizeDeclared(false, true, uniqueReference, uniqueLabel);

		Assertions.assertEquals(1, report.failures().size());
		final String failure = report.failures().get(COLLECTION);
		Assertions.assertTrue(failure.contains(uniqueReference.getName()), failure);
		Assertions.assertTrue(failure.contains(uniqueLabel.getName()), failure);
	}

	@Test
	public void testObsoleteIndexStaysWhenItsReplacementFailsToBuildAndTheEngineDoesNotFailFast() throws Exception {
		final IndexSpec old = IndexSpec.asc("reference").name("first").unique().sparse();
		final IndexSpec wanted = IndexSpec.asc("reference").name("second").unique();
		final IndexSpec other = IndexSpec.asc("label").unique();
		synchronizeDeclared(old, IndexSpec.asc("label"));
		insertTwoDocumentsWithoutReference();

		final IndexReport report = synchronizeDeclared(false, true, wanted, other);

		Assertions.assertFalse(report.isSuccess());
		final String failure = report.failures().get(COLLECTION);
		Assertions.assertTrue(failure.contains("kar_second"), failure);
		// The entry names the obsolete index that was kept, not only the log.
		Assertions.assertTrue(failure.contains("obsolete index [kar_first] was kept"), failure);
		// The index 'second' was to replace is the only one on its keys: it is not dropped at the end of the run.
		Assertions.assertEquals(Set.of("_id_", "kar_first", other.getName()), realIndexNames());
		Assertions.assertEquals(List.of("kar_label_1"), report.dropped().get(COLLECTION));
		// Not cached as in sync: the next run tries again.
		final IndexReport second = synchronizeDeclared(false, true, wanted, other);
		Assertions.assertTrue(second.skippedCollections().isEmpty());
		Assertions.assertFalse(second.isSuccess());
		Assertions.assertTrue(realIndexNames().contains("kar_first"));
	}

	// ========== cache ==========

	@Test
	public void testCacheSkipsAnAlreadySynchronizedCollection() throws Exception {
		final IndexEngine engine = engine(IndexModelEngine.class);
		engine.synchronize();

		final IndexReport second = engine.synchronize();

		Assertions.assertEquals(List.of(COLLECTION), second.skippedCollections());
		Assertions.assertEquals(0, second.createdCount());
	}

	@Test
	public void testCacheIsInvalidatedByAChangedDeclaration() throws Exception {
		engine(IndexModelEngine.class).synchronize();

		// Different declarations on the same collection: the fingerprint differs, no skip.
		final IndexReport report = engine(IndexModelEngineChanged.class).synchronize();

		Assertions.assertTrue(report.skippedCollections().isEmpty());
		Assertions.assertEquals(1, report.createdCount());
	}

	@Test
	public void testStrictModeChangeInvalidatesTheCache() throws Exception {
		final IndexEngine strict = engine(IndexModelEngine.class);
		strict.synchronize();

		final IndexEngine tolerant = engine(IndexModelEngine.class);
		tolerant.setDropUnmanaged(false);
		final IndexReport report = tolerant.synchronize();

		// The option belongs to the fingerprint: the collection is re-checked, not skipped.
		Assertions.assertTrue(report.skippedCollections().isEmpty());
	}

	@Test
	public void testForceCheckIgnoresTheCache() throws Exception {
		final IndexEngine engine = engine(IndexModelEngine.class);
		engine.synchronize();
		// An index removed behind the engine's back: the cache alone would miss it.
		collection().dropIndex("kar_companyId_1_createdOn_-1");

		engine.setForceCheck(true);
		final IndexReport report = engine.synchronize();

		Assertions.assertEquals(1, report.createdCount());
		Assertions.assertTrue(realIndexNames().contains("kar_companyId_1_createdOn_-1"));
	}

	@Test
	public void testCacheCollectionIsNeverManaged() throws Exception {
		final IndexEngine engine = new IndexEngine();
		engine.addClass(IndexModelEngine.class);
		Assertions.assertEquals(List.of(COLLECTION), engine.getCollections());
	}
}
