package ticketing.service;

/** Share of the amount paid that is returned, based on hours left before departure. */
public final class RefundPolicy {
    private RefundPolicy() {
    }

    public static double percent(long hoursBeforeDeparture) {
        if (hoursBeforeDeparture > 24) {
            return 0.90;
        }
        return hoursBeforeDeparture >= 2 ? 0.50 : 0.0;
    }
}
