package dev.superice.gdparser.frontend.ast;

import java.util.List;
import java.util.Objects;

/// A property accessor that names an existing method.
///
/// @param target the bare identifier after `=`, without resolving or invoking it
/// @param range  from `get` or `set` through the target, excluding separators
public record PropertyReferenceAccessor(Kind kind, IdentifierExpression target,
                                        Range range) implements PropertyAccessor {
    public PropertyReferenceAccessor {
        Objects.requireNonNull(kind);
        Objects.requireNonNull(target.name(), "target.name");
        Objects.requireNonNull(target.range(), "target.range");
        Objects.requireNonNull(range);
    }

    @Override
    public List<Node> getChildren() {
        return List.of(target);
    }
}
