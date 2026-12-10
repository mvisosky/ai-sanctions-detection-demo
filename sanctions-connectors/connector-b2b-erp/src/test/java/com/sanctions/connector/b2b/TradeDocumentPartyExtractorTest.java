package com.sanctions.connector.b2b;

import static org.assertj.core.api.Assertions.assertThat;

import com.sanctions.connector.b2b.TradeDocumentPartyExtractor.ExtractedTradeDocument;
import com.sanctions.domain.screening.ScreeningRequest;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.UUID;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;

class TradeDocumentPartyExtractorTest {

    private final TradeDocumentPartyExtractor extractor = new TradeDocumentPartyExtractor();

    @Test
    void extractsTradePartiesVesselImoPortsAndCitationsFromPdf() throws Exception {
        byte[] pdfBytes = createSampleBillOfLadingPdf(
                List.of(
                        "COMMERCIAL BILL OF LADING",
                        "Shipper: Caspian Industrial Trading LLC",
                        "Consignee: Al-Noor Freight Forwarding FZCO",
                        "Notify Party: Black Sea Logistics Ltd",
                        "Port of Loading: Novorossiysk (RU)"
                ),
                List.of(
                        "VESSEL AND ROUTING DETAILS",
                        "Vessel Name: M/V NORTHERN STAR",
                        "IMO Number: 9074729",
                        "Port of Discharge: Jebel Ali, Dubai (AE)"
                )
        );

        ExtractedTradeDocument doc = extractor.extractFromPdf(pdfBytes);

        assertThat(doc.pageCount()).isEqualTo(2);
        assertThat(doc.shipper()).isEqualTo("Caspian Industrial Trading LLC");
        assertThat(doc.consignee()).isEqualTo("Al-Noor Freight Forwarding FZCO");
        assertThat(doc.notifyParty()).isEqualTo("Black Sea Logistics Ltd");
        assertThat(doc.vesselName()).isEqualTo("M/V NORTHERN STAR");
        assertThat(doc.validImoNumbers()).containsExactly("IMO 9074729");
        assertThat(doc.invalidImoNumbers()).isEmpty();
        assertThat(doc.portOfLoading()).contains("Novorossiysk");
        assertThat(doc.portOfDischarge()).contains("Dubai");
        assertThat(doc.citations()).anyMatch(c -> c.pageNumber() == 1 && c.fieldRole().equals("SHIPPER"));
        assertThat(doc.citations()).anyMatch(c -> c.pageNumber() == 2 && c.fieldRole().equals("VESSEL_IMO"));

        List<ScreeningRequest> requests = extractor.toScreeningRequests(UUID.randomUUID(), "BOL-2026-01", doc);
        assertThat(requests).hasSize(4);
        assertThat(requests).anyMatch(r -> r.idNumbers().contains("9074729"));
    }

    private static byte[] createSampleBillOfLadingPdf(List<String> page1Lines, List<String> page2Lines) throws Exception {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            writePage(doc, page1Lines);
            writePage(doc, page2Lines);
            doc.save(out);
            return out.toByteArray();
        }
    }

    private static void writePage(PDDocument doc, List<String> lines) throws Exception {
        PDPage page = new PDPage();
        doc.addPage(page);
        PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
        try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
            cs.beginText();
            cs.setFont(font, 11);
            cs.newLineAtOffset(50, 720);
            for (String line : lines) {
                cs.showText(line);
                cs.newLineAtOffset(0, -18);
            }
            cs.endText();
        }
    }
}
