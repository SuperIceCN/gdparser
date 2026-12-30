package dev.superice.gdparser.frontend.gdscript;

/// A parser-confirmed fact about one physical token. Coordinates refer only to the current source.
interface SyntaxAnchor {
    int startByte();

    GdTokenType tokenType();
}
