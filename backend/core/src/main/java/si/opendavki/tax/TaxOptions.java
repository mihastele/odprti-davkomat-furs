package si.opendavki.tax;

import java.util.Map;

/**
 * Switches that change tax results.
 *
 * @param interestTypeCode the Doh-Obr "Šifra vrste obresti" written on every interest row, or null to omit it. The schema does
 *                         not list the codes, so there is no default: confirm the code with FURS (docs/BLOCKERS.md B2).
 * @param includeFees add broker fees to the purchase cost and subtract them from the sale proceeds (unit values in the
 *                    declaration). Off by default: arts. 98(7) and 99(2) ZDoh-2 allow a flat 1 % of each value, which FURS
 *                    applies itself, and list no actual commissions.
 */
public record TaxOptions(boolean includeFees, String interestTypeCode) {

    public TaxOptions(boolean includeFees) {
        this(includeFees, null);
    }

    public static TaxOptions defaults() {
        return new TaxOptions(false, null);
    }

    public static TaxOptions from(Map<String, String> env) {
        String v = env.getOrDefault("OPENDAVKI_INCLUDE_FEES", "false").trim().toLowerCase(java.util.Locale.ROOT);
        if (!v.equals("true") && !v.equals("false")) {
            throw new IllegalArgumentException("OPENDAVKI_INCLUDE_FEES must be true or false, got '" + v + "'");
        }
        String code = env.getOrDefault("OPENDAVKI_INTEREST_TYPE_CODE", "").trim();
        return new TaxOptions(Boolean.parseBoolean(v), code.isEmpty() ? null : code);
    }
}
