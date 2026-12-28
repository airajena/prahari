package io.github.airajena.prahari.sim.traffic;

/** What a payment is for, with the usual range of amounts in rupees (10 §4.2). */
enum Category {
    GROCERY(30, 100, 2_500),
    FOOD(25, 150, 1_000),
    FUEL(10, 500, 3_000),
    UTILITIES(5, 300, 5_000),
    SHOPPING(25, 300, 10_000),
    TRAVEL(5, 500, 15_000),
    P2P(0, 100, 10_000);

    final int merchantPercent;
    final int lowRupees;
    final int highRupees;

    Category(int merchantPercent, int lowRupees, int highRupees) {
        this.merchantPercent = merchantPercent;
        this.lowRupees = lowRupees;
        this.highRupees = highRupees;
    }

    /** @param percent 0 to 99 */
    static Category ofMerchant(int percent) {
        int left = percent;
        for (Category category : values()) {
            left -= category.merchantPercent;
            if (left < 0) {
                return category;
            }
        }
        throw new IllegalArgumentException("not a percentage: " + percent);
    }
}
