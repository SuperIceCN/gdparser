package dev.superice.gdparser.frontend.gdscript;

import dev.superice.gdparser.frontend.ast.PropertyAccessor;

/// A real parameter opener, even when the incomplete header cannot publish an AST node.
///
/// @param endByte start of the closer or first token outside the list, or physical EOF
/// @param end rejected lists give only an upper bound, not proof of a matching closer
record AccessorParameters(int startByte, int keywordByte, PropertyAccessor.Kind kind, int endByte, End end)
        implements SyntaxAnchor {
    enum End {
        MATCHED, REPLACED, RECOVERY, NEWLINE, EOF, REJECTED_LIMIT
    }

    @Override
    public GdTokenType tokenType() {
        return GdTokenType.PARENTHESIS_OPEN;
    }
}
