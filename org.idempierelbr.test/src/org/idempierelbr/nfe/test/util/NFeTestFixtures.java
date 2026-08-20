package org.idempierelbr.nfe.test.util;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.Properties;

import org.compiere.model.MAttachment;
import org.compiere.model.MAttachmentEntry;
import org.compiere.model.MBPartner;
import org.compiere.model.MBPartnerLocation;
import org.compiere.model.MCity;
import org.compiere.model.MDocType;
import org.compiere.model.MLocation;
import org.compiere.model.MProduct;
import org.compiere.model.MProductCategory;
import org.compiere.model.MProductPO;
import org.compiere.model.MRegion;
import org.compiere.model.MTax;
import org.compiere.model.MTaxCategory;
import org.compiere.model.MUOM;
import org.compiere.model.Query;
import org.compiere.util.Env;
import org.idempierelbr.base.model.MLBRDocLineDetailsNfe;
import org.idempierelbr.base.model.MLBRNFeXML;
import org.idempierelbr.base.model.MLBRNotaFiscal;
import org.idempierelbr.base.model.MLBRNotaFiscalLine;
import org.idempierelbr.base.model.X_LBR_CST_IBSCBS;
import org.idempierelbr.base.model.X_LBR_CST_IS;
import org.idempierelbr.base.model.X_LBR_ClassTrib_IBSCBS;
import org.idempierelbr.base.model.X_LBR_ClassTrib_IS;

/**
 * Shared seed helpers for iDempiereLBR NFe integration tests.
 * All rows land inside the caller's trxName and are rolled back after the test
 * by AbstractTestCase.
 */
public final class NFeTestFixtures {

	private NFeTestFixtures() {
		// utility — no instances
	}

	/**
	 * Build a MLBRNotaFiscal → MLBRNotaFiscalLine → MLBRDocLineDetailsNfe chain with
	 * the NOT NULL columns required by X_LBR_NotaFiscal and its beforeSave. The NF
	 * is marked as received (LBR_IsDocIssuedByOrg=false) so the org-region check
	 * in {@link MLBRNotaFiscal#beforeSave} is skipped.
	 *
	 * @param ctx     iDempiere context (typically {@code Env.getCtx()}).
	 * @param trxName transaction name (typically {@code AbstractTestCase.getTrxName()}).
	 * @return saved MLBRDocLineDetailsNfe attached to the seeded chain.
	 */
	public static MLBRDocLineDetailsNfe seedMinimalDetails(Properties ctx, String trxName) {
		int adOrgId = Env.getAD_Org_ID(ctx);
		int adClientId = Env.getAD_Client_ID(ctx);

		int bpId = new Query(ctx, MBPartner.Table_Name,
			"AD_Client_ID=? AND IsActive='Y' AND IsSummary='N'", trxName)
			.setParameters(adClientId).setOrderBy("C_BPartner_ID").firstId();
		int bpLocId = new Query(ctx, MBPartnerLocation.Table_Name,
			"C_BPartner_ID=? AND IsActive='Y'", trxName)
			.setParameters(bpId).firstId();
		MBPartnerLocation bpLoc = new MBPartnerLocation(ctx, bpLocId, trxName);
		MLocation loc = new MLocation(ctx, bpLoc.getC_Location_ID(), trxName);
		// Prefer the location's own City/Region FK; if unset (Garden World stores city as free text),
		// fall back to any active City / Region so the seed satisfies the NF NOT NULL constraints.
		int cityId = loc.getC_City_ID();
		if (cityId <= 0)
			cityId = new Query(ctx, MCity.Table_Name, "IsActive='Y'", trxName)
				.setOrderBy("C_City_ID").firstId();
		int regionId = loc.getC_Region_ID();
		if (regionId <= 0)
			regionId = new Query(ctx, MRegion.Table_Name, "IsActive='Y'", trxName)
				.setOrderBy("C_Region_ID").firstId();

		int docTypeId = new Query(ctx, MDocType.Table_Name,
			"AD_Client_ID=? AND DocBaseType='ARI'", trxName)
			.setParameters(adClientId).firstId();
		int taxId = new Query(ctx, MTax.Table_Name,
			"AD_Client_ID=? AND IsActive='Y'", trxName)
			.setParameters(adClientId).setOrderBy("Rate ASC, C_Tax_ID ASC").firstId();
		int uomId = MUOM.getDefault_UOM_ID(ctx);

		Timestamp now = new Timestamp(System.currentTimeMillis());

		MLBRNotaFiscal nf = new MLBRNotaFiscal(ctx, 0, trxName);
		nf.setAD_Org_ID(adOrgId);
		nf.setC_BPartner_ID(bpId);
		nf.setC_BPartner_Location_ID(bpLocId);
		nf.setC_City_ID(cityId);
		nf.setC_Region_ID(regionId);
		nf.setC_DocType_ID(docTypeId);
		nf.setDateAcct(now);
		nf.setDateDoc(now);
		nf.setDocAction("CO");
		nf.setDocStatus("DR");
		nf.setDocumentNo("SEED-" + System.nanoTime());
		nf.setIsTaxIncluded(true);
		nf.setLBR_FinNFe("1");
		nf.setLBR_IsDocIssuedByOrg(false);
		nf.setLBR_NFE_DestinationType("1");
		nf.setLBR_NFE_OperationType("1");
		nf.setLBR_NFeIndFinal("0");
		nf.setLBR_NFeIndPres("0");
		nf.setLBR_NFeNatOp("Test");
		nf.setLBR_NFeTpEmis("1");
		nf.setPaymentRule("0"); // à vista — per SEFAZ indPag reference (LBR custom PaymentRule list, not standard iDempiere)
		nf.setPosted(false);
		nf.setProcessed(false);
		nf.saveEx();

		MLBRNotaFiscalLine nfLine = new MLBRNotaFiscalLine(ctx, 0, trxName);
		nfLine.setAD_Org_ID(adOrgId);
		nfLine.setLBR_NotaFiscal_ID(nf.get_ID());
		nfLine.setC_Tax_ID(taxId);
		nfLine.setC_UOM_ID(uomId);
		nfLine.setLine(10);
		nfLine.setLineNetAmt(BigDecimal.TEN);
		nfLine.setPriceActual(BigDecimal.TEN);
		nfLine.setProcessed(false);
		nfLine.setQty(BigDecimal.ONE);
		nfLine.saveEx();

		MLBRDocLineDetailsNfe details = MLBRDocLineDetailsNfe.createFromPO(nfLine);
		details.saveEx();

		return details;
	}

	/** Test-only CST / cClassTrib Value used by the tax-block fixtures. */
	public static final String TEST_CODE = "ZZZ";

	/**
	 * Seed one row in each of {@code LBR_CST_IBSCBS}, {@code LBR_ClassTrib_IBSCBS},
	 * {@code LBR_CST_IS}, {@code LBR_ClassTrib_IS} with Value = {@link #TEST_CODE}
	 * so that {@code NFeXMLImporter.lookupIdByValue} resolves to a real FK.
	 * These columns are NOT NULL on the child records, so tests must seed them
	 * before the parser saves. ClassTrib rows require a parent CST FK, so CST
	 * is seeded first and its ID is threaded into the ClassTrib row.
	 * <p>Idempotent: does nothing if the row already exists in the current trx.
	 * Rolled back with the rest of the test transaction.
	 */
	public static void seedLBRTaxReferenceCodes(Properties ctx, String trxName) {
		int cstIbscbsId = existingId(ctx, X_LBR_CST_IBSCBS.Table_Name, trxName);
		if (cstIbscbsId <= 0) {
			X_LBR_CST_IBSCBS row = new X_LBR_CST_IBSCBS(ctx, 0, trxName);
			row.setAD_Org_ID(0);
			row.setValue(TEST_CODE);
			row.setName("Test " + X_LBR_CST_IBSCBS.Table_Name);
			row.saveEx();
			cstIbscbsId = row.get_ID();
		}
		if (existingId(ctx, X_LBR_ClassTrib_IBSCBS.Table_Name, trxName) <= 0) {
			X_LBR_ClassTrib_IBSCBS row = new X_LBR_ClassTrib_IBSCBS(ctx, 0, trxName);
			row.setAD_Org_ID(0);
			row.setValue(TEST_CODE);
			row.setName("Test " + X_LBR_ClassTrib_IBSCBS.Table_Name);
			row.setLBR_CST_IBSCBS_ID(cstIbscbsId);
			row.saveEx();
		}

		int cstIsId = existingId(ctx, X_LBR_CST_IS.Table_Name, trxName);
		if (cstIsId <= 0) {
			X_LBR_CST_IS row = new X_LBR_CST_IS(ctx, 0, trxName);
			row.setAD_Org_ID(0);
			row.setValue(TEST_CODE);
			row.setName("Test " + X_LBR_CST_IS.Table_Name);
			row.saveEx();
			cstIsId = row.get_ID();
		}
		if (existingId(ctx, X_LBR_ClassTrib_IS.Table_Name, trxName) <= 0) {
			X_LBR_ClassTrib_IS row = new X_LBR_ClassTrib_IS(ctx, 0, trxName);
			row.setAD_Org_ID(0);
			row.setValue(TEST_CODE);
			row.setName("Test " + X_LBR_ClassTrib_IS.Table_Name);
			row.setLBR_CST_IS_ID(cstIsId);
			row.saveEx();
		}
	}

	private static int existingId(Properties ctx, String tableName, String trxName) {
		return new Query(ctx, tableName, "Value=?", trxName).setParameters(TEST_CODE).firstId();
	}

	/**
	 * Seed a minimal {@link MProduct} with the given UPC.
	 * All other NOT NULL columns get the first available reference row from GW.
	 * Rolled back with the test transaction.
	 */
	public static MProduct seedProductWithUPC(Properties ctx, String trxName, String upc) {
		int adClientId = Env.getAD_Client_ID(ctx);
		int uomId = MUOM.getDefault_UOM_ID(ctx);
		if (uomId <= 0) // Garden World without a default UOM configured — pick any active
			uomId = new Query(ctx, MUOM.Table_Name, "IsActive='Y'", trxName)
					.setOrderBy("C_UOM_ID").firstId();
		int categoryId = new Query(ctx, MProductCategory.Table_Name,
				"AD_Client_ID=? AND IsActive='Y'", trxName)
				.setParameters(adClientId).setOrderBy("M_Product_Category_ID").firstId();
		int taxCategoryId = new Query(ctx, MTaxCategory.Table_Name,
				"AD_Client_ID=? AND IsActive='Y'", trxName)
				.setParameters(adClientId).setOrderBy("C_TaxCategory_ID").firstId();

		MProduct p = new MProduct(ctx, 0, trxName);
		p.setAD_Org_ID(Env.getAD_Org_ID(ctx));
		p.setName("Test product UPC=" + upc);
		p.setValue("TEST-" + System.nanoTime());
		p.setUPC(upc);
		p.setProductType(MProduct.PRODUCTTYPE_Item);
		p.setC_UOM_ID(uomId);
		p.setM_Product_Category_ID(categoryId);
		p.setC_TaxCategory_ID(taxCategoryId);
		p.setIsStocked(false);
		p.setWeight(BigDecimal.ONE);
		p.saveEx();
		return p;
	}

	/**
	 * Seed an {@link MProductPO} row linking the given BP↔product with the given
	 * {@code VendorProductNo}, so {@code NFeXMLImporter.getMProductPO} can resolve
	 * cProd → this product.
	 * Rolled back with the test transaction.
	 */
	public static void seedProductPOLink(Properties ctx, String trxName,
			int cbpId, int productId, String vendorNo) {
		MProductPO ppo = new MProductPO(ctx, 0, trxName);
		ppo.setAD_Org_ID(Env.getAD_Org_ID(ctx));
		ppo.setC_BPartner_ID(cbpId);
		ppo.setM_Product_ID(productId);
		ppo.setVendorProductNo(vendorNo);
		ppo.setIsCurrentVendor(true);
		ppo.saveEx();
	}

	/**
	 * Seed a staged {@link MLBRNFeXML} row for the given org, schema, chNFe and NSU.
	 * If {@code xmlContent} is non-null, attaches it as a single entry named
	 * {@code chNFe + "-procNFe.xml"} via {@link MLBRNFeXML#attachXML}.
	 * Rolled back with the test transaction.
	 */
	public static MLBRNFeXML seedStagedNFeXML(Properties ctx, String trxName,
			int adOrgId, String schema, String chNFe, String nsu, String xmlContent) {
		MLBRNFeXML row = new MLBRNFeXML(ctx, 0, trxName);
		row.setAD_Org_ID(adOrgId);
		row.setLBR_SchemaName(schema);
		row.setLBR_NFeID(chNFe);
		row.setLBR_NSU(nsu);
		row.saveEx();
		if (xmlContent != null) {
			// MLBRNFeXML.attachXML hardcodes trxName=null via PO.createAttachment,
			// which fails PO.checkRecordIDCrossTenant when the parent row is still
			// pending in the test trx. Build the MAttachment with the same trxName
			// so the FK check sees the uncommitted parent. try-with-resources
			// guarantees close() runs; saveEx propagates AdempiereException so a
			// fixture failure fails the test loudly rather than silently corrupting
			// downstream assertions.
			try (MAttachment attachment = new MAttachment(ctx,
					MLBRNFeXML.Table_ID, row.get_ID(), row.get_UUID(), trxName)) {
				attachment.addEntry(new MAttachmentEntry(
						chNFe + "-procNFe.xml", xmlContent.getBytes()));
				attachment.saveEx();
			}
		}
		return row;
	}

	/**
	 * Build a minimal well-formed procNFe XML that survives DOM parsing and
	 * exposes {@code <emit>/<CNPJ>} + {@code <protNFe>/<infProt>/<chNFe>} —
	 * everything the batch importer reads before delegating to
	 * {@code NFeXMLImporter.materialize}. Deliberately does NOT include the
	 * full set of tags {@code materialize} would need to create a new NF; the
	 * batch tests exercise dispatch, BP resolution and idempotency paths that
	 * short-circuit before the deep-materialize logic runs.
	 */
	public static String syntheticProcNFeXml(String chNFe, String cnpjEmit) {
		return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
			+ "<nfeProc versao=\"4.00\" xmlns=\"http://www.portalfiscal.inf.br/nfe\">"
			+ "  <NFe><infNFe versao=\"4.00\" Id=\"NFe" + chNFe + "\">"
			+ "    <emit><CNPJ>" + cnpjEmit + "</CNPJ><xNome>Test Emitter</xNome></emit>"
			+ "  </infNFe></NFe>"
			+ "  <protNFe versao=\"4.00\"><infProt>"
			+ "    <chNFe>" + chNFe + "</chNFe>"
			+ "    <cStat>100</cStat><xMotivo>Autorizado</xMotivo>"
			+ "  </infProt></protNFe>"
			+ "</nfeProc>";
	}
}
