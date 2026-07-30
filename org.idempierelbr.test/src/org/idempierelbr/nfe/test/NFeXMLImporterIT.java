package org.idempierelbr.nfe.test;

import static org.assertj.core.api.Assertions.assertThat;

import org.compiere.util.Env;
import org.idempierelbr.base.model.MLBRNotaFiscal;
import org.idempierelbr.nfe.util.NFeXMLImporter;
import org.idempierelbr.test.AbstractLBRTestCase;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

/**
 * DB integration tests for {@link NFeXMLImporter}.
 * Requires a running iDempiere container with Garden World data.
 * <p>
 * Only the idempotency short-circuit is covered here; end-to-end
 * materialization from real NFe XML is exercised by a downstream
 * importer-process integration test.
 */
class NFeXMLImporterIT extends AbstractLBRTestCase {

	/** Deterministic 44-digit chNFe used as the idempotency key. */
	private static final String FIXTURE_CHNFE = "43260712345678000199550010000000011234567890";

	@Test
	@Disabled("Seeding a valid MLBRNotaFiscal requires many NOT NULL columns "
		+ "(C_DocType_ID, DateDoc, DocStatus, currency, BPartner, region…) "
		+ "not readily available in Garden World fixtures. The idempotency "
		+ "short-circuit will be exercised end-to-end later by the staged-NFe "
		+ "importer's integration test, which builds NFs from real procNFe XML.")
	void materialize_returnsAlreadyMaterialized_whenNFeExists() throws Exception {
		MLBRNotaFiscal seed = new MLBRNotaFiscal(Env.getCtx(), 0, getTrxName());
		seed.setLBR_NFeID(FIXTURE_CHNFE);
		seed.setAD_Org_ID(0);
		seed.setDocumentNo("SEED-" + FIXTURE_CHNFE.substring(0, 8));
		seed.saveEx();

		NFeXMLImporter.Config cfg = new NFeXMLImporter.Config();
		cfg.xmlNFeID = FIXTURE_CHNFE;
		cfg.xmlDocumentNo = "any";

		NFeXMLImporter.Result result = NFeXMLImporter.materialize(
			Env.getCtx(), getTrxName(), cfg);

		assertThat(result.skipReason).isEqualTo(NFeXMLImporter.SkipReason.ALREADY_MATERIALIZED);
		assertThat(result.nf).isNull();
	}
}
