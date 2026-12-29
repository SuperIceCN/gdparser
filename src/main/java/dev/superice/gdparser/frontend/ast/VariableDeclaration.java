package dev.superice.gdparser.frontend.ast;

import org.jetbrains.annotations.Nullable;

import java.util.List;

/// var/const declaration.
///
/// @param kind                declaration kind (`VAR` or `CONST`)
/// @param name                declared identifier name
/// @param type                optional explicit or inferred type marker
/// @param value               optional initializer expression
/// @param isStatic            whether the declaration is static
/// @param sourceNodeType      originating CST/AST node type label
/// @param range               source byte/point span
/// @param recoveryAnnotations unattached recovery annotations retained from property accessors in source order
/// @param accessors           accepted property accessors in source order; empty for ordinary variables and constants
public record VariableDeclaration(
        DeclarationKind kind,
        String name,
        @Nullable TypeRef type,
        @Nullable Expression value,
        boolean isStatic,
        String sourceNodeType,
        Range range,
        List<AnnotationStatement> recoveryAnnotations,
        List<PropertyAccessor> accessors
) implements Statement {

    public VariableDeclaration {
        recoveryAnnotations = recoveryAnnotations == null ? List.of() : List.copyOf(recoveryAnnotations);
        accessors = List.copyOf(accessors);
    }

    public VariableDeclaration(
            DeclarationKind kind, String name, @Nullable TypeRef type, @Nullable Expression value,
            boolean isStatic, String sourceNodeType, Range range, List<AnnotationStatement> recoveryAnnotations
    ) {
        this(kind, name, type, value, isStatic, sourceNodeType, range, recoveryAnnotations, List.of());
    }

    public VariableDeclaration(
            DeclarationKind kind,
            String name,
            @Nullable TypeRef type,
            @Nullable Expression value,
            boolean isStatic,
            String sourceNodeType,
            Range range
    ) {
        this(kind, name, type, value, isStatic, sourceNodeType, range, List.of());
    }

    @Override
    public List<Node> getChildren() {
        var children = NodeChildren.builder().add(type).add(value);
        // A recovery annotation may lie inside an accessor's span but belongs directly to the variable.
        var next = 0;
        for (var accessor : accessors) {
            while (next < recoveryAnnotations.size()
                    && recoveryAnnotations.get(next).range().startByte() <= accessor.range().startByte()) {
                children.add(recoveryAnnotations.get(next++));
            }
            children.add(accessor);
        }
        while (next < recoveryAnnotations.size()) {
            children.add(recoveryAnnotations.get(next++));
        }
        return children.toList();
    }
}
