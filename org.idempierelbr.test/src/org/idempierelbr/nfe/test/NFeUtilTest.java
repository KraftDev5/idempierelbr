package org.idempierelbr.nfe.test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.zip.GZIPOutputStream;

import org.idempierelbr.nfe.util.NFeUtil;
import org.junit.jupiter.api.Test;

/**
 * Pure logic tests for {@link NFeUtil}.
 * No DB, no network, no iDempiere container required.
 */
class NFeUtilTest {

	@Test
	void autorizadorFromTpEmis_returnsAN_whenTpEmisIs6() {
		assertThat(NFeUtil.autorizadorFromTpEmis("<NFe><tpEmis>6</tpEmis></NFe>")).isEqualTo("AN");
	}

	@Test
	void autorizadorFromTpEmis_returnsRS_whenTpEmisIs7() {
		assertThat(NFeUtil.autorizadorFromTpEmis("<NFe><tpEmis>7</tpEmis></NFe>")).isEqualTo("RS");
	}

	@Test
	void autorizadorFromTpEmis_returnsNull_whenTpEmisIs1() {
		assertThat(NFeUtil.autorizadorFromTpEmis("<NFe><tpEmis>1</tpEmis></NFe>")).isNull();
	}

	@Test
	void autorizadorFromTpEmis_returnsNull_whenInputIsNull() {
		assertThat(NFeUtil.autorizadorFromTpEmis(null)).isNull();
	}

	@Test
	void autorizadorFromTpEmis_returnsNull_whenTpEmisTagAbsent() {
		assertThat(NFeUtil.autorizadorFromTpEmis("<NFe></NFe>")).isNull();
	}

	@Test
	void autorizadorFromTpEmis_returnsNull_whenTpEmisIsUnknownValue() {
		assertThat(NFeUtil.autorizadorFromTpEmis("<NFe><tpEmis>9</tpEmis></NFe>")).isNull();
	}

	// -------------------------------------------------------------------------
	// decodeFirstDocZip — SEFAZ DistDFe response payload decoding
	// -------------------------------------------------------------------------

	@Test
	void decodeFirstDocZip_returnsInnerXml_whenResponseHasDocZip() throws Exception {
		String innerXml = "<NFe><infNFe><ide><cUF>43</cUF></ide></infNFe></NFe>";
		ByteArrayOutputStream gzBuf = new ByteArrayOutputStream();
		try (GZIPOutputStream gz = new GZIPOutputStream(gzBuf)) {
			gz.write(innerXml.getBytes(StandardCharsets.UTF_8));
		}
		String encoded = Base64.getEncoder().encodeToString(gzBuf.toByteArray());
		String fakeResponse = "<retDistDFeInt><cStat>138</cStat><loteDistDFeInt>"
				+ "<docZip schema=\"procNFe_v4.00\" NSU=\"1\">" + encoded + "</docZip>"
				+ "</loteDistDFeInt></retDistDFeInt>";

		assertThat(NFeUtil.decodeFirstDocZip(fakeResponse)).isEqualTo(innerXml);
	}

	@Test
	void decodeFirstDocZip_returnsNull_whenResponseHasNoDocZip() throws Exception {
		String noDocResponse = "<retDistDFeInt><cStat>137</cStat><xMotivo>No documents</xMotivo></retDistDFeInt>";
		assertThat(NFeUtil.decodeFirstDocZip(noDocResponse)).isNull();
	}

	@Test
	void decodeFirstDocZip_returnsNull_whenResponseIsNullOrBlank() throws Exception {
		assertThat(NFeUtil.decodeFirstDocZip(null)).isNull();
		assertThat(NFeUtil.decodeFirstDocZip("")).isNull();
		assertThat(NFeUtil.decodeFirstDocZip("   \n\t  ")).isNull();
	}

	// -------------------------------------------------------------------------
	// consChNFe — input validation
	// -------------------------------------------------------------------------

	@Test
	void consChNFe_throwsIllegalArgumentException_whenChNFeIsNull() {
		assertThatThrownBy(() -> NFeUtil.consChNFe(null, 0, "1", null, null))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("44 digits");
	}

	@Test
	void consChNFe_throwsIllegalArgumentException_whenChNFeIsNot44Digits() {
		assertThatThrownBy(() -> NFeUtil.consChNFe(null, 0, "1", "not-44-digits", null))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("44 digits");
	}

	@Test
	void consChNFe_throwsIllegalArgumentException_whenChNFeIsNonNumeric() {
		String nonNumeric44 = "abcd5678901234567890123456789012345678901234"; // 44 chars, not all digits
		assertThatThrownBy(() -> NFeUtil.consChNFe(null, 0, "1", nonNumeric44, null))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("44 digits");
	}
}
