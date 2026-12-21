package io.github.tiger3p.bmo;

/**
 * Compound noun decompounding mode for search indexing.
 */
public enum DecompoundMode {
    /** Preserve lexicalized compound nouns as-is. */
    NONE(0),
    /** Emit original compound noun together with constituent sub-tokens. */
    MIXED(1),
    /** Emit constituent sub-tokens only. */
    DISCARD(2);

    private final int code;

    DecompoundMode(int code) {
        this.code = code;
    }

    /**
     * Returns the native ABI integer code for this mode.
     *
     * @return native ABI mode code
     */
    public int code() {
        return code;
    }
}
