package test.atriasoft.archidata.dataAccess.options;

import java.io.IOException;
import java.util.List;

import org.atriasoft.archidata.annotation.Id;
import org.atriasoft.archidata.dataAccess.Filters;
import org.atriasoft.archidata.dataAccess.QueryOptions;
import org.atriasoft.archidata.dataAccess.options.Condition;
import org.atriasoft.archidata.dataAccess.options.FilterValue;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import test.atriasoft.archidata.ConfigureDb;

/** A subclass of a query option is recognised like the option itself. */
class TestOptionSubclass {

	public static class Model {
		@Id
		public ObjectId _id = null;
		public String owner;
		public String name;
		public String other;
	}

	/** An application condition scoping a read or a write to one owner. */
	public static class OwnerCondition extends Condition {
		public OwnerCondition(final String owner) {
			super(Filters.eq("owner", owner));
		}
	}

	/** An application whitelist of fields. */
	public static class NameOnly extends FilterValue {
		public NameOnly() {
			super("name");
		}
	}

	private static ObjectId idA;
	private static ObjectId idB;

	@BeforeAll
	static void setup() throws Exception {
		ConfigureDb.configure();
		final Model a = new Model();
		a.owner = "alice";
		a.name = "nameA";
		a.other = "otherA";
		idA = ConfigureDb.da.insert(a)._id;
		final Model b = new Model();
		b.owner = "bob";
		b.name = "nameB";
		b.other = "otherB";
		idB = ConfigureDb.da.insert(b)._id;
	}

	@AfterAll
	static void cleanup() throws IOException {
		ConfigureDb.clear();
	}

	@Test
	void lookupAcceptsSubclasses() {
		final QueryOptions options = new QueryOptions(new OwnerCondition("alice"), new NameOnly());
		Assertions.assertTrue(options.exist(Condition.class));
		Assertions.assertTrue(options.exist(FilterValue.class));
		Assertions.assertEquals(1, options.get(Condition.class).size());
		Assertions.assertEquals(1, options.get(FilterValue.class).size());
		Assertions.assertEquals(1, options.get(OwnerCondition.class).size());
		Assertions.assertEquals(1, options.get(NameOnly.class).size());
	}

	@Test
	void subclassOfConditionFiltersARead() throws Exception {
		final List<Model> read = ConfigureDb.da.gets(Model.class, new OwnerCondition("alice"));
		Assertions.assertEquals(1, read.size());
		Assertions.assertEquals("alice", read.get(0).owner);
	}

	@Test
	void subclassOfConditionScopesAnUpdateById() throws Exception {
		final Model body = new Model();
		body.owner = "bob";
		body.name = "hijacked";
		final long countOther = ConfigureDb.da.updateById(body, idB, new OwnerCondition("alice"),
				new FilterValue("name"));
		Assertions.assertEquals(0, countOther);
		Assertions.assertEquals("nameB", ConfigureDb.da.getById(Model.class, idB).name);
	}

	@Test
	void subclassOfFilterValueLimitsAnUpdate() throws Exception {
		final Model body = new Model();
		body.owner = "alice";
		body.name = "renamed";
		body.other = "mustNotBeWritten";
		final long count = ConfigureDb.da.updateById(body, idA, new NameOnly());
		Assertions.assertEquals(1, count);
		final Model read = ConfigureDb.da.getById(Model.class, idA);
		Assertions.assertEquals("renamed", read.name);
		Assertions.assertEquals("otherA", read.other);
	}
}
