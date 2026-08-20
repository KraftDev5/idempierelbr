package org.idempierelbr.nfe.util;

import java.io.File;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Properties;
import java.util.logging.Level;

import org.adempiere.exceptions.AdempiereException;
import org.adempiere.model.POWrapper;
import org.compiere.model.MAttachment;
import org.compiere.model.MBPartner;
import org.compiere.model.MBPartnerLocation;
import org.compiere.model.MCity;
import org.compiere.model.MCurrency;
import org.compiere.model.MOrgInfo;
import org.compiere.model.MProduct;
import org.compiere.model.MProductPO;
import org.compiere.model.MSysConfig;
import org.compiere.model.MTable;
import org.compiere.model.MTax;
import org.compiere.model.Query;
import org.compiere.model.Tax;
import org.compiere.process.DocAction;
import org.compiere.util.CLogger;
import org.compiere.util.DB;
import org.compiere.util.Env;
import org.idempierelbr.base.model.MLBRCFOP;
import org.idempierelbr.base.model.MLBRDocLineCOFINS;
import org.idempierelbr.base.model.MLBRDocLineDetailsNfe;
import org.idempierelbr.base.model.MLBRDocLineIBSCBS;
import org.idempierelbr.base.model.MLBRDocLineICMS;
import org.idempierelbr.base.model.MLBRDocLineIPI;
import org.idempierelbr.base.model.MLBRDocLineIS;
import org.idempierelbr.base.model.MLBRDocLineISSQN;
import org.idempierelbr.base.model.MLBRDocLineImportTax;
import org.idempierelbr.base.model.MLBRDocLinePIS;
import org.idempierelbr.base.model.MLBRNotaFiscal;
import org.idempierelbr.base.model.MLBRNotaFiscalLine;
import org.idempierelbr.base.model.MLBRNotaFiscalLineComb;
import org.idempierelbr.base.model.MLBRTax;
import org.idempierelbr.base.model.MLBRTaxLine;
import org.idempierelbr.base.model.X_LBR_TaxGroup;
import org.idempierelbr.base.model.X_LBR_TaxStatus;
import org.idempierelbr.base.util.AdempiereLBR;
import org.idempierelbr.base.util.TextUtil;
import org.idempierelbr.base.wrapper.I_W_C_BPartner;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * Headless materializer that turns a parsed NF-e XML into a full
 * {@link MLBRNotaFiscal} with header, lines, all supported tax models,
 * and the raw XML attached.
 * <p>
 * Extracted from {@code NFFromXMLGen.createNotaFiscal} (the ZK upload
 * form) so both the form and a future automated importer share exactly
 * one materialization path. Callers pass a fully-populated
 * {@link Config}; the util resolves nothing on its own — BPartner,
 * DocType, product mapping, etc. must be resolved and populated before
 * the call.
 * <p>
 * The util is transaction-neutral: it uses the caller-supplied
 * {@code trxName} for every save and never commits. The caller owns
 * the {@code Trx} boundary — the form wraps the call in its historical
 * {@code Trx.createTrxName("NFX")}; a headless caller uses whatever
 * transaction its process framework provides.
 * <p>
 * <b>Strict mode</b>: idempotency is checked eagerly — if a
 * {@link MLBRNotaFiscal} with matching chNFe already exists under the
 * same {@code AD_Client_ID}, {@link #materialize} returns
 * {@link SkipReason#ALREADY_MATERIALIZED} without touching anything
 * (tighter than the pre-existing form guard, which only rejected
 * Autorizado + Completed/Closed rows).
 */
public final class NFeXMLImporter {

	private static final CLogger log = CLogger.getCLogger(NFeXMLImporter.class);

	private NFeXMLImporter() {
		// static-only entry point
	}

	/**
	 * All inputs {@link #materialize} needs. Built by the caller from a
	 * parsed XML plus user or system-supplied defaults. Field access is
	 * intentionally public — plain data holder, not a domain object.
	 */
	public static final class Config {
		/** Raw XML file on disk. Attached to the created {@link MLBRNotaFiscal}. */
		public File xmlFile;
		/** Parsed DOM of {@link #xmlFile}. */
		public Document doc;

		// XML-derived header fields (populated from the parsed doc):
		public String xmlNFeID;
		public String xmlDocumentNo;
		public String xmlTotalLinesAmt;
		public String xmlGrandTotal;
		public String xmlStatusCode;

		// Resolved master data (looked up by the caller):
		public Integer C_BPartner_ID;
		public Integer C_BPartner_Location_ID;
		public Integer AD_Org_ID;

		// Caller policy:
		public Integer C_DocType_ID;
		public String LBR_TransactionType;
		public String description;
		public Timestamp LBR_OwnDateDelivered;
		public String docAction;

		/**
		 * Per-line product map keyed by 1-based line number as a string
		 * ("1", "2", …). Either {@code M_Product_ID} or {@code C_Charge_ID}
		 * must be set per entry.
		 */
		public Map<String, XMLProductInfo> productMap;
	}

	/**
	 * Why {@link #materialize} declined to create a new NF. When present
	 * on a {@link Result}, {@code nf} is null and the staged row should
	 * be left in place for a later run.
	 */
	public enum SkipReason {
		/** A {@link MLBRNotaFiscal} with matching {@code LBR_NFeID} already exists. */
		ALREADY_MATERIALIZED
	}

	/**
	 * Outcome of a {@link #materialize} call. Exactly one of {@link #nf}
	 * and {@link #skipReason} is non-null.
	 */
	public static final class Result {
		public final MLBRNotaFiscal nf;
		public final SkipReason skipReason;

		private Result(MLBRNotaFiscal nf, SkipReason skipReason) {
			this.nf = nf;
			this.skipReason = skipReason;
		}

		public static Result success(MLBRNotaFiscal nf) { return new Result(nf, null); }
		public static Result skip(SkipReason reason)   { return new Result(null, reason); }
	}

	/**
	 * Materializes the parsed NFe XML in {@code cfg} into a full
	 * {@link MLBRNotaFiscal} with header, lines, and every tax model
	 * currently supported by the manual upload form. Uses {@code trxName}
	 * for every save and does NOT commit — the caller owns the transaction.
	 * <p>
	 * Idempotent: if {@link MLBRNotaFiscal#getNFe} already returns a row
	 * with matching chNFe, returns {@link SkipReason#ALREADY_MATERIALIZED}
	 * without touching data. Tighter than the pre-existing form guard,
	 * which only rejected Autorizado + Completed/Closed.
	 * <p>
	 * <b>Tenant scoping caveat</b>: {@code MLBRNotaFiscal.getNFe} and
	 * several helper lookups ({@code getCity}, {@code getMProductPO},
	 * {@code getC_Tax}, {@code getLBR_TaxGroup_ID/Status_ID}) still read
	 * {@code AD_Client_ID} from thread-local {@code Env.getCtx()} rather
	 * than the {@code ctx} argument. This is unchanged from before the
	 * extraction; the argument is currently used only by the direct XML/
	 * DB calls made by {@code materialize} itself. Headless callers MUST
	 * ensure the calling thread's {@code Env.getCtx()} carries the same
	 * {@code AD_Client_ID} as the {@code ctx} they pass. A follow-up
	 * cleanup should thread {@code ctx} through the helper signatures.
	 *
	 * @param ctx     session context (must have valid {@code AD_Client_ID})
	 * @param trxName caller-managed transaction name
	 * @param cfg     fully-populated {@link Config}
	 * @return created NF wrapped in {@link Result#success}, or a
	 *         {@link Result#skip} carrying the reason
	 * @throws AdempiereException on strict-mode failure (missing master data, etc.)
	 * @throws Exception on XML parse or attachment save failures
	 */
	public static Result materialize(Properties ctx, String trxName, Config cfg) throws Exception {
		// Idempotency: any existing NF with this chNFe under the client wins (tighter than
		// the pre-existing form guard which only rejected Autorizado + Completed/Closed).
		if (cfg.xmlNFeID != null) {
			MLBRNotaFiscal oldNF = MLBRNotaFiscal.getNFe(cfg.xmlNFeID, trxName);
			if (oldNF != null)
				return Result.skip(SkipReason.ALREADY_MATERIALIZED);
		}
		
		
		// Create Brazilian Fiscal Invoice
		MLBRNotaFiscal nf = new MLBRNotaFiscal(ctx, 0, trxName);
		nf.setAD_Org_ID(cfg.AD_Org_ID);
		nf.setDescription(cfg.description);
		nf.setLBR_NFeStatus(cfg.xmlStatusCode);
		nf.setLBR_NFeID(cfg.xmlNFeID);
		nf.setDocumentNo(cfg.xmlDocumentNo);
		nf.setLBR_TransactionType(cfg.LBR_TransactionType);
		nf.setC_DocType_ID(cfg.C_DocType_ID);
		
		String versionNo = "";
		
		NodeList nList = cfg.doc.getElementsByTagName("infNFe");
		for (int temp = 0; temp < nList.getLength(); temp++) {
			Node nNode = nList.item(temp);

			if (nNode.getNodeType() == Node.ELEMENT_NODE) {
				Element eElement = (Element) nNode;
				versionNo = eElement.getAttribute("versao");
			}
		}

		nList = cfg.doc.getElementsByTagName("ide");
		for (int temp = 0; temp < nList.getLength(); temp++) {
			Node nNode = nList.item(temp);

			if (nNode.getNodeType() == Node.ELEMENT_NODE) {
				Element eElement = (Element) nNode;
				
				if (!versionNo.equals("4.00")) {
					nf.setLBR_NFE_DestinationType(getPresumedDestinationType(cfg.doc));
					nf.setLBR_NFeIndFinal("0"); // Não
					nf.setLBR_NFeIndPres("0"); // Não se Aplica
				} else {
					nf.setLBR_NFE_DestinationType(eElement.getElementsByTagName("idDest").item(0).getTextContent());
					nf.setLBR_NFeIndFinal(eElement.getElementsByTagName("indFinal").item(0).getTextContent());
					nf.setLBR_NFeIndPres(eElement.getElementsByTagName("indPres").item(0).getTextContent());
					
					if (eElement.getElementsByTagName("indIntermed") != null && eElement.getElementsByTagName("indIntermed").item(0) != null)
						nf.setLBR_NFeIndIntermed(eElement.getElementsByTagName("indIntermed").item(0).getTextContent());
				}
				
				nf.setLBR_NFeModel(eElement.getElementsByTagName("mod").item(0).getTextContent());
				nf.setLBR_NFeSerie(eElement.getElementsByTagName("serie").item(0).getTextContent());
				nf.setLBR_NFE_OperationType(eElement.getElementsByTagName("tpNF").item(0).getTextContent());
				
				if (eElement.getElementsByTagName("dhEmi").item(0) != null)
					nf.setDateDoc(getTimestamp(eElement.getElementsByTagName("dhEmi").item(0).getTextContent()));
				else
					nf.setDateDoc(getTimestamp(eElement.getElementsByTagName("dEmi").item(0).getTextContent()));
					
				nf.setDateAcct(nf.getDateDoc());
				
				if (cfg.LBR_OwnDateDelivered != null)
					nf.setLBR_OwnDateDelivered(cfg.LBR_OwnDateDelivered);
				else
					nf.setLBR_OwnDateDelivered(new Timestamp(new java.util.Date().getTime()));
				
				if (eElement.getElementsByTagName("dhSaiEnt").item(0) != null)
					nf.setDateDelivered(getTimestamp(eElement.getElementsByTagName("dhSaiEnt").item(0).getTextContent()));	
				
				if (eElement.getElementsByTagName("indPag").item(0) != null)
					nf.setPaymentRule(eElement.getElementsByTagName("indPag").item(0).getTextContent());
				
				nf.setLBR_NFeTpEmis(eElement.getElementsByTagName("tpEmis").item(0).getTextContent());
				nf.setLBR_FinNFe(eElement.getElementsByTagName("finNFe").item(0).getTextContent());
				nf.setLBR_NFeNatOp(eElement.getElementsByTagName("natOp").item(0).getTextContent());

				MCity city = getCity(eElement.getElementsByTagName("cMunFG").item(0).getTextContent());
				nf.setC_City_ID(city.get_ID());
				nf.setC_Region_ID(city.getC_Region_ID());		
			}
		}
		
		nf.setVersionNo(versionNo);
		nf.setLBR_IsDocIssuedByOrg(false);
		nf.setC_BPartner_ID(cfg.C_BPartner_ID);
		nf.setC_BPartner_Location_ID(cfg.C_BPartner_Location_ID);
		nf.setIsTaxIncluded(true);
		nf.setTotalLines(new BigDecimal(cfg.xmlTotalLinesAmt));
		nf.setGrandTotal(new BigDecimal(cfg.xmlGrandTotal));
		
		nf.saveEx();
		
		// Attach XML File
		{
			StringBuilder whereClause = new StringBuilder("SELECT AD_Attachment_ID FROM AD_Attachment WHERE AD_Table_ID=?");
			List<Object> params = new ArrayList<Object>();
			params.add(MLBRNotaFiscal.Table_ID);
			if (nf.get_ID() > 0) {
				whereClause.append(" AND Record_ID=?");
				whereClause.append(" AND AD_Client_ID=?");
				params.add(nf.get_ID());
				params.add(nf.getAD_Client_ID());
			}
			int AD_Attachment_ID = DB.getSQLValueEx(trxName, whereClause.toString(), params);
			if (AD_Attachment_ID <= 0) {
				try (MAttachment attachNFe = new MAttachment(nf.getCtx(), MLBRNotaFiscal.Table_ID, nf.get_ID(), nf.get_UUID(), null)) {
					attachNFe.setAD_Org_ID(nf.getAD_Org_ID());
					attachNFe.addEntry(cfg.xmlFile);
					attachNFe.saveEx(trxName);
				}
			}
		}
		
		// Should update/create entries in M_ProductPO ?
		boolean createProductPO = MSysConfig.getBooleanValue("LBR_PRODUCTPO_WHEN_GEN_NF_FROM_XML",
				true, nf.getAD_Client_ID(), nf.getAD_Org_ID());

		// Loop-invariant lookups hoisted out of the per-line loop.
		boolean createLBRTaxLinesFromXml = MSysConfig.getBooleanValue("LBR_CREATE_NF_LBR_TAXLINES_FROM_XML",
				false, nf.getAD_Client_ID(), nf.getAD_Org_ID());
		int stdPrecision = MCurrency.getStdPrecision(ctx, MLBRNotaFiscal.CURRENCY_BRL);

		// Generate Lines
		for (int i = 1; i <= cfg.productMap.size(); i++) {
			String key = String.valueOf(i);
			XMLProductInfo group = cfg.productMap.get(key);
			
			MLBRNotaFiscalLine line = new MLBRNotaFiscalLine(nf);
			line.setAD_Org_ID(nf.getAD_Org_ID());
			line.setLine(i*10);
			
			if (group.M_Product_ID != null){
				line.setM_Product_ID(group.M_Product_ID);
				
				if (group.pPO == null) {
					// Try to get existing MProductPO for BPartner
					MProductPO existingPPO = getMProductPO(cfg.C_BPartner_ID, group.M_Product_ID, trxName);
					
					if (existingPPO == null) {
						group.pPO = new MProductPO(ctx, 0, trxName);
						group.pPO.setAD_Org_ID(cfg.AD_Org_ID);
					} else {
						group.pPO = existingPPO;
					}
				}
				
				// Update MProductPO
				if (createProductPO) {
					group.pPO.setC_BPartner_ID(cfg.C_BPartner_ID);
					group.pPO.setM_Product_ID(group.M_Product_ID);
					group.pPO.setC_UOM_ID(group.C_UOM_ID);
					group.pPO.setVendorProductNo(group.xmlValue);
					group.pPO.set_TrxName(trxName);
					group.pPO.setIsCurrentVendor(false);
					group.pPO.saveEx();
				}
			}
			
			if (group.C_Charge_ID != null)
				line.setC_Charge_ID(group.C_Charge_ID);
			
			line.setQty(group.qty);
			line.setC_UOM_ID(group.C_UOM_ID);
			line.setPriceActual(group.unitPrice);
			
			if (group.qty != null && group.unitPrice != null) {
				BigDecimal LineNetAmt = group.qty.multiply(group.unitPrice);
				if (LineNetAmt.scale() > stdPrecision)
					LineNetAmt = LineNetAmt.setScale(stdPrecision, RoundingMode.HALF_UP);
				line.setLineNetAmt(LineNetAmt);
			}

			line.setC_Tax_ID(getTax(nf, group.M_Product_ID, group.C_Charge_ID));
			
			try {
				line.saveEx();
			} catch (Exception e) {
				throw new AdempiereException("Não foi possível gerar a Linha da Nota Fiscal.");
			}
			
			// Generate details and taxes
			MLBRDocLineDetailsNfe details = MLBRDocLineDetailsNfe.createFromPO(line);
			
			
			Object[] ownInfo = getTaxes(ctx, line, trxName);
			
			if (details != null) {

				// armazena CFOP do declarante
				if ((Integer) ownInfo[2] > 0) {
					details.set_ValueOfColumn("LBR_OwnCFOP_ID", ownInfo[2]);
				}

				details.setProductValue(group.xmlValue);
				details.setProductName(group.xmlName);
				
				// CFOP
				
				// puts a dot after the first CFOP digit
				
				if(group.xmlCFOP != null && !group.xmlCFOP.isEmpty()){
					String cfopValue = group.xmlCFOP.substring(0,1)+"."+group.xmlCFOP.substring(1,4);
					
					MLBRCFOP cfop = MLBRCFOP.getCFOP(ctx, cfopValue, trxName);
					
					if (cfop != null)
						details.setLBR_CFOP_ID(cfop.get_ID());
				}
				
				// freight and other charges
				details.setFreightAmt(group.freightAmt);
				details.setSurcharges(group.surCharges);
				details.setInsuredAmount(group.InsuredAmount);
				details.setDiscountAmt(group.DiscountAmt);
				
				details.saveEx();
				
				// ICMS
				MLBRDocLineICMS docLineICMS = createICMS(ctx, details, group.eElement, cfg.C_BPartner_ID, trxName);
				// IPI
				MLBRDocLineIPI docLineIPI = createIPI(ctx, details, group.eElement, trxName);
				// PIS
				MLBRDocLinePIS docLinePIS = createPIS(ctx, details, group.eElement, trxName);
				// COFINS
				MLBRDocLineCOFINS docLineCOFINS = createCOFINS(ctx, details, group.eElement, trxName);
				// II
				createII(ctx, details, group.eElement, trxName);
				// ISSQN or IS (mutually exclusive per SEFAZ RT design) + IBSCBS (orthogonal)
				dispatchIsOrIssqnAndIbscbs(ctx, details, group.eElement, trxName);
				
				@SuppressWarnings("unchecked")
				Map<Integer, MLBRTaxLine> ownTaxesMap = (Map<Integer, MLBRTaxLine>) ownInfo[0];
				for ( Entry<Integer, MLBRTaxLine> entry : ownTaxesMap.entrySet() ) {
					MLBRTaxLine taxline = entry.getValue();
					String taxName = taxline.getLBR_TaxName().getName();
					
					if (docLineICMS != null && taxName.equals("ICMSPROD")) {
						docLineICMS.set_ValueOfColumn("LBR_ICMS_OwnTaxStatus", taxline.getLBR_TaxStatus().getName());
						docLineICMS.saveEx();
					} else if (docLineIPI != null && taxName.equals("IPI")) {
						docLineIPI.set_ValueOfColumn("LBR_IPI_OwnTaxStatus", taxline.getLBR_TaxStatus().getPO_Name());
						docLineIPI.saveEx();
					} else if (docLinePIS != null && taxName.equals("PISPROD")) {
						docLinePIS.set_ValueOfColumn("LBR_PIS_OwnTaxStatus", taxline.getLBR_TaxStatus().getName());
						docLinePIS.saveEx();
					} else if (docLineCOFINS != null && taxName.equals("COFINSPROD")) {
						docLineCOFINS.set_ValueOfColumn("LBR_COF_OwnTaxStatus", taxline.getLBR_TaxStatus().getName());
						docLineCOFINS.saveEx();
					}
					
					// FIXME??? - ICMSSERV?

					// remove dados de impostos temporários - precisávamos apenas das CST
					taxline.deleteEx(true);

				}
				
				try {
					
					// SYSCONFIG-gated (evaluated once above the loop)
					if (createLBRTaxLinesFromXml) {

						/*
						 * Generate LBR_Tax and LBR_TaxLine records from XML taxes  
						 */
						generateLBRTaxFromNFeTaxes(ctx, line, details, trxName);
						
					}
				} catch (Exception e) {
					log.log(Level.SEVERE, "Falha ao criar registros de impostos na LBR_TaxLine a partir do XML.", e);
				}
			}
			
			// Create Fuel and Lubricants group:
			if(group.xmlcProdANP != null){
				MLBRNotaFiscalLineComb nfLineComb = MLBRNotaFiscalLineComb.createFromPO(line);
				nfLineComb.setLBR_CodANP(group.xmlcProdANP);
				nfLineComb.setLBR_pMixGN(group.pMixGN);
				nfLineComb.setLBR_CODIF(group.xmlCODIF);
				nfLineComb.setLBR_qTemp(group.qTemp);
				nfLineComb.setC_Region_ID(AdempiereLBR.getC_Region_ID(group.xmlUFCons, trxName));
				
				nfLineComb.saveEx();
			}
			
		}
		
		NFeUtil nfeUtil = new NFeUtil(nf);
		nfeUtil.calculateTaxTotal();
		
		// Process
		if (cfg.docAction != null && !DocAction.ACTION_None.equals(cfg.docAction)) {
			String msg = "Não foi possível gerar/processar a Nota Fiscal.";
			try {
				if (!nf.processIt(cfg.docAction)) {
					log.warning("Falha ao processar NF. Erro: " + nf.getProcessMsg());
					throw new AdempiereException(msg);
				}
				nf.saveEx(trxName);
			} catch (AdempiereException ae) {
				throw ae;
			} catch (Exception e) {
				log.log(Level.SEVERE, msg, e);
				throw new AdempiereException(msg);
			}
		}

		return Result.success(nf);
	}

	public static MCity getCity(String cMunFG) {
		MTable table = MTable.get (Env.getCtx(), MCity.Table_Name);
		Query query =  new Query(Env.getCtx(), table, "LBR_CityCode=?", null);
		query.setParameters(new Object[]{cMunFG});
		
		return query.first();
	}
	

	public static String getPresumedDestinationType(Document doc) {
		String cPaisEmit = "";
		String cPaisDest = "";
		String xPaisEmit = "";
		String xPaisDest = "";
		String UFEmit = "";
		String UFDest = "";
		
		NodeList nList = doc.getElementsByTagName("enderEmit");
		for (int temp = 0; temp < nList.getLength(); temp++) {
			Node nNode = nList.item(temp);

			if (nNode.getNodeType() == Node.ELEMENT_NODE) {
				Element eElement = (Element) nNode;
				
				//
				if (eElement.getElementsByTagName("cPais").item(0) != null)
					cPaisEmit = eElement.getElementsByTagName("cPais").item(0).getTextContent();
				
				//
				if (eElement.getElementsByTagName("xPais").item(0) != null)
					xPaisEmit = eElement.getElementsByTagName("xPais").item(0).getTextContent();
				
				UFEmit = eElement.getElementsByTagName("UF").item(0).getTextContent();
			}
		}
		
		nList = doc.getElementsByTagName("enderDest");
		for (int temp = 0; temp < nList.getLength(); temp++) {
			Node nNode = nList.item(temp);

			if (nNode.getNodeType() == Node.ELEMENT_NODE) {
				Element eElement = (Element) nNode;
				
				//
				if (eElement.getElementsByTagName("cPais").item(0) != null)
					cPaisDest = eElement.getElementsByTagName("cPais").item(0).getTextContent();
				
				//
				if (eElement.getElementsByTagName("xPais").item(0) != null)
					xPaisDest = eElement.getElementsByTagName("xPais").item(0).getTextContent();

				UFDest = eElement.getElementsByTagName("UF").item(0).getTextContent();
			}
		}
		
		if (!(cPaisEmit.equals(cPaisDest) || xPaisEmit.equalsIgnoreCase(xPaisDest)))
			return "3"; // Operação com o Exterior
		
		if (UFEmit.equals(UFDest))
			return "1"; // Operação Interna
		
		return "2"; // Operação Interestadual;
	}
	

	public static Timestamp getTimestamp(String date) {
		SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd");
	    Date parsedDate = null;
		try {
			parsedDate = dateFormat.parse(date.substring(0, 10));
		} catch (ParseException e) {
			throw new AdempiereException("Data inválida no XML: " + date, e);
		}
	    return new java.sql.Timestamp(parsedDate.getTime());
	}

	public static MLBRDocLineICMS createICMS(Properties ctx, MLBRDocLineDetailsNfe details, Element element, Integer C_BPartner_ID, String trxName) {
		NodeList nList = element.getElementsByTagName("ICMS");
		for (int temp = 0; temp < nList.getLength(); temp++) {
			MLBRDocLineICMS icms;
			MLBRDocLineICMS[] icmsEntries = MLBRDocLineICMS.getOfDetails(details);
			
			if (icmsEntries != null && icmsEntries.length > 0)
				icms = icmsEntries[0];
			else
				icms = new MLBRDocLineICMS(ctx, 0, trxName);
			
			icms.setAD_Org_ID(details.getAD_Org_ID());
			icms.setLBR_DocLine_Details_ID(details.get_ID());
			
			Node nNode = nList.item(temp);
			if (nNode.getNodeType() == Node.ELEMENT_NODE) {
				Element eElementICMS = (Element) nNode;
				
				if (eElementICMS.getElementsByTagName("orig").item(0) != null) {
					String productSource = eElementICMS.getElementsByTagName("orig").item(0).getTextContent();
					icms.setLBR_ProductSource(productSource);
				}
				
				String taxStatus = "";
				if (eElementICMS.getElementsByTagName("CST").item(0) != null)
					taxStatus = eElementICMS.getElementsByTagName("CST").item(0).getTextContent();
				
				// If not found, try to identify CSOSN
				if (taxStatus != null && taxStatus.equals("")) {
					if (eElementICMS.getElementsByTagName("CSOSN").item(0) != null)
						taxStatus = eElementICMS.getElementsByTagName("CSOSN").item(0).getTextContent();
				}
				
				// Tax Status Suffix
				String taxStatusSuffix = "";
				NodeList nICMSPart = element.getElementsByTagName("ICMSPart");
				NodeList nICMSST = element.getElementsByTagName("ICMSST");

				if (taxStatus != null) {
					if (taxStatus.equals("10")) {
						if (nICMSPart != null && nICMSPart.getLength() > 0)
							taxStatusSuffix = "_2";
						else
							taxStatusSuffix = "_1";
					} else if (taxStatus.equals("41")) {
						if (nICMSST != null && nICMSST.getLength() > 0)
							taxStatusSuffix = "_2";
						else
							taxStatusSuffix = "_1";
					} else if (taxStatus.equals("90")) {
						if (nICMSPart != null && nICMSPart.getLength() > 0)
							taxStatusSuffix = "_2";
						else
							taxStatusSuffix = "_1";
					}
				}
				
				boolean isSimplesNacional = true;
				
				if (taxStatus.length() == 2)
					isSimplesNacional = false;
				
				if (isSimplesNacional) {
					icms.setLBR_ICMS_TaxStatusSN(taxStatus);
					icms.setLBR_ICMSRegime(MLBRDocLineICMS.LBR_ICMSREGIME_SimpleTaxation);
				} else { 
					taxStatus = taxStatus + taxStatusSuffix;
					icms.setLBR_ICMS_TaxStatusTN(taxStatus);
					icms.setLBR_ICMSRegime(MLBRDocLineICMS.LBR_ICMSREGIME_DefaultTaxation);
				}
				
				icms.setIsTaxIncluded(true);
				
				if (TextUtil.match (taxStatus,
						MLBRDocLineICMS.LBR_ICMS_TAXSTATUSTN_10_TributadaEComCobrancaDoICMSPorSubTributaria,
						MLBRDocLineICMS.LBR_ICMS_TAXSTATUSTN_30_IsentaOuNao_TribEComCobrDoICMSPorSubTribut,
						MLBRDocLineICMS.LBR_ICMS_TAXSTATUSTN_70_ComRedDeBaseDeCalcECobrDoICMSPorSubTrib)) {
					icms.setLBR_ICMSST_IsTaxIncluded(false);
				}
				
				if (TextUtil.match (taxStatus,
						MLBRDocLineICMS.LBR_ICMS_TAXSTATUSTN_00_TributadaIntegralmente,
						MLBRDocLineICMS.LBR_ICMS_TAXSTATUSTN_10_TributadaEComCobrancaDoICMSPorSubTributaria,
						MLBRDocLineICMS.LBR_ICMS_TAXSTATUSTN_20_ComReducaoDeBaseDeCalculo,
						MLBRDocLineICMS.LBR_ICMS_TAXSTATUSTN_51_Diferimento,
						MLBRDocLineICMS.LBR_ICMS_TAXSTATUSTN_70_ComRedDeBaseDeCalcECobrDoICMSPorSubTrib,
						MLBRDocLineICMS.LBR_ICMS_TAXSTATUSTN_90_Outras,
						MLBRDocLineICMS.LBR_ICMS_TAXSTATUSSN_900_Outros)) {

					if (eElementICMS.getElementsByTagName("modBC").item(0) != null)
						icms.setLBR_ICMS_TaxBaseType(eElementICMS.getElementsByTagName("modBC").item(0).getTextContent());
					
					if (eElementICMS.getElementsByTagName("vBC").item(0) != null) {
						String taxBaseAmt = eElementICMS.getElementsByTagName("vBC").item(0).getTextContent();
						if (taxBaseAmt != null)
							icms.setLBR_TaxBaseAmt(new BigDecimal(taxBaseAmt));
					}
					
					if (eElementICMS.getElementsByTagName("pICMS").item(0) != null) {
						String taxRate = eElementICMS.getElementsByTagName("pICMS").item(0).getTextContent();
						if (taxRate != null)
							icms.setLBR_TaxRate(new BigDecimal(taxRate));
					}
					
					if (eElementICMS.getElementsByTagName("vICMS").item(0) != null) {
						String taxAmt = eElementICMS.getElementsByTagName("vICMS").item(0).getTextContent();
						if (taxAmt != null)
							icms.setLBR_TaxAmt(new BigDecimal(taxAmt));
					}
				}
				
				if (TextUtil.match (taxStatus,
						MLBRDocLineICMS.LBR_ICMS_TAXSTATUSTN_40_Isenta,
						MLBRDocLineICMS.LBR_ICMS_TAXSTATUSTN_41_Nao_Tributada,
						MLBRDocLineICMS.LBR_ICMS_TAXSTATUSTN_50_Suspensao)) {

					if (eElementICMS.getElementsByTagName("vICMS").item(0) != null) {
						String taxAmt = eElementICMS.getElementsByTagName("vICMS").item(0).getTextContent();
						if (taxAmt != null)
							icms.setLBR_TaxAmt(new BigDecimal(taxAmt));
					}
					
					MBPartner bp = new MBPartner(ctx, C_BPartner_ID, trxName);
					I_W_C_BPartner bpW = POWrapper.create(bp, I_W_C_BPartner.class);
					
					if (bpW.getLBR_Suframa() != null && !bpW.getLBR_Suframa().isEmpty())
						icms.setLBR_ICMS_TaxReliefType(MLBRDocLineICMS.LBR_ICMS_TAXRELIEFTYPE_SUFRAMA);
					else
						icms.setLBR_ICMS_TaxReliefType(MLBRDocLineICMS.LBR_ICMS_TAXRELIEFTYPE_Other);
				}
				
				//	ICMS-ST
				if (TextUtil.match (taxStatus,
						MLBRDocLineICMS.LBR_ICMS_TAXSTATUSTN_10_TributadaEComCobrancaDoICMSPorSubTributaria,
						MLBRDocLineICMS.LBR_ICMS_TAXSTATUSTN_30_IsentaOuNao_TribEComCobrDoICMSPorSubTribut,
						MLBRDocLineICMS.LBR_ICMS_TAXSTATUSTN_70_ComRedDeBaseDeCalcECobrDoICMSPorSubTrib,
						MLBRDocLineICMS.LBR_ICMS_TAXSTATUSTN_90_Outras,
						MLBRDocLineICMS.LBR_ICMS_TAXSTATUSSN_201_TributadaComPermissaoDeCredito,
						MLBRDocLineICMS.LBR_ICMS_TAXSTATUSSN_202_TributadaSemPermissaoDeCredito,
						MLBRDocLineICMS.LBR_ICMS_TAXSTATUSSN_203_IsencaoDoICMSParaFaixaDeReceitaBruta,
						MLBRDocLineICMS.LBR_ICMS_TAXSTATUSSN_900_Outros)) {
					
					if (eElementICMS.getElementsByTagName("modBCST").item(0) != null)
						icms.setLBR_ICMSST_TaxBaseType(eElementICMS.getElementsByTagName("modBCST").item(0).getTextContent());
					
					if (eElementICMS.getElementsByTagName("pMVAST").item(0) != null) {
						String mvaST = eElementICMS.getElementsByTagName("pMVAST").item(0).getTextContent();
						if (mvaST != null)
							icms.setLBR_ICMSST_TaxAdded(new BigDecimal(mvaST));
					}
					
					if (eElementICMS.getElementsByTagName("pRedBCST").item(0) != null) {
						String taxBaseRedST = eElementICMS.getElementsByTagName("pRedBCST").item(0).getTextContent();
						if (taxBaseRedST != null)
							icms.setLBR_ICMSST_TaxBase(new BigDecimal(taxBaseRedST));
					}
					
					if (eElementICMS.getElementsByTagName("vBCST").item(0) != null) {
						String taxBaseAmtST = eElementICMS.getElementsByTagName("vBCST").item(0).getTextContent();
						if (taxBaseAmtST != null)
							icms.setLBR_ICMSST_TaxBaseAmt(new BigDecimal(taxBaseAmtST));
					}
					
					if (eElementICMS.getElementsByTagName("pICMSST").item(0) != null) {
						String taxRateST = eElementICMS.getElementsByTagName("pICMSST").item(0).getTextContent();
						if (taxRateST != null)
							icms.setLBR_ICMSST_TaxRate(new BigDecimal(taxRateST));
					}
					
					if (eElementICMS.getElementsByTagName("vICMSST").item(0) != null) {
						String taxAmtST = eElementICMS.getElementsByTagName("vICMSST").item(0).getTextContent();
						if (taxAmtST != null)
							icms.setLBR_ICMSST_TaxAmt(new BigDecimal(taxAmtST));
					}
				}

				if (TextUtil.match (taxStatus,
						MLBRDocLineICMS.LBR_ICMS_TAXSTATUSTN_60_ICMSCobradoAnteriormentePorSubstituicaoTributaria,
						MLBRDocLineICMS.LBR_ICMS_TAXSTATUSSN_500_ICMSCobradoAnteriormente)) {
					
					if (eElementICMS.getElementsByTagName("vBCSTRet").item(0) != null) {
						String taxBAmtWhd = eElementICMS.getElementsByTagName("vBCSTRet").item(0).getTextContent();
						if (taxBAmtWhd != null)
							icms.setLBR_ICMSST_TaxBAmtWhd(new BigDecimal(taxBAmtWhd));
					}
					
					if (eElementICMS.getElementsByTagName("vICMSSTRet").item(0) != null) {
						String taxAmtWhd = eElementICMS.getElementsByTagName("vICMSSTRet").item(0).getTextContent();
						if (taxAmtWhd != null)
							icms.setLBR_ICMSST_TaxAmtWhd(new BigDecimal(taxAmtWhd));
					}
				}
				
				if (TextUtil.match (taxStatus,
						MLBRDocLineICMS.LBR_ICMS_TAXSTATUSSN_101_TributadaComPermissaoDeCredito,
						MLBRDocLineICMS.LBR_ICMS_TAXSTATUSSN_201_TributadaComPermissaoDeCredito,
						MLBRDocLineICMS.LBR_ICMS_TAXSTATUSSN_900_Outros)) {
					
					if (eElementICMS.getElementsByTagName("pCredSN").item(0) != null) {
						String taxRateCredit = eElementICMS.getElementsByTagName("pCredSN").item(0).getTextContent();
						if (taxRateCredit != null)
							icms.setLBR_TaxRateCredit(new BigDecimal(taxRateCredit));
					}
					
					if (eElementICMS.getElementsByTagName("vCredICMSSN").item(0) != null) {
						String taxAmtCredit = eElementICMS.getElementsByTagName("vCredICMSSN").item(0).getTextContent();
						if (taxAmtCredit != null)
							icms.setLBR_TaxAmtCredit(new BigDecimal(taxAmtCredit));
					}
				}
				
				
				// DIFAL
				NodeList nICMSUFDest = element.getElementsByTagName("ICMSUFDest");
				if (nICMSUFDest != null && nICMSUFDest.getLength() > 0) {

					// get element
					Node nNodeItem = nICMSUFDest.item(0);
					if (nNodeItem.getNodeType() == Node.ELEMENT_NODE) {
						
						// 
						Element eElementDIFAL = (Element) nNodeItem;
						
						//
						if (eElementDIFAL.getElementsByTagName("pFCPUFDest").item(0) != null) {
							String amt = eElementDIFAL.getElementsByTagName("pFCPUFDest").item(0).getTextContent();
							if (amt != null)
								icms.setLBR_DIFAL_TaxRateFCPUFDest(new BigDecimal(amt));
						}
						
						//
						if (eElementDIFAL.getElementsByTagName("pICMSUFDest").item(0) != null) {
							String amt = eElementDIFAL.getElementsByTagName("pICMSUFDest").item(0).getTextContent();
							if (amt != null)
								icms.setLBR_DIFAL_TaxRateICMSUFDest(new BigDecimal(amt));
						}
						
						//
						if (eElementDIFAL.getElementsByTagName("pICMSInterPart").item(0) != null) {
							String amt = eElementDIFAL.getElementsByTagName("pICMSInterPart").item(0).getTextContent();
							if (amt != null)
								icms.setLBR_DIFAL_RateICMSInterPart(new BigDecimal(amt));
						}
						
						//
						if (eElementDIFAL.getElementsByTagName("vFCPUFDest").item(0) != null) {
							String amt = eElementDIFAL.getElementsByTagName("vFCPUFDest").item(0).getTextContent();
							if (amt != null)
								icms.setLBR_DIFAL_TaxAmtFCPUFDest(new BigDecimal(amt));
						}
						
						//
						if (eElementDIFAL.getElementsByTagName("vICMSUFDest").item(0) != null) {
							String amt = eElementDIFAL.getElementsByTagName("vICMSUFDest").item(0).getTextContent();
							if (amt != null)
								icms.setLBR_DIFAL_TaxAmtICMSUFDest(new BigDecimal(amt));
						}
						
						//
						if (eElementDIFAL.getElementsByTagName("vICMSUFRemet").item(0) != null) {
							String amt = eElementDIFAL.getElementsByTagName("vICMSUFRemet").item(0).getTextContent();
							if (amt != null)
								icms.setLBR_DIFAL_TaxAmtICMSUFRemet(new BigDecimal(amt));
						}
					}
					
				}
											
				icms.saveEx();
				return icms;
			}
		}
		
		return null;
	}
	
	/**
	 * 	Create IPI (child of Doc Line Details)
	 * @param element 
	 */

	public static MLBRDocLineIPI createIPI(Properties ctx, MLBRDocLineDetailsNfe details, Element element, String trxName) {
		NodeList nList = element.getElementsByTagName("IPI");
		for (int temp = 0; temp < nList.getLength(); temp++) {
			MLBRDocLineIPI ipi;
			MLBRDocLineIPI[] ipiEntries = MLBRDocLineIPI.getOfDetails(details);
			
			if (ipiEntries != null && ipiEntries.length > 0)
				ipi = ipiEntries[0];
			else
				ipi = new MLBRDocLineIPI(ctx, 0, trxName);

			ipi.setAD_Org_ID(details.getAD_Org_ID());
			ipi.setLBR_DocLine_Details_ID(details.get_ID());
			ipi.setIsTaxIncluded(false);
			
			Node nNode = nList.item(temp);

			if (nNode.getNodeType() == Node.ELEMENT_NODE) {
				Element eElementIPI = (Element) nNode;
				String taxBaseAmt = null;
				
				if (eElementIPI.getElementsByTagName("CST").item(0) != null)
					ipi.setLBR_IPI_TaxStatus(eElementIPI.getElementsByTagName("CST").item(0).getTextContent());
				
				if (eElementIPI.getElementsByTagName("vBC").item(0) != null) {
					taxBaseAmt = eElementIPI.getElementsByTagName("vBC").item(0).getTextContent();
					if (taxBaseAmt != null)
						ipi.setLBR_TaxBaseAmt(new BigDecimal(taxBaseAmt));
				}

				if (eElementIPI.getElementsByTagName("pIPI").item(0) != null) {
					ipi.setCalculationType("PER");
					
					String taxRate = eElementIPI.getElementsByTagName("pIPI").item(0).getTextContent();
					if (taxRate != null)
						ipi.setLBR_TaxRate(new BigDecimal(taxRate));
				}
				
				if (eElementIPI.getElementsByTagName("qUnid").item(0) != null) {
					ipi.setCalculationType("AMT");
					
					String qUnid = eElementIPI.getElementsByTagName("qUnid").item(0).getTextContent();
					if (qUnid != null)
						ipi.setTotalQty(new BigDecimal(qUnid));
				}
				
				if (eElementIPI.getElementsByTagName("vUnid").item(0) != null) {
					String vUnid = eElementIPI.getElementsByTagName("vUnid").item(0).getTextContent();
					if (vUnid != null)
						ipi.setPriceActual(new BigDecimal(vUnid));
				}
				
				if (eElementIPI.getElementsByTagName("vIPI").item(0) != null) {
					String taxAmt = eElementIPI.getElementsByTagName("vIPI").item(0).getTextContent();
					if (taxAmt != null)
						ipi.setLBR_TaxAmt(new BigDecimal(taxAmt));
					
					
					// force taxbaseamt
					if (taxBaseAmt == null)
						ipi.setLBR_TaxBaseAmt(Env.ZERO);
				}
				
				ipi.saveEx();
				return ipi;
			}
		}
		
		return null;
	}
	
	/**
	 * 	Create II (child of Doc Line Details)
	 */

	public static MLBRDocLineImportTax createII(Properties ctx, MLBRDocLineDetailsNfe details, Element element, String trxName) {
		NodeList nList = element.getElementsByTagName("II");
		for (int temp = 0; temp < nList.getLength(); temp++) {
			MLBRDocLineImportTax ii;
			MLBRDocLineImportTax[] iiEntries = MLBRDocLineImportTax.getOfDetails(details);
			
			if (iiEntries != null && iiEntries.length > 0)
				ii = iiEntries[0];
			else
				ii = new MLBRDocLineImportTax(ctx, 0, trxName);
			
			ii.setAD_Org_ID(details.getAD_Org_ID());
			ii.setLBR_DocLine_Details_ID(details.get_ID());
			ii.setIsTaxIncluded(true);
			
			Node nNode = nList.item(temp);

			if (nNode.getNodeType() == Node.ELEMENT_NODE) {
				Element eElement = (Element) nNode;
				String taxBaseAmt = null;
				
				if (eElement.getElementsByTagName("vBC").item(0) != null) {
					taxBaseAmt = eElement.getElementsByTagName("vBC").item(0).getTextContent();
					if (taxBaseAmt != null)
						ii.setLBR_TaxBaseAmt(new BigDecimal(taxBaseAmt));
				}
				
				if (eElement.getElementsByTagName("vDespAdu").item(0) != null) {
					String customsValue = eElement.getElementsByTagName("vDespAdu").item(0).getTextContent();
					if (customsValue != null)
						ii.setCustomsValue(new BigDecimal(customsValue));
				}
				
				if (eElement.getElementsByTagName("vII").item(0) != null) {
					String taxAmt = eElement.getElementsByTagName("vII").item(0).getTextContent();
					if (taxAmt != null)
						ii.setLBR_TaxAmt(new BigDecimal(taxAmt));
				}
				
				if (eElement.getElementsByTagName("vIOF").item(0) != null) {
					String iofAmt = eElement.getElementsByTagName("vIOF").item(0).getTextContent();
					if (iofAmt != null)
						ii.setLBR_IOFAmt(new BigDecimal(iofAmt));
					
					if (taxBaseAmt == null)
						ii.setLBR_TaxBaseAmt(Env.ZERO);
						
				}
				
				ii.saveEx();
				return ii;
			}
		}
		
		return null;
	}
	
	/**
	 * 	Create PIS (child of Doc Line Details)
	 */

	public static MLBRDocLinePIS createPIS(Properties ctx, MLBRDocLineDetailsNfe details, Element element, String trxName) {
		NodeList nList = element.getElementsByTagName("PIS");
		for (int temp = 0; temp < nList.getLength(); temp++) {
			MLBRDocLinePIS pis;
			MLBRDocLinePIS[] pisEntries = MLBRDocLinePIS.getOfDetails(details);
			
			if (pisEntries != null && pisEntries.length > 0)
				pis = pisEntries[0];
			else
				pis = new MLBRDocLinePIS(ctx, 0, trxName);
			
			pis.setAD_Org_ID(details.getAD_Org_ID());
			pis.setLBR_DocLine_Details_ID(details.get_ID());
			pis.setIsTaxIncluded(true);
			
			Node nNode = nList.item(temp);

			if (nNode.getNodeType() == Node.ELEMENT_NODE) {
				Element eElementPIS = (Element) nNode;

				if (eElementPIS.getElementsByTagName("CST").item(0) != null) {
					String taxStatus = eElementPIS.getElementsByTagName("CST").item(0).getTextContent();
					if (taxStatus != null)
						pis.setLBR_PIS_TaxStatus(taxStatus);
				}
				
				String taxBaseAmt = null;
				if (eElementPIS.getElementsByTagName("vBC").item(0) != null) {
					taxBaseAmt = eElementPIS.getElementsByTagName("vBC").item(0).getTextContent();
					if (taxBaseAmt != null)
						pis.setLBR_TaxBaseAmt(new BigDecimal(taxBaseAmt));
				}
				
				if (eElementPIS.getElementsByTagName("pPIS").item(0) != null) {
					String taxRate = eElementPIS.getElementsByTagName("pPIS").item(0).getTextContent();
					if (taxRate != null)
						pis.setLBR_TaxRate(new BigDecimal(taxRate));
				}
				
				if (eElementPIS.getElementsByTagName("vPIS").item(0) != null) {
					String taxAmt = eElementPIS.getElementsByTagName("vPIS").item(0).getTextContent();
					if (taxAmt != null) {
						pis.setLBR_TaxAmt(new BigDecimal(taxAmt));
						
						// force taxbaseamt
						if (taxBaseAmt == null)
							pis.setLBR_TaxBaseAmt(Env.ZERO);
					}
				}
				
				pis.saveEx();
				return pis;
			}
		}
		
		return null;
	}
	
	/**
	 * 	Create COFINS (child of Doc Line Details)
	 */

	public static MLBRDocLineCOFINS createCOFINS(Properties ctx, MLBRDocLineDetailsNfe details, Element element, String trxName) {
		NodeList nList = element.getElementsByTagName("COFINS");
		for (int temp = 0; temp < nList.getLength(); temp++) {
			MLBRDocLineCOFINS cofins;
			MLBRDocLineCOFINS[] cofinsEntries = MLBRDocLineCOFINS.getOfDetails(details);
			
			if (cofinsEntries != null && cofinsEntries.length > 0)
				cofins = cofinsEntries[0];
			else
				cofins = new MLBRDocLineCOFINS(ctx, 0, trxName);

			cofins.setAD_Org_ID(details.getAD_Org_ID());
			cofins.setLBR_DocLine_Details_ID(details.get_ID());
			cofins.setIsTaxIncluded(true);
			
			Node nNode = nList.item(temp);

			if (nNode.getNodeType() == Node.ELEMENT_NODE) {
				Element eElementCOFINS = (Element) nNode;

				if (eElementCOFINS.getElementsByTagName("CST").item(0) != null) {
					String taxStatus = eElementCOFINS.getElementsByTagName("CST").item(0).getTextContent();
					if (taxStatus != null)
						cofins.setLBR_COF_TaxStatus(taxStatus);
				}
				
				String taxBaseAmt = null;
				if (eElementCOFINS.getElementsByTagName("vBC").item(0) != null) {
					taxBaseAmt = eElementCOFINS.getElementsByTagName("vBC").item(0).getTextContent();
					if (taxBaseAmt != null)
						cofins.setLBR_TaxBaseAmt(new BigDecimal(taxBaseAmt));
				}
				
				if (eElementCOFINS.getElementsByTagName("pCOFINS").item(0) != null) {
					String taxRate = eElementCOFINS.getElementsByTagName("pCOFINS").item(0).getTextContent();
					if (taxRate != null)
						cofins.setLBR_TaxRate(new BigDecimal(taxRate));
				}
				
				if (eElementCOFINS.getElementsByTagName("vCOFINS").item(0) != null) {
					String taxAmt = eElementCOFINS.getElementsByTagName("vCOFINS").item(0).getTextContent();
					if (taxAmt != null)
						cofins.setLBR_TaxAmt(new BigDecimal(taxAmt));
					
					// force taxbaseamt
					if (taxBaseAmt == null)
						cofins.setLBR_TaxBaseAmt(Env.ZERO);
				}
				
				cofins.saveEx();
				return cofins;
			}
		}
		
		return null;
	}
	
	/**
	 * 	Create ISSQN (child of Doc Line Details)
	 */

	public static MLBRDocLineISSQN createISSQN(Properties ctx, MLBRDocLineDetailsNfe details, Element element, String trxName) {
		NodeList nList = element.getElementsByTagName("ISSQN");
		for (int temp = 0; temp < nList.getLength(); temp++) {
			MLBRDocLineISSQN issqn;
			MLBRDocLineISSQN[] issqnEntries = MLBRDocLineISSQN.getOfDetails(details);
			
			if (issqnEntries != null && issqnEntries.length > 0)
				issqn = issqnEntries[0];
			else
				issqn = new MLBRDocLineISSQN(ctx, 0, trxName);

			issqn.setAD_Org_ID(details.getAD_Org_ID());
			issqn.setLBR_DocLine_Details_ID(details.get_ID());
			issqn.setIsTaxIncluded(true);
			
			Node nNode = nList.item(temp);

			if (nNode.getNodeType() == Node.ELEMENT_NODE) {
				Element eElement = (Element) nNode;
				
				if (eElement.getElementsByTagName("vBC").item(0) != null) {
					String taxBaseAmt = eElement.getElementsByTagName("vBC").item(0).getTextContent();
					if (taxBaseAmt != null)
						issqn.setLBR_TaxBaseAmt(new BigDecimal(taxBaseAmt));
				}
				
				if (eElement.getElementsByTagName("vAliq").item(0) != null) {
					String taxRate = eElement.getElementsByTagName("vAliq").item(0).getTextContent();
					if (taxRate != null)
						issqn.setLBR_TaxRate(new BigDecimal(taxRate));
				}
				
				if (eElement.getElementsByTagName("vISSQN").item(0) != null) {
					String taxAmt = eElement.getElementsByTagName("vISSQN").item(0).getTextContent();
					if (taxAmt != null)
						issqn.setLBR_TaxAmt(new BigDecimal(taxAmt));
				}
				
				issqn.saveEx();
				return issqn;
			}
		}

		return null;
	}

	/**
	 * Resolve an LBR reference-table row id by its Value column.
	 * @return the row id, or 0 if value is null/blank/not-found. Warns on not-found.
	 */
	private static int lookupIdByValue(Properties ctx, String tableName, String value, String trxName) {
		if (value == null || value.trim().isEmpty())
			return 0;
		int id = new Query(ctx, tableName, "Value=?", trxName).setParameters(value).firstId();
		if (id <= 0)
			log.warning(tableName + ": no row for Value='" + value + "' — leaving FK at 0");
		return id;
	}

	/**
	 * Parse the &lt;IS&gt; block under the given line element into a MLBRDocLineIS record.
	 * Reuses existing record if MLBRDocLineIS.getOfDetails(details) non-empty.
	 * @return the saved record, or null if &lt;IS&gt; absent from lineElement.
	 */
	public static MLBRDocLineIS createIS(Properties ctx, MLBRDocLineDetailsNfe details, Element element, String trxName) {
		NodeList nList = element.getElementsByTagName("IS");
		for (int temp = 0; temp < nList.getLength(); temp++) {
			MLBRDocLineIS is;
			MLBRDocLineIS[] isEntries = MLBRDocLineIS.getOfDetails(details);

			if (isEntries != null && isEntries.length > 0)
				is = isEntries[0];
			else
				is = new MLBRDocLineIS(ctx, 0, trxName);

			is.setAD_Org_ID(details.getAD_Org_ID());
			is.setLBR_DocLine_Details_ID(details.get_ID());

			Node nNode = nList.item(temp);
			if (nNode.getNodeType() != Node.ELEMENT_NODE)
				continue;
			Element eElement = (Element) nNode;

			if (eElement.getElementsByTagName("CSTIS").item(0) != null)
				is.setLBR_CST_IS_ID(lookupIdByValue(ctx, "LBR_CST_IS",
						eElement.getElementsByTagName("CSTIS").item(0).getTextContent(), trxName));

			if (eElement.getElementsByTagName("cClassTribIS").item(0) != null)
				is.setLBR_ClassTrib_IS_ID(lookupIdByValue(ctx, "LBR_ClassTrib_IS",
						eElement.getElementsByTagName("cClassTribIS").item(0).getTextContent(), trxName));

			if (eElement.getElementsByTagName("vBCIS").item(0) != null)
				is.setLBR_TaxBaseAmt(new BigDecimal(eElement.getElementsByTagName("vBCIS").item(0).getTextContent()));

			if (eElement.getElementsByTagName("pIS").item(0) != null)
				is.setLBR_TaxRate(new BigDecimal(eElement.getElementsByTagName("pIS").item(0).getTextContent()));

			if (eElement.getElementsByTagName("adRemIS").item(0) != null)
				is.setLBR_TaxRateEspec(new BigDecimal(eElement.getElementsByTagName("adRemIS").item(0).getTextContent()));

			if (eElement.getElementsByTagName("qTrib").item(0) != null)
				is.setLBR_QtyTax(new BigDecimal(eElement.getElementsByTagName("qTrib").item(0).getTextContent()));

			if (eElement.getElementsByTagName("vIS").item(0) != null)
				is.setLBR_TaxAmt(new BigDecimal(eElement.getElementsByTagName("vIS").item(0).getTextContent()));

			is.saveEx();
			return is;
		}
		return null;
	}

	/**
	 * Parse the &lt;IBSCBS&gt; block (SEFAZ RT NT 2025.002) into a MLBRDocLineIBSCBS record.
	 * <p>
	 * Always sets CST + cClassTrib when the block is present. If the main-choice
	 * {@code <gIBSCBS>} branch is present, parses the full IBS-UF / IBS-Mun / CBS
	 * payload including optional gDif / gDevTrib / gRed sub-groups. If an alt-choice
	 * branch (gIBSCBSMono / gTransfCred / gAjusteCompet, CSTs 620/800/811) is present
	 * instead, logs INFO and saves a CST-only record — payload not modeled today.
	 *
	 * @return the saved record, or {@code null} if &lt;IBSCBS&gt; absent from lineElement.
	 */
	public static MLBRDocLineIBSCBS createIBSCBS(Properties ctx, MLBRDocLineDetailsNfe details, Element element, String trxName) {
		NodeList nList = element.getElementsByTagName("IBSCBS");
		for (int temp = 0; temp < nList.getLength(); temp++) {
			MLBRDocLineIBSCBS ibsCbs;
			MLBRDocLineIBSCBS[] existing = MLBRDocLineIBSCBS.getOfDetails(details);

			if (existing != null && existing.length > 0)
				ibsCbs = existing[0];
			else
				ibsCbs = new MLBRDocLineIBSCBS(ctx, 0, trxName);

			ibsCbs.setAD_Org_ID(details.getAD_Org_ID());
			ibsCbs.setLBR_DocLine_Details_ID(details.get_ID());

			Node nNode = nList.item(temp);
			if (nNode.getNodeType() != Node.ELEMENT_NODE)
				continue;
			Element ibsCbsEl = (Element) nNode;

			// Always set — present regardless of alt-choice branch
			Element cstEl = first(ibsCbsEl, "CST");
			if (cstEl != null)
				ibsCbs.setLBR_CST_IBSCBS_ID(lookupIdByValue(ctx, "LBR_CST_IBSCBS", cstEl.getTextContent(), trxName));
			Element classEl = first(ibsCbsEl, "cClassTrib");
			if (classEl != null)
				ibsCbs.setLBR_ClassTrib_IBSCBS_ID(lookupIdByValue(ctx, "LBR_ClassTrib_IBSCBS", classEl.getTextContent(), trxName));

			// Choice: gIBSCBS (main, CSTs 010–590) vs gIBSCBSMono/gTransfCred/gAjusteCompet (CSTs 620/800/811)
			Element gIbsCbs = first(ibsCbsEl, "gIBSCBS");
			if (gIbsCbs != null) {
				Element vBCel = first(gIbsCbs, "vBC");
				if (vBCel != null) ibsCbs.setLBR_TaxBaseAmt(new BigDecimal(vBCel.getTextContent()));

				Element gIbsUF = first(gIbsCbs, "gIBSUF");
				if (gIbsUF != null) {
					Element pUF = first(gIbsUF, "pIBSUF");
					if (pUF != null) ibsCbs.setLBR_IBS_UF_TaxRate(new BigDecimal(pUF.getTextContent()));
					Element vUF = first(gIbsUF, "vIBSUF");
					if (vUF != null) ibsCbs.setLBR_IBS_UF_TaxAmt(new BigDecimal(vUF.getTextContent()));
					Element ufDif = first(gIbsUF, "gDif");
					if (ufDif != null) {
						Element pDif = first(ufDif, "pDif");
						if (pDif != null) ibsCbs.setLBR_IBS_UF_TaxDeferralRate(new BigDecimal(pDif.getTextContent()));
						Element vDif = first(ufDif, "vDif");
						if (vDif != null) ibsCbs.setLBR_IBS_UF_TaxDeferralAmt(new BigDecimal(vDif.getTextContent()));
					}
					Element ufDevTrib = first(gIbsUF, "gDevTrib");
					if (ufDevTrib != null) {
						Element vDev = first(ufDevTrib, "vDevTrib");
						if (vDev != null) ibsCbs.setLBR_IBS_UF_TaxDevAmt(new BigDecimal(vDev.getTextContent()));
					}
					Element ufRed = first(gIbsUF, "gRed");
					if (ufRed != null) {
						Element pRed = first(ufRed, "pRedAliq");
						if (pRed != null) ibsCbs.setLBR_IBS_UF_TaxRedRate(new BigDecimal(pRed.getTextContent()));
						Element pEfet = first(ufRed, "pAliqEfet");
						if (pEfet != null) ibsCbs.setLBR_IBS_UF_TaxRedEfetRate(new BigDecimal(pEfet.getTextContent()));
					}
				}

				Element gIbsMun = first(gIbsCbs, "gIBSMun");
				if (gIbsMun != null) {
					Element pMun = first(gIbsMun, "pIBSMun");
					if (pMun != null) ibsCbs.setLBR_IBS_Mun_TaxRate(new BigDecimal(pMun.getTextContent()));
					Element vMun = first(gIbsMun, "vIBSMun");
					if (vMun != null) ibsCbs.setLBR_IBS_Mun_TaxAmt(new BigDecimal(vMun.getTextContent()));
					Element munDif = first(gIbsMun, "gDif");
					if (munDif != null) {
						Element pDif = first(munDif, "pDif");
						if (pDif != null) ibsCbs.setLBR_IBS_Mun_TaxDeferralRate(new BigDecimal(pDif.getTextContent()));
						Element vDif = first(munDif, "vDif");
						if (vDif != null) ibsCbs.setLBR_IBS_Mun_TaxDeferralAmt(new BigDecimal(vDif.getTextContent()));
					}
					Element munDevTrib = first(gIbsMun, "gDevTrib");
					if (munDevTrib != null) {
						Element vDev = first(munDevTrib, "vDevTrib");
						if (vDev != null) ibsCbs.setLBR_IBS_Mun_TaxDevAmt(new BigDecimal(vDev.getTextContent()));
					}
					Element munRed = first(gIbsMun, "gRed");
					if (munRed != null) {
						Element pRed = first(munRed, "pRedAliq");
						if (pRed != null) ibsCbs.setLBR_IBS_Mun_TaxRedRate(new BigDecimal(pRed.getTextContent()));
						Element pEfet = first(munRed, "pAliqEfet");
						if (pEfet != null) ibsCbs.setLBR_IBS_Mun_TaxRedEfetRate(new BigDecimal(pEfet.getTextContent()));
					}
				}

				Element gCBS = first(gIbsCbs, "gCBS");
				if (gCBS != null) {
					Element pCBS = first(gCBS, "pCBS");
					if (pCBS != null) ibsCbs.setLBR_CBS_TaxRate(new BigDecimal(pCBS.getTextContent()));
					Element vCBS = first(gCBS, "vCBS");
					if (vCBS != null) ibsCbs.setLBR_CBS_TaxAmt(new BigDecimal(vCBS.getTextContent()));
					Element cbsDif = first(gCBS, "gDif");
					if (cbsDif != null) {
						Element pDif = first(cbsDif, "pDif");
						if (pDif != null) ibsCbs.setLBR_CBS_TaxDeferralRate(new BigDecimal(pDif.getTextContent()));
						Element vDif = first(cbsDif, "vDif");
						if (vDif != null) ibsCbs.setLBR_CBS_TaxDeferralAmt(new BigDecimal(vDif.getTextContent()));
					}
					Element cbsDevTrib = first(gCBS, "gDevTrib");
					if (cbsDevTrib != null) {
						Element vDev = first(cbsDevTrib, "vDevTrib");
						if (vDev != null) ibsCbs.setLBR_CBS_TaxDevAmt(new BigDecimal(vDev.getTextContent()));
					}
					Element cbsRed = first(gCBS, "gRed");
					if (cbsRed != null) {
						Element pRed = first(cbsRed, "pRedAliq");
						if (pRed != null) ibsCbs.setLBR_CBS_TaxRedRate(new BigDecimal(pRed.getTextContent()));
						Element pEfet = first(cbsRed, "pAliqEfet");
						if (pEfet != null) ibsCbs.setLBR_CBS_TaxRedEfetRate(new BigDecimal(pEfet.getTextContent()));
					}
				}
			} else {
				for (String altBranch : new String[]{"gIBSCBSMono", "gTransfCred", "gAjusteCompet"}) {
					if (first(ibsCbsEl, altBranch) != null) {
						log.info("IBSCBS line uses <" + altBranch + "> — payload not modeled, CST-only record");
						break;
					}
				}
			}

			ibsCbs.saveEx();
			return ibsCbs;
		}
		return null;
	}

	/** First descendant element with the given tag under {@code parent}, or null if absent. */
	private static Element first(Element parent, String tagName) {
		NodeList list = parent.getElementsByTagName(tagName);
		return list.getLength() > 0 ? (Element) list.item(0) : null;
	}

	/**
	 * Dispatch the SEFAZ RT NT 2025.002 tax blocks that were introduced alongside
	 * (and partly replacing) the classic ISSQN block. IS and ISSQN are mutually
	 * exclusive per line by SEFAZ design; IBSCBS is orthogonal and attempted whenever
	 * the block is present.
	 * <p>Public so tests can exercise the wiring without constructing a full
	 * {@code materialize} call.
	 */
	public static void dispatchIsOrIssqnAndIbscbs(Properties ctx, MLBRDocLineDetailsNfe details, Element lineElement, String trxName) {
		NodeList isNodes = lineElement.getElementsByTagName("IS");
		if (isNodes.getLength() > 0) {
			createIS(ctx, details, lineElement, trxName);
		} else {
			createISSQN(ctx, details, lineElement, trxName);
		}
		createIBSCBS(ctx, details, lineElement, trxName);
	}


	public static int getTax(MLBRNotaFiscal nf, Integer M_Product_ID, Integer C_Charge_ID) {
		int C_Tax_ID = 0;
		
		if (M_Product_ID != null) {
			C_Tax_ID = Tax.getProduct(nf.getCtx(), M_Product_ID, nf.getDateDoc(), nf.getDateDoc(), nf.getAD_Org_ID(),
					0, nf.getC_BPartner_Location_ID(), nf.getC_BPartner_Location_ID(), nf.isSOTrx(), null);
		} else if (C_Charge_ID != null) {
			C_Tax_ID = Tax.getCharge(nf.getCtx(), C_Charge_ID, nf.getDateDoc(), nf.getDateDoc(), nf.getAD_Org_ID(),
					0, nf.getC_BPartner_Location_ID(), nf.getC_BPartner_Location_ID(), nf.isSOTrx(), null);
		}

		return C_Tax_ID;
	}
	

	public static MProductPO getMProductPO(Integer C_BPartner_ID, String vendorProductNo, String trxName) {
		if (C_BPartner_ID == null || vendorProductNo == null)
			return null;

		MTable table = MTable.get(Env.getCtx(), MProductPO.Table_Name);
		Query query = new Query(Env.getCtx(), table, "C_BPartner_ID=? AND VendorProductNo=?", trxName);
		query.setParameters(new Object[]{C_BPartner_ID, vendorProductNo});
		return query.first();
	}

	public static MProductPO getMProductPO(Integer C_BPartner_ID, Integer M_Product_ID, String trxName) {
		if (C_BPartner_ID == null || M_Product_ID == null)
			return null;

		MTable table = MTable.get(Env.getCtx(), MProductPO.Table_Name);
		Query query = new Query(Env.getCtx(), table, "C_BPartner_ID=? AND M_Product_ID=?", trxName);
		query.setParameters(new Object[]{C_BPartner_ID, M_Product_ID});
		return query.first();
	}

	/**
	 * Two-strategy product resolution for inbound NF-e lines:
	 * <ol>
	 *   <li>cProd → {@code MProductPO.VendorProductNo} filtered by the resolved BP</li>
	 *   <li>cEAN → {@code M_Product.UPC} (any BP; UPC is universal)</li>
	 * </ol>
	 * Callers requiring fail-loud semantics (e.g. batch importer) null-check
	 * and throw with both identifiers in the message.
	 *
	 * @return the resolved {@link MProduct}, or {@code null} if both strategies miss.
	 */
	/**
	 * Look up a {@link MBPartner} by its CPF (11 digits) or CNPJ (any other
	 * length), scoped to the given tenant. Callers in headless contexts (e.g.
	 * the {@code ImportStagedNFe} batch) pass an explicit {@code adClientId}
	 * and {@code trxName}; UI callers can source them from {@link Env}.
	 *
	 * @param ctx        iDempiere context.
	 * @param documentNo BP CPF (len 11) or CNPJ; {@code null} → returns {@code null}.
	 * @param adClientId tenant filter (never cross-tenant read).
	 * @param trxName    transaction name, may be {@code null} for autocommit lookups.
	 * @return the resolved {@link MBPartner}, or {@code null} if no active row matches.
	 */
	public static MBPartner getPresumedBPartner(Properties ctx, String documentNo,
			int adClientId, String trxName) {
		if (documentNo == null)
			return null;
		String where = documentNo.length() == 11
				? "IsActive=? AND LBR_CPF=? AND AD_Client_ID=?"
				: "IsActive=? AND LBR_CNPJ=? AND AD_Client_ID=?";
		return new Query(ctx, MBPartner.Table_Name, where, trxName)
				.setParameters(true, documentNo, adClientId)
				.first();
	}

	public static MProduct resolveProduct(Properties ctx, int C_BPartner_ID,
			String cProd, String cEAN, String trxName) {
		// 1. cProd via MProductPO for the resolved BP
		if (cProd != null && !cProd.trim().isEmpty() && C_BPartner_ID > 0) {
			MProductPO ppo = getMProductPO(C_BPartner_ID, cProd, trxName);
			if (ppo != null)
				return new MProduct(ctx, ppo.getM_Product_ID(), trxName);
		}
		// 2. Fallback: cEAN via M_Product.UPC. SEFAZ emitters send a "SEM..."
		// sentinel (typically "SEM GTIN") when the product has no barcode; skip
		// any value starting with "SEM" to avoid wrong-matching an M_Product
		// whose UPC field happens to hold that sentinel string.
		if (cEAN != null) {
			String trimmed = cEAN.trim();
			if (!trimmed.isEmpty() && !trimmed.toUpperCase().startsWith("SEM")) {
				// Filter by AD_Client_ID to avoid cross-tenant reads (iDempiere's
				// checkCrossTenant blocks reads from another client's data).
				// AD_Client_ID=0 (System) is included per the standard iDempiere
				// pattern for shared reference data.
				int pid = new Query(ctx, MProduct.Table_Name,
						"UPC=? AND AD_Client_ID IN (0, ?)", trxName)
						.setParameters(trimmed, Env.getAD_Client_ID(ctx))
						.firstId();
				if (pid > 0)
					return new MProduct(ctx, pid, trxName);
			}
		}
		return null;
	}

	public static Object[] getTaxes(Properties ctx, MLBRNotaFiscalLine ol, String trxName) {

		//
		MLBRNotaFiscal o = new MLBRNotaFiscal(ctx, ol.getLBR_NotaFiscal_ID(), trxName);
		MProduct p = new MProduct(ctx, ol.getM_Product_ID(), trxName);
		MOrgInfo oi = MOrgInfo.get(ctx, o.getAD_Org_ID(), trxName);
		MBPartner bp = new MBPartner(ctx, o.getC_BPartner_ID(), trxName);
		MBPartnerLocation bpLoc = new MBPartnerLocation(ctx, o.getC_BPartner_Location_ID(), trxName);

		//
		return MLBRTax.getTaxes(ctx, o.getC_DocType_ID(), o.isSOTrx(), ol.getLBR_NotaFiscal().getLBR_TransactionType(), p,
				oi, bp, bpLoc, o.getDateAcct(), trxName);
	} // getTaxes	
	
	/**
	 * Create a LBR_Tax and LBR_TaxLine by XML imported taxes 
	 * 
	 * Do a reverse enginnering to get tax in Details Tax Lines and put 
	 * in LBR_Tax and LBR_TaxLine
	 * 
	 * 
	 * @param ctx
	 * @param nfline
	 * @param details
	 * @param trxName
	 * @throws Exception
	 * 
	 * @author pablo, 26/09/2015, pablo@roundit.com.br
	 */

	public static void generateLBRTaxFromNFeTaxes(Properties ctx, MLBRNotaFiscalLine nfline, MLBRDocLineDetailsNfe details,
			String trxName) throws Exception {

		// get lbr_tax_id
		int LBR_Tax_ID = details.getLBR_Tax_ID();

		// load/create and overide infos
		MLBRTax m_tax = new MLBRTax(ctx, LBR_Tax_ID, trxName);
		m_tax.setAD_Org_ID(details.getAD_Org_ID());
		m_tax.saveEx(trxName);

		// delete lines to recreate
		m_tax.deleteLines();

		// create taxlines
		createLBRTaxLineICMS(ctx, LBR_Tax_ID, nfline.getC_Tax_ID(), details, trxName);
		createLBRTaxLinePIS(ctx, LBR_Tax_ID, nfline.getC_Tax_ID(), details, trxName);
		createLBRTaxLineCOFINS(ctx, LBR_Tax_ID, nfline.getC_Tax_ID(), details, trxName);
		createLBRTaxLineIPI(ctx, LBR_Tax_ID, nfline.getC_Tax_ID(), details, trxName);
		
		// save with new description
		m_tax.setDescription();
		m_tax.saveEx(trxName);
	}

	/**
	 * Create ICMS and/or ST taxLine
	 * 
	 * @param ctx
	 * @param LBR_Tax_ID
	 * @param C_Tax_ID
	 * @param taxFrom
	 * @param trxName
	 * @throws Exception
	 */

	public static void createLBRTaxLineICMS(Properties ctx, int LBR_Tax_ID, int C_Tax_ID, MLBRDocLineDetailsNfe details,
			String trxName) throws Exception {

		// get c_tax
		MTax m_taxICMS = getC_Tax(ctx, C_Tax_ID, "ICMS", trxName);

		// check if has c_tax
		if (m_taxICMS == null || m_taxICMS.get_ID() == 0) {
			log.severe("Alíquota de Imposto não cadastrada para o ICMS!");
			return;
		}
		
		// get icms from
		MLBRDocLineICMS[] taxesFrom = MLBRDocLineICMS.getOfDetails(details);
		if (taxesFrom == null || taxesFrom.length <= 0) 
			throw new Exception("Nenhum registro de ICMS encontrado!");

		// get first
		MLBRDocLineICMS taxFrom = taxesFrom[0];
		
		// taxstatus
		String taxStatus = taxFrom.getLBR_ICMSRegime().equals(MLBRDocLineICMS.LBR_ICMSREGIME_DefaultTaxation)
				? taxFrom.getLBR_ICMS_TaxStatusTN() : taxFrom.getLBR_ICMS_TaxStatusSN();

		// create ICMS
		MLBRTaxLine icms = new MLBRTaxLine(ctx, 0, trxName);
		icms.setAD_Org_ID(details.getAD_Org_ID());
		icms.setLBR_Tax_ID(LBR_Tax_ID);
		icms.setLBR_TaxName_ID(m_taxICMS.get_ValueAsInt("LBR_TaxName_ID"));
		icms.setLBR_TaxRate(checkAmt(taxFrom.getLBR_TaxRate()));
		icms.setLBR_TaxBase(checkAmt(taxFrom.getLBR_TaxBase()));
		icms.setLBR_TaxStatus_ID(getLBR_TaxStatus_ID(ctx, taxStatus, icms.getLBR_TaxName_ID(), trxName));
		icms.setLBR_TaxAmt(checkAmt(taxFrom.getLBR_TaxAmt()));
		icms.setLBR_TaxBaseAmt(checkAmt(taxFrom.getLBR_TaxBaseAmt()));
		icms.setIsTaxIncluded(taxFrom.isTaxIncluded());
		icms.saveEx(trxName);
		
			
		//	create ICMS-ST (is ST and has taxRate)
		if (TextUtil.match (taxStatus,
				MLBRDocLineICMS.LBR_ICMS_TAXSTATUSTN_10_TributadaEComCobrancaDoICMSPorSubTributaria,
				MLBRDocLineICMS.LBR_ICMS_TAXSTATUSTN_30_IsentaOuNao_TribEComCobrDoICMSPorSubTribut,
				MLBRDocLineICMS.LBR_ICMS_TAXSTATUSTN_70_ComRedDeBaseDeCalcECobrDoICMSPorSubTrib,
				MLBRDocLineICMS.LBR_ICMS_TAXSTATUSTN_90_Outras,
				MLBRDocLineICMS.LBR_ICMS_TAXSTATUSSN_201_TributadaComPermissaoDeCredito,
				MLBRDocLineICMS.LBR_ICMS_TAXSTATUSSN_202_TributadaSemPermissaoDeCredito,
				MLBRDocLineICMS.LBR_ICMS_TAXSTATUSSN_203_IsencaoDoICMSParaFaixaDeReceitaBruta,
				MLBRDocLineICMS.LBR_ICMS_TAXSTATUSSN_900_Outros)
				&& checkAmt(taxFrom.getLBR_ICMSST_TaxRate()).signum() == 1) {
			
			// get c_tax
			MTax m_taxICMSST = getC_Tax(ctx, C_Tax_ID, "ICMSST", trxName);

			// check if has c_tax
			if (m_taxICMSST == null || m_taxICMSST.get_ID() == 0) {
				log.severe("Alíquota de Imposto não cadastrada para o ICMS-ST!");
				return;
			}
			
			// create lbr_taxline
			MLBRTaxLine icmsST = new MLBRTaxLine(ctx, 0, trxName);
			icmsST.setAD_Org_ID(details.getAD_Org_ID());
			icmsST.setLBR_Tax_ID(LBR_Tax_ID);
			icmsST.setLBR_TaxName_ID(m_taxICMSST.get_ValueAsInt("LBR_TaxName_ID"));
			icmsST.setLBR_TaxStatus_ID(getLBR_TaxStatus_ID(ctx, taxStatus, icmsST.getLBR_TaxName_ID(), trxName));
			icmsST.setLBR_TaxRate(checkAmt(taxFrom.getLBR_ICMSST_TaxRate()));
			icmsST.setLBR_TaxBase(checkAmt(taxFrom.getLBR_ICMSST_TaxBase()));
			icmsST.setLBR_TaxAmt(checkAmt(taxFrom.getLBR_ICMSST_TaxAmt()));
			icmsST.setLBR_TaxBaseAmt(checkAmt(taxFrom.getLBR_ICMSST_TaxBaseAmt()));
			icmsST.setIsTaxIncluded(taxFrom.isLBR_ICMSST_IsTaxIncluded());
			icmsST.saveEx(trxName);
		}
	}
	
	/**
	 * Create PIS lbr_taxline
	 * 
	 * @param ctx
	 * @param LBR_Tax_ID
	 * @param C_Tax_ID
	 * @param taxFrom
	 * @param trxName
	 * @throws Exception
	 */

	public static void createLBRTaxLinePIS(Properties ctx, int LBR_Tax_ID, int C_Tax_ID, MLBRDocLineDetailsNfe details,
			String trxName) throws Exception {

		// get c_tax
		MTax m_tax = getC_Tax(ctx, C_Tax_ID, "PIS", trxName);

		// check if has c_tax
		if (m_tax == null || m_tax.get_ID() == 0) {
			log.warning("Alíquota de Imposto não cadastrada para o PIS!");
			return;
		}

		// get taxes from
		MLBRDocLinePIS[] taxesFrom = MLBRDocLinePIS.getOfDetails(details);
		if (taxesFrom == null || taxesFrom.length <= 0) 
			return;

		// get first
		MLBRDocLinePIS taxFrom = taxesFrom[0];

		// create PIS
		MLBRTaxLine tax = new MLBRTaxLine(ctx, 0, trxName);
		tax.setAD_Org_ID(details.getAD_Org_ID());
		tax.setLBR_TaxBase(Env.ZERO);
		tax.setLBR_Tax_ID(LBR_Tax_ID);
		tax.setLBR_TaxName_ID(m_tax.get_ValueAsInt("LBR_TaxName_ID"));
		tax.setLBR_TaxRate(checkAmt(taxFrom.getLBR_TaxRate()));
		tax.setLBR_TaxAmt(checkAmt(taxFrom.getLBR_TaxAmt()));
		tax.setLBR_TaxBaseAmt(checkAmt(taxFrom.getLBR_TaxBaseAmt()));
		tax.setLBR_TaxStatus_ID(getLBR_TaxStatus_ID(ctx, taxFrom.getLBR_PIS_TaxStatus(), tax.getLBR_TaxName_ID(), trxName));
		tax.setIsTaxIncluded(taxFrom.isTaxIncluded());
		tax.saveEx(trxName);
	}	
	
	/**
	 * Create COFINS lbr_taxline
	 * 
	 * @param ctx
	 * @param LBR_Tax_ID
	 * @param C_Tax_ID
	 * @param taxFrom
	 * @param trxName
	 * @throws Exception
	 */

	public static void createLBRTaxLineCOFINS(Properties ctx, int LBR_Tax_ID, int C_Tax_ID, MLBRDocLineDetailsNfe details,
			String trxName) throws Exception {

		// get c_tax
		MTax m_tax = getC_Tax(ctx, C_Tax_ID, "COFINS", trxName);

		// check if has c_tax
		if (m_tax == null || m_tax.get_ID() == 0) {
			log.warning("Alíquota de Imposto não cadastrada para o COFINS!");
			return;
		}

		// get taxes from
		MLBRDocLineCOFINS[] taxesFrom = MLBRDocLineCOFINS.getOfDetails(details);
		if (taxesFrom == null || taxesFrom.length <= 0) 
			return;

		// get first
		MLBRDocLineCOFINS taxFrom = taxesFrom[0];

		// create COFINS
		MLBRTaxLine tax = new MLBRTaxLine(ctx, 0, trxName);
		tax.setAD_Org_ID(details.getAD_Org_ID());
		tax.setLBR_TaxBase(Env.ZERO);
		tax.setLBR_Tax_ID(LBR_Tax_ID);
		tax.setLBR_TaxName_ID(m_tax.get_ValueAsInt("LBR_TaxName_ID"));
		tax.setLBR_TaxRate(checkAmt(taxFrom.getLBR_TaxRate()));
		tax.setLBR_TaxAmt(checkAmt(taxFrom.getLBR_TaxAmt()));
		tax.setLBR_TaxBaseAmt(checkAmt(taxFrom.getLBR_TaxBaseAmt()));
		tax.setLBR_TaxStatus_ID(getLBR_TaxStatus_ID(ctx, taxFrom.getLBR_COF_TaxStatus(), tax.getLBR_TaxName_ID(), trxName));
		tax.setIsTaxIncluded(taxFrom.isTaxIncluded());
		tax.saveEx(trxName);
	}	
	
	
	/**
	 * Create IPI lbr_taxline
	 * 
	 * @param ctx
	 * @param LBR_Tax_ID
	 * @param C_Tax_ID
	 * @param taxFrom
	 * @param trxName
	 * @throws Exception
	 */

	public static void createLBRTaxLineIPI(Properties ctx, int LBR_Tax_ID, int C_Tax_ID, MLBRDocLineDetailsNfe details,
			String trxName) throws Exception {

		// get c_tax
		MTax m_tax = getC_Tax(ctx, C_Tax_ID, "IPI", trxName);

		// check if has c_tax
		if (m_tax == null || m_tax.get_ID() == 0) {
			log.warning("Alíquota de Imposto não cadastrada para o IPI!");
			return;
		}

		// get taxes from
		MLBRDocLineIPI[] taxesFrom = MLBRDocLineIPI.getOfDetails(details);
		if (taxesFrom == null || taxesFrom.length <= 0) 
			return;

		// get first
		MLBRDocLineIPI taxFrom = taxesFrom[0];

		// create IPI
		MLBRTaxLine tax = new MLBRTaxLine(ctx, 0, trxName);
		tax.setAD_Org_ID(details.getAD_Org_ID());
		tax.setLBR_Tax_ID(LBR_Tax_ID);
		tax.setLBR_TaxName_ID(m_tax.get_ValueAsInt("LBR_TaxName_ID"));
		tax.setLBR_TaxRate(checkAmt(taxFrom.getLBR_TaxRate()));
		tax.setLBR_TaxBase(Env.ZERO);
		tax.setLBR_TaxAmt(checkAmt(taxFrom.getLBR_TaxAmt()));
		tax.setLBR_TaxBaseAmt(checkAmt(taxFrom.getLBR_TaxBaseAmt()));
		tax.setLBR_TaxStatus_ID(getLBR_TaxStatus_ID(ctx, taxFrom.getLBR_IPI_TaxStatus(), tax.getLBR_TaxName_ID(), trxName));
		tax.setIsTaxIncluded(taxFrom.isTaxIncluded());
		tax.saveEx(trxName);
	}	
	

	/**
	 * Return always a valid amt or zero
	 * 
	 * @param amt
	 * @return
	 */
	public static BigDecimal checkAmt(BigDecimal amt) {
		return checkAmt(amt, Env.ZERO);
	}
	
	/**
	 * Return always a valid amt or zero
	 * 
	 * @param amt
	 * @param defaultAmt
	 * @return
	 */
	public static BigDecimal checkAmt(BigDecimal amt, BigDecimal defaultAmt) {
		
		if (defaultAmt == null)
			defaultAmt = Env.ZERO;
		
		if (amt == null)
			return defaultAmt;
		
		return amt;
	}
	

	/**
	 * Get C_Tax by LBR_TaxGroup
	 * 
	 * @param ctx
	 * @param C_Tax_ID
	 * @param LBR_TaxGroup_ID
	 * @param trxName
	 * @return
	 */
	private static MTax getC_Tax(Properties ctx, int C_Tax_ID, String taxName, String trxName) {

		// get lbr_taxgroup_id
		int LBR_TaxGroup_ID = getLBR_TaxGroup_ID(ctx, taxName, trxName);

		// no group tax found
		if (LBR_TaxGroup_ID <= 0)
			return null;

		// where
		String where = " LBR_TaxGroup_ID=? AND Parent_Tax_ID=? AND IsActive = 'Y'";

		// query
		Query q = new Query(Env.getCtx(), MTax.Table_Name, where, null);
		q.setParameters(new Object[] { LBR_TaxGroup_ID, C_Tax_ID });
		return q.first();
	}

	/**
	 * Get LBR_TaxGroup_ID by Name
	 * 
	 * @param ctx
	 * @param name
	 * @param trxName
	 * @return
	 */
	public static int getLBR_TaxGroup_ID(Properties ctx, String name, String trxName) {

		// where
		String where = " Name=? AND IsActive = 'Y'";

		// query
		Query q = new Query(Env.getCtx(), X_LBR_TaxGroup.Table_Name, where, null);
		q.setParameters(new Object[] { name });
		return q.firstId();
	}


	/**
	 * Get LBR_TaxStatus_ID by CST and LBR_TaxName_ID
	 * 
	 * @param ctx
	 * @param name
	 * @param LBR_TaxName_ID
	 * @param trxName
	 * @return
	 */
	public static int getLBR_TaxStatus_ID(Properties ctx, String name, int LBR_TaxName_ID, String trxName) {

		// where
		String where = " Name=? AND LBR_TaxName_ID=? AND IsActive = 'Y' ";

		// query
		Query q = new Query(Env.getCtx(), X_LBR_TaxStatus.Table_Name, where, null);
		q.setParameters(new Object[] { name, LBR_TaxName_ID });
		return q.firstId();
	}

	public static class XMLProductInfo{
		Element eElement;
		
		String xmlLineNo;
		String xmlValue;
		String xmlcEAN;
		String xmlName;
		String xmlUOM;
		String xmlQty;
		String xmlUnitPrice;
		String xmlLineAmt;
		String xmlCFOP;
		
		// Fuel and Lubricants
		String xmlcProdANP;
		String xmlpMixGN;
		String xmlCODIF;
		String xmlqTemp;
		String xmlUFCons;
		
		BigDecimal pMixGN;
		BigDecimal qTemp;
		
		Integer M_Product_ID;
		Integer C_Charge_ID;
		Integer C_UOM_ID;
		BigDecimal qty;
		BigDecimal unitPrice;
		
		String xmlFreightAmt;
		BigDecimal freightAmt;
		String xmlSurCharges;
		BigDecimal surCharges;
		String xmlInsuredAmount;
		BigDecimal InsuredAmount;
		String xmlDiscountAmt;
		BigDecimal DiscountAmt;
		
		MProductPO pPO;

		public Element geteElement() {
			return eElement;
		}


		public void seteElement(Element eElement) {
			this.eElement = eElement;
		}


		public String getXmlLineNo() {
			return xmlLineNo;
		}


		public void setXmlLineNo(String xmlLineNo) {
			this.xmlLineNo = xmlLineNo;
		}


		public String getXmlValue() {
			return xmlValue;
		}


		public void setXmlValue(String xmlValue) {
			this.xmlValue = xmlValue;
		}


		public String getXmlcEAN() {
			return xmlcEAN;
		}


		public void setXmlcEAN(String xmlcEAN) {
			this.xmlcEAN = xmlcEAN;
		}


		public String getXmlName() {
			return xmlName;
		}


		public void setXmlName(String xmlName) {
			this.xmlName = xmlName;
		}


		public String getXmlUOM() {
			return xmlUOM;
		}


		public void setXmlUOM(String xmlUOM) {
			this.xmlUOM = xmlUOM;
		}


		public String getXmlQty() {
			return xmlQty;
		}


		public void setXmlQty(String xmlQty) {
			this.xmlQty = xmlQty;
		}


		public String getXmlUnitPrice() {
			return xmlUnitPrice;
		}


		public void setXmlUnitPrice(String xmlUnitPrice) {
			this.xmlUnitPrice = xmlUnitPrice;
		}


		public String getXmlLineAmt() {
			return xmlLineAmt;
		}


		public void setXmlLineAmt(String xmlLineAmt) {
			this.xmlLineAmt = xmlLineAmt;
		}


		public String getXmlCFOP() {
			return xmlCFOP;
		}


		public void setXmlCFOP(String xmlCFOP) {
			this.xmlCFOP = xmlCFOP;
		}


		public String getXmlcProdANP() {
			return xmlcProdANP;
		}


		public void setXmlcProdANP(String xmlcProdANP) {
			this.xmlcProdANP = xmlcProdANP;
		}


		public String getXmlpMixGN() {
			return xmlpMixGN;
		}


		public void setXmlpMixGN(String xmlpMixGN) {
			this.xmlpMixGN = xmlpMixGN;
		}


		public String getXmlCODIF() {
			return xmlCODIF;
		}


		public void setXmlCODIF(String xmlCODIF) {
			this.xmlCODIF = xmlCODIF;
		}


		public String getXmlqTemp() {
			return xmlqTemp;
		}


		public void setXmlqTemp(String xmlqTemp) {
			this.xmlqTemp = xmlqTemp;
		}


		public String getXmlUFCons() {
			return xmlUFCons;
		}


		public void setXmlUFCons(String xmlUFCons) {
			this.xmlUFCons = xmlUFCons;
		}


		public BigDecimal getpMixGN() {
			return pMixGN;
		}


		public void setpMixGN(BigDecimal pMixGN) {
			this.pMixGN = pMixGN;
		}


		public BigDecimal getqTemp() {
			return qTemp;
		}


		public void setqTemp(BigDecimal qTemp) {
			this.qTemp = qTemp;
		}


		public Integer getM_Product_ID() {
			return M_Product_ID;
		}


		public void setM_Product_ID(Integer m_Product_ID) {
			M_Product_ID = m_Product_ID;
		}


		public Integer getC_Charge_ID() {
			return C_Charge_ID;
		}


		public void setC_Charge_ID(Integer c_Charge_ID) {
			C_Charge_ID = c_Charge_ID;
		}


		public Integer getC_UOM_ID() {
			return C_UOM_ID;
		}


		public void setC_UOM_ID(Integer c_UOM_ID) {
			C_UOM_ID = c_UOM_ID;
		}


		public BigDecimal getQty() {
			return qty;
		}


		public void setQty(BigDecimal qty) {
			this.qty = qty;
		}


		public BigDecimal getUnitPrice() {
			return unitPrice;
		}


		public void setUnitPrice(BigDecimal unitPrice) {
			this.unitPrice = unitPrice;
		}


		public String getXmlFreightAmt() {
			return xmlFreightAmt;
		}


		public void setXmlFreightAmt(String xmlFreightAmt) {
			this.xmlFreightAmt = xmlFreightAmt;
		}


		public BigDecimal getFreightAmt() {
			return freightAmt;
		}


		public void setFreightAmt(BigDecimal freightAmt) {
			this.freightAmt = freightAmt;
		}


		public String getXmlSurCharges() {
			return xmlSurCharges;
		}


		public void setXmlSurCharges(String xmlSurCharges) {
			this.xmlSurCharges = xmlSurCharges;
		}


		public BigDecimal getSurCharges() {
			return surCharges;
		}


		public void setSurCharges(BigDecimal surCharges) {
			this.surCharges = surCharges;
		}


		public String getXmlInsuredAmount() {
			return xmlInsuredAmount;
		}


		public void setXmlInsuredAmount(String xmlInsuredAmount) {
			this.xmlInsuredAmount = xmlInsuredAmount;
		}


		public BigDecimal getInsuredAmount() {
			return InsuredAmount;
		}


		public void setInsuredAmount(BigDecimal insuredAmount) {
			InsuredAmount = insuredAmount;
		}


		public String getXmlDiscountAmt() {
			return xmlDiscountAmt;
		}


		public void setXmlDiscountAmt(String xmlDiscountAmt) {
			this.xmlDiscountAmt = xmlDiscountAmt;
		}


		public BigDecimal getDiscountAmt() {
			return DiscountAmt;
		}


		public void setDiscountAmt(BigDecimal discountAmt) {
			DiscountAmt = discountAmt;
		}


		public MProductPO getpPO() {
			return pPO;
		}


		public void setpPO(MProductPO pPO) {
			this.pPO = pPO;
		}
	}
	
	
}
