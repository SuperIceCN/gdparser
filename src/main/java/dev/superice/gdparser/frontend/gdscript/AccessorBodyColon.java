package dev.superice.gdparser.frontend.gdscript;

import dev.superice.gdparser.frontend.ast.PropertyAccessor;

/// Only a complete, admitted header owns a body slot. Trailing whitespace need not lie in its AST range.
record AccessorBodyColon(int startByte, int keywordByte, PropertyAccessor.Kind kind) implements SyntaxAnchor {
    @Override
    public GdTokenType tokenType() {
        return GdTokenType.COLON;
    }
}
