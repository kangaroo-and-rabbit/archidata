package test.atriasoft.archidata.dataAccess.relationships;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import org.atriasoft.archidata.annotation.Collection;
import org.atriasoft.archidata.annotation.Field;
import org.atriasoft.archidata.annotation.ManyToOneDoc;
import org.atriasoft.archidata.dataAccess.options.FilterValue;
import org.atriasoft.archidata.exception.DataAccessException;
import org.atriasoft.archidata.model.OIDGenericData;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import test.atriasoft.archidata.ConfigureDb;
import test.atriasoft.archidata.dataAccess.model.TypeManyToManyDocOIDRemote;
import test.atriasoft.archidata.dataAccess.model.TypeManyToManyDocOIDRoot;
import test.atriasoft.archidata.dataAccess.model.TypeManyToManyDocOIDRootExpand;
import test.atriasoft.archidata.dataAccess.model.TypeManyToOneDocOIDChildExpand;
import test.atriasoft.archidata.dataAccess.model.TypeManyToOneDocOIDChildTTT;
import test.atriasoft.archidata.dataAccess.model.TypeManyToOneDocOIDParentIgnore;
import test.atriasoft.archidata.dataAccess.model.TypeOneToManyDocOIDRemote;
import test.atriasoft.archidata.dataAccess.model.TypeOneToManyDocOIDRoot;
import test.atriasoft.archidata.dataAccess.model.TypeOneToManyDocOIDRootExpand;

/**
 * A relation field declared with the target entity (to expand it on read) is not writable: a write with a value in
 * it is refused before anything is written, a {@code null} value there is left alone.
 */
class TestExpandedRelationWrite {

	private static final String M2O_CHILD = "TypeManyToOneDocOIDChild";
	private static final String M2O_PARENT = "TypeManyToOneDocOIDParent";
	private static final String O2M_ROOT = "TypeOneToManyDocOIDRoot";
	private static final String O2M_REMOTE = "TypeOneToManyDocOIDRemote";
	private static final String M2M_ROOT = "TypeManyToManyDocOIDRoot";
	private static final String M2M_REMOTE = "TypeManyToManyDocOIDRemote";

	@BeforeAll
	static void setup() throws Exception {
		ConfigureDb.configure();
	}

	@AfterAll
	static void cleanup() throws IOException {
		ConfigureDb.clear();
	}

	private static List<Document> raw(final String... collections) throws Exception {
		final List<Document> out = new ArrayList<>();
		for (final String collection : collections) {
			out.addAll(ConfigureDb.da.getBsonDocuments(collection));
		}
		return out;
	}

	/** Runs the write, expects the refusal, and checks that no document of the collections moved. */
	private static void assertRefused(
			final Class<?> expandedClass,
			final String fieldName,
			final Executable write,
			final String... collections) throws Exception {
		final List<Document> before = raw(collections);
		final DataAccessException ex = Assertions.assertThrows(DataAccessException.class, write);
		Assertions.assertTrue(ex.getMessage().contains(expandedClass.getSimpleName()), ex.getMessage());
		Assertions.assertTrue(ex.getMessage().contains(fieldName), ex.getMessage());
		Assertions.assertTrue(ex.getMessage().contains("key"), ex.getMessage());
		Assertions.assertEquals(before, raw(collections));
	}

	// ========== ManyToOne ==========

	@Test
	void manyToOneWriteIsRefused() throws Exception {
		final TypeManyToOneDocOIDParentIgnore p1 = ConfigureDb.da
				.insert(new TypeManyToOneDocOIDParentIgnore("p1", new ArrayList<>()));
		final TypeManyToOneDocOIDParentIgnore p2 = ConfigureDb.da
				.insert(new TypeManyToOneDocOIDParentIgnore("p2", new ArrayList<>()));
		final TypeManyToOneDocOIDChildTTT seed = ConfigureDb.da
				.insert(new TypeManyToOneDocOIDChildTTT("seed", p1.getOid()));

		final TypeManyToOneDocOIDChildExpand body = new TypeManyToOneDocOIDChildExpand();
		body.otherData = "body";
		body.parent = p2;
		assertRefused(TypeManyToOneDocOIDChildExpand.class, "parent", () -> ConfigureDb.da.insert(body), M2O_CHILD,
				M2O_PARENT);
		assertRefused(TypeManyToOneDocOIDChildExpand.class, "parent",
				() -> ConfigureDb.da.updateById(body, seed.getOid()), M2O_CHILD, M2O_PARENT);
		assertRefused(TypeManyToOneDocOIDChildExpand.class, "parent",
				() -> ConfigureDb.da.updateById(body, seed.getOid(), new FilterValue("parentOid")), M2O_CHILD,
				M2O_PARENT);

		// The field is not written when the update does not name it:
		Assertions.assertEquals(1, ConfigureDb.da.updateById(body, seed.getOid(), new FilterValue("otherData")));
		Assertions.assertEquals("body",
				ConfigureDb.da.getById(TypeManyToOneDocOIDChildTTT.class, seed.getOid()).otherData);
		Assertions.assertEquals(p1.getOid(),
				ConfigureDb.da.getById(TypeManyToOneDocOIDChildTTT.class, seed.getOid()).parentOid);
	}

	@Test
	void manyToOneNullKeepsTheStoredKeyAndReadsStillExpand() throws Exception {
		final TypeManyToOneDocOIDParentIgnore p = ConfigureDb.da
				.insert(new TypeManyToOneDocOIDParentIgnore("pNull", new ArrayList<>()));
		final TypeManyToOneDocOIDChildTTT seed = ConfigureDb.da
				.insert(new TypeManyToOneDocOIDChildTTT("seedNull", p.getOid()));
		final TypeManyToOneDocOIDChildExpand read = ConfigureDb.da.getById(TypeManyToOneDocOIDChildExpand.class,
				seed.getOid());
		Assertions.assertNotNull(read.parent);
		Assertions.assertEquals(p.getOid(), read.parent.getOid());

		final TypeManyToOneDocOIDChildExpand body = new TypeManyToOneDocOIDChildExpand();
		body.otherData = "kept";
		body.parent = null;
		Assertions.assertEquals(1, ConfigureDb.da.updateById(body, seed.getOid()));
		final TypeManyToOneDocOIDChildTTT after = ConfigureDb.da.getById(TypeManyToOneDocOIDChildTTT.class,
				seed.getOid());
		Assertions.assertEquals("kept", after.otherData);
		Assertions.assertEquals(p.getOid(), after.parentOid);
		Assertions.assertEquals(List.of(seed.getOid()),
				ConfigureDb.da.getById(TypeManyToOneDocOIDParentIgnore.class, p.getOid()).childOids);
		// a partial update naming the field, and an insert, with null: no error
		Assertions.assertEquals(1, ConfigureDb.da.updateById(body, seed.getOid(), new FilterValue("parentOid")));
		Assertions.assertEquals(p.getOid(),
				ConfigureDb.da.getById(TypeManyToOneDocOIDChildTTT.class, seed.getOid()).parentOid);
		Assertions.assertNotNull(ConfigureDb.da.insert(body).getOid());
	}

	/** A model carrying the key and the expanded view of the relation on one stored name. */
	@Collection("TypeManyToOneDocOIDChild")
	public static class KeyAndExpanded extends OIDGenericData {
		public String otherData;
		@ManyToOneDoc(targetEntity = TypeManyToOneDocOIDParentIgnore.class, remoteField = "childOids")
		@Field("parentOid")
		public ObjectId parentKey;
		@ManyToOneDoc(targetEntity = TypeManyToOneDocOIDParentIgnore.class, remoteField = "childOids")
		@Field("parentOid")
		public TypeManyToOneDocOIDParentIgnore parent;
	}

	@Test
	void keyAndExpandedFieldsOnOneStoredNameWriteTheKey() throws Exception {
		final TypeManyToOneDocOIDParentIgnore p1 = ConfigureDb.da
				.insert(new TypeManyToOneDocOIDParentIgnore("sp1", new ArrayList<>()));
		final TypeManyToOneDocOIDParentIgnore p2 = ConfigureDb.da
				.insert(new TypeManyToOneDocOIDParentIgnore("sp2", new ArrayList<>()));
		final KeyAndExpanded body = new KeyAndExpanded();
		body.otherData = "both";
		body.parentKey = p1.getOid();
		body.parent = p1;
		final KeyAndExpanded inserted = ConfigureDb.da.insert(body);
		Assertions.assertEquals(p1.getOid(), ConfigureDb.da.getById(KeyAndExpanded.class, inserted.getOid()).parentKey);
		// partial update naming the stored name: the key is written, the expanded field is not refused
		body.parentKey = p2.getOid();
		body.parent = p1;
		Assertions.assertEquals(1, ConfigureDb.da.updateById(body, inserted.getOid(), new FilterValue("parentOid")));
		Assertions.assertEquals(p2.getOid(), ConfigureDb.da.getById(KeyAndExpanded.class, inserted.getOid()).parentKey);
		// full update
		body.parentKey = p1.getOid();
		body.parent = p2;
		Assertions.assertEquals(1, ConfigureDb.da.updateById(body, inserted.getOid()));
		Assertions.assertEquals(p1.getOid(), ConfigureDb.da.getById(KeyAndExpanded.class, inserted.getOid()).parentKey);
	}

	// ========== OneToMany ==========

	@Test
	void oneToManyWriteIsRefused() throws Exception {
		final TypeOneToManyDocOIDRemote r1 = ConfigureDb.da.insert(remoteOneToMany("r1"));
		final TypeOneToManyDocOIDRemote r2 = ConfigureDb.da.insert(remoteOneToMany("r2"));
		final TypeOneToManyDocOIDRoot seed = new TypeOneToManyDocOIDRoot();
		seed.otherData = "seed";
		seed.remoteIds = new ArrayList<>(List.of(r1.getOid()));
		final TypeOneToManyDocOIDRoot seeded = ConfigureDb.da.insert(seed);

		final TypeOneToManyDocOIDRootExpand body = new TypeOneToManyDocOIDRootExpand();
		body.otherData = "body";
		body.remotes = new ArrayList<>(List.of(r2));
		assertRefused(TypeOneToManyDocOIDRootExpand.class, "remotes", () -> ConfigureDb.da.insert(body), O2M_ROOT,
				O2M_REMOTE);
		assertRefused(TypeOneToManyDocOIDRootExpand.class, "remotes",
				() -> ConfigureDb.da.updateById(body, seeded.getOid()), O2M_ROOT, O2M_REMOTE);
		assertRefused(TypeOneToManyDocOIDRootExpand.class, "remotes",
				() -> ConfigureDb.da.updateById(body, seeded.getOid(), new FilterValue("remoteIds")), O2M_ROOT,
				O2M_REMOTE);
		// An empty list is a value too:
		final TypeOneToManyDocOIDRootExpand empty = new TypeOneToManyDocOIDRootExpand();
		empty.remotes = new ArrayList<>();
		assertRefused(TypeOneToManyDocOIDRootExpand.class, "remotes",
				() -> ConfigureDb.da.updateById(empty, seeded.getOid()), O2M_ROOT, O2M_REMOTE);
	}

	@Test
	void oneToManyNullKeepsTheStoredKeysAndReadsStillExpand() throws Exception {
		final TypeOneToManyDocOIDRemote r1 = ConfigureDb.da.insert(remoteOneToMany("rn1"));
		final TypeOneToManyDocOIDRoot seed = new TypeOneToManyDocOIDRoot();
		seed.otherData = "seedNull";
		seed.remoteIds = new ArrayList<>(List.of(r1.getOid()));
		final TypeOneToManyDocOIDRoot seeded = ConfigureDb.da.insert(seed);
		final TypeOneToManyDocOIDRootExpand read = ConfigureDb.da.getById(TypeOneToManyDocOIDRootExpand.class,
				seeded.getOid());
		Assertions.assertEquals(1, read.remotes.size());

		final TypeOneToManyDocOIDRootExpand body = new TypeOneToManyDocOIDRootExpand();
		body.otherData = "kept";
		Assertions.assertEquals(1, ConfigureDb.da.updateById(body, seeded.getOid()));
		final TypeOneToManyDocOIDRoot after = ConfigureDb.da.getById(TypeOneToManyDocOIDRoot.class, seeded.getOid());
		Assertions.assertEquals("kept", after.otherData);
		Assertions.assertEquals(List.of(r1.getOid()), after.remoteIds);
		Assertions.assertEquals(seeded.getOid(),
				ConfigureDb.da.getById(TypeOneToManyDocOIDRemote.class, r1.getOid()).rootOid);
		Assertions.assertEquals(1, ConfigureDb.da.updateById(body, seeded.getOid(), new FilterValue("remoteIds")));
		Assertions.assertEquals(List.of(r1.getOid()),
				ConfigureDb.da.getById(TypeOneToManyDocOIDRoot.class, seeded.getOid()).remoteIds);
		Assertions.assertNotNull(ConfigureDb.da.insert(body).getOid());
	}

	// ========== ManyToMany ==========

	@Test
	void manyToManyWriteIsRefused() throws Exception {
		final TypeManyToManyDocOIDRemote r1 = ConfigureDb.da.insert(remoteManyToMany("r1"));
		final TypeManyToManyDocOIDRemote r2 = ConfigureDb.da.insert(remoteManyToMany("r2"));
		final TypeManyToManyDocOIDRoot seed = new TypeManyToManyDocOIDRoot();
		seed.otherData = "seed";
		seed.remote = new ArrayList<>(List.of(r1.getOid()));
		final TypeManyToManyDocOIDRoot seeded = ConfigureDb.da.insert(seed);

		final TypeManyToManyDocOIDRootExpand body = new TypeManyToManyDocOIDRootExpand();
		body.otherData = "body";
		body.remote = new ArrayList<>(List.of(r2));
		assertRefused(TypeManyToManyDocOIDRootExpand.class, "remote", () -> ConfigureDb.da.insert(body), M2M_ROOT,
				M2M_REMOTE);
		assertRefused(TypeManyToManyDocOIDRootExpand.class, "remote",
				() -> ConfigureDb.da.updateById(body, seeded.getOid()), M2M_ROOT, M2M_REMOTE);
		assertRefused(TypeManyToManyDocOIDRootExpand.class, "remote",
				() -> ConfigureDb.da.updateById(body, seeded.getOid(), new FilterValue("remote")), M2M_ROOT,
				M2M_REMOTE);
	}

	@Test
	void manyToManyNullKeepsTheStoredKeysAndReadsStillExpand() throws Exception {
		final TypeManyToManyDocOIDRemote r1 = ConfigureDb.da.insert(remoteManyToMany("rn1"));
		final TypeManyToManyDocOIDRoot seed = new TypeManyToManyDocOIDRoot();
		seed.otherData = "seedNull";
		seed.remote = new ArrayList<>(List.of(r1.getOid()));
		final TypeManyToManyDocOIDRoot seeded = ConfigureDb.da.insert(seed);
		final TypeManyToManyDocOIDRootExpand read = ConfigureDb.da.getById(TypeManyToManyDocOIDRootExpand.class,
				seeded.getOid());
		Assertions.assertEquals(1, read.remote.size());

		final TypeManyToManyDocOIDRootExpand body = new TypeManyToManyDocOIDRootExpand();
		body.otherData = "kept";
		Assertions.assertEquals(1, ConfigureDb.da.updateById(body, seeded.getOid()));
		final TypeManyToManyDocOIDRoot after = ConfigureDb.da.getById(TypeManyToManyDocOIDRoot.class, seeded.getOid());
		Assertions.assertEquals("kept", after.otherData);
		Assertions.assertEquals(List.of(r1.getOid()), after.remote);
		Assertions.assertEquals(List.of(seeded.getOid()),
				ConfigureDb.da.getById(TypeManyToManyDocOIDRemote.class, r1.getOid()).remoteToParent);
		Assertions.assertEquals(1, ConfigureDb.da.updateById(body, seeded.getOid(), new FilterValue("remote")));
		Assertions.assertEquals(List.of(r1.getOid()),
				ConfigureDb.da.getById(TypeManyToManyDocOIDRoot.class, seeded.getOid()).remote);
		Assertions.assertNotNull(ConfigureDb.da.insert(body).getOid());
	}

	private static TypeOneToManyDocOIDRemote remoteOneToMany(final String data) {
		final TypeOneToManyDocOIDRemote remote = new TypeOneToManyDocOIDRemote();
		remote.data = data;
		return remote;
	}

	private static TypeManyToManyDocOIDRemote remoteManyToMany(final String data) {
		final TypeManyToManyDocOIDRemote remote = new TypeManyToManyDocOIDRemote();
		remote.data = data;
		return remote;
	}
}
