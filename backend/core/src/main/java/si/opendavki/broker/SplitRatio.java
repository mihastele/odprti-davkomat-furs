package si.opendavki.broker;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * A split ratio derived from the position before and after it, for statements that give positions instead of the ratio.
 *
 * @param newQuantity units held after for every {@code oldQuantity} held before
 */
public record SplitRatio(BigDecimal newQuantity, BigDecimal oldQuantity) {
    private static final int MAX_DENOMINATOR = 1000;

    /**
     * The smallest whole-number ratio that reproduces {@code after} within {@code tolerance} units, so the same split
     * reported by another broker is recognised as a duplicate; otherwise the two positions themselves.
     */
    public static SplitRatio of(BigDecimal before, BigDecimal after, BigDecimal tolerance) {
        if (before.signum() <= 0 || after.signum() <= 0) {
            throw new IllegalArgumentException("a split needs positive positions, got " + before + " and " + after);
        }
        for (int d = 1; d <= MAX_DENOMINATOR; d++) {
            BigDecimal denominator = BigDecimal.valueOf(d);
            BigDecimal numerator = after.multiply(denominator).divide(before, 0, RoundingMode.HALF_UP);
            if (numerator.signum() > 0 && before.multiply(numerator).divide(denominator, 12, RoundingMode.HALF_UP)
                    .subtract(after).abs().compareTo(tolerance) <= 0) {
                return new SplitRatio(numerator, denominator);
            }
        }
        return new SplitRatio(after, before);
    }
}
