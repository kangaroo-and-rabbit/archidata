package org.atriasoft.archidata.index;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.stream.Collectors;

import org.bson.BsonDocument;
import org.bson.BsonInt32;
import org.bson.BsonString;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.mongodb.MongoCommandException;
import com.mongodb.MongoException;
import com.mongodb.MongoExecutionTimeoutException;
import com.mongodb.MongoInterruptedException;
import com.mongodb.MongoNodeIsRecoveringException;
import com.mongodb.MongoNotPrimaryException;
import com.mongodb.MongoSocketReadException;
import com.mongodb.MongoWriteConcernException;
import com.mongodb.ServerAddress;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.IndexOptions;

import test.atriasoft.archidata.ConfigureDb;

/**
 * The branches of an attempt to make room for an index that a real server does not reach on its own: the
 * writes are real, except the one a test makes fail through the {@link IndexEngine.IndexWriter} seam.
 */
public class TestIndexEngineMakeRoom {

	private static final String COLLECTION = "IndexMakeRoomTable";

	@BeforeAll
	public static void configure() throws Exception {
		TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
		ConfigureDb.configure();
	}

	@AfterAll
	public static void clear() throws IOException {
		ConfigureDb.clear();
	}

	@BeforeEach
	public void cleanState() {
		collection().drop();
	}

	private static MongoDatabase db() {
		return ConfigureDb.da.getInterface().getDatabase();
	}

	private static MongoCollection<Document> collection() {
		return db().getCollection(COLLECTION);
	}

	private static Set<String> names() {
		return collection().listIndexes().into(new java.util.ArrayList<>()).stream()
				.map(index -> index.getString("name")).collect(Collectors.toSet());
	}

	private static MongoCommandException serverError(final int code) {
		return new MongoCommandException(new BsonDocument("ok", new BsonInt32(0)).append("code", new BsonInt32(code))
				.append("errmsg", new BsonString("injected error " + code)), new ServerAddress());
	}

	/** The pending drops of a run that found these indexes obsolete. */
	private static Map<String, IndexAction> pending(final String... names) {
		final Map<String, IndexAction> out = new LinkedHashMap<>();
		for (final String name : names) {
			out.put(name, new IndexAction(COLLECTION, IndexAction.Kind.DROP, name, null, "not declared any more"));
		}
		return out;
	}

	/** The real writer, but for the calls a test makes fail. */
	private static final class FailingWriter implements IndexEngine.IndexWriter {
		private final IndexEngine.IndexWriter real = IndexEngine.writerOf(db(), collection());
		private int createCalls = 0;
		private int dropCalls = 0;
		int failCreateFrom = Integer.MAX_VALUE;
		RuntimeException createFailure = null;
		Error createError = null;
		boolean interruptOnCreateFailure = false;
		int failDropFrom = Integer.MAX_VALUE;
		RuntimeException dropFailure = null;
		RuntimeException restoreFailure = null;

		@Override
		public void create(final IndexSpec spec) {
			this.createCalls++;
			if (this.createCalls >= this.failCreateFrom) {
				if (this.interruptOnCreateFailure) {
					// What the driver does when the thread is interrupted during a call: it sets the flag again.
					Thread.currentThread().interrupt();
				}
				if (this.createError != null) {
					throw this.createError;
				}
				throw this.createFailure;
			}
			this.real.create(spec);
		}

		@Override
		public void drop(final String name) {
			this.dropCalls++;
			if (this.dropCalls >= this.failDropFrom) {
				throw this.dropFailure;
			}
			this.real.drop(name);
		}

		@Override
		public void restore(final Document definition) {
			if (this.restoreFailure != null) {
				throw this.restoreFailure;
			}
			this.real.restore(definition);
		}
	}

	private static void plant(final String name, final boolean unique) {
		collection().createIndex(new Document("label", 1), new IndexOptions().name(name).unique(unique));
	}

	private static IndexSpec declared() {
		return IndexSpec.asc("label").name("d");
	}

	/** Run the attempt, and hand back what it threw. */
	private static RuntimeException attempt(
			final FailingWriter writer,
			final Map<String, IndexAction> pending,
			final IndexEngine.Attempt attempt) {
		return Assertions.assertThrows(RuntimeException.class,
				() -> IndexEngine.createOrMakeRoom(db(), collection(), declared(), pending, attempt, writer));
	}

	@Test
	public void testDroppedIndexIsRebuiltWhenTheCreationFailsOnTheData() {
		plant("kar_x", false);
		final FailingWriter writer = new FailingWriter();
		final MongoCommandException duplicates = serverError(11000);
		writer.failCreateFrom = 2;
		writer.createFailure = duplicates;
		final Map<String, IndexAction> pending = pending("kar_x");
		final IndexEngine.Attempt attempt = new IndexEngine.Attempt();

		final RuntimeException thrown = attempt(writer, pending, attempt);

		Assertions.assertSame(duplicates, thrown, "the original exception is the one thrown");
		Assertions.assertEquals(Set.of("_id_", "kar_x"), names());
		Assertions.assertTrue(attempt.dropped.isEmpty(), "nothing is gone: " + attempt.dropped);
		Assertions.assertEquals(Set.of("kar_x"), pending.keySet(), "back among the indexes the run drops at its end");
		final String message = IndexEngine.failureMessage(COLLECTION,
				new IndexAction(COLLECTION, IndexAction.Kind.CREATE, "kar_d", declared(), null), duplicates, attempt);
		Assertions.assertTrue(message.contains("rebuilt as it was"), message);
		Assertions.assertFalse(message.contains("does not hold it any more"), message);
		Assertions.assertFalse(message.contains("unknown"), message);
	}

	@Test
	public void testDroppedIndexIsRebuiltWhenTheConnectionIsLostAndTheStateIsSaidUnknown() {
		plant("kar_x", false);
		final FailingWriter writer = new FailingWriter();
		final MongoSocketReadException lost = new MongoSocketReadException("lost", new ServerAddress());
		writer.failCreateFrom = 2;
		writer.createFailure = lost;
		final IndexEngine.Attempt attempt = new IndexEngine.Attempt();

		final RuntimeException thrown = attempt(writer, pending("kar_x"), attempt);

		Assertions.assertSame(lost, thrown);
		Assertions.assertTrue(names().contains("kar_x"));
		final String message = IndexEngine.failureMessage(COLLECTION,
				new IndexAction(COLLECTION, IndexAction.Kind.CREATE, "kar_d", declared(), null), lost, attempt);
		Assertions.assertTrue(message.contains("unknown"), message);
		Assertions.assertFalse(message.contains("does not hold it any more"), message);
	}

	@Test
	public void testDroppedIndexIsRebuiltWhenAnythingElseIsThrown() {
		plant("kar_x", false);
		final FailingWriter writer = new FailingWriter();
		final IllegalStateException boom = new IllegalStateException("boom");
		writer.failCreateFrom = 2;
		writer.createFailure = boom;

		final RuntimeException thrown = attempt(writer, pending("kar_x"), new IndexEngine.Attempt());

		Assertions.assertSame(boom, thrown);
		Assertions.assertTrue(names().contains("kar_x"));
	}

	@Test
	public void testIndexThatCannotBeRebuiltIsSaidGoneWhenTheServerAnswered() {
		plant("kar_x", false);
		final FailingWriter writer = new FailingWriter();
		final MongoCommandException duplicates = serverError(11000);
		writer.failCreateFrom = 2;
		writer.createFailure = duplicates;
		writer.restoreFailure = serverError(11000);
		final IndexEngine.Attempt attempt = new IndexEngine.Attempt();

		attempt(writer, pending("kar_x"), attempt);

		Assertions.assertEquals(Set.of("_id_"), names());
		final String message = IndexEngine.failureMessage(COLLECTION,
				new IndexAction(COLLECTION, IndexAction.Kind.CREATE, "kar_d", declared(), null), duplicates, attempt);
		Assertions.assertTrue(message.contains("COULD NOT be rebuilt"), message);
		Assertions.assertTrue(message.contains("does not hold it any more"), message);
	}

	@Test
	public void testIndexThatCannotBeRebuiltIsSaidUnknownWhenTheConnectionIsLost() {
		plant("kar_x", false);
		final FailingWriter writer = new FailingWriter();
		final MongoCommandException duplicates = serverError(11000);
		writer.failCreateFrom = 2;
		writer.createFailure = duplicates;
		writer.restoreFailure = new MongoSocketReadException("lost", new ServerAddress());
		final IndexEngine.Attempt attempt = new IndexEngine.Attempt();

		attempt(writer, pending("kar_x"), attempt);

		final String message = IndexEngine.failureMessage(COLLECTION,
				new IndexAction(COLLECTION, IndexAction.Kind.CREATE, "kar_d", declared(), null), duplicates, attempt);
		Assertions.assertTrue(message.contains("COULD NOT be rebuilt"), message);
		Assertions.assertTrue(message.contains("unknown"), message);
		Assertions.assertFalse(message.contains("does not hold it any more"), message);
	}

	@Test
	public void testEveryDroppedIndexIsRebuiltWhenTheSecondDropFails() {
		// 'kar_x1' (unique) goes first and does not remove the refusal, 'kar_x2' (plain) is the one MongoDB refuses on.
		plant("kar_x1", true);
		plant("kar_x2", false);
		final FailingWriter writer = new FailingWriter();
		final MongoCommandException failure = serverError(13);
		writer.failDropFrom = 2;
		writer.dropFailure = failure;
		final Map<String, IndexAction> pending = pending("kar_x1", "kar_x2");
		final IndexEngine.Attempt attempt = new IndexEngine.Attempt();

		final RuntimeException thrown = attempt(writer, pending, attempt);

		Assertions.assertSame(failure, thrown);
		Assertions.assertEquals(Set.of("_id_", "kar_x1", "kar_x2"), names());
		Assertions.assertTrue(attempt.dropped.isEmpty(), "nothing is gone: " + attempt.dropped);
		Assertions.assertEquals(Set.of("kar_x1", "kar_x2"), pending.keySet());
		Assertions.assertTrue(
				collection().listIndexes().into(new java.util.ArrayList<>()).stream()
						.filter(index -> "kar_x1".equals(index.getString("name")))
						.allMatch(index -> Boolean.TRUE.equals(index.getBoolean("unique"))),
				"the unique index is rebuilt unique");
	}

	@Test
	public void testNothingIsDroppedWhenTheRefusedIndexIsNotAPendingDrop() {
		plant("kar_x", false);
		final FailingWriter writer = new FailingWriter();

		final RuntimeException thrown = attempt(writer, pending(), new IndexEngine.Attempt());

		Assertions.assertTrue(thrown instanceof MongoCommandException, thrown.toString());
		Assertions.assertEquals(0, writer.dropCalls);
		Assertions.assertEquals(Set.of("_id_", "kar_x"), names());
	}

	@Test
	public void testSafeToDropIsEmptyWhenOneIndexOnTheKeysIsOnAnotherFilter() {
		final IndexSpec spec = declared();
		final Document id = new Document("name", "_id_").append("key", new Document("_id", 1));
		final Document same = new Document("name", "kar_a").append("key", new Document("label", 1));
		final Document filtered = new Document("name", "kar_b").append("key", new Document("label", 1))
				.append("partialFilterExpression", new Document("reference", "x"));
		final Map<String, Document> existing = new LinkedHashMap<>();
		existing.put("_id_", id);
		existing.put("kar_a", same);
		Assertions.assertEquals(List.of(same), IndexEngine.indexesSafeToDrop(spec, existing, Set.of("kar_a")));

		existing.put("kar_b", filtered);
		Assertions.assertTrue(IndexEngine.indexesSafeToDrop(spec, existing, Set.of("kar_a", "kar_b")).isEmpty());
		// A different collation is another index to MongoDB: it does not count.
		filtered.append("collation", new Document("locale", "fr"));
		Assertions.assertEquals(List.of(same), IndexEngine.indexesSafeToDrop(spec, existing, Set.of("kar_a", "kar_b")));
		// An index that is not a pending drop, on the keys: nothing goes.
		Assertions.assertTrue(IndexEngine.indexesSafeToDrop(spec, existing, Set.of("kar_b")).isEmpty());
	}

	@Test
	public void testDroppedIndexIsRebuiltWhenTheCreationIsInterruptedAndTheFlagIsKept() {
		plant("kar_x", false);
		final FailingWriter writer = new FailingWriter();
		final MongoInterruptedException interrupted = new MongoInterruptedException("interrupted", null);
		writer.failCreateFrom = 2;
		writer.createFailure = interrupted;
		writer.interruptOnCreateFailure = true;
		final IndexEngine.Attempt attempt = new IndexEngine.Attempt();
		final boolean flagAfter;
		final Set<String> after;
		final RuntimeException thrown;
		try {
			thrown = attempt(writer, pending("kar_x"), attempt);
			flagAfter = Thread.currentThread().isInterrupted();
		} finally {
			// Whatever happens, the test thread must not stay interrupted.
			Thread.interrupted();
		}
		after = names();

		Assertions.assertSame(interrupted, thrown);
		Assertions.assertTrue(flagAfter, "the interruption is still there for the caller");
		Assertions.assertTrue(after.contains("kar_x"), "rebuilt although the flag was set: " + after);
		Assertions.assertTrue(attempt.dropped.isEmpty(), "nothing is gone: " + attempt.dropped);
		Assertions.assertTrue(attempt.stateUnknown, "an interrupted creation says nothing about the new index");
	}

	@Test
	public void testFailedRebuildIsAddedAsSuppressedToTheOriginalException() {
		plant("kar_x", false);
		final FailingWriter writer = new FailingWriter();
		final MongoCommandException duplicates = serverError(11000);
		final MongoCommandException refused = serverError(13);
		writer.failCreateFrom = 2;
		writer.createFailure = duplicates;
		writer.restoreFailure = refused;

		final RuntimeException thrown = attempt(writer, pending("kar_x"), new IndexEngine.Attempt());

		Assertions.assertSame(duplicates, thrown);
		Assertions.assertArrayEquals(new Throwable[] { refused }, thrown.getSuppressed());
	}

	@Test
	public void testDroppedIndexIsRebuiltWhenAnErrorIsThrownAndTheErrorPropagates() {
		plant("kar_x", false);
		final FailingWriter writer = new FailingWriter();
		final StackOverflowError error = new StackOverflowError("injected");
		writer.failCreateFrom = 2;
		writer.createError = error;

		final StackOverflowError thrown = Assertions.assertThrows(StackOverflowError.class, () -> IndexEngine
				.createOrMakeRoom(db(), collection(), declared(), pending("kar_x"), new IndexEngine.Attempt(), writer));

		Assertions.assertSame(error, thrown);
		Assertions.assertTrue(names().contains("kar_x"));
	}

	@Test
	public void testOnlyAnAnswerOfTheServerRefusingTheCommandIsDefinite() {
		Assertions.assertTrue(IndexEngine.isDefinite(serverError(11000)));
		Assertions.assertTrue(IndexEngine.isDefinite(serverError(13)));
		// A state change: the build may go on, or end on another node.
		Assertions.assertFalse(IndexEngine.isDefinite(serverError(11602)));
		Assertions.assertFalse(IndexEngine.isDefinite(serverError(10107)));
		Assertions.assertFalse(IndexEngine.isDefinite(serverError(189)));
		Assertions.assertFalse(IndexEngine.isDefinite(serverError(50)));
		final MongoCommandException labelled = serverError(13);
		labelled.addLabel(MongoException.RETRYABLE_ERROR_LABEL);
		Assertions.assertFalse(IndexEngine.isDefinite(labelled));
		final BsonDocument reply = new BsonDocument("ok", new BsonInt32(0)).append("code", new BsonInt32(10107));
		Assertions.assertFalse(IndexEngine.isDefinite(new MongoNotPrimaryException(reply, new ServerAddress())));
		Assertions.assertFalse(IndexEngine.isDefinite(new MongoNodeIsRecoveringException(
				new BsonDocument("ok", new BsonInt32(0)).append("code", new BsonInt32(11602)), new ServerAddress())));
		Assertions.assertFalse(IndexEngine.isDefinite(new MongoExecutionTimeoutException(50, "timeout")));
		Assertions.assertFalse(IndexEngine.isDefinite(new MongoInterruptedException("interrupted", null)));
		Assertions.assertFalse(IndexEngine.isDefinite(new MongoSocketReadException("lost", new ServerAddress())));
		Assertions.assertFalse(IndexEngine.isDefinite(new IllegalStateException("boom")));
		Assertions.assertFalse(IndexEngine.isDefinite(new MongoWriteConcernException(
				new com.mongodb.bulk.WriteConcernError(64, "WriteConcernFailed", "w", new BsonDocument()),
				com.mongodb.WriteConcernResult.acknowledged(0, false, null), new ServerAddress())));
	}

	@Test
	public void testAStepDownAfterTheDropNeverSaysTheCollectionDoesNotHoldTheIndex() {
		plant("kar_x", false);
		final FailingWriter writer = new FailingWriter();
		final MongoCommandException stepDown = serverError(11602);
		writer.failCreateFrom = 2;
		writer.createFailure = stepDown;
		final IndexEngine.Attempt attempt = new IndexEngine.Attempt();
		attempt(writer, pending("kar_x"), attempt);

		final String message = IndexEngine.failureMessage(COLLECTION,
				new IndexAction(COLLECTION, IndexAction.Kind.CREATE, "kar_d", declared(), null), stepDown, attempt);

		Assertions.assertTrue(message.contains("unknown"), message);
		Assertions.assertFalse(message.contains("does not hold it any more"), message);
	}
}
