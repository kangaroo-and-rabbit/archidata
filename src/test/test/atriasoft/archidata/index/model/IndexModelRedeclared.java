package test.atriasoft.archidata.index.model;

import java.util.Date;

import org.atriasoft.archidata.annotation.Collection;
import org.atriasoft.archidata.model.OIDGenericData;

/**
 * Same collection as {@link IndexModelEngine}, with no annotation: the tests declare its indexes
 * programmatically, and declare them again differently to simulate a new version of the code.
 */
@Collection("IndexEngineTable")
public class IndexModelRedeclared extends OIDGenericData {

	public String reference;

	public String label;

	public Date createdOn;
}
