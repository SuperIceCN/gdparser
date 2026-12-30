package dev.superice.gdparser.frontend.gdscript;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/// Source-ordered facts, independent of the nodes that survived recovery.
final class SyntaxAnchors {
    static final SyntaxAnchors EMPTY = new SyntaxAnchors(List.of());
    private final List<SyntaxAnchor> facts;
    private final long collectionSteps;
    private final int freezeSteps;

    SyntaxAnchors(List<SyntaxAnchor> facts) {
        this(facts, 0);
    }

    private SyntaxAnchors(List<SyntaxAnchor> facts, long collectionSteps) {
        this.facts = List.copyOf(facts);
        this.collectionSteps = collectionSteps;
        var previous = -1;
        var checked = 0;
        for (var fact : this.facts) {
            checked++;
            if (fact.startByte() < previous || fact.startByte() < 0) {
                throw new IllegalArgumentException("Syntax anchors must be in source order");
            }
            previous = fact.startByte();
        }
        freezeSteps = checked;
    }

    List<SyntaxAnchor> facts() {
        return facts;
    }

    /// Slot writes, including reservations that must be settled later.
    long collectionSteps() {
        return collectionSteps;
    }

    /// Fact visits while validating the immutable snapshot.
    int freezeSteps() {
        return freezeSteps;
    }

    static final class Builder {
        private final List<SyntaxAnchor> facts = new ArrayList<>();
        private long writes;

        /// A delimiter's end is not known until after its contents have been parsed.
        int reserve() {
            facts.add(null);
            writes++;
            return facts.size() - 1;
        }

        void complete(int slot, SyntaxAnchor fact) {
            if (facts.get(slot) != null) {
                throw new IllegalStateException("Syntax anchor already completed");
            }
            facts.set(slot, Objects.requireNonNull(fact));
            writes++;
        }

        void add(SyntaxAnchor fact) {
            facts.add(Objects.requireNonNull(fact));
            writes++;
        }

        SyntaxAnchors freeze() {
            return facts.isEmpty() ? EMPTY : new SyntaxAnchors(facts, writes);
        }
    }

    Cursor cursor() {
        return new Cursor();
    }

    /// Both scans see the same physical bytes, but may emit different layout and error tokens.
    final class Cursor {
        private int first;
        private long scanSteps;

        long scanSteps() {
            return scanSteps;
        }

        <T extends SyntaxAnchor> @Nullable T find(GdToken token, Class<T> kind) {
            switch (token.type()) {
                case NEWLINE, INDENT, DEDENT, ERROR, EOF -> {
                    return null;
                }
                default -> {
                }
            }
            T result = null;
            for (var i = first; i < facts.size(); i++) {
                var fact = facts.get(i);
                scanSteps++;
                // Keep the current group available for other kinds at this byte.
                if (fact.startByte() < token.startByte()) {
                    first = i + 1;
                    continue;
                }
                if (fact.startByte() > token.startByte()) {
                    break;
                }
                if (fact.getClass() == kind) {
                    // Conflicting observations are not evidence for either interpretation.
                    if (result != null) {
                        return null;
                    }
                    result = kind.cast(fact);
                }
            }
            return result != null && result.tokenType() == token.type() ? result : null;
        }
    }
}
