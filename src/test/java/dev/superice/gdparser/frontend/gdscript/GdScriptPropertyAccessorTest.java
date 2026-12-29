package dev.superice.gdparser.frontend.gdscript;

import dev.superice.gdparser.frontend.ast.AnnotationStatement;
import dev.superice.gdparser.frontend.ast.ASTNodeHandler;
import dev.superice.gdparser.frontend.ast.ASTWalker;
import dev.superice.gdparser.frontend.ast.AssignmentExpression;
import dev.superice.gdparser.frontend.ast.AstDiagnostic;
import dev.superice.gdparser.frontend.ast.AstMappingResult;
import dev.superice.gdparser.frontend.ast.AttributeExpression;
import dev.superice.gdparser.frontend.ast.ClassDeclaration;
import dev.superice.gdparser.frontend.ast.CommentStatement;
import dev.superice.gdparser.frontend.ast.ExpressionStatement;
import dev.superice.gdparser.frontend.ast.FunctionDeclaration;
import dev.superice.gdparser.frontend.ast.FrontendASTTraversalDirective;
import dev.superice.gdparser.frontend.ast.IdentifierExpression;
import dev.superice.gdparser.frontend.ast.IfStatement;
import dev.superice.gdparser.frontend.ast.LambdaExpression;
import dev.superice.gdparser.frontend.ast.LiteralExpression;
import dev.superice.gdparser.frontend.ast.MatchStatement;
import dev.superice.gdparser.frontend.ast.MissingAttributeStep;
import dev.superice.gdparser.frontend.ast.Node;
import dev.superice.gdparser.frontend.ast.PassStatement;
import dev.superice.gdparser.frontend.ast.PropertyAccessor;
import dev.superice.gdparser.frontend.ast.PropertyBlockAccessor;
import dev.superice.gdparser.frontend.ast.PropertyReferenceAccessor;
import dev.superice.gdparser.frontend.ast.RegionDirectiveStatement;
import dev.superice.gdparser.frontend.ast.ReturnStatement;
import dev.superice.gdparser.frontend.ast.SourceFile;
import dev.superice.gdparser.frontend.ast.VariableDeclaration;
import dev.superice.gdparser.frontend.serialize.AstSexprDeserializer;
import dev.superice.gdparser.frontend.serialize.AstSexprSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;

import static dev.superice.gdparser.frontend.ast.PropertyAccessor.Kind.GET;
import static dev.superice.gdparser.frontend.ast.PropertyAccessor.Kind.SET;
import static dev.superice.gdparser.frontend.gdscript.GdScriptParserErrorRecoveryTest.assertDamage;
import static dev.superice.gdparser.frontend.gdscript.GdScriptParserErrorRecoveryTest.utf8Range;
import static org.junit.jupiter.api.Assertions.*;

class GdScriptPropertyAccessorTest {
    private final GdScriptParserFacade facade = new GdScriptParserFacade();

    private SourceFile clean(String source) {
        var result = facade.parse(source);
        assertEquals(List.of(), result.diagnostics(), source);
        assertEquals(result.ast(), facade.parseStrict(source));
        GdScriptParserRangeInvariantTest.assertEnvelope(result.ast(), () -> source);
        return result.ast();
    }

    private AstMappingResult invalid(String source, String... codes) {
        var result = facade.parse(source);
        assertEquals(List.of(codes), result.diagnostics().stream().map(AstDiagnostic::code).toList(), source);
        assertThrows(IllegalStateException.class, () -> facade.parseStrict(source));
        GdScriptParserRangeInvariantTest.assertEnvelope(result.ast(), () -> source);
        GdScriptParserRangeInvariantTest.assertDiagnosticInvariants(source, result, () -> source);
        return result;
    }

    private VariableDeclaration damaged(String declaration, String... codes) {
        var result = invalid(declaration + "\nvar after = 1\n", codes);
        var statements = result.ast().statements();
        assertEquals(2, statements.size());
        assertEquals("after", assertInstanceOf(VariableDeclaration.class, statements.getLast()).name());
        var prop = assertInstanceOf(VariableDeclaration.class, statements.getFirst());
        for (var diagnostic : result.diagnostics()) {
            assertSame(prop, diagnostic.recovery().owner());
            assertEquals(DiagnosticCodes.STATEMENT_TRAILING.equals(diagnostic.code())
                    ? "statement.trailing" : "variable.property", diagnostic.recovery().facet());
        }
        return prop;
    }

    private static List<String> targets(VariableDeclaration property) {
        return property.accessors().stream().map(a ->
                assertInstanceOf(PropertyReferenceAccessor.class, a).target().name()).toList();
    }

    private static PropertyBlockAccessor block(VariableDeclaration property, PropertyAccessor.Kind kind) {
        var accessor = property.accessors().stream().filter(a -> a.kind() == kind).findFirst().orElseThrow();
        return assertInstanceOf(PropertyBlockAccessor.class, accessor);
    }

    @Test
    void nestedStaticPropertyRetainsLambdaMatchAndLocalScopes() {
        for (var newline : List.of("\n", "\r\n")) {
            var source = """
                    # 中文
                    class A:
                    \tstatic var 数量 := 0:
                    \t\tset(值):
                    \t\t\tvar cb = func(): return 值
                    \t\t\tmatch cb():
                    \t\t\t\t_: 数量 = 值
                    \t\tget(): return 数量
                    \tvar ok = 1""".replace("\n", newline);
            var tree = clean(source);
            var members = assertInstanceOf(ClassDeclaration.class, tree.statements().getLast()).body().statements();
            assertEquals(2, members.size());
            var property = assertInstanceOf(VariableDeclaration.class, members.getFirst());
            assertTrue(property.isStatic());
            assertEquals("数量", property.name());
            assertEquals(":=", property.type().sourceText());
            var setter = block(property, SET);
            var start = source.indexOf('值');
            assertEquals(utf8Range(source, start, start + 1), setter.parameter().range());
            assertEquals("值", setter.parameter().name());
            var statements = setter.body().statements();
            assertEquals(2, statements.size());
            var local = assertInstanceOf(VariableDeclaration.class, statements.getFirst());
            assertEquals("cb", local.name());
            assertTrue(local.accessors().isEmpty());
            var lambda = assertInstanceOf(LambdaExpression.class, local.value());
            var ret = assertInstanceOf(ReturnStatement.class, lambda.body().statements().getFirst());
            assertEquals("值", assertInstanceOf(IdentifierExpression.class, ret.value()).name());
            var match = assertInstanceOf(MatchStatement.class, statements.getLast());
            var write = assertInstanceOf(ExpressionStatement.class, match.sections().getFirst().body().statements().getFirst());
            assertInstanceOf(AssignmentExpression.class, write.expression());
            assertInstanceOf(ReturnStatement.class, block(property, GET).body().statements().getFirst());
            assertEquals("ok", assertInstanceOf(VariableDeclaration.class, members.getLast()).name());
        }
    }

    @Test
    void commentsRegionsAndValidDirectivesStayInTheirOwnSuites() {
        var tree = clean("""
                var p:
                    get: # header
                        #region demo
                        return 1 # tail
                        #endregion
                    # between
                    set(v):
                        @warning_ignore("unused_variable")
                        @warning_ignore_start("unreachable_code")
                        pass
                        @warning_ignore_restore("unreachable_code")
                # outer
                var after = 1
                """);
        assertEquals(3, tree.statements().size());
        var p = assertInstanceOf(VariableDeclaration.class, tree.statements().getFirst());
        var getter = block(p, GET).body().statements();
        assertEquals(4, getter.size());
        assertEquals("demo", assertInstanceOf(RegionDirectiveStatement.class, getter.getFirst()).label());
        assertInstanceOf(ReturnStatement.class, getter.get(1));
        assertEquals("# tail", assertInstanceOf(CommentStatement.class, getter.get(2)).text());
        assertEquals("end", assertInstanceOf(RegionDirectiveStatement.class, getter.getLast()).directive());
        var setter = block(p, SET).body().statements();
        assertEquals(4, setter.size());
        assertInstanceOf(PassStatement.class, setter.get(2));
        assertEquals(List.of("warning_ignore", "warning_ignore_start", "warning_ignore_restore"),
                setter.stream().filter(AnnotationStatement.class::isInstance)
                        .map(AnnotationStatement.class::cast).map(AnnotationStatement::name).toList());
        assertTrue(p.recoveryAnnotations().isEmpty());
        assertEquals("# outer", assertInstanceOf(CommentStatement.class, tree.statements().get(1)).text());
    }

    @Test
    void recoveredAnnotationLeavesItsTrailingCommentInTheGetter() {
        for (var annotation : List.of("@warning_ignore_restore(\"missing\")", "@export", "@warning_ignore(\"x\")")) {
            var code = switch (annotation) {
                case "@export" -> DiagnosticCodes.ANNOTATION_INVALID_LEVEL;
                case "@warning_ignore(\"x\")" -> DiagnosticCodes.ANNOTATION_DANGLING;
                default -> DiagnosticCodes.SYNTAX_UNEXPECTED_TOKEN;
            };
            var source = "var p:\n\tget:\n\t\t" + annotation + " # tail\n# outer\nvar after = 1\n";
            var result = invalid(source, code);
            var statements = result.ast().statements();
            assertEquals(3, statements.size());
            var p = assertInstanceOf(VariableDeclaration.class, statements.getFirst());
            assertEquals(1, p.recoveryAnnotations().size());
            assertDamage(result, code, p, "variable.property", p.recoveryAnnotations().getFirst().range());
            var get = block(p, GET);
            assertEquals(1, get.body().statements().size());
            var comment = assertInstanceOf(CommentStatement.class, get.body().statements().getFirst());
            assertEquals("# tail", comment.text());
            assertEquals(utf8Range(source, source.indexOf('#'), source.indexOf("\n# outer")), comment.range());
            assertEquals(comment.range().endByte(), get.range().endByte());
            assertEquals("# outer", assertInstanceOf(CommentStatement.class, statements.get(1)).text());
            assertEquals("after", assertInstanceOf(VariableDeclaration.class, statements.getLast()).name());
        }
    }

    @Test
    void brokenDirectiveDelimitersDoNotActivateTheWarningOrPublishTheDirective() {
        var start = "@warning_ignore_start(\"unused_variable\"";
        for (var closer : List.of("", "]")) {
            var source = "var p:\n\tget:\n\t\t" + start + closer + "\n\t\t" + start
                    + ")\n\t\tpass\n\tset(v): pass\nvar after = 1\n";
            var code = closer.isEmpty() ? DiagnosticCodes.MISSING_CLOSER_ANNOTATION : DiagnosticCodes.MISMATCHED_CLOSER_ANNOTATION;
            var result = invalid(source, code);
            var p = assertInstanceOf(VariableDeclaration.class, result.ast().statements().getFirst());
            assertEquals(1, p.recoveryAnnotations().size());
            var broken = p.recoveryAnnotations().getFirst();
            assertDamage(result, code, broken, "annotation.arguments", utf8Range(source, 54, 54 + closer.length()));
            var statements = block(p, GET).body().statements();
            assertEquals(2, statements.size());
            var valid = assertInstanceOf(AnnotationStatement.class, statements.getFirst());
            assertEquals("warning_ignore_start", valid.name());
            assertEquals(source.lastIndexOf('@'), valid.range().startByte());
            assertInstanceOf(PassStatement.class, statements.getLast());
            assertInstanceOf(PassStatement.class, block(p, SET).body().statements().getFirst());
            assertEquals("after", assertInstanceOf(VariableDeclaration.class, result.ast().statements().getLast()).name());
        }
    }

    @Test
    void damagedWarningRegionsNeverChangeTheNextDirectivesState() {
        var start = "@warning_ignore_start(\"unused_variable\"";
        var restore = "@warning_ignore_restore(\"unused_variable\"";
        for (var directive : List.of(start, restore)) {
            var before = directive.equals(start) ? "" : start + ")\n\t\t";
            for (var suffix : List.of(" §)", ") §", ", 1)", ", \"UNUSED_VARIABLE\")", ") pass")) {
                var source = "var p:\n\tget:\n\t\t" + before + directive + suffix + "\n\t\t" + directive
                        + ")\n\t\tpass\nvar after = 1\n";
                var code = suffix.contains("§") ? DiagnosticCodes.LEXICAL_ERROR : DiagnosticCodes.SYNTAX_UNEXPECTED_TOKEN;
                var result = invalid(source, code);
                var p = assertInstanceOf(VariableDeclaration.class, result.ast().statements().getFirst());
                assertEquals(1, p.recoveryAnnotations().size());
                var broken = p.recoveryAnnotations().getFirst();
                assertEquals(source.indexOf(directive), broken.range().startByte());
                var link = result.diagnostics().getFirst().recovery();
                var argumentError = suffix.equals(" §)");
                assertSame(argumentError ? broken : p, link.owner());
                assertEquals(argumentError ? "annotation.arguments" : "variable.property", link.facet());
                var published = block(p, GET).body().statements().stream()
                        .filter(AnnotationStatement.class::isInstance).toList();
                assertEquals(before.isEmpty() ? 1 : 2, published.size());
                assertEquals(utf8Range(source, source.lastIndexOf('@'), source.indexOf("\n\t\tpass")),
                        published.getLast().range());
                assertEquals("after", assertInstanceOf(VariableDeclaration.class, result.ast().statements().getLast()).name());
            }
        }
        clean("var p:\n\tget:\n\t\t" + start + ", \"unreachable_code\")\n\t\tpass\n\t\t"
                + restore + ", \"UNREACHABLE_CODE\")\n");
    }

    @Test
    void annotationArgumentLambdasNeverDuplicateTheVariablesRecoveryChildren() {
        for (var first : List.of("", "\tget: pass\n")) {
            for (var newline : List.of("\n", "\r\n")) {
                var source = ("# 中文\nvar p:\n" + first + "\tget:\n\t\t@export(func(): @export pass)\nvar after = 1\n")
                        .replace("\n", newline);
                var level = DiagnosticCodes.ANNOTATION_INVALID_LEVEL;
                var result = first.isEmpty() ? invalid(source, level, level)
                        : invalid(source, DiagnosticCodes.PROPERTY_DUPLICATE_GETTER, level, level);
                var original = assertInstanceOf(VariableDeclaration.class, result.ast().statements().get(1));
                for (var diagnostic : result.diagnostics()) {
                    assertSame(original, diagnostic.recovery().owner());
                    assertEquals("variable.property", diagnostic.recovery().facet());
                }
                var writer = new AstSexprSerializer();
                var reader = new AstSexprDeserializer();
                for (var tree : List.of(result.ast(), reader.deserialize(writer.serialize(result.ast())),
                        reader.deserialize(writer.serializePretty(result.ast())))) {
                    var p = assertInstanceOf(VariableDeclaration.class, tree.statements().get(1));
                    assertEquals(1, p.accessors().size());
                    var getter = block(p, GET);
                    if (first.isEmpty()) {
                        assertTrue(getter.body().statements().isEmpty());
                    } else {
                        assertInstanceOf(PassStatement.class, getter.body().statements().getFirst());
                    }
                    var visited = new ArrayList<AnnotationStatement>();
                    new ASTWalker(new ASTNodeHandler() {
                        @Override
                        public FrontendASTTraversalDirective handleAnnotationStatement(AnnotationStatement node) {
                            visited.add(node);
                            return FrontendASTTraversalDirective.CONTINUE;
                        }
                    }).walk(tree);
                    assertEquals(List.of(utf8Range(source, source.indexOf('@'), source.lastIndexOf(')') + 1),
                                    utf8Range(source, source.lastIndexOf('@'), source.lastIndexOf('@') + 7)),
                            visited.stream().map(Node::range).toList());
                    assertEquals(visited, p.recoveryAnnotations());
                    var lambda = assertInstanceOf(LambdaExpression.class, visited.getFirst().arguments().getFirst());
                    assertEquals(1, lambda.body().statements().size());
                    assertInstanceOf(PassStatement.class, lambda.body().statements().getFirst());
                    assertEquals("after", assertInstanceOf(VariableDeclaration.class, tree.statements().getLast()).name());
                }
            }
        }
    }

    @Test
    void nestedRecoveryAnnotationBelongsOnlyToTheVariable() {
        var property = damaged("var p:\n\tget:\n\t\tif ready:\n\t\t\t@export\n\t\t\tpass\n\tset(v): pass",
                DiagnosticCodes.ANNOTATION_INVALID_LEVEL);
        assertEquals(1, property.recoveryAnnotations().size());
        var branch = assertInstanceOf(IfStatement.class, block(property, GET).body().statements().getFirst());
        assertEquals(1, branch.body().statements().size());
        assertInstanceOf(PassStatement.class, branch.body().statements().getFirst());
        assertInstanceOf(PassStatement.class, block(property, SET).body().statements().getFirst());
    }

    @Test
    void onlyCompleteIndentedCodeHeadersPublishBodies() {
        assertTrue(damaged("var p: get: return 1", DiagnosticCodes.PROPERTY_INVALID_ACCESSOR).accessors().isEmpty());
        assertTrue(damaged("var p:\n\tset: pass", DiagnosticCodes.PROPERTY_INVALID_ACCESSOR,
                DiagnosticCodes.DECLARATION_MISSING_NAME).accessors().isEmpty());
        var missing = damaged("var p:\n\tget =\n\tset(v): pass", DiagnosticCodes.PROPERTY_INVALID_ACCESSOR);
        assertEquals(List.of(block(missing, SET)), missing.accessors());
        assertEquals(List.of("g"), targets(damaged("var p:\n\tset(v\n\tget = g,\n\tset = s",
                DiagnosticCodes.MISSING_CLOSER_PARAMETER_LIST, DiagnosticCodes.PROPERTY_INVALID_ACCESSOR,
                DiagnosticCodes.SYNTAX_UNEXPECTED_TOKEN, DiagnosticCodes.PROPERTY_DUPLICATE_SETTER)));
        for (var head : List.of("get", "get()")) {
            var p = assertInstanceOf(VariableDeclaration.class, clean("var p:\n\t" + head + ": return 1; pass").statements().getFirst());
            var body = block(p, GET).body().statements();
            assertEquals(2, body.size());
            assertInstanceOf(ReturnStatement.class, body.getFirst());
            assertInstanceOf(PassStatement.class, body.getLast());
        }
    }

    @Test
    void localDiagnosticsFollowTheSameDamagedBodyOnlyWhenItSurvives() {
        for (var prefix : List.of("", "# 中文\r\n")) {
            for (var first : List.of("", "\tget:\n\t\tpass\n")) {
                var source = prefix + ("var p:\n" + first + "\tget:\n\t\tvar = 1\n\t\tvar y = [1 2]\n"
                        + "\tset(v): pass\nvar after = 1\n").replace("\n", prefix.isEmpty() ? "\n" : "\r\n");
                var name = DiagnosticCodes.DECLARATION_MISSING_NAME;
                var comma = DiagnosticCodes.MISSING_SEPARATOR_COMMA;
                var duplicate = DiagnosticCodes.PROPERTY_DUPLICATE_GETTER;
                var result = first.isEmpty() ? invalid(source, name, comma) : invalid(source, duplicate, name, comma);
                var statements = result.ast().statements();
                var p = assertInstanceOf(VariableDeclaration.class, statements.get(prefix.isEmpty() ? 0 : 1));
                var locals = block(p, GET).body().statements();
                var start = source.indexOf("var =");
                var gap = source.indexOf(" 2]");
                if (first.isEmpty()) {
                    assertEquals(2, locals.size());
                    assertDamage(result, name, assertInstanceOf(VariableDeclaration.class, locals.getFirst()),
                            "declaration.name", utf8Range(source, start, start + 3));
                    assertDamage(result, comma, assertInstanceOf(VariableDeclaration.class, locals.getLast()),
                            "variable.initializer", utf8Range(source, gap, gap));
                } else {
                    assertEquals(1, locals.size());
                    assertInstanceOf(PassStatement.class, locals.getFirst());
                    var rejected = source.lastIndexOf("get:");
                    assertDamage(result, duplicate, p, "variable.property", utf8Range(source, rejected, rejected + 3));
                    assertDamage(result, name, p, "variable.property", utf8Range(source, start, start + 3));
                    assertDamage(result, comma, p, "variable.property", utf8Range(source, gap, gap));
                }
                assertInstanceOf(PassStatement.class, block(p, SET).body().statements().getFirst());
                assertEquals("after", assertInstanceOf(VariableDeclaration.class, statements.getLast()).name());
            }
        }
    }

    @Test
    void orphanClosersAndFailedExpressionsPreferTheNearestSurvivingSuite() {
        for (var body : List.of(")\n\t\tpass", "pass\n\t\t)", "pass )", "if true:\n\t\t\t)\n\t\t\tpass", "$foo//\n\t\tpass")) {
            var source = "var p:\n\tget:\n\t\t" + body + "\n\tset(v): pass\nvar after = 1\n";
            var code = body.startsWith("$") ? DiagnosticCodes.NODE_PATH_INVALID : DiagnosticCodes.UNEXPECTED_CLOSER;
            var result = invalid(source, code);
            var p = assertInstanceOf(VariableDeclaration.class, result.ast().statements().getFirst());
            var get = block(p, GET);
            var trailing = body.equals("pass )");
            var owner = trailing || body.startsWith("if") ? get.body().statements().getFirst() : get;
            var offset = body.startsWith("$") ? source.lastIndexOf('/') : source.indexOf(')');
            assertDamage(result, code, owner, trailing ? "statement.trailing" : "suite.body",
                    utf8Range(source, offset, offset + 1));
            assertEquals("after", assertInstanceOf(VariableDeclaration.class, result.ast().statements().getLast()).name());
            var rejected = damaged("var p:\n\tget: pass\n\tget:\n\t\t" + body + "\n\tset(v): pass",
                    DiagnosticCodes.PROPERTY_DUPLICATE_GETTER, code);
            assertEquals(2, rejected.accessors().size());
        }
    }

    @Test
    void droppedLambdaDefaultInAccessorFallsBackToTheEnclosingLambdaSignature() {
        var source = "var p:\n\tget:\n\t\tvar cb = func(x, x = func(): return =3): pass\nvar after = 1\n";
        var result = invalid(source, DiagnosticCodes.SLOT_RETURN_VALUE, DiagnosticCodes.SIGNATURE_DUPLICATE_PARAMETER);
        var p = assertInstanceOf(VariableDeclaration.class, result.ast().statements().getFirst());
        var cb = assertInstanceOf(VariableDeclaration.class, block(p, GET).body().statements().getFirst());
        var lambda = assertInstanceOf(LambdaExpression.class, cb.value());
        assertEquals(1, lambda.parameters().size());
        for (var diagnostic : result.diagnostics()) {
            assertSame(lambda, diagnostic.recovery().owner());
            assertEquals("function.signature", diagnostic.recovery().facet());
        }
        assertEquals("after", assertInstanceOf(VariableDeclaration.class, result.ast().statements().getLast()).name());
    }

    @Test
    void missingSuiteAtEofEndsAtTheColonEvenWithAFinalNewline() {
        for (var end : List.of("", "\n", "\r\n")) {
            var source = "var p:\n\tget:" + end;
            var result = invalid(source, DiagnosticCodes.SYNTAX_UNEXPECTED_TOKEN);
            var get = block(assertInstanceOf(VariableDeclaration.class, result.ast().statements().getFirst()), GET);
            assertEquals(utf8Range(source, 8, 12), get.range());
            assertEquals(utf8Range(source, 12, 12), get.body().range());
            // The layout diagnostic spans the LF token, not the CR or the empty block.
            var newline = end.isEmpty() ? source.length() : source.lastIndexOf('\n');
            assertDamage(result, DiagnosticCodes.SYNTAX_UNEXPECTED_TOKEN, get, "suite.body",
                    utf8Range(source, newline, source.length()));
        }
    }

    @Test
    void missingBodyAndBrokenReturnKeepTheNextSetter() {
        for (var body : List.of("", "\t\treturn a.\n")) {
            var source = "var p:\n\tget:\n" + body + "\tset(v): pass\nvar after = 1\n";
            var result = invalid(source, body.isEmpty() ? DiagnosticCodes.SYNTAX_UNEXPECTED_TOKEN
                    : DiagnosticCodes.ATTRIBUTE_MISSING_NAME);
            var p = assertInstanceOf(VariableDeclaration.class, result.ast().statements().getFirst());
            var getter = block(p, GET);
            var link = result.diagnostics().getFirst().recovery();
            if (body.isEmpty()) {
                assertTrue(getter.body().statements().isEmpty());
                assertSame(getter, link.owner());
                assertEquals("suite.body", link.facet());
            } else {
                assertEquals(utf8Range(source, 23, 24), result.diagnostics().getFirst().range());
                var ret = assertInstanceOf(ReturnStatement.class, getter.body().statements().getFirst());
                assertInstanceOf(MissingAttributeStep.class, assertInstanceOf(AttributeExpression.class, ret.value()).steps().getLast());
                assertSame(ret, link.owner());
                assertEquals("return.value", link.facet());
            }
            assertInstanceOf(PassStatement.class, block(p, SET).body().statements().getFirst());
            assertEquals("after", assertInstanceOf(VariableDeclaration.class, result.ast().statements().getLast()).name());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"\n", "\r\n"})
    void nestedHeaderLexicalDamageUsesTheSurvivingElif(String newline) {
        var original = "var p:\n\tget:\n\t\tif ready:\n\t\t\tpass\n\t\telif ok: §\n\t\t\tpass\nvar after = 1\n";
        for (var candidate : List.of(original, original.replace("ok: §", "ok:").replace("get:", "get: §"),
                original.replace("get:", "get: pass\n\tget:"))) {
            var source = candidate.replace("\n", newline);
            var discarded = candidate.contains("get: pass");
            var result = discarded ? invalid(source, DiagnosticCodes.PROPERTY_DUPLICATE_GETTER, DiagnosticCodes.LEXICAL_ERROR)
                    : invalid(source, DiagnosticCodes.LEXICAL_ERROR);
            var p = assertInstanceOf(VariableDeclaration.class, result.ast().statements().getFirst());
            var diagnostic = result.diagnostics().getLast();
            assertEquals(utf8Range(source, source.indexOf('§'), source.indexOf('§') + 1), diagnostic.range());
            if (discarded || source.contains("get: §")) {
                assertSame(p, diagnostic.recovery().owner());
                assertEquals("variable.property", diagnostic.recovery().facet());
            } else {
                var branch = assertInstanceOf(IfStatement.class, block(p, GET).body().statements().getFirst());
                assertSame(branch.elifClauses().getFirst(), diagnostic.recovery().owner());
                assertEquals("suite.body", diagnostic.recovery().facet());
            }
            assertEquals("after", assertInstanceOf(VariableDeclaration.class, result.ast().statements().getLast()).name());
        }
        clean(original.replace(" §", "").replace("\n", newline));
    }

    @Test
    @Timeout(5)
    void breakerInsideARecoveryArgumentKeepsItsLambdaEvenInADuplicateGetter() {
        for (var first : List.of("", "\tget: pass\n")) {
            var source = "var p:\n" + first + "\tget:\n\t\t@export(func():\n" + "\t\t\tvar\n".repeat(102)
                    + "\t\t\tpass)\n\tset(v): pass\nvar after = 1\n";
            var result = facade.parse(source);
            GdScriptParserRangeInvariantTest.assertDiagnosticInvariants(source, result, () -> source);
            var p = assertInstanceOf(VariableDeclaration.class, result.ast().statements().getFirst());
            assertEquals(2, p.accessors().size());
            var annotation = p.recoveryAnnotations().getFirst();
            var lambda = assertInstanceOf(LambdaExpression.class, annotation.arguments().getFirst());
            var newline = source.lastIndexOf("\n\t\t\tpass)");
            assertDamage(result, DiagnosticCodes.STATEMENT_TOO_MANY_ERRORS, lambda, "suite.body",
                    utf8Range(source, newline, newline + 1));
            assertEquals("after", assertInstanceOf(VariableDeclaration.class, result.ast().statements().getLast()).name());
            assertThrows(IllegalStateException.class, () -> facade.parseStrict(source));
        }
    }

    @Test
    @Timeout(5)
    void breakerTargetsOnlySurvivingSuitesAndResetsBetweenParses() {
        var parser = new GdScriptParser();
        for (var header : List.of("get:\n", "get:\n\t\tif true:\n", "get: pass\n\tget:\n")) {
            var nested = header.contains("if");
            var source = "var p:\n\t" + header + (nested ? "\t\t\t, +\n" : "\t\t, +\n").repeat(105) + "var after = 1\n";
            var result = parser.parse(source);
            GdScriptParserRangeInvariantTest.assertDiagnosticInvariants(source, result, () -> source);
            var property = assertInstanceOf(VariableDeclaration.class, result.ast().statements().getFirst());
            var getter = block(property, GET);
            var discarded = header.contains("get: pass");
            var diagnostics = result.diagnostics();
            assertEquals(discarded ? 104 : 103, diagnostics.size());
            if (discarded) {
                assertEquals(DiagnosticCodes.PROPERTY_DUPLICATE_GETTER, diagnostics.getFirst().code());
                assertDamage(result, DiagnosticCodes.PROPERTY_DUPLICATE_GETTER, property, "variable.property",
                        utf8Range(source, 19, 22));
            }
            var comma = source.indexOf(',');
            for (var i = 0; i < 102; i++) {
                var diagnostic = diagnostics.get(i + (discarded ? 1 : 0));
                assertEquals(DiagnosticCodes.SYNTAX_UNEXPECTED_TOKEN, diagnostic.code());
                assertEquals(utf8Range(source, comma, comma + 1), diagnostic.range());
                if (i < 101) {
                    comma = source.indexOf(',', comma + 1);
                }
            }
            var breaker = diagnostics.getLast();
            assertEquals(DiagnosticCodes.STATEMENT_TOO_MANY_ERRORS, breaker.code());
            assertEquals(utf8Range(source, comma + 3, comma + 4), breaker.range());
            var link = breaker.recovery();
            if (discarded) {
                assertNull(link);
            } else {
                Node owner = nested ? assertInstanceOf(IfStatement.class, getter.body().statements().getFirst()) : getter;
                assertSame(owner, link.owner());
                assertEquals("suite.body", link.facet());
            }
            assertEquals("after", assertInstanceOf(VariableDeclaration.class, result.ast().statements().getLast()).name());
            assertThrows(IllegalStateException.class, () -> facade.parseStrict(source));
            var healthy = "var p:\n\tset(v): p = v\n\tget: return p";
            assertEquals(facade.parse(healthy), parser.parse(healthy));
        }
    }

    @Test
    void setterBeforeGetterKeepsTheParameterAndBothBodies() {
        for (var newline : List.of("\n", "\r\n")) {
            for (var prefix : List.of("", "# 中文 🌱\n")) {
                var source = (prefix + "var p:\n\tset(v): p = v\n\tget(): return p\nvar after = 1\n")
                        .replace("\n", newline);
                var statements = clean(source).statements();
                var property = assertInstanceOf(VariableDeclaration.class, statements.get(prefix.isEmpty() ? 0 : 1));
                assertEquals(2, property.accessors().size());
                var set = assertInstanceOf(PropertyBlockAccessor.class, property.accessors().getFirst());
                var get = assertInstanceOf(PropertyBlockAccessor.class, property.accessors().getLast());
                assertEquals(SET, set.kind());
                assertEquals(GET, get.kind());
                assertNull(get.parameter());
                var setter = source.indexOf("set(");
                var write = source.indexOf("p = v");
                var read = source.indexOf("return p");
                assertEquals(utf8Range(source, setter, write + 5), set.range());
                assertEquals(utf8Range(source, setter + 4, setter + 5), set.parameter().range());
                assertEquals("v", set.parameter().name());
                assertEquals(utf8Range(source, write, write + 5), set.body().range());
                var statement = assertInstanceOf(ExpressionStatement.class, set.body().statements().getFirst());
                var assignment = assertInstanceOf(AssignmentExpression.class, statement.expression());
                assertEquals("p", assertInstanceOf(IdentifierExpression.class, assignment.left()).name());
                assertEquals("v", assertInstanceOf(IdentifierExpression.class, assignment.right()).name());
                assertEquals(utf8Range(source, source.indexOf("get()"), read + 8), get.range());
                assertEquals(utf8Range(source, read, read + 8), get.body().range());
                var result = assertInstanceOf(ReturnStatement.class, get.body().statements().getFirst());
                assertEquals("p", assertInstanceOf(IdentifierExpression.class, result.value()).name());
                assertEquals(utf8Range(source, source.indexOf("var p"), read + 8), property.range());
                assertEquals("after", assertInstanceOf(VariableDeclaration.class, statements.getLast()).name());
                assertEquals(utf8Range(source, source.indexOf("var after"), source.length() - newline.length()),
                        statements.getLast().range());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"\n", "\r\n"})
    void referencesRetainLogicalOrderAndPhysicalByteRanges(String newline) {
        for (var declaration : List.of("var p: set = 读, get = 读", "var p:\n\tset = 读,\n\tget = 读",
                "var p: int: set = 读, \\\n\tget = 读", "var p = 0: set = 读, get = 读")) {
            var source = ("# 读\n" + declaration + "\nvar after = 1\n").replace("\n", newline);
            var tree = clean(source);
            var prop = assertInstanceOf(VariableDeclaration.class, tree.statements().get(1));
            assertEquals(List.of(SET, GET), prop.accessors().stream().map(PropertyAccessor::kind).toList());
            for (var accessor : prop.accessors()) {
                var ref = assertInstanceOf(PropertyReferenceAccessor.class, accessor);
                var start = source.indexOf(ref.kind() == SET ? "set =" : "get =");
                var name = source.indexOf('读', start);
                assertEquals(new IdentifierExpression("读", utf8Range(source, name, name + 1)), ref.target());
                assertEquals(utf8Range(source, start, name + 1), ref.range());
            }
            assertEquals(utf8Range(source, source.indexOf("var p"), source.lastIndexOf('读') + 1), prop.range());
            assertEquals("after", assertInstanceOf(VariableDeclaration.class, tree.statements().getLast()).name());
            assertEquals(tree, new AstSexprDeserializer().deserialize(new AstSexprSerializer().serialize(tree)));
        }
    }

    @Test
    void inferredTypeAndInitializerRemainSeparateFromAccessors() {
        for (var marker : List.of(":=", ": =")) {
            var tree = clean("static var p " + marker + " 0: set = s, get = g; var t = 1\n");
            var prop = assertInstanceOf(VariableDeclaration.class, tree.statements().getFirst());
            assertTrue(prop.isStatic());
            assertEquals("variable_statement", prop.sourceNodeType());
            assertEquals(marker, prop.type().sourceText());
            assertEquals("0", assertInstanceOf(LiteralExpression.class, prop.value()).sourceText());
            assertEquals(List.of("s", "g"), targets(prop));
            assertEquals(List.of(prop.type(), prop.value(), prop.accessors().getFirst(), prop.accessors().getLast()),
                    prop.getChildren());
            assertEquals("t", assertInstanceOf(VariableDeclaration.class, tree.statements().getLast()).name());
        }
    }

    @Test
    void onlyTheAnnotatedMemberHasAnAccessor() {
        var tree = clean("""
                class A:
                    @export var p: int: get = g
                    var get = 2
                    const C = 1
                    func f():
                        var set = 1
                """);
        assertEquals(1, tree.statements().size());
        var members = assertInstanceOf(ClassDeclaration.class, tree.statements().getFirst()).body().statements();
        assertEquals(5, members.size());
        assertEquals("export", assertInstanceOf(AnnotationStatement.class, members.getFirst()).name());
        var p = assertInstanceOf(VariableDeclaration.class, members.get(1));
        assertEquals("p", p.name());
        assertEquals(List.of("g"), targets(p));
        assertEquals(GET, p.accessors().getFirst().kind());
        var function = assertInstanceOf(FunctionDeclaration.class, members.getLast());
        var local = assertInstanceOf(VariableDeclaration.class, function.body().statements().getFirst());
        var ordinary = List.of(assertInstanceOf(VariableDeclaration.class, members.get(2)),
                assertInstanceOf(VariableDeclaration.class, members.get(3)), local);
        assertEquals(List.of("get", "C", "set"), ordinary.stream().map(VariableDeclaration::name).toList());
        ordinary.forEach(v -> assertTrue(v.accessors().isEmpty()));
    }

    @Test
    void duplicateReferencesPointAtTheRejectedKeywords() {
        for (var prefix : List.of("", "# 中文\r\n")) {
            var newline = prefix.isEmpty() ? "\n" : "\r\n";
            var source = prefix + "var p: get = g1, get = g2, set = s1, set = s2" + newline + "var after = 1" + newline;
            var parsed = facade.parse(source);
            var get = source.lastIndexOf("get");
            var set = source.lastIndexOf("set");
            assertEquals(List.of(utf8Range(source, get, get + 3), utf8Range(source, set, set + 3)),
                    parsed.diagnostics().stream().map(AstDiagnostic::range).toList());
            assertEquals(List.of(DiagnosticCodes.PROPERTY_DUPLICATE_GETTER, DiagnosticCodes.PROPERTY_DUPLICATE_SETTER),
                    parsed.diagnostics().stream().map(AstDiagnostic::code).toList());
            var p = assertInstanceOf(VariableDeclaration.class, parsed.ast().statements().get(prefix.isEmpty() ? 0 : 1));
            assertEquals(List.of("g1", "s1"), targets(p));
            assertEquals(utf8Range(source, prefix.length(), source.indexOf("s2") + 2), p.range());
            for (var d : parsed.diagnostics()) {
                assertSame(p, d.recovery().owner());
                assertEquals("variable.property", d.recovery().facet());
            }
            assertEquals("after", assertInstanceOf(VariableDeclaration.class, parsed.ast().statements().getLast()).name());
            assertThrows(IllegalStateException.class, () -> facade.parseStrict(source));
        }
    }

    @Test
    void rejectedEntriesNeverReplaceAcceptedTargetsOrInventIdentifiers() {
        assertEquals(List.of("s"), targets(damaged("var p:\n\tget =\n\tget = foo,\n\tset = s",
                DiagnosticCodes.PROPERTY_INVALID_ACCESSOR, DiagnosticCodes.PROPERTY_DUPLICATE_GETTER)));
        assertEquals(List.of("g"), targets(damaged("var p:\n\toops = q, get = g", DiagnosticCodes.PROPERTY_INVALID_ACCESSOR)));
        assertEquals(List.of("foo"), targets(damaged("var p: get = foo()", DiagnosticCodes.STATEMENT_TRAILING)));
        assertEquals(List.of("g"), targets(damaged("var p: get = g,", DiagnosticCodes.SYNTAX_UNEXPECTED_TOKEN)));
        assertEquals(List.of("g"), targets(damaged("var p:\n\tget = g,", DiagnosticCodes.PROPERTY_INVALID_ACCESSOR)));
        assertEquals(List.of("g", "s"), targets(damaged("var p:\n\tget = g,, set = s", DiagnosticCodes.PROPERTY_INVALID_ACCESSOR)));
        assertEquals(List.of("g", "s"), targets(damaged("var p:\n\tget = g\n\tset = s", DiagnosticCodes.MISSING_SEPARATOR_COMMA)));
    }
}
