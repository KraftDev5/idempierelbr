package org.idempierelbr.nfe.process;

import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.logging.Level;

import org.adempiere.exceptions.AdempiereException;
import org.compiere.model.MAttachment;
import org.compiere.model.MAttachmentEntry;
import org.compiere.model.MBPartner;
import org.compiere.model.MBPartnerLocation;
import org.compiere.model.MDocType;
import org.compiere.model.MProduct;
import org.compiere.model.Query;
import org.compiere.process.ProcessInfoParameter;
import org.compiere.process.SvrProcess;
import org.compiere.util.CLogger;
import org.compiere.util.Env;
import org.compiere.util.Trx;
import org.idempierelbr.base.model.MLBRNFeXML;
import org.idempierelbr.nfe.util.NFeUtil;
import org.idempierelbr.nfe.util.NFeXMLImporter;
import org.idempierelbr.nfe.util.SefazSoapUtils;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * Batch importer that walks unmaterialized {@code LBR_NFeXML} rows and, for
 * each {@code procNFe}-schema row, resolves master data and delegates to
 * {@link NFeXMLImporter#materialize} to create the {@code MLBRNotaFiscal}.
 * <p>
 * Idempotency is enforced primarily at the SQL query level:
 * {@code procNFe}-schema rows whose {@code LBR_NFeID} already has a matching
 * {@code LBR_NotaFiscal} (same tenant) are excluded from the batch. The
 * {@code materialize} helper's internal check remains as a race-condition
 * safety net. Together these keep the batch from re-scanning past history on
 * every run.
 * <p>
 * Row-level atomicity: production runs (invoked via {@link #doIt}) wrap each
 * row in its own {@link Trx}, so a failed row rolls back and leaves its staged
 * source in {@code LBR_NFeXML} for the next batch to retry, without derailing
 * siblings. Headless test runs (invoked via {@link #runInline}) share the
 * caller's transaction — everything is rolled back together by the test
 * harness, and per-row trx isolation is a production-only concern verified by
 * inspection.
 * <p>
 * Schema dispatch:
 * <ul>
 *   <li>{@code procNFe*} → load attachment, resolve BP, delegate to
 *       {@code materialize} — the primary path.</li>
 *   <li>{@code resNFe*} → deferred to a follow-up commit that wires
 *       {@link NFeUtil#consChNFe} (needs a {@code tpAmb} decision that belongs
 *       to the download → import pipeline commit). Counted as
 *       {@code skipped_resNFe_pending}. Not excluded by the SQL filter, so
 *       these rows accumulate at the top of the queue until commit 7 lands.</li>
 *   <li>{@code resEvento*} / {@code procEventoNFe*} → deferred to the event
 *       handlers commit. Counted as {@code skipped_other}. Not excluded by
 *       the SQL filter — commit 6 replaces the dispatch branch with the real
 *       handler and picks them up in-band.</li>
 *   <li>anything else → counted as {@code skipped_other}, logged.</li>
 * </ul>
 * <p>
 * Loop is intentionally sequential — no {@code parallelStream}. The counter
 * map is not thread-safe; if the loop ever goes concurrent, the counter needs
 * a rework at that point.
 */
public class ImportStagedNFe extends SvrProcess {

	private static final CLogger log = CLogger.getCLogger(ImportStagedNFe.class);

	static final int DEFAULT_MAX_ROWS = 100;

	private int p_AD_Org_ID = 0;
	private int p_LBR_MaxRows = DEFAULT_MAX_ROWS;

	@Override
	protected void prepare() {
		for (ProcessInfoParameter para : getParameter()) {
			String name = para.getParameterName();
			if (para.getParameter() == null)
				continue;
			if ("AD_Org_ID".equals(name))
				p_AD_Org_ID = para.getParameterAsInt();
			else if ("LBR_MaxRows".equals(name))
				p_LBR_MaxRows = para.getParameterAsInt();
			else
				log.log(Level.WARNING, "Unknown parameter: " + name);
		}
	}

	@Override
	protected String doIt() throws Exception {
		if (p_AD_Org_ID <= 0)
			throw new Exception("AD_Org_ID is required");

		int[] ids = queryStagedRowIds(getCtx(), p_AD_Org_ID, p_LBR_MaxRows, get_TrxName());
		Result agg = new Result();
		for (int id : ids) {
			agg.inc("processed");
			// Row-level atomicity: one trx per NFe. A failure isolates to this row,
			// which stays staged for the next run to retry.
			Trx trx = Trx.get(Trx.createTrxName("NFI-" + id), true);
			try {
				dispatchRow(getCtx(), id, agg, trx.getTrxName());
				trx.commit(true);
			} catch (Exception e) {
				trx.rollback();
				log.log(Level.SEVERE, "LBR_NFeXML_ID=" + id + " failed", e);
				agg.inc("failed");
			} finally {
				// Isolate close() failure so it can't mask the try/catch outcome
				// (Trx.close is not declared to throw but the pool underneath can).
				try {
					trx.close();
				} catch (Exception closeEx) {
					log.log(Level.WARNING, "trx.close failed for LBR_NFeXML_ID=" + id, closeEx);
				}
			}
		}
		return agg.toMessage();
	}

	/**
	 * Headless entry point used by integration tests and future in-process
	 * callers (commit 7 chains this after {@code DownloadNFeXML}). All rows
	 * execute inside {@code trxName} — no per-row trx isolation, unlike
	 * {@link #doIt}. Failures still isolate at the counter level (row counted
	 * as {@code failed}, remaining rows continue).
	 * <p>
	 * {@code maxRows &lt;= 0} is silently promoted to {@link #DEFAULT_MAX_ROWS}
	 * to preserve the SvrProcess default when a parameter is left unset.
	 * Callers wanting a "process nothing" run should not invoke this at all.
	 */
	public static Result runInline(Properties ctx, int adOrgId, int maxRows, String trxName) {
		// Several downstream helpers in NFeXMLImporter (getNFe, getCity, getMProductPO,
		// getC_Tax, getLBR_TaxGroup_ID, getLBR_TaxStatus_ID) still sniff Env.getCtx()
		// for AD_Client_ID instead of the passed ctx (documented caveat on materialize).
		// Diverging clients here silently read the wrong tenant's NFs, producing
		// duplicates or false idempotency hits. Fail loud until the helpers are
		// threaded through with ctx.
		int ctxClient = Env.getAD_Client_ID(ctx);
		int envClient = Env.getAD_Client_ID(Env.getCtx());
		if (ctxClient != envClient)
			throw new AdempiereException("runInline requires ctx AD_Client_ID (" + ctxClient
					+ ") to match Env.getCtx() AD_Client_ID (" + envClient
					+ "); downstream helpers still read Env.getCtx().");

		int[] ids = queryStagedRowIds(ctx, adOrgId, maxRows, trxName);
		Result agg = new Result();
		for (int id : ids) {
			agg.inc("processed");
			try {
				dispatchRow(ctx, id, agg, trxName);
			} catch (Exception e) {
				log.log(Level.SEVERE, "LBR_NFeXML_ID=" + id + " failed (inline)", e);
				agg.inc("failed");
			}
		}
		return agg;
	}

	/**
	 * Selects staged rows for the given tenant + org, oldest NSU first, capped
	 * at {@code maxRows}. {@code procNFe}-schema rows whose target chNFe is
	 * already materialized are excluded so the batch does not spin on past
	 * history and starve new arrivals past the paginator's page. Event and
	 * {@code resNFe} schemas pass through — commits 6/7 will replace their
	 * dispatch branches and can add matching exclusions at that point.
	 */
	private static int[] queryStagedRowIds(Properties ctx, int adOrgId, int maxRows, String trxName) {
		final String where =
				  "AD_Client_ID=? AND AD_Org_ID=? "
				+ "AND (LBR_SchemaName IS NULL "
				+ "     OR LBR_SchemaName NOT LIKE 'procNFe%' "
				+ "     OR NOT EXISTS ("
				+ "         SELECT 1 FROM LBR_NotaFiscal nf "
				+ "         WHERE nf.LBR_NFeID = LBR_NFeXML.LBR_NFeID "
				+ "           AND nf.AD_Client_ID = LBR_NFeXML.AD_Client_ID))";
		return new Query(ctx, MLBRNFeXML.Table_Name, where, trxName)
				.setParameters(Env.getAD_Client_ID(ctx), adOrgId)
				.setOrderBy("LBR_NSU ASC")
				.setPageSize(maxRows > 0 ? maxRows : DEFAULT_MAX_ROWS)
				.getIDs();
	}

	private static void dispatchRow(Properties ctx, int xmlRowId, Result agg, String trxName) throws Exception {
		MLBRNFeXML row = new MLBRNFeXML(ctx, xmlRowId, trxName);
		String schema = row.getLBR_SchemaName();
		if (schema == null) {
			agg.inc("skipped_other");
			return;
		}
		if (schema.startsWith("procNFe")) {
			materializeProcNFe(ctx, row, agg, trxName);
		} else if (schema.startsWith("resNFe")) {
			// Deferred: wired in the AutoImport commit alongside consChNFe.
			agg.inc("skipped_resNFe_pending");
		} else {
			// resEvento_*, procEventoNFe_*, and unknown — deferred to the event
			// handlers commit which will replace this branch with real dispatch.
			agg.inc("skipped_other");
		}
	}

	private static void materializeProcNFe(Properties ctx, MLBRNFeXML row, Result agg, String trxName) throws Exception {
		MAttachment attach = row.getAttachment(true);
		if (attach == null || attach.getEntryCount() == 0) {
			agg.inc("skipped_no_xml");
			return;
		}
		MAttachmentEntry entry = attach.getEntry(0);
		// Self-managed temp file: streamed from the attachment blob, deleted after
		// materialize returns. Avoids the shared /tmp path + MD5 re-check dance in
		// NFeUtil.getAttachmentEntryFile, which would leak one persistent file per
		// staged row across batch runs.
		File xmlFile = Files.createTempFile("NFI-", ".xml").toFile();
		try {
			try (InputStream in = entry.getInputStream()) {
				Files.copy(in, xmlFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
			}
			Document doc = SefazSoapUtils.newHardenedDocumentBuilder().parse(xmlFile);

			String emitCNPJ = firstTextInside(doc, "emit", "CNPJ");
			if (emitCNPJ == null || emitCNPJ.isBlank()) {
				agg.inc("skipped_bp");
				return;
			}
			int adClientId = Env.getAD_Client_ID(ctx);
			MBPartner bp = NFeXMLImporter.getPresumedBPartner(ctx, emitCNPJ, adClientId, trxName);
			if (bp == null) {
				agg.inc("skipped_bp");
				return;
			}
			int bpLocationId = new Query(ctx, MBPartnerLocation.Table_Name,
					"C_BPartner_ID=? AND IsActive='Y'", trxName)
					.setParameters(bp.get_ID()).firstId();
			if (bpLocationId <= 0) {
				agg.inc("skipped_bp");
				return;
			}
			int docTypeId = defaultDocType(ctx, adClientId, trxName);

			NFeXMLImporter.Config cfg = new NFeXMLImporter.Config();
			cfg.xmlFile = xmlFile;
			cfg.doc = doc;
			cfg.xmlNFeID = row.getLBR_NFeID();
			cfg.xmlDocumentNo = firstText(doc, "nNF");
			cfg.xmlStatusCode = firstTextInside(doc, "infProt", "cStat");
			cfg.xmlTotalLinesAmt = firstTextInside(doc, "ICMSTot", "vProd");
			cfg.xmlGrandTotal = firstTextInside(doc, "ICMSTot", "vNF");
			cfg.C_BPartner_ID = bp.get_ID();
			cfg.C_BPartner_Location_ID = bpLocationId;
			cfg.AD_Org_ID = row.getAD_Org_ID();
			cfg.C_DocType_ID = docTypeId;
			cfg.LBR_TransactionType = defaultTransactionType(bp);
			cfg.docAction = null; // caller policy: leave DR; a follow-up can auto-complete.
			cfg.productMap = new LinkedHashMap<>();
			buildProductMap(ctx, doc, bp.get_ID(), cfg.productMap, trxName);

			NFeXMLImporter.Result mr = NFeXMLImporter.materialize(ctx, trxName, cfg);
			if (mr.skipReason == NFeXMLImporter.SkipReason.ALREADY_MATERIALIZED)
				agg.inc("skipped_already");
			else
				agg.inc("materialized_new");
		} finally {
			xmlFile.delete();
		}
	}

	private static void buildProductMap(Properties ctx, Document doc, int cbpId,
			Map<String, NFeXMLImporter.XMLProductInfo> map, String trxName) {
		NodeList dets = doc.getElementsByTagName("det");
		for (int i = 0; i < dets.getLength(); i++) {
			Element det = (Element) dets.item(i);
			NFeXMLImporter.XMLProductInfo info = new NFeXMLImporter.XMLProductInfo();
			info.seteElement(det);
			info.setXmlLineNo(String.valueOf(i + 1));
			info.setXmlValue(firstTextInside(det, "cProd"));
			String cEAN = firstTextInside(det, "cEAN");
			if (cEAN != null)
				info.setXmlcEAN(cEAN);
			// Product resolution: cProd → MProductPO, cEAN → M_Product.UPC.
			// Fail loud with diagnostic info if neither strategy resolves — leaving
			// M_Product_ID null causes materialize to NPE on line.setC_UOM_ID(null)
			// (setter takes primitive int), and the outer catch would log a bare
			// NPE with no product identifier. Throwing here keeps the same net
			// effect (row counted as failed, rest of batch continues) with a
			// message operators can actually act on.
			MProduct product = NFeXMLImporter.resolveProduct(ctx, cbpId,
					info.getXmlValue(), cEAN, trxName);
			if (product == null)
				throw new AdempiereException("Line " + (i + 1)
						+ ": product not resolved (cProd=" + info.getXmlValue()
						+ ", cEAN=" + cEAN + ")");
			info.setM_Product_ID(product.get_ID());
			info.setC_UOM_ID(product.getC_UOM_ID());
			map.put(info.getXmlLineNo(), info);
		}
	}

	private static int defaultDocType(Properties ctx, int adClientId, String trxName) {
		int id = new Query(ctx, MDocType.Table_Name,
				"AD_Client_ID=? AND DocBaseType='ARI' AND IsActive='Y'", trxName)
				.setParameters(adClientId)
				.setOrderBy("IsDefault DESC, C_DocType_ID")
				.firstId();
		if (id <= 0)
			throw new AdempiereException("No active DocBaseType='ARI' DocType configured for AD_Client_ID=" + adClientId);
		return id;
	}

	private static String defaultTransactionType(MBPartner bp) {
		String bpDefault = bp.get_ValueAsString("LBR_TransactionType");
		return (bpDefault != null && !bpDefault.isBlank()) ? bpDefault : "END";
	}

	/** First occurrence of {@code tagName} anywhere in {@code doc}, or {@code null}. */
	private static String firstText(Document doc, String tagName) {
		NodeList list = doc.getElementsByTagName(tagName);
		return list.getLength() == 0 ? null : list.item(0).getTextContent();
	}

	/** First {@code childTag} inside the first {@code parentTag}, or {@code null}. */
	private static String firstTextInside(Document doc, String parentTag, String childTag) {
		NodeList parents = doc.getElementsByTagName(parentTag);
		if (parents.getLength() == 0) return null;
		return firstTextInside((Element) parents.item(0), childTag);
	}

	private static String firstTextInside(Element parent, String childTag) {
		NodeList children = parent.getElementsByTagName(childTag);
		return children.getLength() == 0 ? null : children.item(0).getTextContent();
	}

	/**
	 * Ordered per-phase counter carrying the outcome of a batch run. Not
	 * thread-safe by design — see class Javadoc. Preserves insertion order so
	 * the assembled process message is stable across runs.
	 */
	public static final class Result {
		private final Map<String, Integer> counters = new LinkedHashMap<>();

		public int count(String key) {
			Integer v = counters.get(key);
			return v == null ? 0 : v;
		}

		void inc(String key) {
			counters.merge(key, 1, Integer::sum);
		}

		public String toMessage() {
			if (counters.isEmpty()) return "0 rows";
			StringBuilder sb = new StringBuilder();
			int processed = count("processed");
			sb.append(processed).append(" processed");
			boolean first = true;
			for (Map.Entry<String, Integer> e : counters.entrySet()) {
				if ("processed".equals(e.getKey())) continue;
				sb.append(first ? ": " : ", ");
				sb.append(e.getKey()).append('=').append(e.getValue());
				first = false;
			}
			return sb.toString();
		}

		Map<String, Integer> snapshot() {
			return new HashMap<>(counters);
		}
	}
}
