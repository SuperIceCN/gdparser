package dev.superice.gdparser.frontend.ast;

import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Objects;

/// An accessor with its own suite. Both `get:` and `get():` have the same shape.
///
/// @param parameter the setter's single bare parameter, absent for a getter
/// @param body      the parsed suite, possibly empty after error recovery
/// @param range     from the accessor keyword through the suite
public record PropertyBlockAccessor(Kind kind, @Nullable Parameter parameter, Block body, Range range)
        implements PropertyAccessor {
    public PropertyBlockAccessor {
        Objects.requireNonNull(kind);
        Objects.requireNonNull(body.range(), "body.range");
        Objects.requireNonNull(range);
        if ((kind == Kind.SET) == (parameter == null)) {
            throw new IllegalArgumentException("Only a setter must have a parameter");
        }
        if (parameter != null) {
            Objects.requireNonNull(parameter.name(), "parameter.name");
            Objects.requireNonNull(parameter.range(), "parameter.range");
            if (parameter.type() != null || parameter.defaultValue() != null || parameter.variadic()) {
                throw new IllegalArgumentException("A setter requires a single untyped parameter without a default");
            }
        }
    }

    @Override
    public List<Node> getChildren() {
        return parameter == null ? List.of(body) : List.of(parameter, body);
    }
}
