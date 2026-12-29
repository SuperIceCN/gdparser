package dev.superice.gdparser.frontend.ast;

/// Part of a member variable, not a separate class member or an initializer.
public sealed interface PropertyAccessor extends Node permits PropertyReferenceAccessor, PropertyBlockAccessor {
    enum Kind {GET, SET}

    Kind kind();
}
