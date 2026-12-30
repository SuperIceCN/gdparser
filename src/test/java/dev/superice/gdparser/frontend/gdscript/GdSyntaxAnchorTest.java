package dev.superice.gdparser.frontend.gdscript;

import dev.superice.gdparser.frontend.ast.PropertyReferenceAccessor;
import dev.superice.gdparser.frontend.ast.VariableDeclaration;
import dev.superice.gdparser.frontend.gdscript.AccessorParameters.End;
import dev.superice.gdparser.frontend.gdscript.CompletionContext.Kind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import static dev.superice.gdparser.frontend.ast.PropertyAccessor.Kind.GET;
import static dev.superice.gdparser.frontend.ast.PropertyAccessor.Kind.SET;
import static dev.superice.gdparser.frontend.gdscript.GdScriptParserRangeInvariantTest.assertDiagnosticInvariants;
import static dev.superice.gdparser.frontend.gdscript.GdTokenType.COLON;
import static dev.superice.gdparser.frontend.gdscript.GdTokenType.IDENTIFIER;
import static dev.superice.gdparser.frontend.gdscript.GdTokenType.PARENTHESIS_OPEN;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GdSyntaxAnchorTest {
    private static final GdScriptParserFacade FACADE = new GdScriptParserFacade();

    private static final String PROPERTY = "var p:\n\t";

    @Test
    void incompleteParametersCarryTheirActualRecoveryBoundary() {
        checkFacts(PROPERTY + "set(", new AccessorParameters(11, 8, SET, 12, End.EOF));
        checkFacts(PROPERTY + "set(   ", new AccessorParameters(11, 8, SET, 15, End.EOF));
        checkFacts(PROPERTY + "get(", new AccessorParameters(11, 8, GET, 12, End.EOF));
        checkFacts(PROPERTY + "set(): pass", new AccessorParameters(11, 8, SET, 12, End.MATCHED));
        checkFacts(PROPERTY + "set(v]", new AccessorParameters(11, 8, SET, 13, End.REPLACED));
        checkFacts(PROPERTY + "set(v = f())", new AccessorParameters(11, 8, SET, 14, End.RECOVERY));
        checkFacts(PROPERTY + "set(\n\tget: ", new AccessorParameters(11, 8, SET, 12, End.NEWLINE),
                new AccessorBodyColon(17, 14, GET));
        checkFacts(PROPERTY + "get =\n\tset(v): pass", new AccessorParameters(18, 15, SET, 20, End.MATCHED),
                new AccessorBodyColon(21, 15, SET));
    }

    @Test
    void depthRecoverySettlesAtTheDelimiterItActuallyConsumes() {
        // The initializer exhausts the depth budget before the accessor is dispatched.
        var head = "var p = " + "~".repeat(256) + ":\n\tset(v, ";
        var closer = head.length() + 1;
        checkFacts(head + "w): pass", new AccessorParameters(270, 267, SET, closer, End.MATCHED),
                new AccessorBodyColon(closer + 1, 267, SET));
        checkFacts(head + "w]: pass", new AccessorParameters(270, 267, SET, closer, End.REPLACED));
        checkFacts(head + "w", new AccessorParameters(270, 267, SET, closer, End.EOF));
        checkFacts(head + "w\n\tget: pass", new AccessorParameters(270, 267, SET, closer, End.NEWLINE),
                new AccessorBodyColon(280, 277, GET));
        checkFacts(head + "f()", new AccessorParameters(270, 267, SET, head.length() + 3, End.EOF));
    }

    @Test
    void physicalTokensSurviveMissingBodiesAndSharePositionsWithUnrelatedFacts() {
        checkFacts(PROPERTY + "get:", new AccessorBodyColon(11, 8, GET));
        checkFacts(PROPERTY + "get(): ", new AccessorParameters(11, 8, GET, 12, End.MATCHED),
                new AccessorBodyColon(13, 8, GET));
        var source = "# 😀\r\nvar 数量:\r\n\tset(值): ";
        var keyword = source.substring(0, source.indexOf("set")).getBytes(UTF_8).length;
        var open = keyword + 3;
        var params = new AccessorParameters(open, keyword, SET, open + 4, End.MATCHED);
        var body = new AccessorBodyColon(open + 5, keyword, SET);
        checkFacts(source, params, body);
        var hint = new Hint(open, PARENTHESIS_OPEN);
        var mixed = new SyntaxAnchors(List.of(new Hint(keyword, IDENTIFIER), hint, params, body));
        var cursor = mixed.cursor();
        var tokens = FACADE.tokenize(source);
        var paren = tokens.stream().filter(t -> t.startByte() == open && t.type() == PARENTHESIS_OPEN).findFirst().orElseThrow();
        assertEquals(params, cursor.find(paren, AccessorParameters.class));
        assertEquals(hint, cursor.find(paren, Hint.class));
        var offset = source.getBytes(UTF_8).length;
        assertEquals(FACADE.parseCompletionContext(source, offset),
                CompletionContextAnalyzer.analyze(source, FACADE.parse(source).ast(), offset, mixed));
    }

    @Test
    void rejectedHeadsRecordOnlyTheirOwnUpperBound() {
        var inline = "var p: int: get = g, set(): pass";
        var parsed = new GdScriptParser().parseWithAnchors(inline);
        assertEquals(List.of(new AccessorParameters(24, 21, SET, 25, End.REJECTED_LIMIT)), parsed.anchors().facts());
        var variable = assertInstanceOf(VariableDeclaration.class, parsed.result().ast().statements().getFirst());
        assertEquals(1, variable.accessors().size());
        var ref = assertInstanceOf(PropertyReferenceAccessor.class, variable.accessors().getFirst());
        assertEquals(GET, ref.kind());
        assertEquals("g", ref.target().name());
        assertEquals(1, parsed.result().diagnostics().size());
        assertEquals("parse.property.invalid_accessor", parsed.result().diagnostics().getFirst().code());

        var first = new AccessorParameters(11, 8, SET, 13, End.MATCHED);
        var body = new AccessorBodyColon(14, 8, SET);
        var head = PROPERTY + "set(v): pass\n\tset(";
        var limit = new AccessorParameters(25, 22, SET, 28, End.REJECTED_LIMIT);
        checkFacts(head + "w])", first, body, limit);
        checkFacts(head + "f(\n\tget: return 1 ", first, body, limit, new AccessorBodyColon(33, 30, GET));
        checkFacts(head + "w): self.set()", first, body, new AccessorParameters(25, 22, SET, 27, End.REJECTED_LIMIT));
        checkFacts(PROPERTY + "get = read,\n\tset(", new AccessorParameters(24, 21, SET, 25, End.REJECTED_LIMIT));
        checkFacts(PROPERTY + "get: return p\n\tget(): pass", new AccessorBodyColon(11, 8, GET),
                new AccessorParameters(26, 23, GET, 27, End.REJECTED_LIMIT));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "var p: get = read, set = write", "var p: set(v): pass", "var p:\nset(v): pass",
            "func f():\n\tvar p:\n\t\tset(v): pass", "var p = set(1)", "var p:\n\tother(v): pass",
            "var p:\n\tset: pass", "var p:\n\tget = read()"
    })
    void unrelatedOrUndispatchedSyntaxHasNoAnchors(String source) {
        checkFacts(source);
    }

    private static void checkFacts(String source, SyntaxAnchor... expected) {
        var parsed = new GdScriptParser().parseWithAnchors(source);
        assertEquals(List.of(expected), parsed.anchors().facts(), source);
        assertEquals(FACADE.parse(source), parsed.result(), source);
        assertDiagnosticInvariants(source, parsed.result(), () -> source);
    }

    private record Binding(int startByte, GdTokenType tokenType, String name) implements SyntaxAnchor {
    }

    private record Hint(int startByte, GdTokenType tokenType) implements SyntaxAnchor {
    }

    @Test
    void independentCursorsShareFrozenFactsButNotProgress() {
        var builder = new SyntaxAnchors.Builder();
        var slot = builder.reserve();
        var hint = new Hint(0, IDENTIFIER);
        var name = new Binding(0, IDENTIFIER, "量");
        var args = new Hint(3, PARENTHESIS_OPEN);
        builder.add(hint);
        builder.add(args);
        builder.complete(slot, name);
        var anchors = builder.freeze();
        builder.add(new Hint(4, IDENTIFIER));
        assertEquals(List.of(name, hint, args), anchors.facts());
        assertThrows(UnsupportedOperationException.class, () -> anchors.facts().clear());

        var tokens = FACADE.tokenize("量(x)");
        var first = anchors.cursor();
        var second = anchors.cursor();
        assertEquals(args, first.find(tokens.get(1), Hint.class));
        assertNull(first.find(tokens.getFirst(), Hint.class));
        assertEquals(name, second.find(tokens.getFirst(), Binding.class));
        assertEquals(hint, second.find(tokens.getFirst(), Hint.class));
        assertNull(first.find(tokens.get(2), Hint.class));
        assertEquals(args, second.find(tokens.get(1), Hint.class));
    }

    @Test
    void outOfOrderFactsCannotReachAForwardOnlyCursor() {
        assertThrows(IllegalArgumentException.class, () -> {
            var builder = new SyntaxAnchors.Builder();
            builder.add(new Hint(1, PARENTHESIS_OPEN));
            builder.add(new Hint(0, IDENTIFIER));
            builder.freeze();
        });
    }

    @Test
    void oneKindCannotClaimTwoTokenTypesAtTheSameByte() {
        var open = FACADE.tokenize("f(x)").get(1);
        var name = new Binding(1, PARENTHESIS_OPEN, "f");
        var cursor = new SyntaxAnchors(List.of(new Hint(1, COLON), name, new Hint(1, PARENTHESIS_OPEN))).cursor();
        assertNull(cursor.find(open, Hint.class));
        assertEquals(name, cursor.find(open, Binding.class));
    }

    @Test
    void conflictsAndWrongTokensCannotMoveToAnotherSlot() {
        var tokens = FACADE.tokenize("f(x)");
        var open = tokens.get(1);
        var other = new Hint(1, PARENTHESIS_OPEN);
        var facts = new SyntaxAnchors(List.of(new Hint(0, COLON),
                new Binding(1, PARENTHESIS_OPEN, "left"), other, new Binding(1, PARENTHESIS_OPEN, "right")));
        var cursor = facts.cursor();
        assertNull(cursor.find(tokens.getFirst(), Hint.class));
        assertNull(cursor.find(open, Binding.class));
        assertEquals(other, cursor.find(open, Hint.class));
        assertNull(cursor.find(tokens.get(2), Binding.class));
        var result = CompletionContextAnalyzer.analyze("f(x)", FACADE.parse("f(x)").ast(), 2, facts);
        assertEquals(FACADE.parseCompletionContext("f(x)", 2), result);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", "var p:\n\tset(", "var p:\n\tset(v): ", "var p:\n\tget: return p\n\tset(v): p = v",
            "var p:\n\tget: §\n\tset(v): pass", "var p: int: get = g, set(v:\n\tvar leaked = 1\nvar after = 2\n",
            "var p:\n\tget = g,\n\tset(v:\n\t\tvar leaked = 1\nvar after = 2\n",
            "var p:\n\tget: pass\n\tget:\n\t\t@export(func(): @export pass)\nvar after = 1\n",
            "var p:\n\tget:\n\t\tif ready:\n\t\t\tpass\n\t\telif ok: §\n\t\t\tpass\nvar after = 1\n",
            "var p:\r\n\tget:\r\n\t\tif ready:\r\n\t\t\tpass\r\n\t\telif ok: §\r\n\t\t\tpass\r\nvar after = 1\r\n",
            "var p:\n\tset(v): pass\n\tset(f(\n\tget: return 1 \n))"
    })
    void collectingDoesNotChangeTheTreeOrRecovery(String source) {
        var parser = new GdScriptParser();
        var plain = parser.parse(source);
        var collected = parser.parseWithAnchors(source);
        assertEquals(plain, collected.result());
        assertDiagnosticInvariants(source, plain, () -> source);
        assertDiagnosticInvariants(source, collected.result(), () -> source);
        var clean = "var x = set(1)";
        assertEquals(FACADE.parse(clean), parser.parse(clean));
        assertTrue(parser.parseWithAnchors(clean).anchors().facts().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(ints = {256, 512, 1024, 2048})
    @Timeout(15)
    void anchorWorkStaysLinearAcrossProperties(int count) {
        checkWork(count, "set(| v): pass\n\tget: return 1", 3, Kind.PARAMETER_NAME);
        checkWork(count, "set(\n\tget:| return 1", 2, Kind.SUITE_START);
        checkWork(count, "set(v): pass\n\tset(| f(\n\tget: return 1", 4, Kind.UNKNOWN);
        checkWork(count, "get(): return obj.get(|)\n\tset(v): obj.set(f(v))", 4, Kind.CALL_ARGUMENT);
    }

    private static void checkWork(int count, String marked, int factsPerProperty, Kind expected) {
        var body = marked.replace("|", "");
        var input = new StringBuilder();
        for (var i = 0; i < count; i++) {
            input.append("var p").append(i).append(":\n\t").append(body).append('\n');
        }
        var source = input.toString();
        var offset = source.lastIndexOf(body) + marked.indexOf('|');
        var parser = new GdScriptParser();
        var parsed = parser.parseWithAnchors(source);
        var anchors = parsed.anchors();
        var facts = count * factsPerProperty;
        assertEquals(count, parsed.result().ast().statements().size(), marked);
        assertEquals(facts, anchors.facts().size(), marked);
        assertTrue(anchors.collectionSteps() >= facts && anchors.collectionSteps() <= 2L * facts, marked);
        assertTrue(anchors.freezeSteps() <= 2L * facts, marked);
        assertTrue(parser.bracketOracleScanCount() <= 1, marked);

        var stream = new CompletionTokenStream(source, anchors);
        var analyzer = new CompletionContextAnalyzer(stream, parsed.result().ast(), offset);
        var context = analyzer.analyze();
        assertEquals(expected, context.kind(), marked);
        assertEquals(offset, context.replaceableRange().startByte(), marked);
        assertEquals(offset, context.replaceableRange().endByte(), marked);
        assertEquals(context, FACADE.parseCompletionContext(source, offset), marked);
        assertEquals(context, analyzer.analyze(), marked);
        // Each fact can match once and expire once. Each token can stop at one future fact.
        var steps = stream.anchorScanSteps();
        assertTrue(steps >= facts && steps <= 2L * facts + stream.entries().size(),
                () -> marked + ": " + steps + " visits for " + facts + " facts");
        assertTrue(stream.oracleScanCount() <= 1, marked);
    }

    @Test
    @Timeout(15)
    void concurrentCallsDoNotShareClassificationState() throws Exception {
        var sources = List.of("var p:\n\tset(", "var p:\n\tget(", "var p = set(", "func f():\n\tset(", "var p:\n\tget: ");
        var expected = sources.stream().map(s -> FACADE.parseCompletionContext(s, s.length())).toList();
        try (var pool = Executors.newFixedThreadPool(8)) {
            var calls = IntStream.range(0, 100).<Callable<CompletionContext>>mapToObj(i -> () -> {
                var source = sources.get(i % sources.size());
                return FACADE.parseCompletionContext(source, source.length());
            }).toList();
            var results = pool.invokeAll(calls);
            for (var i = 0; i < results.size(); i++) {
                assertEquals(expected.get(i % sources.size()), results.get(i).get());
            }
        }
    }
}
