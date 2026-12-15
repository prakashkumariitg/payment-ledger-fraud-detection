package dev.prakash.ledger.intent;

/** Paise to "₹1,25,000" / "₹125.50" (Indian digit grouping), for text a human reads before confirming. */
final class Inr {

    private Inr() {
    }

    static String format(long paise) {
        String digits = Long.toString(paise / 100);
        StringBuilder out = new StringBuilder();
        if (digits.length() > 3) {
            String head = digits.substring(0, digits.length() - 3);
            for (int i = 0; i < head.length(); i++) {
                if (i > 0 && (head.length() - i) % 2 == 0) {
                    out.append(',');
                }
                out.append(head.charAt(i));
            }
            out.append(',').append(digits.substring(digits.length() - 3));
        } else {
            out.append(digits);
        }
        long p = paise % 100;
        return "₹" + out + (p == 0 ? "" : String.format(".%02d", p));
    }
}
