package io.github.tiger3p.bmo;

/**
 * Opt-in runtime typo recovery presets and bitmask flags.
 */
public enum TypoMode {
    /** Disabled (zero overhead). */
    NONE(0),
    /** Common Hangul jamo/coda/vowel typos. */
    BASIC(1),
    /** Basic typos plus word-final colloquial endings. */
    COLLOQUIAL(1 | 2),
    /** All typo rules: basic, colloquial, continual, and lengthening. */
    FULL(1 | 2 | 4 | 8);

    /** Individual flag: common jamo/coda/vowel typos. */
    public static final int FLAG_BASIC = 1;
    /** Individual flag: word-final colloquial endings. */
    public static final int FLAG_COLLOQUIAL = 1 << 1;
    /** Individual flag: inter-morpheme continual typos. */
    public static final int FLAG_CONTINUAL = 1 << 2;
    /** Individual flag: vowel lengthening compression. */
    public static final int FLAG_LENGTHENING = 1 << 3;

    private final int mask;

    TypoMode(int mask) {
        this.mask = mask;
    }

    /**
     * Returns the bitmask value passed to the native analyzer.
     *
     * @return bitmask value in {@code 0..15}
     */
    public int mask() {
        return mask;
    }

    /**
     * Combines one or more individual {@code FLAG_*} bitmask values.
     *
     * @param flags individual flag bits
     * @return combined bitmask
     */
    public static int combine(int... flags) {
        int out = 0;
        for (int f : flags) {
            out |= f;
        }
        if (out < 0 || out > 0x0F) {
            throw new IllegalArgumentException("Invalid typo bitmask: " + out);
        }
        return out;
    }
}
