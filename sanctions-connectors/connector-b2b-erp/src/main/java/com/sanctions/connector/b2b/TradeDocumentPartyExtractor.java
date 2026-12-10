package com.sanctions.connector.b2b;

import com.sanctions.connector.b2b.VesselImoValidator.ImoValidationResult;
import com.sanctions.domain.billing.ConnectorType;
import com.sanctions.domain.screening.EntitySchemaType;
import com.sanctions.domain.screening.ScreeningRequest;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;

/**
 * Extracts trade parties (Shipper, Consignee, Notify Party), Vessel name & IMO number,
 * ports of loading/discharge, and verbatim page citations from PDF Commercial Invoices
 * and Bills of Lading using Apache PDFBox 3.x.
 */
public class TradeDocumentPartyExtractor {

    private static final Pattern SHIPPER_PATTERN = Pattern.compile(
            "(?im)^(?:shipper|exporter|seller)\\s*[:\\-]\\s*(.+)$");
    private static final Pattern CONSIGNEE_PATTERN = Pattern.compile(
            "(?im)^(?:consignee|buyer|importer)\\s*[:\\-]\\s*(.+)$");
    private static final Pattern NOTIFY_PATTERN = Pattern.compile(
            "(?im)^(?:notify\\s*party)\\s*[:\\-]\\s*(.+)$");
    private static final Pattern VESSEL_PATTERN = Pattern.compile(
            "(?im)^(?:vessel|vessel\\s*name|ocean\\s*vessel|m/v)\\s*[:\\-]\\s*(.+)$");
    private static final Pattern IMO_PATTERN = Pattern.compile(
            "(?i)\\bIMO\\s*(?:NO\\.?|NUMBER)?\\s*[:\\-#]?\\s*(\\d{7})\\b");
    private static final Pattern PORT_LOADING_PATTERN = Pattern.compile(
            "(?im)^(?:port\\s+of\\s+loading|pol)\\s*[:\\-]\\s*(.+)$");
    private static final Pattern PORT_DISCHARGE_PATTERN = Pattern.compile(
            "(?im)^(?:port\\s+of\\s+discharge|pod|final\\s+destination)\\s*[:\\-]\\s*(.+)$");
    private static final Pattern COUNTRY_ISO_PATTERN = Pattern.compile(
            "(?i)(?:country|\\()\\s*[:\\-]?\\s*([A-Z]{2})(?:\\)|\\b)");

    public ExtractedTradeDocument extractFromPdf(byte[] pdfBytes) {
        if (pdfBytes == null || pdfBytes.length == 0) {
            throw new IllegalArgumentException("PDF content must not be empty");
        }

        try (PDDocument document = Loader.loadPDF(pdfBytes)) {
            int totalPages = document.getNumberOfPages();
            PDFTextStripper stripper = new PDFTextStripper();

            String shipper = null;
            String consignee = null;
            String notifyParty = null;
            String vesselName = null;
            String portOfLoading = null;
            String portOfDischarge = null;
            Set<String> validImos = new LinkedHashSet<>();
            Set<String> invalidImos = new LinkedHashSet<>();
            List<DocumentCitation> citations = new ArrayList<>();

            for (int page = 1; page <= totalPages; page++) {
                stripper.setStartPage(page);
                stripper.setEndPage(page);
                String pageText = stripper.getText(document);
                if (pageText == null || pageText.isBlank()) {
                    continue;
                }

                shipper = captureFirst(SHIPPER_PATTERN, pageText, page, "SHIPPER", shipper, citations);
                consignee = captureFirst(CONSIGNEE_PATTERN, pageText, page, "CONSIGNEE", consignee, citations);
                notifyParty = captureFirst(NOTIFY_PATTERN, pageText, page, "NOTIFY_PARTY", notifyParty, citations);
                vesselName = captureFirst(VESSEL_PATTERN, pageText, page, "VESSEL", vesselName, citations);
                portOfLoading = captureFirst(PORT_LOADING_PATTERN, pageText, page, "PORT_OF_LOADING", portOfLoading, citations);
                portOfDischarge = captureFirst(PORT_DISCHARGE_PATTERN, pageText, page, "PORT_OF_DISCHARGE", portOfDischarge, citations);

                Matcher imoMatcher = IMO_PATTERN.matcher(pageText);
                while (imoMatcher.find()) {
                    String rawDigits = imoMatcher.group(1);
                    String verbatim = imoMatcher.group(0).trim();
                    ImoValidationResult result = VesselImoValidator.validate(rawDigits);
                    if (result.valid()) {
                        validImos.add(result.normalizedImo());
                        citations.add(new DocumentCitation(page, "VESSEL_IMO", result.normalizedImo(), verbatim));
                    } else {
                        invalidImos.add(rawDigits);
                        citations.add(new DocumentCitation(page, "VESSEL_IMO_INVALID", rawDigits, verbatim));
                    }
                }
            }

            return new ExtractedTradeDocument(
                    totalPages,
                    shipper,
                    consignee,
                    notifyParty,
                    vesselName,
                    List.copyOf(validImos),
                    List.copyOf(invalidImos),
                    portOfLoading,
                    portOfDischarge,
                    List.copyOf(citations)
            );
        } catch (IOException ex) {
            throw new IllegalArgumentException("Failed to read PDF trade document", ex);
        }
    }

    /**
     * Converts extracted trade document parties and vessel/IMO into batch {@link ScreeningRequest}s.
     */
    public List<ScreeningRequest> toScreeningRequests(UUID merchantId,
                                                      String documentReference,
                                                      ExtractedTradeDocument doc) {
        List<ScreeningRequest> requests = new ArrayList<>();
        String ref = (documentReference == null || documentReference.isBlank())
                ? "DOC-" + UUID.randomUUID().toString().substring(0, 8)
                : documentReference;

        if (doc.shipper() != null && !doc.shipper().isBlank()) {
            requests.add(buildPartyRequest(merchantId, ref + ":SHIPPER", doc.shipper(),
                    EntitySchemaType.COMPANY, extractCountryHint(doc.portOfLoading()), List.of()));
        }
        if (doc.consignee() != null && !doc.consignee().isBlank()) {
            requests.add(buildPartyRequest(merchantId, ref + ":CONSIGNEE", doc.consignee(),
                    EntitySchemaType.COMPANY, extractCountryHint(doc.portOfDischarge()), List.of()));
        }
        if (doc.notifyParty() != null && !doc.notifyParty().isBlank()) {
            requests.add(buildPartyRequest(merchantId, ref + ":NOTIFY_PARTY", doc.notifyParty(),
                    EntitySchemaType.COMPANY, extractCountryHint(doc.portOfDischarge()), List.of()));
        }
        if ((doc.vesselName() != null && !doc.vesselName().isBlank()) || !doc.validImoNumbers().isEmpty()) {
            String vesselLabel = (doc.vesselName() != null && !doc.vesselName().isBlank())
                    ? doc.vesselName()
                    : doc.validImoNumbers().get(0);
            List<String> imoDigits = doc.validImoNumbers().stream()
                    .map(s -> s.replace("IMO ", "").trim())
                    .toList();
            requests.add(buildPartyRequest(merchantId, ref + ":VESSEL", vesselLabel,
                    EntitySchemaType.VESSEL, extractCountryHint(doc.portOfDischarge()), imoDigits));
        }
        return requests;
    }

    private ScreeningRequest buildPartyRequest(UUID merchantId,
                                               String externalId,
                                               String name,
                                               EntitySchemaType schemaType,
                                               String countryCode,
                                               List<String> idNumbers) {
        return new ScreeningRequest(
                merchantId,
                ConnectorType.DIRECT_API,
                externalId,
                null,
                name,
                schemaType.isCorporate() ? name : null,
                schemaType,
                countryCode,
                null,
                null,
                null,
                countryCode,
                null,
                null,
                null,
                null,
                idNumbers,
                BigDecimal.ZERO,
                "Extracted from PDF trade document",
                List.of()
        );
    }

    private static String captureFirst(Pattern pattern,
                                       String pageText,
                                       int page,
                                       String role,
                                       String currentValue,
                                       List<DocumentCitation> citations) {
        Matcher matcher = pattern.matcher(pageText);
        if (matcher.find()) {
            String value = matcher.group(1).trim();
            String verbatim = matcher.group(0).trim();
            if (!value.isEmpty()) {
                citations.add(new DocumentCitation(page, role, value, verbatim));
                return currentValue == null ? value : currentValue;
            }
        }
        return currentValue;
    }

    private static String extractCountryHint(String portText) {
        if (portText == null || portText.isBlank()) {
            return null;
        }
        Matcher m = COUNTRY_ISO_PATTERN.matcher(portText);
        if (m.find()) {
            return m.group(1).toUpperCase();
        }
        return null;
    }

    public record DocumentCitation(
            int pageNumber,
            String fieldRole,
            String extractedValue,
            String verbatimExcerpt
    ) {}

    public record ExtractedTradeDocument(
            int pageCount,
            String shipper,
            String consignee,
            String notifyParty,
            String vesselName,
            List<String> validImoNumbers,
            List<String> invalidImoNumbers,
            String portOfLoading,
            String portOfDischarge,
            List<DocumentCitation> citations
    ) {}
}
