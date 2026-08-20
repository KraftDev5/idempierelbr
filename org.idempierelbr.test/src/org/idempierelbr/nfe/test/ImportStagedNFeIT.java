package org.idempierelbr.nfe.test;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Properties;

import org.compiere.model.MBPartner;
import org.compiere.model.Query;
import org.compiere.util.Env;
import org.idempierelbr.base.model.MLBRDocLineDetailsNfe;
import org.idempierelbr.base.model.MLBRNFeXML;
import org.idempierelbr.base.model.MLBRNotaFiscal;
import org.idempierelbr.base.model.MLBRNotaFiscalLine;
import org.idempierelbr.nfe.process.ImportStagedNFe;
import org.idempierelbr.nfe.test.util.NFeTestFixtures;
import org.idempierelbr.test.AbstractLBRTestCase;
import org.junit.jupiter.api.Test;

/**
 * Integration tests for {@link ImportStagedNFe}.
 * Requires a running iDempiere container with Garden World data.
 * <p>
 * Deliberately does NOT cover the deep {@code materialize} → new-NF path (that
 * requires a fully valid procNFe XML with resolvable city code, taxes, CFOP, etc.
 * — exercised in manual E2E against SEFAZ homologação during PR review). What
 * IS covered here is the batch orchestration surface that commit 5 introduces:
 * the SQL-level idempotency filter, event-schema deferral, and BP-resolution
 * short-circuit.
 */
class ImportStagedNFeIT extends AbstractLBRTestCase {

	private static final String TEST_CHNFE   = "43260712345678000199550010000000011234567890";
	private static final String TEST_CNPJ    = "12345678000199";
	private static final String UNKNOWN_CNPJ = "99999999000199";
	private static final String TEST_NSU     = "000000000000001";

	@Test
	void procNFeSchema_whenChNFeAlreadyMaterialized_isExcludedByQueryFilter() throws Exception {
		Properties ctx = Env.getCtx();
		int adOrgId = Env.getAD_Org_ID(ctx);
		// Pre-seed a matching NF plus the staged row. The SQL filter must exclude
		// the row so the batch never even loads its attachment.
		seedBPartnerWithCNPJ(ctx, TEST_CNPJ);
		seedMaterializedNF(ctx, TEST_CHNFE);
		NFeTestFixtures.seedStagedNFeXML(ctx, getTrxName(), adOrgId,
				"procNFe_v4.00.xsd", TEST_CHNFE, TEST_NSU,
				NFeTestFixtures.syntheticProcNFeXml(TEST_CHNFE, TEST_CNPJ));

		ImportStagedNFe.Result result = ImportStagedNFe.runInline(ctx, adOrgId, 100, getTrxName());

		assertThat(result.count("processed")).isZero();
		assertThat(result.count("materialized_new")).isZero();
		assertThat(result.count("failed")).isZero();
	}

	@Test
	void eventSchema_isDeferredAsSkippedOther() throws Exception {
		Properties ctx = Env.getCtx();
		int adOrgId = Env.getAD_Org_ID(ctx);
		MLBRNFeXML row = NFeTestFixtures.seedStagedNFeXML(ctx, getTrxName(), adOrgId,
				"resEvento_v1.0.0.xsd", TEST_CHNFE, TEST_NSU, null);

		ImportStagedNFe.Result result = ImportStagedNFe.runInline(ctx, adOrgId, 100, getTrxName());

		assertThat(result.count("processed")).isEqualTo(1);
		assertThat(result.count("skipped_other")).isEqualTo(1);
		assertThat(result.count("materialized_new")).isZero();
		// Row must remain staged so commit 6's real handler can process it.
		int stillStaged = new Query(ctx, MLBRNFeXML.Table_Name,
				"LBR_NFeXML_ID=?", getTrxName())
				.setParameters(row.get_ID()).count();
		assertThat(stillStaged).isEqualTo(1);
	}

	@Test
	void procNFeSchema_whenBPCannotBeResolved_countsSkippedBp() throws Exception {
		Properties ctx = Env.getCtx();
		int adOrgId = Env.getAD_Org_ID(ctx);
		// No BP seeded for UNKNOWN_CNPJ — batch must skip without touching materialize.
		NFeTestFixtures.seedStagedNFeXML(ctx, getTrxName(), adOrgId,
				"procNFe_v4.00.xsd", TEST_CHNFE, TEST_NSU,
				NFeTestFixtures.syntheticProcNFeXml(TEST_CHNFE, UNKNOWN_CNPJ));

		ImportStagedNFe.Result result = ImportStagedNFe.runInline(ctx, adOrgId, 100, getTrxName());

		assertThat(result.count("processed")).isEqualTo(1);
		assertThat(result.count("skipped_bp")).isEqualTo(1);
		assertThat(result.count("materialized_new")).isZero();
		assertThat(result.count("failed")).isZero();
	}

	private void seedBPartnerWithCNPJ(Properties ctx, String cnpj) {
		// Stamp LBR_CNPJ onto an existing active tenant BP rather than build a
		// fresh one — MBPartner beforeSave requires C_BP_Group_ID and other
		// defaults that Garden World only guarantees on seeded rows. The
		// mutation rolls back with the test transaction.
		int bpId = new Query(ctx, MBPartner.Table_Name,
				"AD_Client_ID=? AND IsActive='Y' AND IsSummary='N'", getTrxName())
				.setParameters(Env.getAD_Client_ID(ctx))
				.setOrderBy("C_BPartner_ID").firstId();
		MBPartner bp = new MBPartner(ctx, bpId, getTrxName());
		bp.set_ValueOfColumn("LBR_CNPJ", cnpj);
		bp.saveEx();
	}

	private void seedMaterializedNF(Properties ctx, String chNFe) {
		// Full LBR NF seed chain (satisfies every NOT NULL column via
		// NFeTestFixtures.seedMinimalDetails) with the target chNFe stamped on
		// top, so the SQL idempotency filter in queryStagedRowIds excludes the
		// matching staged row.
		MLBRDocLineDetailsNfe details = NFeTestFixtures.seedMinimalDetails(ctx, getTrxName());
		MLBRNotaFiscalLine line = new MLBRNotaFiscalLine(ctx, details.getLBR_NotaFiscalLine_ID(), getTrxName());
		MLBRNotaFiscal nf = new MLBRNotaFiscal(ctx, line.getLBR_NotaFiscal_ID(), getTrxName());
		nf.setLBR_NFeID(chNFe);
		nf.saveEx();
	}

}
