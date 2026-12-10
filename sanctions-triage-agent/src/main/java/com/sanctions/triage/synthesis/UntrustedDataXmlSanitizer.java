package com.sanctions.triage.synthesis;

import com.sanctions.domain.screening.ScreeningRequest;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Neutralizes buyer-controlled input strings before wrapping them inside
 * {@code <untrusted_buyer_data>...</untrusted_buyer_data>} XML delimiters so prompt-injection
 * payloads cannot break out of the untrusted data fence.
 */
@Component
public class UntrustedDataXmlSanitizer {

    public static final String ROOT_OPEN_TAG = "<untrusted_buyer_data>";
    public static final String ROOT_CLOSE_TAG = "</untrusted_buyer_data>";

    private static final Pattern UNTRUSTED_TAG_PATTERN =
            Pattern.compile("<\\s*/?\\s*untrusted_buyer_data\\s*>", Pattern.CASE_INSENSITIVE);

    /**
     * Neutralizes any raw {@code untrusted_buyer_data} delimiter tags and XML angle brackets / entities
     * in buyer-controlled strings.
     */
    public String sanitizeValue(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String withoutNulls = raw.replace("\u0000", "");
        String neutralizedTags = UNTRUSTED_TAG_PATTERN.matcher(withoutNulls).replaceAll("[BLOCKED_TAG]");
        return neutralizedTags
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
    }

    /**
     * Wraps all buyer-controlled fields of a {@link ScreeningRequest} cleanly inside
     * {@code <untrusted_buyer_data>...</untrusted_buyer_data>}.
     */
    public String wrapBuyerData(ScreeningRequest request) {
        if (request == null) {
            return ROOT_OPEN_TAG + "\n" + ROOT_CLOSE_TAG;
        }
        StringBuilder sb = new StringBuilder(512);
        sb.append(ROOT_OPEN_TAG).append('\n');
        appendElement(sb, "party_name", request.partyName());
        appendElement(sb, "company_name", request.companyName());
        appendElement(sb, "entity_type_hint", request.entityTypeHint() != null ? request.entityTypeHint().name() : "");
        appendElement(sb, "shipping_country", request.shippingCountry());
        appendElement(sb, "shipping_region", request.shippingRegion());
        appendElement(sb, "shipping_city", request.shippingCity());
        appendElement(sb, "shipping_postal_code", request.shippingPostalCode());
        appendElement(sb, "billing_country", request.billingCountry());
        appendElement(sb, "email", request.email());
        appendElement(sb, "birth_date", request.birthDate());
        appendElement(sb, "birth_year", request.birthYear() != null ? request.birthYear().toString() : "");
        appendElement(sb, "order_value_usd", request.orderValueUsd() != null ? request.orderValueUsd().toPlainString() : "0");
        appendElement(sb, "order_note", request.orderNote());
        appendList(sb, "id_numbers", "id_number", request.idNumbers());
        appendList(sb, "line_item_titles", "item", request.lineItemTitles());
        sb.append(ROOT_CLOSE_TAG);
        return sb.toString();
    }

    private void appendElement(StringBuilder sb, String tagName, String value) {
        sb.append("  <").append(tagName).append('>')
                .append(sanitizeValue(value))
                .append("</").append(tagName).append(">\n");
    }

    private void appendList(StringBuilder sb, String containerTag, String itemTag, List<String> items) {
        sb.append("  <").append(containerTag).append(">\n");
        if (items != null) {
            for (String item : items) {
                sb.append("    <").append(itemTag).append('>')
                        .append(sanitizeValue(item))
                        .append("</").append(itemTag).append(">\n");
            }
        }
        sb.append("  </").append(containerTag).append(">\n");
    }
}
