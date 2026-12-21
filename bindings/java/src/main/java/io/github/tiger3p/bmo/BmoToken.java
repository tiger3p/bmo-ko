package io.github.tiger3p.bmo;

import java.util.Objects;

/**
 * Immutable analyzed morpheme token with UTF-8 byte offsets and token-graph metadata.
 */
public final class BmoToken {
    private final String form;
    private final String pos;
    private final int byteStart;
    private final int byteEnd;
    private final int positionIncrement;
    private final int positionLength;
    private final boolean exactOffset;
    private final boolean typoCorrected;

    /**
     * Creates a new immutable token.
     *
     * @param form              morpheme surface or lemma form
     * @param pos               Sejong-44 POS tag
     * @param byteStart         inclusive UTF-8 byte start offset
     * @param byteEnd           exclusive UTF-8 byte end offset
     * @param positionIncrement token-graph position increment
     * @param positionLength    token-graph position length
     * @param exactOffset       whether {@code form} exactly matches the source slice
     * @param typoCorrected     whether the token was produced via runtime typo recovery
     */
    public BmoToken(
            String form,
            String pos,
            int byteStart,
            int byteEnd,
            int positionIncrement,
            int positionLength,
            boolean exactOffset,
            boolean typoCorrected) {
        this.form = Objects.requireNonNull(form, "form");
        this.pos = Objects.requireNonNull(pos, "pos");
        this.byteStart = byteStart;
        this.byteEnd = byteEnd;
        this.positionIncrement = positionIncrement;
        this.positionLength = positionLength;
        this.exactOffset = exactOffset;
        this.typoCorrected = typoCorrected;
    }

    /** @return morpheme form */
    public String form() {
        return form;
    }

    /** @return Sejong-44 POS tag */
    public String pos() {
        return pos;
    }

    /** @return inclusive UTF-8 byte start offset */
    public int byteStart() {
        return byteStart;
    }

    /** @return exclusive UTF-8 byte end offset */
    public int byteEnd() {
        return byteEnd;
    }

    /** @return token-graph position increment */
    public int positionIncrement() {
        return positionIncrement;
    }

    /** @return token-graph position length */
    public int positionLength() {
        return positionLength;
    }

    /** @return {@code true} if {@code form} matches the input UTF-8 byte slice verbatim */
    public boolean isExactOffset() {
        return exactOffset;
    }

    /** @return {@code true} if produced by opt-in runtime typo recovery */
    public boolean isTypoCorrected() {
        return typoCorrected;
    }

    @Override
    public String toString() {
        return form + "/" + pos;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof BmoToken)) return false;
        BmoToken that = (BmoToken) o;
        return byteStart == that.byteStart
                && byteEnd == that.byteEnd
                && positionIncrement == that.positionIncrement
                && positionLength == that.positionLength
                && exactOffset == that.exactOffset
                && typoCorrected == that.typoCorrected
                && form.equals(that.form)
                && pos.equals(that.pos);
    }

    @Override
    public int hashCode() {
        return Objects.hash(form, pos, byteStart, byteEnd, positionIncrement, positionLength, exactOffset, typoCorrected);
    }
}
