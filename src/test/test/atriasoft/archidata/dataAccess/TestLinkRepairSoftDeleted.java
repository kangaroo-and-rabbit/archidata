package test.atriasoft.archidata.dataAccess;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import org.atriasoft.archidata.annotation.ManyToManyDoc;
import org.atriasoft.archidata.annotation.ManyToOneDoc;
import org.atriasoft.archidata.annotation.OneToManyDoc;
import org.atriasoft.archidata.dataAccess.commonTools.LinkRepairTools;
import org.atriasoft.archidata.dataAccess.commonTools.RepairReport;
import org.atriasoft.archidata.dataAccess.mongo.MongoLinkManager;
import org.atriasoft.archidata.dataAccess.options.AccessDeletedItems;
import org.atriasoft.archidata.dataAccess.options.ReadAllColumn;
import org.atriasoft.archidata.model.OIDGenericDataSoftDelete;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import test.atriasoft.archidata.ConfigureDb;

/**
 * A soft-deleted document counts as existing for {@link LinkRepairTools}: a link to it is removed only when the
 * other side is really gone, whatever the two flags; the flags only select the documents that are walked.
 */
class TestLinkRepairSoftDeleted {

	/** Root side of a many-to-many link, soft deletable. */
	public static class SdRoot extends OIDGenericDataSoftDelete {
		public String name;
		@ManyToManyDoc(targetEntity = SdRemote.class, remoteField = "roots")
		public List<ObjectId> remotes;
	}

	/** Remote side of a many-to-many link, soft deletable. */
	public static class SdRemote extends OIDGenericDataSoftDelete {
		public String name;
		@ManyToManyDoc(targetEntity = SdRoot.class, remoteField = "remotes")
		public List<ObjectId> roots;
	}

	/** Parent side of a one-to-many link, soft deletable. */
	public static class SdParent extends OIDGenericDataSoftDelete {
		public String name;
		@OneToManyDoc(targetEntity = SdChild.class, remoteField = "parent")
		public List<ObjectId> childs;
	}

	/** Child side of a one-to-many link, soft deletable. */
	public static class SdChild extends OIDGenericDataSoftDelete {
		public String name;
		@ManyToOneDoc(targetEntity = SdParent.class, remoteField = "childs", removeLinkWhenDelete = false)
		public ObjectId parent;
	}

	@BeforeAll
	static void setup() throws Exception {
		ConfigureDb.configure();
	}

	@AfterAll
	static void cleanup() throws IOException {
		ConfigureDb.clear();
	}

	@BeforeEach
	void clean() throws Exception {
		ConfigureDb.da.cleanAll(SdRoot.class);
		ConfigureDb.da.cleanAll(SdRemote.class);
		ConfigureDb.da.cleanAll(SdParent.class);
		ConfigureDb.da.cleanAll(SdChild.class);
	}

	private static <T> T readAny(final Class<T> clazz, final ObjectId id) throws Exception {
		return ConfigureDb.da.getById(clazz, id, new AccessDeletedItems(), new ReadAllColumn());
	}

	private static SdRoot root(final String name, final List<ObjectId> remotes) throws Exception {
		final SdRoot root = new SdRoot();
		root.name = name;
		root.remotes = remotes == null ? null : new ArrayList<>(remotes);
		return ConfigureDb.da.insert(root);
	}

	private static SdRemote remote(final String name) throws Exception {
		final SdRemote remote = new SdRemote();
		remote.name = name;
		return ConfigureDb.da.insert(remote);
	}

	private static SdParent parent(final String name) throws Exception {
		final SdParent parent = new SdParent();
		parent.name = name;
		return ConfigureDb.da.insert(parent);
	}

	private static SdChild child(final String name, final ObjectId parent) throws Exception {
		final SdChild child = new SdChild();
		child.name = name;
		child.parent = parent;
		return ConfigureDb.da.insert(child);
	}

	// ========== ManyToMany ==========

	@Test
	void manyToManySoftDeletedRemoteKeepsItsLink() throws Exception {
		final SdRemote remote = remote("x");
		final SdRoot root = root("r", List.of(remote.getOid()));
		Assertions.assertEquals(1, ConfigureDb.da.deleteSoftById(SdRemote.class, remote.getOid()));
		for (final boolean[] flags : new boolean[][] { { false, false }, { true, false }, { false, true },
				{ true, true } }) {
			final RepairReport report = LinkRepairTools.repairLinks(SdRoot.class, "remotes", flags[0], flags[1]);
			Assertions.assertEquals(0, report.getBrokenLinksRemoved(), report.toString());
			Assertions.assertEquals(List.of(remote.getOid()), readAny(SdRoot.class, root.getOid()).remotes);
		}
		// restored, the remote still lists the root:
		ConfigureDb.da.restoreById(SdRemote.class, remote.getOid());
		Assertions.assertEquals(List.of(root.getOid()), readAny(SdRemote.class, remote.getOid()).roots);
	}

	@Test
	void manyToManySoftDeletedRootKeepsItsReverseLink() throws Exception {
		final SdRemote remote = remote("x");
		final SdRoot root = root("r", List.of(remote.getOid()));
		Assertions.assertEquals(1, ConfigureDb.da.deleteSoftById(SdRoot.class, root.getOid()));
		for (final boolean[] flags : new boolean[][] { { false, false }, { true, false }, { false, true },
				{ true, true } }) {
			final RepairReport report = LinkRepairTools.repairLinks(SdRoot.class, "remotes", flags[0], flags[1]);
			Assertions.assertEquals(0, report.getBrokenLinksRemoved(), report.toString());
			Assertions.assertEquals(List.of(root.getOid()), readAny(SdRemote.class, remote.getOid()).roots);
		}
	}

	@Test
	void manyToManyHardDeletedDocumentStillBreaksTheLink() throws Exception {
		final SdRemote remote = remote("x");
		final SdRoot root = root("r", List.of(remote.getOid()));
		Assertions.assertEquals(1, ConfigureDb.da.deleteHardById(SdRemote.class, remote.getOid()));
		final RepairReport report = LinkRepairTools.repairLinks(SdRoot.class, "remotes", false, false);
		Assertions.assertEquals(1, report.getBrokenLinksRemoved(), report.toString());
		Assertions.assertTrue(readAny(SdRoot.class, root.getOid()).remotes == null
				|| readAny(SdRoot.class, root.getOid()).remotes.isEmpty());

		final SdRemote remote2 = remote("y");
		final SdRoot root2 = root("r2", List.of(remote2.getOid()));
		Assertions.assertEquals(1, ConfigureDb.da.deleteHardById(SdRoot.class, root2.getOid()));
		final RepairReport report2 = LinkRepairTools.repairLinks(SdRoot.class, "remotes", true, true);
		Assertions.assertEquals(1, report2.getBrokenLinksRemoved(), report2.toString());
		Assertions.assertTrue(readAny(SdRemote.class, remote2.getOid()).roots == null
				|| readAny(SdRemote.class, remote2.getOid()).roots.isEmpty());
	}

	@Test
	void manyToManyFlagsStillSelectTheWalkedDocuments() throws Exception {
		final SdRemote remote = remote("x");
		final SdRoot root = root("r", List.of(remote.getOid()));
		ConfigureDb.da.deleteSoftById(SdRemote.class, remote.getOid());
		// the reverse link of the soft-deleted remote is lost:
		MongoLinkManager.removeFromList(ConfigureDb.da, SdRemote.class, remote.getOid(), "roots", root.getOid());
		Assertions.assertTrue(readAny(SdRemote.class, remote.getOid()).roots == null
				|| readAny(SdRemote.class, remote.getOid()).roots.isEmpty());

		// not walked: the soft-deleted remote is left as it is, the link of the root is kept
		final RepairReport notWalked = LinkRepairTools.repairLinks(SdRoot.class, "remotes", false, false);
		Assertions.assertEquals(0, notWalked.getTotalFixes(), notWalked.toString());
		Assertions.assertTrue(readAny(SdRemote.class, remote.getOid()).roots == null
				|| readAny(SdRemote.class, remote.getOid()).roots.isEmpty());
		Assertions.assertEquals(List.of(remote.getOid()), readAny(SdRoot.class, root.getOid()).remotes);

		// walked: its reverse link is repaired
		final RepairReport walked = LinkRepairTools.repairLinks(SdRoot.class, "remotes", false, true);
		Assertions.assertEquals(1, walked.getMissingLinksAdded(), walked.toString());
		Assertions.assertEquals(List.of(root.getOid()), readAny(SdRemote.class, remote.getOid()).roots);
	}

	// ========== OneToMany ==========

	@Test
	void oneToManySoftDeletedChildKeepsItsLinkInTheParent() throws Exception {
		final SdParent parent = parent("p");
		final SdChild child = child("c", parent.getOid());
		Assertions.assertEquals(List.of(child.getOid()), readAny(SdParent.class, parent.getOid()).childs);
		Assertions.assertEquals(1, ConfigureDb.da.deleteSoftById(SdChild.class, child.getOid()));
		for (final boolean[] flags : new boolean[][] { { false, false }, { true, false }, { false, true },
				{ true, true } }) {
			final RepairReport report = LinkRepairTools.repairLinks(SdParent.class, "childs", flags[0], flags[1]);
			Assertions.assertEquals(0, report.getBrokenLinksRemoved(), report.toString());
			Assertions.assertEquals(List.of(child.getOid()), readAny(SdParent.class, parent.getOid()).childs);
		}
	}

	@Test
	void oneToManySoftDeletedParentKeepsTheParentOfItsChild() throws Exception {
		final SdParent parent = parent("p");
		final SdChild child = child("c", parent.getOid());
		Assertions.assertEquals(1, ConfigureDb.da.deleteSoftById(SdParent.class, parent.getOid()));
		for (final boolean[] flags : new boolean[][] { { false, false }, { true, false }, { false, true },
				{ true, true } }) {
			final RepairReport report = LinkRepairTools.repairLinks(SdParent.class, "childs", flags[0], flags[1]);
			Assertions.assertEquals(0, report.getBrokenLinksRemoved(), report.toString());
			Assertions.assertEquals(parent.getOid(), readAny(SdChild.class, child.getOid()).parent);
		}
	}

	@Test
	void oneToManyHardDeletedDocumentStillBreaksTheLink() throws Exception {
		final SdParent parent = parent("p");
		final SdChild child = child("c", parent.getOid());
		Assertions.assertEquals(1, ConfigureDb.da.deleteHardById(SdChild.class, child.getOid()));
		final RepairReport report = LinkRepairTools.repairLinks(SdParent.class, "childs", false, false);
		Assertions.assertEquals(1, report.getBrokenLinksRemoved(), report.toString());

		final SdParent parent2 = parent("p2");
		final SdChild child2 = child("c2", parent2.getOid());
		Assertions.assertEquals(1, ConfigureDb.da.deleteHardById(SdParent.class, parent2.getOid()));
		final RepairReport report2 = LinkRepairTools.repairLinks(SdParent.class, "childs", false, false);
		Assertions.assertEquals(1, report2.getBrokenLinksRemoved(), report2.toString());
		Assertions.assertNull(readAny(SdChild.class, child2.getOid()).parent);
	}

	// ========== ManyToOne ==========

	@Test
	void manyToOneSoftDeletedParentKeepsTheParentOfItsChild() throws Exception {
		final SdParent parent = parent("p");
		final SdChild child = child("c", parent.getOid());
		Assertions.assertEquals(1, ConfigureDb.da.deleteSoftById(SdParent.class, parent.getOid()));
		for (final boolean[] flags : new boolean[][] { { false, false }, { true, false }, { false, true },
				{ true, true } }) {
			final RepairReport report = LinkRepairTools.repairLinks(SdChild.class, "parent", flags[0], flags[1]);
			Assertions.assertEquals(0, report.getBrokenLinksRemoved(), report.toString());
			Assertions.assertEquals(parent.getOid(), readAny(SdChild.class, child.getOid()).parent);
		}
		ConfigureDb.da.restoreById(SdParent.class, parent.getOid());
		Assertions.assertEquals(List.of(child.getOid()), readAny(SdParent.class, parent.getOid()).childs);
	}

	@Test
	void manyToOneSoftDeletedChildKeepsItsLinkInTheParent() throws Exception {
		final SdParent parent = parent("p");
		final SdChild child = child("c", parent.getOid());
		Assertions.assertEquals(1, ConfigureDb.da.deleteSoftById(SdChild.class, child.getOid()));
		for (final boolean[] flags : new boolean[][] { { false, false }, { true, false }, { false, true },
				{ true, true } }) {
			final RepairReport report = LinkRepairTools.repairLinks(SdChild.class, "parent", flags[0], flags[1]);
			Assertions.assertEquals(0, report.getBrokenLinksRemoved(), report.toString());
			Assertions.assertEquals(List.of(child.getOid()), readAny(SdParent.class, parent.getOid()).childs);
		}
	}

	@Test
	void manyToOneHardDeletedDocumentStillBreaksTheLink() throws Exception {
		final SdParent parent = parent("p");
		final SdChild child = child("c", parent.getOid());
		Assertions.assertEquals(1, ConfigureDb.da.deleteHardById(SdParent.class, parent.getOid()));
		final RepairReport report = LinkRepairTools.repairLinks(SdChild.class, "parent", false, false);
		Assertions.assertEquals(1, report.getBrokenLinksRemoved(), report.toString());
		Assertions.assertNull(readAny(SdChild.class, child.getOid()).parent);

		final SdParent parent2 = parent("p2");
		final SdChild child2 = child("c2", parent2.getOid());
		Assertions.assertEquals(1, ConfigureDb.da.deleteHardById(SdChild.class, child2.getOid()));
		final RepairReport report2 = LinkRepairTools.repairLinks(SdChild.class, "parent", false, false);
		Assertions.assertEquals(1, report2.getBrokenLinksRemoved(), report2.toString());
		Assertions.assertTrue(readAny(SdParent.class, parent2.getOid()).childs == null
				|| readAny(SdParent.class, parent2.getOid()).childs.isEmpty());
	}

	// ========== An id that designates no document ==========

	@Test
	void manyToManyReverseListWithANullAndAnEmbeddedDocumentIsCleaned() throws Exception {
		final SdRemote remote = remote("x");
		final SdRoot root = root("r", List.of(remote.getOid()));
		MongoLinkManager.addToList(ConfigureDb.da, SdRemote.class, remote.getOid(), "roots", null);
		MongoLinkManager.addToList(ConfigureDb.da, SdRemote.class, remote.getOid(), "roots",
				new Document("data", "embedded"));
		final RepairReport report = LinkRepairTools.repairLinks(SdRoot.class, "remotes", false, false);
		Assertions.assertEquals(2, report.getBrokenLinksRemoved(), report.toString());
		Assertions.assertEquals(List.of(root.getOid()), readAny(SdRemote.class, remote.getOid()).roots);
	}

	@Test
	void manyToOneParentListWithANullAndAnEmbeddedDocumentIsCleaned() throws Exception {
		final SdParent parent = parent("p");
		final SdChild child = child("c", parent.getOid());
		MongoLinkManager.addToList(ConfigureDb.da, SdParent.class, parent.getOid(), "childs", null);
		MongoLinkManager.addToList(ConfigureDb.da, SdParent.class, parent.getOid(), "childs",
				new Document("data", "embedded"));
		final RepairReport report = LinkRepairTools.repairLinks(SdChild.class, "parent", false, false);
		Assertions.assertEquals(2, report.getBrokenLinksRemoved(), report.toString());
		Assertions.assertEquals(List.of(child.getOid()), readAny(SdParent.class, parent.getOid()).childs);
	}
}
