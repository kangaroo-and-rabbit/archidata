package test.atriasoft.archidata.dataAccess;

import java.io.IOException;
import java.util.List;

import org.atriasoft.archidata.dataAccess.Filters;
import org.atriasoft.archidata.dataAccess.options.AccessDeletedItems;
import org.atriasoft.archidata.dataAccess.options.Condition;
import org.atriasoft.archidata.dataAccess.options.ReadAllColumn;
import org.atriasoft.archidata.exception.DataAccessException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import test.atriasoft.archidata.ConfigureDb;
import test.atriasoft.archidata.dataAccess.model.SimpleTable;
import test.atriasoft.archidata.dataAccess.model.TypeManyToOneDocOIDChildTTT;
import test.atriasoft.archidata.dataAccess.model.TypeManyToOneDocOIDParentDelete;
import test.atriasoft.archidata.dataAccess.model.TypeManyToOneDocOIDParentIgnore;

/**
 * A soft delete of a class without a {@code @DataDeleted} field is refused with a clear error, before any
 * relation side effect (cascade, link removal) has run.
 */
class TestSoftDeleteWithoutDeletedField {

	@BeforeAll
	static void setup() throws Exception {
		ConfigureDb.configure();
	}

	@AfterAll
	static void cleanup() throws IOException {
		ConfigureDb.clear();
	}

	@Test
	void deleteSoftOfAParentWithACascadeLeavesTheChildrenAlone() throws Exception {
		final TypeManyToOneDocOIDChildTTT child = ConfigureDb.da.insert(new TypeManyToOneDocOIDChildTTT("c", null));
		final TypeManyToOneDocOIDParentDelete parent = ConfigureDb.da
				.insert(new TypeManyToOneDocOIDParentDelete("p", List.of(child.getOid())));
		final DataAccessException ex = Assertions.assertThrows(DataAccessException.class,
				() -> ConfigureDb.da.deleteSoftById(TypeManyToOneDocOIDParentDelete.class, parent.getOid()));
		Assertions.assertTrue(ex.getMessage().contains(TypeManyToOneDocOIDParentDelete.class.getSimpleName()),
				ex.getMessage());
		Assertions.assertTrue(ex.getMessage().contains("@DataDeleted"), ex.getMessage());
		Assertions.assertTrue(ex.getMessage().contains("deleteHard"), ex.getMessage());
		Assertions.assertThrows(DataAccessException.class, () -> ConfigureDb.da
				.deleteSoft(TypeManyToOneDocOIDParentDelete.class, new Condition(Filters.eq("data", "p"))));
		Assertions.assertThrows(DataAccessException.class,
				() -> ConfigureDb.da.restoreById(TypeManyToOneDocOIDParentDelete.class, parent.getOid()));
		// the cascade (DELETE of the children) did not run, and the parent is still there:
		Assertions.assertNotNull(ConfigureDb.da.getById(TypeManyToOneDocOIDChildTTT.class, child.getOid(),
				new AccessDeletedItems(), new ReadAllColumn()));
		Assertions.assertNotNull(ConfigureDb.da.getById(TypeManyToOneDocOIDParentDelete.class, parent.getOid()));
	}

	@Test
	void deleteSoftOfAChildKeepsTheLinkOfItsParent() throws Exception {
		final TypeManyToOneDocOIDParentIgnore parent = ConfigureDb.da
				.insert(new TypeManyToOneDocOIDParentIgnore("p2", List.of()));
		final TypeManyToOneDocOIDChildTTT child = ConfigureDb.da
				.insert(new TypeManyToOneDocOIDChildTTT("c2", parent.getOid()));
		Assertions.assertEquals(List.of(child.getOid()),
				ConfigureDb.da.getById(TypeManyToOneDocOIDParentIgnore.class, parent.getOid()).childOids);
		Assertions.assertThrows(DataAccessException.class,
				() -> ConfigureDb.da.deleteSoftById(TypeManyToOneDocOIDChildTTT.class, child.getOid()));
		// the link of the parent to the child was not removed:
		Assertions.assertEquals(List.of(child.getOid()),
				ConfigureDb.da.getById(TypeManyToOneDocOIDParentIgnore.class, parent.getOid()).childOids);
	}

	@Test
	void deleteAndDeleteByIdStillChooseTheHardDelete() throws Exception {
		final SimpleTable one = new SimpleTable();
		one.data = "toDelete";
		final SimpleTable inserted = ConfigureDb.da.insert(one);
		Assertions.assertEquals(1, ConfigureDb.da.deleteById(SimpleTable.class, inserted.getId()));
		final SimpleTable two = new SimpleTable();
		two.data = "toDelete2";
		ConfigureDb.da.insert(two);
		Assertions.assertEquals(1,
				ConfigureDb.da.delete(SimpleTable.class, new Condition(Filters.eq("data", "toDelete2"))));
	}
}
