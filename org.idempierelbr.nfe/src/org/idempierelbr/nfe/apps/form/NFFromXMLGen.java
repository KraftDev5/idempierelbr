package org.idempierelbr.nfe.apps.form;

import java.io.File;
import java.io.InputStream;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.logging.Level;

import org.idempierelbr.nfe.util.SefazSoapUtils;

import org.adempiere.webui.util.ReaderInputStream;
import org.compiere.model.MBPartner;
import org.compiere.model.MOrg;
import org.compiere.model.MProduct;
import org.compiere.model.MProductPO;
import org.compiere.model.MTable;
import org.compiere.model.Query;
import org.compiere.util.CLogger;
import org.compiere.util.Env;
import org.compiere.util.Trx;
import org.idempierelbr.base.util.TextUtil;
import org.idempierelbr.nfe.util.NFeXMLImporter;
import org.idempierelbr.nfe.util.NFeXMLImporter.XMLProductInfo;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.zkoss.io.Files;
import org.zkoss.util.media.Media;

public class NFFromXMLGen
{
	/**	Logger			*/
	public static CLogger log = CLogger.getCLogger(NFFromXMLGen.class);
	
	// XML File
	File xmlFile;
	
	// DOM Document
	Document doc;
	
	// Document Fields
	Integer C_DocType_ID;
	String LBR_TransactionType;
	String description;
	Timestamp LBR_OwnDateDelivered;
	String docAction;
	
	// XML Fields
	String xmlDocumentNo;
	String xmlIssueDate;
	String xmlTotalLinesAmt;
	String xmlGrandTotal;
	String xmlInfo;
	String xmlStatus;
	String xmlStatusCode;
	String xmlNFeID;
	
	String xmlOrgName;
	String xmlOrgCPF;
	String xmlOrgCNPJ;
	String xmlOrgLocation;
	
	String xmlBPartnerName;
	String xmlBPartnerCPF;
	String xmlBPartnerCNPJ;
	String xmlBPartnerLocation;
	
	// Internal Fields
	Integer C_BPartner_ID;
	Integer C_BPartner_Location_ID;
	Integer AD_Org_ID;
	
	Map<String, XMLProductInfo> xmlProductMap = new TreeMap<String, XMLProductInfo>();

	public String cmd_save() {
		String errorMsg = validateMandatoryFields();
		if (errorMsg != null && errorMsg.length() > 0)
			return errorMsg;
		
		errorMsg = createNotaFiscal();
		if (errorMsg != null && errorMsg.length() > 0)
			return errorMsg;
		
		doc = null;
		return null;
	}

	protected void processUploadMedia(Media media) throws Exception {
		if (media == null)
			return;

		xmlFile = File.createTempFile("GenNFFromXML_", ".xml");
		Files.copy(xmlFile, media.getStreamData());

		InputStream istream;
		if (media.isBinary()) {
			istream = media.getStreamData();
		} else {
			istream = new ReaderInputStream(media.getReaderData());
		}
		
		// XXE-hardened parser — uploaded NF-e XML is untrusted input.
		doc = SefazSoapUtils.newHardenedDocumentBuilder().parse(istream);

		if (log.isLoggable(Level.CONFIG)) log.config(media.getName());

		refreshXMLInfo();
	}
	
	protected String refreshXMLInfo() {
		xmlDocumentNo = null;
		xmlIssueDate = null;
		xmlTotalLinesAmt = null;
		xmlGrandTotal = null;
		xmlInfo = null;
		xmlStatus = null;
		xmlStatusCode = null;
		xmlNFeID = null;
		
		xmlOrgName = null;
		xmlOrgCPF = null;
		xmlOrgCNPJ = null;
		xmlOrgLocation = null;
		
		xmlBPartnerName = null;
		xmlBPartnerCPF = null;
		xmlBPartnerCNPJ = null;
		xmlBPartnerLocation = null;
		
		C_BPartner_ID = null;
		C_BPartner_Location_ID = null;
		AD_Org_ID = null;
		
		xmlProductMap = new HashMap<String, XMLProductInfo>();
		
		if (doc == null)
			return null;
		
		// NF-e General Info
		NodeList nList = doc.getElementsByTagName("ide");
		for (int temp = 0; temp < nList.getLength(); temp++) {
			Node nNode = nList.item(temp);

			if (nNode.getNodeType() == Node.ELEMENT_NODE) {
				Element eElement = (Element) nNode;
				
				// Document No.
				xmlDocumentNo = eElement.getElementsByTagName("nNF").item(0).getTextContent();
				
				// Issue Date
				if (eElement.getElementsByTagName("dhEmi").item(0) != null)
					xmlIssueDate = eElement.getElementsByTagName("dhEmi").item(0).getTextContent();
				else // XML 2.0
					xmlIssueDate = eElement.getElementsByTagName("dEmi").item(0).getTextContent();
			}
		}
		
		nList = doc.getElementsByTagName("ICMSTot");
		for (int temp = 0; temp < nList.getLength(); temp++) {
			Node nNode = nList.item(temp);

			if (nNode.getNodeType() == Node.ELEMENT_NODE) {
				Element eElement = (Element) nNode;
				
				// Total Lines Amount
				xmlTotalLinesAmt = eElement.getElementsByTagName("vProd").item(0).getTextContent();
				
				// Grand Total
				xmlGrandTotal = eElement.getElementsByTagName("vNF").item(0).getTextContent();
			}
		}
		
		nList = doc.getElementsByTagName("infAdic");
		for (int temp = 0; temp < nList.getLength(); temp++) {
			Node nNode = nList.item(temp);

			if (nNode.getNodeType() == Node.ELEMENT_NODE) {
				Element eElement = (Element) nNode;
				
				StringBuilder info = new StringBuilder();
				
				// Tax Payer Info
				if (eElement.getElementsByTagName("infCpl").item(0) != null)
					info.append(eElement.getElementsByTagName("infCpl").item(0).getTextContent());
				
				// Fiscal Info
				if (eElement.getElementsByTagName("infAdFisco").item(0) != null) {
					info.append(" | ");
					info.append(eElement.getElementsByTagName("infAdFisco").item(0).getTextContent());
				}
				
				xmlInfo = info.toString();
			}
		}
		
		nList = doc.getElementsByTagName("infProt");
		for (int temp = 0; temp < nList.getLength(); temp++) {
			Node nNode = nList.item(temp);

			if (nNode.getNodeType() == Node.ELEMENT_NODE) {
				Element eElement = (Element) nNode;
				
				// Status
				if (eElement.getElementsByTagName("xMotivo").item(0) != null)
					xmlStatus = eElement.getElementsByTagName("xMotivo").item(0).getTextContent();
				
				if (eElement.getElementsByTagName("cStat").item(0) != null)
					xmlStatusCode = eElement.getElementsByTagName("cStat").item(0).getTextContent();
				
				// ID
				if (eElement.getElementsByTagName("chNFe").item(0) != null)
					xmlNFeID = eElement.getElementsByTagName("chNFe").item(0).getTextContent();
			}
		}
		
		// Org
		nList = doc.getElementsByTagName("dest");
		for (int temp = 0; temp < nList.getLength(); temp++) {
			Node nNode = nList.item(temp);

			if (nNode.getNodeType() == Node.ELEMENT_NODE) {
				Element eElement = (Element) nNode;
				
				// Name
				xmlOrgName = TextUtil.unescapeHtml3( eElement.getElementsByTagName("xNome").item(0).getTextContent() ); 
				
				// CPF
				NodeList cpf = eElement.getElementsByTagName("CPF");
				
				if (cpf != null && cpf.getLength() > 0)
					xmlOrgCPF = cpf.item(0).getTextContent();
				
				// CNPJ
				NodeList cnpj = eElement.getElementsByTagName("CNPJ");
				
				if (cnpj != null && cnpj.getLength() > 0)
					xmlOrgCNPJ = cnpj.item(0).getTextContent();
				
				// Check any Org with CPF/CNPJ (in a linked BP)
				MOrg org = getPresumedOrg(xmlOrgCPF != null ? xmlOrgCPF : xmlOrgCNPJ);
				
				if (org != null)
					AD_Org_ID = org.get_ID();
				
				// Location
				StringBuilder location = new StringBuilder();
				NodeList xLgr = eElement.getElementsByTagName("xLgr");
				
				if (xLgr != null && xLgr.getLength() > 0)
					location.append(TextUtil.unescapeHtml3(xLgr.item(0).getTextContent()));
				
				NodeList nro = eElement.getElementsByTagName("nro");
				
				if (nro != null && nro.getLength() > 0)
					location.append(", ").append(nro.item(0).getTextContent());
				
				NodeList xMun = eElement.getElementsByTagName("xMun");
				
				if (xMun != null && xMun.getLength() > 0)
					location.append(", ").append(TextUtil.unescapeHtml3(xMun.item(0).getTextContent()));
				
				NodeList UF = eElement.getElementsByTagName("UF");
				
				if (UF != null && UF.getLength() > 0)
					location.append("-").append(UF.item(0).getTextContent());
				
				NodeList CEP = eElement.getElementsByTagName("CEP");
				
				if (CEP != null && CEP.getLength() > 0)
					location.append(", CEP ").append(CEP.item(0).getTextContent());

				xmlOrgLocation = location.toString();
		    }
		}
		
		// Business Partner
		nList = doc.getElementsByTagName("emit");
		for (int temp = 0; temp < nList.getLength(); temp++) {
			Node nNode = nList.item(temp);

			if (nNode.getNodeType() == Node.ELEMENT_NODE) {
				Element eElement = (Element) nNode;
				
				// Name
				xmlBPartnerName = TextUtil.unescapeHtml3(eElement.getElementsByTagName("xNome").item(0).getTextContent());
				
				// CPF
				NodeList cpf = eElement.getElementsByTagName("CPF");
				
				if (cpf != null && cpf.getLength() > 0)
					xmlBPartnerCPF = cpf.item(0).getTextContent();
				
				// CNPJ
				NodeList cnpj = eElement.getElementsByTagName("CNPJ");
				
				if (cnpj != null && cnpj.getLength() > 0)
					xmlBPartnerCNPJ = cnpj.item(0).getTextContent();
				
				// Check any BP with CPF/CNPJ
				MBPartner bp = getPresumedBPartner(xmlBPartnerCPF != null ? xmlBPartnerCPF : xmlBPartnerCNPJ);
				
				if (bp != null)
					C_BPartner_ID = bp.get_ID();
				
				// Location
				StringBuilder location = new StringBuilder(TextUtil.unescapeHtml3(eElement.getElementsByTagName("xLgr").item(0).getTextContent()))
					.append(", ")
					.append(eElement.getElementsByTagName("nro").item(0).getTextContent())
					.append(", ")
					.append(TextUtil.unescapeHtml3(eElement.getElementsByTagName("xMun").item(0).getTextContent()))
					.append("-")
					.append(eElement.getElementsByTagName("UF").item(0).getTextContent())
					.append(", CEP ")
					.append(eElement.getElementsByTagName("CEP").item(0).getTextContent());
				xmlBPartnerLocation = location.toString();
		    }
		}
		
		// Products / Charges
		nList = doc.getElementsByTagName("det");

		for (int temp = 0; temp < nList.getLength(); temp++) {
			Node nNode = nList.item(temp);

			if (nNode.getNodeType() == Node.ELEMENT_NODE) {
				Element eElement = (Element) nNode;
				
				XMLProductInfo infoGroup = new XMLProductInfo();

				// Store Element
				infoGroup.seteElement(eElement);
				
				// Line No.
				infoGroup.setXmlLineNo(String.valueOf(temp + 1));
				
				// Name
				infoGroup.setXmlName(TextUtil.unescapeHtml3(eElement.getElementsByTagName("xProd").item(0).getTextContent()));
				
				// Value
				infoGroup.setXmlValue(eElement.getElementsByTagName("cProd").item(0).getTextContent());

				// cEAN (GTIN/barcode) — optional per SEFAZ; used as fallback in NFeXMLImporter.resolveProduct
				if (eElement.getElementsByTagName("cEAN").item(0) != null)
					infoGroup.setXmlcEAN(eElement.getElementsByTagName("cEAN").item(0).getTextContent());

				// Qty
				infoGroup.setXmlQty(eElement.getElementsByTagName("qCom").item(0).getTextContent());
				infoGroup.setQty(toBigDecimal(infoGroup.getXmlQty()));
				
				// UOM
				infoGroup.setXmlUOM(eElement.getElementsByTagName("uCom").item(0).getTextContent());
				
				// Unit Price
				infoGroup.setXmlUnitPrice(eElement.getElementsByTagName("vUnCom").item(0).getTextContent());
				infoGroup.setUnitPrice(toBigDecimal(infoGroup.getXmlUnitPrice()));
				
				// Line Amount
				infoGroup.setXmlLineAmt(eElement.getElementsByTagName("vProd").item(0).getTextContent());
				
				// Freight Amt
				if (eElement.getElementsByTagName("vFrete").item(0) != null) {
					infoGroup.setXmlFreightAmt(eElement.getElementsByTagName("vFrete").item(0).getTextContent());
					infoGroup.setFreightAmt(toBigDecimal(infoGroup.getXmlFreightAmt()));
				}

				// Other Charges
				if (eElement.getElementsByTagName("vOutro").item(0) != null) {
					infoGroup.setXmlSurCharges(eElement.getElementsByTagName("vOutro").item(0).getTextContent());
					infoGroup.setSurCharges(toBigDecimal(infoGroup.getXmlSurCharges()));
				}
				
				// Insurance Amt
				if (eElement.getElementsByTagName("vSeg").item(0) != null) {
					infoGroup.setXmlInsuredAmount(eElement.getElementsByTagName("vSeg").item(0).getTextContent());
					infoGroup.setInsuredAmount(toBigDecimal(infoGroup.getXmlInsuredAmount()));
				}
				
				// Discount Amt
				if (eElement.getElementsByTagName("vDesc").item(0) != null) {
					infoGroup.setXmlDiscountAmt(eElement.getElementsByTagName("vDesc").item(0).getTextContent());
					infoGroup.setDiscountAmt(toBigDecimal(infoGroup.getXmlDiscountAmt()));
				}
				
				infoGroup.setXmlCFOP(eElement.getElementsByTagName("CFOP").item(0).getTextContent());
				
				// Fuels and Lubricants
				if (eElement.getElementsByTagName("comb").item(0) != null) {
					Element comb = (Element) eElement.getElementsByTagName("comb").item(0);
					
					// cProdANP
					infoGroup.setXmlcProdANP(comb.getElementsByTagName("cProdANP").item(0).getTextContent());
					
					// pMixGN
					if (eElement.getElementsByTagName("pMixGN").item(0) != null) {
						infoGroup.setXmlpMixGN(eElement.getElementsByTagName("pMixGN").item(0).getTextContent());
						infoGroup.setpMixGN(toBigDecimal(infoGroup.getXmlpMixGN()));
					}
					
					// CODIF
					
					if (eElement.getElementsByTagName("CODIF").item(0) != null) {
						infoGroup.setXmlCODIF(eElement.getElementsByTagName("CODIF").item(0).getTextContent());
					}
					
					// qTemp
					
					if (eElement.getElementsByTagName("qTemp").item(0) != null) {
						infoGroup.setXmlqTemp(eElement.getElementsByTagName("qTemp").item(0).getTextContent());
						infoGroup.setqTemp(toBigDecimal(infoGroup.getXmlqTemp()));
					}
					
					// UFCons
					
					infoGroup.setXmlUFCons(comb.getElementsByTagName("UFCons").item(0).getTextContent());
				}
				
				xmlProductMap.put(String.valueOf(temp + 1), infoGroup);
		    }
		}
		
		getPresumedProducts();
		return null;
	}
	
	private BigDecimal toBigDecimal(String amt) {
		if (amt == null)
			return null;
		
		BigDecimal convertedAmt = null;
		
		try {
			convertedAmt = new BigDecimal(amt);
		} catch (Exception e) {
			return null;
		}
		
		return convertedAmt;
	}
	
	private MBPartner getPresumedBPartner(String documentNo) {
		if (documentNo == null)
			return null;
		
		MTable table = MTable.get (Env.getCtx(), MBPartner.Table_Name);
		
		String where = "IsActive=?";
		
		if (documentNo.length() == 11)
			where += " AND LBR_CPF=? AND AD_Client_ID=?";
		else
			where += " AND LBR_CNPJ=? AND AD_Client_ID=?";

		Query query =  new Query(Env.getCtx(), table, where, null);
		query.setParameters(new Object[]{true, documentNo, Env.getAD_Client_ID(Env.getCtx())});

		return query.first();
	}
	
	private MOrg getPresumedOrg(String documentNo) {
		MBPartner bp = getPresumedBPartner(documentNo);
		
		if (bp == null)
			return null;
		
		int AD_Org_ID = bp.getAD_Org_ID();
		
		if (AD_Org_ID <= 0)
			return null;
		
		return new MOrg(Env.getCtx(), AD_Org_ID, null);
	}
	
	protected void getPresumedProducts() {
		for (int i = 1; i <= xmlProductMap.size(); i++) {
			String key = String.valueOf(i);
			XMLProductInfo group = xmlProductMap.get(key);
			MProduct p = NFeXMLImporter.resolveProduct(Env.getCtx(), C_BPartner_ID,
					group.getXmlValue(), group.getXmlcEAN(), null);

			if (p != null) {
				group.setM_Product_ID(p.get_ID());
				group.setC_UOM_ID(p.getC_UOM_ID());
				// Cache the BP↔product link if one exists so materialize can skip a
				// re-lookup at L327. Null when the resolve came via the cEAN fallback
				// (no MProductPO exists yet for this BP) — materialize's L329 branch
				// handles that by constructing one when createProductPO is enabled.
				MProductPO pPO = NFeXMLImporter.getMProductPO(C_BPartner_ID, p.get_ID(), null);
				if (pPO != null)
					group.setpPO(pPO);
			}
		}
	}

	protected String validateMandatoryFields() {
		boolean valid = true;
		String mandatoryMsg = "Por favor, preencha todos os campos obrigatórios.";
		
		if (C_BPartner_ID == null ||
				C_BPartner_Location_ID == null ||
				AD_Org_ID == null)
			valid = false;
		
		for (int i = 1; i <= xmlProductMap.size(); i++) {
			String key = String.valueOf(i);
			XMLProductInfo group = xmlProductMap.get(key);
			
			if (!(group.getM_Product_ID() != null || group.getC_Charge_ID() != null) ||
					group.getC_UOM_ID() == null ||
					group.getQty() == null ||
					group.getUnitPrice() == null)
				valid = false;
		}
		
		return valid ? null : mandatoryMsg;
	}
	
	

	/**
	 * Builds the {@link NFeXMLImporter.Config} from this form's instance state
	 * and delegates materialization to {@link NFeXMLImporter#materialize}.
	 * Wraps the call in a form-owned {@code Trx} to preserve historical
	 * transaction behavior.
	 *
	 * @return Portuguese error string on failure, {@code null} on success,
	 *         or the "already imported" message when the chNFe is a duplicate.
	 */
	private String createNotaFiscal() {
		NFeXMLImporter.Config cfg = new NFeXMLImporter.Config();
		cfg.xmlFile               = this.xmlFile;
		cfg.doc                   = this.doc;
		cfg.xmlNFeID              = this.xmlNFeID;
		cfg.xmlDocumentNo         = this.xmlDocumentNo;
		cfg.xmlTotalLinesAmt      = this.xmlTotalLinesAmt;
		cfg.xmlGrandTotal         = this.xmlGrandTotal;
		cfg.xmlStatusCode         = this.xmlStatusCode;
		cfg.C_BPartner_ID         = this.C_BPartner_ID;
		cfg.C_BPartner_Location_ID = this.C_BPartner_Location_ID;
		cfg.AD_Org_ID             = this.AD_Org_ID;
		cfg.C_DocType_ID          = this.C_DocType_ID;
		cfg.LBR_TransactionType   = this.LBR_TransactionType;
		cfg.description           = this.description;
		cfg.LBR_OwnDateDelivered  = this.LBR_OwnDateDelivered;
		cfg.docAction             = this.docAction;
		cfg.productMap            = this.xmlProductMap;

		Trx trx = Trx.get(Trx.createTrxName("NFX"), true);
		try {
			NFeXMLImporter.Result result = NFeXMLImporter.materialize(Env.getCtx(), trx.getTrxName(), cfg);

			if (result.skipReason == NFeXMLImporter.SkipReason.ALREADY_MATERIALIZED)
				return "Nota Fiscal já foi importada anteriormente. Número: " + this.xmlDocumentNo;

			try {
				trx.commit(true);
			} catch (SQLException e) {
				trx.rollback();
				return "Erro ao salvar nota.\n\n" + e.getMessage();
			}
			return null;
		} catch (Exception e) {
			try { trx.rollback(); } catch (Exception ignored) { /* best effort */ }
			return e.getMessage() != null ? e.getMessage() : "Falha ao gerar Nota Fiscal.";
		} finally {
			trx.close();
		}
	}
}

