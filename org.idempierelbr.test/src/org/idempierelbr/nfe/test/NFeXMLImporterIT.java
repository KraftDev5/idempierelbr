package org.idempierelbr.nfe.test;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.StringReader;

import org.compiere.model.MBPartner;
import org.compiere.model.MProduct;
import org.compiere.model.Query;
import org.compiere.util.Env;
import org.idempierelbr.base.model.MLBRDocLineDetailsNfe;
import org.idempierelbr.base.model.MLBRDocLineIBSCBS;
import org.idempierelbr.base.model.MLBRDocLineIS;
import org.idempierelbr.base.model.MLBRDocLineISSQN;
import org.idempierelbr.base.model.MLBRNotaFiscal;
import org.idempierelbr.nfe.test.util.NFeTestFixtures;
import org.idempierelbr.nfe.util.NFeXMLImporter;
import org.idempierelbr.nfe.util.SefazSoapUtils;
import org.idempierelbr.test.AbstractLBRTestCase;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;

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

	// -------------------------------------------------------------------------
	// createIS — SEFAZ RT NT 2025.002 <IS> block parsing
	// -------------------------------------------------------------------------

	@Test
	void createIS_absent_returnsNullAndPersistsNoRecord() throws Exception {
		MLBRDocLineDetailsNfe details = NFeTestFixtures.seedMinimalDetails(Env.getCtx(), getTrxName());
		Element line = parseLineElement(
			"<det><imposto><ICMS><vBC>0.00</vBC></ICMS></imposto></det>");

		MLBRDocLineIS result = NFeXMLImporter.createIS(Env.getCtx(), details, line, getTrxName());

		assertThat(result).isNull();
		assertThat(MLBRDocLineIS.getOfDetails(details)).isEmpty();
	}

	@Test
	void createIS_fullBlock_populatesEveryMappedField() throws Exception {
		MLBRDocLineDetailsNfe details = NFeTestFixtures.seedMinimalDetails(Env.getCtx(), getTrxName());
		NFeTestFixtures.seedLBRTaxReferenceCodes(Env.getCtx(), getTrxName());
		Element line = parseLineElement(
			"<det><imposto>"
			+ "  <IS>"
			+ "    <CSTIS>ZZZ</CSTIS>"
			+ "    <cClassTribIS>ZZZ</cClassTribIS>"
			+ "    <vBCIS>100.00</vBCIS>"
			+ "    <pIS>3.50</pIS>"
			+ "    <adRemIS>1.2345</adRemIS>"
			+ "    <uTrib>UN</uTrib>"
			+ "    <qTrib>10.0000</qTrib>"
			+ "    <vIS>3.50</vIS>"
			+ "  </IS>"
			+ "</imposto></det>");

		MLBRDocLineIS result = NFeXMLImporter.createIS(Env.getCtx(), details, line, getTrxName());

		assertThat(result).isNotNull();
		assertThat(result.get_ID()).isPositive();
		assertThat(result.getLBR_CST_IS_ID()).isPositive();
		assertThat(result.getLBR_ClassTrib_IS_ID()).isPositive();
		assertThat(result.getLBR_TaxBaseAmt()).isEqualByComparingTo("100.00");
		assertThat(result.getLBR_TaxRate()).isEqualByComparingTo("3.50");
		assertThat(result.getLBR_TaxRateEspec()).isEqualByComparingTo("1.2345");
		assertThat(result.getLBR_QtyTax()).isEqualByComparingTo("10.0000");
		assertThat(result.getLBR_TaxAmt()).isEqualByComparingTo("3.50");
	}

	// -------------------------------------------------------------------------
	// createIBSCBS — SEFAZ RT NT 2025.002 <IBSCBS> block parsing
	// -------------------------------------------------------------------------

	@Test
	void createIBSCBS_absent_returnsNullAndPersistsNoRecord() throws Exception {
		MLBRDocLineDetailsNfe details = NFeTestFixtures.seedMinimalDetails(Env.getCtx(), getTrxName());
		Element line = parseLineElement(
			"<det><imposto><ICMS><vBC>0.00</vBC></ICMS></imposto></det>");

		MLBRDocLineIBSCBS result = NFeXMLImporter.createIBSCBS(Env.getCtx(), details, line, getTrxName());

		assertThat(result).isNull();
		assertThat(MLBRDocLineIBSCBS.getOfDetails(details)).isEmpty();
	}

	@Test
	void createIBSCBS_fullBlock_populatesUFMunCBSWithAllSubgroups() throws Exception {
		MLBRDocLineDetailsNfe details = NFeTestFixtures.seedMinimalDetails(Env.getCtx(), getTrxName());
		NFeTestFixtures.seedLBRTaxReferenceCodes(Env.getCtx(), getTrxName());
		Element line = parseLineElement(
			"<det><imposto>"
			+ "  <IBSCBS>"
			+ "    <CST>ZZZ</CST>"
			+ "    <cClassTrib>ZZZ</cClassTrib>"
			+ "    <gIBSCBS>"
			+ "      <vBC>1000.00</vBC>"
			+ "      <gIBSUF>"
			+ "        <pIBSUF>10.0000</pIBSUF>"
			+ "        <gDif><pDif>50.0000</pDif><vDif>50.00</vDif></gDif>"
			+ "        <gDevTrib><pDevTrib>0.0000</pDevTrib><vDevTrib>5.00</vDevTrib></gDevTrib>"
			+ "        <gRed><pRedAliq>20.0000</pRedAliq><pAliqEfet>8.0000</pAliqEfet></gRed>"
			+ "        <vIBSUF>80.00</vIBSUF>"
			+ "      </gIBSUF>"
			+ "      <gIBSMun>"
			+ "        <pIBSMun>2.0000</pIBSMun>"
			+ "        <gDif><pDif>10.0000</pDif><vDif>2.00</vDif></gDif>"
			+ "        <gDevTrib><vDevTrib>1.00</vDevTrib></gDevTrib>"
			+ "        <gRed><pRedAliq>5.0000</pRedAliq><pAliqEfet>1.9000</pAliqEfet></gRed>"
			+ "        <vIBSMun>19.00</vIBSMun>"
			+ "      </gIBSMun>"
			+ "      <vIBS>99.00</vIBS>"
			+ "      <gCBS>"
			+ "        <pCBS>1.5000</pCBS>"
			+ "        <gDif><pDif>5.0000</pDif><vDif>0.75</vDif></gDif>"
			+ "        <gDevTrib><vDevTrib>0.50</vDevTrib></gDevTrib>"
			+ "        <gRed><pRedAliq>10.0000</pRedAliq><pAliqEfet>1.3500</pAliqEfet></gRed>"
			+ "        <vCBS>13.50</vCBS>"
			+ "      </gCBS>"
			+ "    </gIBSCBS>"
			+ "  </IBSCBS>"
			+ "</imposto></det>");

		MLBRDocLineIBSCBS result = NFeXMLImporter.createIBSCBS(Env.getCtx(), details, line, getTrxName());

		assertThat(result).isNotNull();
		assertThat(result.get_ID()).isPositive();
		// CST + cClassTrib resolved to seeded reference rows
		assertThat(result.getLBR_CST_IBSCBS_ID()).isPositive();
		assertThat(result.getLBR_ClassTrib_IBSCBS_ID()).isPositive();
		// Base
		assertThat(result.getLBR_TaxBaseAmt()).isEqualByComparingTo("1000.00");
		// IBS-UF
		assertThat(result.getLBR_IBS_UF_TaxRate()).isEqualByComparingTo("10.0000");
		assertThat(result.getLBR_IBS_UF_TaxAmt()).isEqualByComparingTo("80.00");
		assertThat(result.getLBR_IBS_UF_TaxDeferralRate()).isEqualByComparingTo("50.0000");
		assertThat(result.getLBR_IBS_UF_TaxDeferralAmt()).isEqualByComparingTo("50.00");
		assertThat(result.getLBR_IBS_UF_TaxDevAmt()).isEqualByComparingTo("5.00");
		assertThat(result.getLBR_IBS_UF_TaxRedRate()).isEqualByComparingTo("20.0000");
		assertThat(result.getLBR_IBS_UF_TaxRedEfetRate()).isEqualByComparingTo("8.0000");
		// IBS-Mun
		assertThat(result.getLBR_IBS_Mun_TaxRate()).isEqualByComparingTo("2.0000");
		assertThat(result.getLBR_IBS_Mun_TaxAmt()).isEqualByComparingTo("19.00");
		assertThat(result.getLBR_IBS_Mun_TaxDeferralRate()).isEqualByComparingTo("10.0000");
		assertThat(result.getLBR_IBS_Mun_TaxDeferralAmt()).isEqualByComparingTo("2.00");
		assertThat(result.getLBR_IBS_Mun_TaxDevAmt()).isEqualByComparingTo("1.00");
		assertThat(result.getLBR_IBS_Mun_TaxRedRate()).isEqualByComparingTo("5.0000");
		assertThat(result.getLBR_IBS_Mun_TaxRedEfetRate()).isEqualByComparingTo("1.9000");
		// CBS
		assertThat(result.getLBR_CBS_TaxRate()).isEqualByComparingTo("1.5000");
		assertThat(result.getLBR_CBS_TaxAmt()).isEqualByComparingTo("13.50");
		assertThat(result.getLBR_CBS_TaxDeferralRate()).isEqualByComparingTo("5.0000");
		assertThat(result.getLBR_CBS_TaxDeferralAmt()).isEqualByComparingTo("0.75");
		assertThat(result.getLBR_CBS_TaxDevAmt()).isEqualByComparingTo("0.50");
		assertThat(result.getLBR_CBS_TaxRedRate()).isEqualByComparingTo("10.0000");
		assertThat(result.getLBR_CBS_TaxRedEfetRate()).isEqualByComparingTo("1.3500");
	}

	@Test
	void createIBSCBS_altChoiceMonoBranch_savesCSTOnlyWithNoAmounts() throws Exception {
		MLBRDocLineDetailsNfe details = NFeTestFixtures.seedMinimalDetails(Env.getCtx(), getTrxName());
		NFeTestFixtures.seedLBRTaxReferenceCodes(Env.getCtx(), getTrxName());
		Element line = parseLineElement(
			"<det><imposto>"
			+ "  <IBSCBS>"
			+ "    <CST>ZZZ</CST>"
			+ "    <cClassTrib>ZZZ</cClassTrib>"
			+ "    <gIBSCBSMono>"
			+ "      <qBCMono>10.0000</qBCMono>"
			+ "      <adRemIBS>1.2345</adRemIBS>"
			+ "      <vIBSMono>12.35</vIBSMono>"
			+ "    </gIBSCBSMono>"
			+ "  </IBSCBS>"
			+ "</imposto></det>");

		MLBRDocLineIBSCBS result = NFeXMLImporter.createIBSCBS(Env.getCtx(), details, line, getTrxName());

		assertThat(result).isNotNull();
		assertThat(result.get_ID()).isPositive();
		// CST + cClassTrib set from seeded reference rows; no payload from alt-choice branch
		assertThat(result.getLBR_CST_IBSCBS_ID()).isPositive();
		assertThat(result.getLBR_ClassTrib_IBSCBS_ID()).isPositive();
		assertThat(result.getLBR_TaxBaseAmt()).isNull();
		assertThat(result.getLBR_IBS_UF_TaxAmt()).isNull();
		assertThat(result.getLBR_IBS_Mun_TaxAmt()).isNull();
		assertThat(result.getLBR_CBS_TaxAmt()).isNull();
		assertThat(result.getLBR_IBS_UF_TaxRate()).isNull();
		assertThat(result.getLBR_CBS_TaxRate()).isNull();
	}

	@Test
	void createIBSCBS_absentBlockChoice_savesCSTOnlyWithNoAmounts() throws Exception {
		// XSD allows CST + cClassTrib without any choice branch (indDoacao/no-op record).
		MLBRDocLineDetailsNfe details = NFeTestFixtures.seedMinimalDetails(Env.getCtx(), getTrxName());
		NFeTestFixtures.seedLBRTaxReferenceCodes(Env.getCtx(), getTrxName());
		Element line = parseLineElement(
			"<det><imposto>"
			+ "  <IBSCBS>"
			+ "    <CST>ZZZ</CST>"
			+ "    <cClassTrib>ZZZ</cClassTrib>"
			+ "  </IBSCBS>"
			+ "</imposto></det>");

		MLBRDocLineIBSCBS result = NFeXMLImporter.createIBSCBS(Env.getCtx(), details, line, getTrxName());

		assertThat(result).isNotNull();
		assertThat(result.get_ID()).isPositive();
		assertThat(result.getLBR_TaxBaseAmt()).isNull();
		assertThat(result.getLBR_IBS_UF_TaxAmt()).isNull();
		assertThat(result.getLBR_CBS_TaxAmt()).isNull();
	}

	// -------------------------------------------------------------------------
	// dispatchIsOrIssqnAndIbscbs — materialize's per-line RT-tax wiring
	// -------------------------------------------------------------------------

	@Test
	void dispatch_whenLineHasIS_createsISNotISSQN_andAttemptsIBSCBS() throws Exception {
		MLBRDocLineDetailsNfe details = NFeTestFixtures.seedMinimalDetails(Env.getCtx(), getTrxName());
		NFeTestFixtures.seedLBRTaxReferenceCodes(Env.getCtx(), getTrxName());
		Element line = parseLineElement(
			"<det><imposto>"
			+ "  <IS>"
			+ "    <CSTIS>ZZZ</CSTIS><cClassTribIS>ZZZ</cClassTribIS>"
			+ "    <vBCIS>50.00</vBCIS><pIS>1.00</pIS><vIS>0.50</vIS>"
			+ "  </IS>"
			+ "  <IBSCBS><CST>ZZZ</CST><cClassTrib>ZZZ</cClassTrib></IBSCBS>"
			+ "</imposto></det>");

		NFeXMLImporter.dispatchIsOrIssqnAndIbscbs(Env.getCtx(), details, line, getTrxName());

		assertThat(MLBRDocLineIS.getOfDetails(details)).hasSize(1);
		assertThat(MLBRDocLineISSQN.getOfDetails(details)).isEmpty();
		assertThat(MLBRDocLineIBSCBS.getOfDetails(details)).hasSize(1);
	}

	@Test
	void dispatch_whenLineHasISSQNOnly_createsISSQNNotIS_andAttemptsIBSCBS() throws Exception {
		MLBRDocLineDetailsNfe details = NFeTestFixtures.seedMinimalDetails(Env.getCtx(), getTrxName());
		NFeTestFixtures.seedLBRTaxReferenceCodes(Env.getCtx(), getTrxName());
		Element line = parseLineElement(
			"<det><imposto>"
			+ "  <ISSQN>"
			+ "    <vBC>50.00</vBC><vAliq>2.00</vAliq><vISSQN>1.00</vISSQN>"
			+ "  </ISSQN>"
			+ "  <IBSCBS><CST>ZZZ</CST><cClassTrib>ZZZ</cClassTrib></IBSCBS>"
			+ "</imposto></det>");

		NFeXMLImporter.dispatchIsOrIssqnAndIbscbs(Env.getCtx(), details, line, getTrxName());

		assertThat(MLBRDocLineISSQN.getOfDetails(details)).hasSize(1);
		assertThat(MLBRDocLineIS.getOfDetails(details)).isEmpty();
		assertThat(MLBRDocLineIBSCBS.getOfDetails(details)).hasSize(1);
	}

	// -------------------------------------------------------------------------
	// resolveProduct — two-strategy inbound product resolution (cProd then cEAN)
	// -------------------------------------------------------------------------

	@Test
	void resolveProduct_whenCProdMatchesMProductPO_returnsBPLinkedProduct() throws Exception {
		int bpId = firstActiveBPId();
		MProduct cProdProduct = NFeTestFixtures.seedProductWithUPC(Env.getCtx(), getTrxName(), "UPC-NOT-USED");
		NFeTestFixtures.seedProductPOLink(Env.getCtx(), getTrxName(), bpId, cProdProduct.get_ID(), "ACME-123");
		// A different product with the EAN we'll pass, to prove cEAN is NOT consulted when cProd hits.
		MProduct eanProduct = NFeTestFixtures.seedProductWithUPC(Env.getCtx(), getTrxName(), "7891234567890");

		MProduct resolved = NFeXMLImporter.resolveProduct(
				Env.getCtx(), bpId, "ACME-123", "7891234567890", getTrxName());

		assertThat(resolved).isNotNull();
		assertThat(resolved.get_ID()).isEqualTo(cProdProduct.get_ID());
		assertThat(resolved.get_ID()).isNotEqualTo(eanProduct.get_ID());
	}

	@Test
	void resolveProduct_whenCProdMissesButCEANMatchesUPC_returnsUPCLinkedProduct() throws Exception {
		int bpId = firstActiveBPId();
		MProduct eanProduct = NFeTestFixtures.seedProductWithUPC(Env.getCtx(), getTrxName(), "7891234567890");

		MProduct resolved = NFeXMLImporter.resolveProduct(
				Env.getCtx(), bpId, "UNKNOWN-CPROD", "7891234567890", getTrxName());

		assertThat(resolved).isNotNull();
		assertThat(resolved.get_ID()).isEqualTo(eanProduct.get_ID());
	}

	@Test
	void resolveProduct_whenBothMiss_returnsNull() throws Exception {
		int bpId = firstActiveBPId();

		MProduct resolved = NFeXMLImporter.resolveProduct(
				Env.getCtx(), bpId, "NONE-CPROD", "NONE-EAN", getTrxName());

		assertThat(resolved).isNull();
	}

	@Test
	void resolveProduct_whenCEANIsSEMGTINSentinel_skipsCEANLookup() throws Exception {
		int bpId = firstActiveBPId();
		// Seed a product whose UPC literally equals the SEFAZ "no-barcode" sentinel.
		// The guard must skip cEAN lookup so this product is NEVER wrong-matched.
		NFeTestFixtures.seedProductWithUPC(Env.getCtx(), getTrxName(), "SEM GTIN");

		MProduct resolved = NFeXMLImporter.resolveProduct(
				Env.getCtx(), bpId, "UNKNOWN-CPROD", "SEM GTIN", getTrxName());

		assertThat(resolved).isNull();
	}

	@Test
	void resolveProduct_whenCProdIsBlank_skipsCProdLookupAndFallsThroughToCEAN() throws Exception {
		int bpId = firstActiveBPId();
		MProduct eanProduct = NFeTestFixtures.seedProductWithUPC(Env.getCtx(), getTrxName(), "7891234567890");

		MProduct resolved = NFeXMLImporter.resolveProduct(
				Env.getCtx(), bpId, "   ", "7891234567890", getTrxName());

		assertThat(resolved).isNotNull();
		assertThat(resolved.get_ID()).isEqualTo(eanProduct.get_ID());
	}

	@Test
	void resolveProduct_whenBPartnerIdIsZero_skipsCProdLookupAndFallsThroughToCEAN() throws Exception {
		MProduct eanProduct = NFeTestFixtures.seedProductWithUPC(Env.getCtx(), getTrxName(), "7891234567890");

		MProduct resolved = NFeXMLImporter.resolveProduct(
				Env.getCtx(), 0, "ACME-123", "7891234567890", getTrxName());

		assertThat(resolved).isNotNull();
		assertThat(resolved.get_ID()).isEqualTo(eanProduct.get_ID());
	}

	private int firstActiveBPId() {
		return new Query(Env.getCtx(), MBPartner.Table_Name,
				"AD_Client_ID=? AND IsActive='Y' AND IsSummary='N'", getTrxName())
				.setParameters(Env.getAD_Client_ID(Env.getCtx()))
				.setOrderBy("C_BPartner_ID").firstId();
	}

	/** Parse a &lt;det&gt; XML fragment and return its element for parser input.
	 *  Uses the XXE-hardened builder shared with the SOAP transport for defense-in-depth. */
	private Element parseLineElement(String detXml) throws Exception {
		Document doc = SefazSoapUtils.newHardenedDocumentBuilder()
			.parse(new InputSource(new StringReader(detXml)));
		return (Element) doc.getElementsByTagName("det").item(0);
	}
}
