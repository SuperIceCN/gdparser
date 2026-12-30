package dev.superice.gdparser.frontend.gdscript;

import dev.superice.gdparser.frontend.ast.AstDiagnostic;
import dev.superice.gdparser.frontend.ast.PropertyAccessor;
import dev.superice.gdparser.frontend.ast.PropertyBlockAccessor;
import dev.superice.gdparser.frontend.ast.Range;
import dev.superice.gdparser.frontend.ast.SourceFile;
import dev.superice.gdparser.frontend.ast.VariableDeclaration;
import dev.superice.gdparser.frontend.gdscript.CompletionContext.Kind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static dev.superice.gdparser.frontend.gdscript.CompletionContext.Kind.CALL_ARGUMENT;
import static dev.superice.gdparser.frontend.gdscript.CompletionContext.Kind.IDENTIFIER;
import static dev.superice.gdparser.frontend.gdscript.CompletionContext.Kind.MEMBER_ACCESS;
import static dev.superice.gdparser.frontend.gdscript.CompletionContext.Kind.PARAMETER_NAME;
import static dev.superice.gdparser.frontend.gdscript.CompletionContext.Kind.SUITE_START;
import static dev.superice.gdparser.frontend.gdscript.CompletionContext.Kind.TYPE_POSITION;
import static dev.superice.gdparser.frontend.gdscript.CompletionContext.Kind.UNKNOWN;
import static dev.superice.gdparser.frontend.gdscript.GdScriptParserErrorRecoveryTest.assertDamage;
import static dev.superice.gdparser.frontend.gdscript.GdScriptParserErrorRecoveryTest.utf8Range;
import static dev.superice.gdparser.frontend.gdscript.GdScriptParserRangeInvariantTest.assertDiagnosticInvariants;
import static dev.superice.gdparser.frontend.gdscript.GdScriptParserRangeInvariantTest.assertEnvelope;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GdAccessorCompletionTest {
    private static final GdScriptParserFacade FACADE = new GdScriptParserFacade();
    private static final String PROPERTY = "var p:\n\t";
    private static final SourceFile EMPTY_AST = new SourceFile(List.of(), utf8Range("", 0, 0));

    @ParameterizedTest
    @ValueSource(strings = {
            "set(|", "set( |", "set(|)", "set(|): pass", "set( | ): pass", "set ( |  v ): pass",
            "set(\\\n\t\t|): pass", "set( |\n\tget: return 1", "get =\n\tset(|): pass",
            "get: return p\n\tset( |): pass", "set( |# pending", "set( |§"
    })
    void onlyTheFirstSetterSlotOffersAParameter(String tail) {
        check(PROPERTY + tail, PARAMETER_NAME);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "get(|", "get(|): pass", "get( | ): pass", "set(value |): pass", "set(v, |)", "set(...|)",
            "set(v: |)", "set(v = |)", "set(v := |)", "set(\n\t\t|): pass", "set(§ |", "set( # |name",
            "set(v): pass\n\tset(|", "get: return p\n\tget(|): pass", "get = read,\n\tset(|",
            "set(v): pass\n\tset(w]|)", "set(v): pass\n\tset(w): |"
    })
    void restrictedOrRejectedHeadersAreNotCalls(String tail) {
        check(PROPERTY + tail, UNKNOWN);
    }

    @Test
    void anExistingNameWinsEvenAtItsEdges() {
        for (var name : List.of("|value", "va|lue", "value|")) {
            check(PROPERTY + "set(" + name + "): pass", IDENTIFIER, "value", null);
        }
        check("# 中文 😀\r\n@export var 数量: int:\r\n\tset(输入|值): pass", IDENTIFIER, "输入值", null);
        check(PROPERTY + "set(v): |x = 1", IDENTIFIER, "x", null);
        check(PROPERTY + "get: return self.na|", MEMBER_ACCESS, "na", "self");
    }

    static Stream<String> suiteStarts() {
        return Stream.of(PROPERTY + "set(v):", PROPERTY + "get:", PROPERTY + "get():", "func f(v):")
                .flatMap(header -> Stream.of("", " ", "\t")
                        .flatMap(space -> Stream.of("", "\n\t\tpass", "# c\n\t\tpass", "  pass")
                                .map(suffix -> header + space + "|" + suffix)));
    }

    @ParameterizedTest
    @MethodSource("suiteStarts")
    void bodyGapsFollowTheSameRulesAsFunctions(String marked) {
        check(marked, SUITE_START);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "set(): |", "set(v]: |", "set(v): |pass", "set(v): pass |", "get:\n\t\t|", "set(v): # |note",
            "get: \"s|\"", "get: \"unfinished|", "set(v): § |", "get(): return p |"
    })
    void bodySlotsRequireACompleteHeaderAndAnUnfilledGap(String tail) {
        check(PROPERTY + tail, UNKNOWN);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "set(\n\tget: |", "set(\n\tget(): |", "set(v): \\\n\t\t|", "get: |§",
            "set(v): |\n\tget: return p", "set(v): pass\n\tget(): |", "set(v): |\"text\""
    })
    void aBodyGapBelongsToItsOwnHeader(String tail) {
        check(PROPERTY + tail, SUITE_START);
    }

    @Test
    void onlyTheDispatchedPropertyHeaderSuppliesSlots() {
        assertAll(
                () -> check("class C:\r\n\tstatic var 量 := 0:\r\n\t\tset( |): pass", PARAMETER_NAME),
                () -> check("var p: int = 0:\n\tget: return p\n\tset(v): |", SUITE_START),
                () -> check("var p := {\"k\": func(): return 1}:\n\tset(|)", PARAMETER_NAME),
                () -> check("# 😀\n@export var 数量: int:\n\tset(值): |", SUITE_START)
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "func f():\n\tset(|)", "func f():\n\tif obj.set(|): pass", "var p = set(|)", "var d = {set(|): 1}",
            PROPERTY + "set(v = f(|))", PROPERTY + "set(v): f(|)", PROPERTY + "set(v):\n\t\tset(|)",
            PROPERTY + "set(\n\tget: return f(|)", PROPERTY + "set(v): pass\n\tset(w): self.set(|)",
            PROPERTY + "set(v): pass\n\tset(w):\n\t\tself.set(|)", PROPERTY + "get: return get(|)"
    })
    void ordinaryCallsKeepTheirArgumentContext(String marked) {
        check(marked, CALL_ARGUMENT);
    }

    @Test
    void otherColonAndSignatureOwnersRemainDistinct() {
        check("var d = {set(v): |}", IDENTIFIER);
        check("var p: |", TYPE_POSITION);
        check("func set(|): pass", PARAMETER_NAME);
        check("var p: get = rea|", IDENTIFIER, "rea", null);
        check("func f():\n\tif set(v): |", UNKNOWN);
        check("var p: set(v): |", UNKNOWN);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "\n))"})
    void anUnclosedCallInARejectedHeaderStopsAtTheSibling(String suffix) {
        var head = PROPERTY + "set(v): pass\n\tset(f(";
        var source = head + "\n\tget: return 1 " + suffix;
        var result = FACADE.parse(source);
        var variable = assertInstanceOf(VariableDeclaration.class, result.ast().statements().getFirst());
        assertEquals(List.of(PropertyAccessor.Kind.SET, PropertyAccessor.Kind.GET),
                variable.accessors().stream().map(PropertyAccessor::kind).toList());
        assertEquals(suffix.isEmpty() ? 1 : 2, result.diagnostics().size());
        assertDamage(result, "parse.property.duplicate_setter", variable, "variable.property", utf8Range(source, 22, 25));
        if (!suffix.isEmpty()) {
            var closer = result.diagnostics().getLast();
            assertEquals("parse.unexpected_closer", closer.code());
            assertEquals(utf8Range(source, 45, 46), closer.range());
        }
        assertThrows(IllegalStateException.class, () -> FACADE.parseStrict(source));
        assertAll(
                () -> check(head + "|\n\tget: return 1 " + suffix, CALL_ARGUMENT),
                () -> check(head + "\n\tget:| return 1 " + suffix, SUITE_START),
                () -> check(head + "\n\tget: return 1 |" + suffix, UNKNOWN)
        );
    }

    @Test
    void aLexicalErrorEndsTheGapButDoesNotInvalidateTheHeader() {
        var source = PROPERTY + "get: §";
        var result = FACADE.parse(source);
        var variable = assertInstanceOf(VariableDeclaration.class, result.ast().statements().getFirst());
        var getter = assertInstanceOf(PropertyBlockAccessor.class, variable.accessors().getFirst());
        assertEquals(List.of("parse.lexical.error", "parse.syntax.unexpected_token"),
                result.diagnostics().stream().map(AstDiagnostic::code).toList());
        assertDamage(result, "parse.lexical.error", variable, "variable.property", utf8Range(source, 13, 14));
        assertDamage(result, "parse.syntax.unexpected_token", getter, "suite.body", utf8Range(source, 14, 14));
        assertThrows(IllegalStateException.class, () -> FACADE.parseStrict(source));
        check(source + "|", UNKNOWN);
    }

    @Test
    void completionDoesNotRequireAnAccessorNodeOrAnEmptyBlock() {
        var incomplete = PROPERTY + "set(): pass";
        var parsed = FACADE.parse(incomplete);
        var declaration = assertInstanceOf(VariableDeclaration.class, parsed.ast().statements().getFirst());
        assertTrue(declaration.accessors().isEmpty());
        assertEquals(List.of("parse.declaration.missing_name"), parsed.diagnostics().stream().map(AstDiagnostic::code).toList());
        assertThrows(IllegalStateException.class, () -> FACADE.parseStrict(incomplete));

        var valid = PROPERTY + "set(v): \n\t\tpass";
        var variable = assertInstanceOf(VariableDeclaration.class, FACADE.parseStrict(valid).statements().getFirst());
        var setter = assertInstanceOf(PropertyBlockAccessor.class, variable.accessors().getFirst());
        assertEquals(1, setter.body().statements().size());
    }

    @Test
    void missingBodyAndItsDiagnosticHaveDifferentEndpoints() {
        var source = PROPERTY + "set(v): ";
        var result = FACADE.parse(source);
        var variable = assertInstanceOf(VariableDeclaration.class, result.ast().statements().getFirst());
        var setter = assertInstanceOf(PropertyBlockAccessor.class, variable.accessors().getFirst());
        assertEquals(PropertyAccessor.Kind.SET, setter.kind());
        assertTrue(setter.body().statements().isEmpty());
        assertEquals(utf8Range(source, 15, 15), setter.body().range());
        assertEquals(1, result.diagnostics().size());
        assertDamage(result, "parse.syntax.unexpected_token", setter, "suite.body", utf8Range(source, 16, 16));
        assertThrows(IllegalStateException.class, () -> FACADE.parseStrict(source));
    }

    @Test
    void anUnconsumedEqualsIsOutsideTheHeaderButTheInnerCallStillPairs() {
        var stream = anchored(PROPERTY + "set(v = f())");
        var header = positionAt(stream, 11);
        assertEquals(14, stream.effectiveEnd(header));
        assertFalse(stream.isWithinEffectiveEnd(header, 14));
        assertEquals(-1, stream.partner(header));
        assertEquals(-1, stream.partner(positionAt(stream, 19)));
        var open = positionAt(stream, 17);
        var close = positionAt(stream, 18);
        assertEquals(close, stream.partner(open));
        assertEquals(open, stream.partner(close));
    }

    @Test
    void aRejectedInlineHeaderCanPairWithoutOpeningEitherSlot() {
        var marked = "var p: int: get = g, set(|): pass";
        check(marked, UNKNOWN);
        var stream = anchored(marked.replace("|", ""));
        var open = positionAt(stream, 24);
        var close = positionAt(stream, 25);
        assertEquals(close, stream.partner(open));
        assertEquals(open, stream.partner(close));
        assertEquals(25, stream.effectiveEnd(open));
        assertTrue(stream.isWithinEffectiveEnd(open, 25));
        assertNull(stream.cursorGap(open, 25));
        assertNull(stream.cursorGap(positionAt(stream, 26), 27));
    }

    @Test
    void anEarlierReplacementBeatsTheRejectedHeadersUpperBound() {
        var stream = anchored(PROPERTY + "set(v): pass\n\tset(w])");
        var opener = positionAt(stream, 25);
        assertEquals(27, stream.effectiveEnd(opener));
        assertEquals(-1, stream.partner(opener));
        assertEquals(-1, stream.partner(positionAt(stream, 28)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "\n))"})
    void neitherHeaderNorNestedCallCanPairAcrossTheSibling(String suffix) {
        var stream = anchored(PROPERTY + "set(v): pass\n\tset(f(\n\tget: return 1 " + suffix);
        for (var start : List.of(25, 27)) {
            var opener = positionAt(stream, start);
            assertEquals(28, stream.effectiveEnd(opener));
            assertTrue(stream.isWithinEffectiveEnd(opener, 28));
            assertFalse(stream.isWithinEffectiveEnd(opener, 29));
            assertEquals(-1, stream.partner(opener));
        }
        if (!suffix.isEmpty()) {
            assertEquals(-1, stream.partner(positionAt(stream, 45)));
            assertEquals(-1, stream.partner(positionAt(stream, 46)));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"set(v).|", "get().|", "set(v)(|)", "set(v) not |"})
    void parameterListsCannotProduceAnExpression(String tail) {
        check(PROPERTY + tail, UNKNOWN);
    }

    private static CompletionTokenStream anchored(String source) {
        return new CompletionTokenStream(source, new GdScriptParser().parseWithAnchors(source).anchors());
    }

    private static int positionAt(CompletionTokenStream stream, int offset) {
        for (var i = 0; i < stream.entries().size(); i++) {
            var token = stream.entries().get(i).token();
            if (token.startByte() == offset && !CompletionTokenStream.isLayout(token.type())) {
                return i;
            }
        }
        throw new AssertionError("No token at byte " + offset);
    }

    @Test
    void incompleteSetterEndsAtTheLineBreakWithoutHidingTheNextGetter() {
        var source = PROPERTY + "set(\n\tget: ";
        var stream = anchored(source);
        var opener = positionAt(stream, 11);
        assertEquals(-1, stream.partner(opener));
        assertEquals(12, stream.effectiveEnd(opener));
        assertTrue(stream.isWithinEffectiveEnd(opener, 12));
        assertFalse(stream.isWithinEffectiveEnd(opener, 13));
        var gap = stream.cursorGap(positionAt(stream, 17), 19);
        assertNotNull(gap);
        assertEquals(positionAt(stream, 14), gap.owner());
        assertEquals(SUITE_START, gap.kind());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Child", "灯"})
    void onlyAnExpressionOperandTurnsANodePrefixIntoModulo(String name) {
        check(PROPERTY + "set(v %" + name + ".na|", MEMBER_ACCESS, "na", "%" + name);
        check(PROPERTY + "set(v): v % " + name + ".na|", MEMBER_ACCESS, "na", name);
        check(PROPERTY + "set(v): %" + name + ".na|", MEMBER_ACCESS, "na", "%" + name);
    }

    @ParameterizedTest
    @ValueSource(strings = {"v", "match", "when", "PI", "TAU", "NAN", "INF"})
    void onlyTheBindingOccurrenceIsExcludedFromExpressions(String name) {
        var binding = PROPERTY + "set(" + name;
        check(binding + "(|))", UNKNOWN);
        check(binding + ".|)", UNKNOWN);
        check(binding + "|): pass", IDENTIFIER, name, null);
        check(binding + "): " + name + "(|)", CALL_ARGUMENT);
        check(binding + "): " + name + ".|", MEMBER_ACCESS, "", name);
    }

    @Test
    void anAbandonedSiblingCannotSupplyAMemberOrTypePrefix() {
        check(PROPERTY + "oops(a.\n\tge|t: pass", IDENTIFIER, "get", null);
        check(PROPERTY + "oops(a.\n\tse|t(v): pass", IDENTIFIER, "set", null);
        check(PROPERTY + "oops(var x:\n\tge|t: pass", IDENTIFIER, "get", null);
        check(PROPERTY + "oops(foo is\n\tge|t: pass", IDENTIFIER, "get", null);
        check(PROPERTY + "oops(var\n\tget: |", SUITE_START);
    }

    @ParameterizedTest
    @ValueSource(strings = {"oops[", "oops("})
    void anAbandonedSiblingCannotExtendBodyOrArgumentGaps(String broken) {
        var head = PROPERTY + broken + "\n\t";
        check(head + "get: |", SUITE_START);
        check(head + "get:\n\t\t|", UNKNOWN);
        check(head + "get: return 1 |", UNKNOWN);
        check(head + "set(v):\n\t\t|", UNKNOWN);
        check(head + "set(\n\t\t|", UNKNOWN);
        check(head + "get: \\\n\t\t|", SUITE_START);
        check(head + "get: return f(|)", CALL_ARGUMENT);
    }

    @Test
    void typingAndErasingRestoreTheSameSetterSlots() {
        var tail = "set(value): pass";
        var lengths = IntStream.rangeClosed("set(".length(), tail.length()).boxed().toList();
        for (var length : Stream.concat(lengths.stream(), lengths.reversed().stream().skip(1)).toList()) {
            var marked = PROPERTY + tail.substring(0, length) + "|";
            switch (length) {
                case 4 -> check(marked, PARAMETER_NAME);
                case 5, 6, 7, 8, 9 -> check(marked, IDENTIFIER, tail.substring(4, length), null);
                case 10, 16 -> check(marked, UNKNOWN);
                case 11, 12 -> check(marked, SUITE_START);
                case 13, 14, 15 -> check(marked, IDENTIFIER, tail.substring(12, length), null);
                default -> throw new AssertionError(marked);
            }
        }
    }

    @ParameterizedTest
    @Timeout(15)
    @ValueSource(strings = {
            "# 😀\r\n@export var 量: int:\r\n\tset(输入): 量 = 输入\r\n\tget(): return self.量",
            PROPERTY + "set(\n\tget: return f(值)",
            PROPERTY + "set(v): pass\n\tset(f(\n\tget: return 1 \n))",
            PROPERTY + "set(\\\n\t\t值): §\n\tget: \"unfinished"
    })
    void everyUtf8PrefixKeepsRecoveryAndCursorRangesInBounds(String sample) {
        for (var i = 0; i <= sample.length(); i++) {
            if (i < sample.length() && Character.isLowSurrogate(sample.charAt(i))) {
                continue;
            }
            var source = sample.substring(0, i);
            var parsed = new GdScriptParser().parseWithAnchors(source);
            assertEnvelope(parsed.result().ast(), () -> source);
            assertDiagnosticInvariants(source, parsed.result(), () -> source);
            var bytes = source.getBytes(UTF_8);
            var actual = FACADE.parseCompletionContext(source, bytes.length);
            var fallback = CompletionContextAnalyzer.analyze(source, EMPTY_AST, bytes.length, parsed.anchors());
            for (var context : List.of(actual, fallback)) {
                var replacement = context.replaceableRange();
                checkSpan(source, bytes, replacement);
                assertEquals(context.kind() == MEMBER_ACCESS, context.receiverRange() != null, source);
                if (context.receiverRange() != null) {
                    checkSpan(source, bytes, context.receiverRange());
                    assertTrue(context.receiverRange().endByte() <= replacement.startByte(), source);
                }
            }
        }
    }

    private static void checkSpan(String source, byte[] bytes, Range span) {
        assertTrue(0 <= span.startByte() && span.startByte() <= span.endByte() && span.endByte() <= bytes.length, source);
        var start = new String(bytes, 0, span.startByte(), UTF_8).length();
        var end = new String(bytes, 0, span.endByte(), UTF_8).length();
        assertEquals(utf8Range(source, start, end), span, source);
    }

    private static void check(String marked, Kind kind) {
        check(marked, kind, "", null);
    }

    private static void check(String marked, Kind kind, String replacement, String receiver) {
        var cursor = marked.indexOf('|');
        var source = marked.replace("|", "");
        var offset = source.substring(0, cursor).getBytes(UTF_8).length;
        var start = source.lastIndexOf(replacement, cursor);
        assertTrue(start >= 0 && start + replacement.length() >= cursor, marked);
        var receiverStart = receiver == null ? -1 : source.lastIndexOf(receiver, start);
        assertTrue(receiver == null || receiverStart >= 0, marked);
        var expected = new CompletionContext(kind, utf8Range(source, start, start + replacement.length()),
                receiver == null ? null : utf8Range(source, receiverStart, receiverStart + receiver.length()));
        // Removing the AST must not remove the parser's evidence for an unfinished declaration.
        var anchors = new GdScriptParser().parseWithAnchors(source).anchors();
        assertAll(marked,
                () -> assertEquals(expected, FACADE.parseCompletionContext(source, offset)),
                () -> assertEquals(expected, CompletionContextAnalyzer.analyze(source, EMPTY_AST, offset, anchors)));
    }
}
