package com.example.httpsecurity;

import com.sun.source.tree.AnnotationTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.ModifiersTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Some vulnerabilities of Spring are only fixed in its next major version. .trivyignore.yaml accepts them for now, because the
 * code does not use what they need. This checks that it stays so, in the code of every module that is not a test.
 *
 * If this fails, do not only change the test: the vulnerability it names can now be reached. Do without what was added, or take
 * its entry out of .trivyignore.yaml and upgrade. Once the upgrade is done, the check for it can go.
 *
 * It reads what this repository says itself, not what its libraries do. That Spring Boot does not use the first two on its own is
 * in {@link HttpSecurityStartupTest}.
 */
class AcceptedVulnerabilitiesTest {

    private static final String BINDING = "CVE-2026-59282";

    private static final Path ROOT = Path.of("..", "..");

    /** Names that the code must not have, and the vulnerabilities each one opens. */
    private static final Map<String, String> UNUSED = Map.ofEntries(
            entry("EndpointRequest", "CVE-2026-59414"),
            entry("PathRequest", "CVE-2026-59414"),
            // Views: every controller writes its answer itself.
            entry("Controller", "CVE-2026-47884"),
            entry("ModelAndView", "CVE-2026-47884"),
            entry("XsltView", "CVE-2026-47884"),
            entry("XsltViewResolver", "CVE-2026-47884"),
            // Server-sent events, with fragments of views or from the functional web framework.
            entry("FragmentsRendering", "CVE-2026-47890"),
            entry("ResponseBodyEmitter", "CVE-2026-47890"),
            entry("SseEmitter", "CVE-2026-47890"),
            entry("ServerSentEvent", "CVE-2026-47890"),
            entry("TEXT_EVENT_STREAM", "CVE-2026-47890"),
            entry("TEXT_EVENT_STREAM_VALUE", "CVE-2026-47890"),
            entry("RouterFunction", "CVE-2026-59313"),
            entry("RouterFunctions", "CVE-2026-59313"),
            // Binding by hand. What Spring MVC binds by itself is found by the parameters of the handlers.
            entry("BeanWrapper", BINDING),
            entry("BeanWrapperImpl", BINDING),
            entry("DataBinder", BINDING),
            entry("ModelAttribute", BINDING),
            entry("ServletRequestDataBinder", BINDING),
            entry("WebDataBinder", BINDING));

    /** What says that a handler's parameter is a single value or the body. Spring binds one without any to the request's parameters. */
    private static final Set<String> NOT_BOUND = Set.of("PathVariable", "RequestBody", "RequestHeader", "RequestParam");

    @Test
    void theCodeUsesNothingThatAnAcceptedVulnerabilityNeeds() throws IOException {
        assertThat(findings(sources())).isEmpty();
    }

    /** CVE-2026-47889 needs WebFlux on Jetty. The services use Spring MVC on Tomcat. */
    @Test
    void noModuleAsksForWebFluxOrJetty() throws IOException {
        for (Path module : modules()) {
            assertThat(Files.readString(module.resolve("pom.xml"))).as("CVE-2026-47889 in %s", module)
                    .doesNotContainPattern("<artifactId>[^<]*(webflux|jetty)[^<]*</artifactId>");
        }
    }

    /** Otherwise the checks above would pass by looking at nothing. */
    @Test
    void readsEveryModule() throws IOException {
        List<String> read = sources().stream().map(source -> Path.of(source.toUri()).getFileName().toString()).toList();

        assertThat(read).contains("HttpSecurityAutoConfiguration.java", "OutboxRelay.java", "Traces.java", "ProviderSimulator.java",
                "PaymentController.java", "BalanceController.java", "StockController.java", "OrderController.java", "Reconciliation.java");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            CVE-2026-59414 | import org.springframework.boot.actuate.autoconfigure.security.servlet.EndpointRequest; class A { }
            CVE-2026-59414 | class A { Object a = org.springframework.boot.autoconfigure.security.servlet.PathRequest.toH2Console(); }
            CVE-2026-47884 | @Controller class A { }
            CVE-2026-47884 | class A { ModelAndView a() { return null; } }
            CVE-2026-47890 | class A { @GetMapping(produces = "text/event-stream") Object a() { return null; } }
            CVE-2026-59313 | class A { RouterFunction<?> a; }
            CVE-2026-59282 | class A { @InitBinder void a(WebDataBinder binder) { } }
            CVE-2026-59282 | class A { @GetMapping void a(Filter filter) { } }
            CVE-2026-59282 | class A { @RequestMapping("/a") void a(@Valid Filter filter) { } }
            CVE-2026-59282 | class A { @org.springframework.web.bind.annotation.PostMapping void a(Filter filter) { } }
            """)
    void noticesWhatAVulnerabilityNeeds(String vulnerability, String code) {
        assertThat(findings(List.of(source(code)))).singleElement().asString().startsWith("A.java:1 ").contains(vulnerability);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/** Not an {@link EndpointRequest}. */ class A { String a = \"PathRequest\"; } // SseEmitter",
            "@RestController class A { @PutMapping(\"/{a}\") void a(Caller caller, @PathVariable String a, @Valid @RequestBody Body body) { } }",
            "class A { @GetMapping void a(@RequestParam(required = false) UUID after, @RequestHeader(\"Idempotency-Key\") String key) { } }",
            "class A { void notAHandler(Filter filter) { } }"})
    void leavesOtherCodeAlone(String code) {
        assertThat(findings(List.of(source(code)))).isEmpty();
    }

    // ---- reading the code ----------------------------------------------------------------------------------------

    /** The modules of the root POM, so that a new one is checked too. */
    private static List<Path> modules() throws IOException {
        return Pattern.compile("<module>([^<]+)</module>").matcher(Files.readString(ROOT.resolve("pom.xml"))).results()
                .map(module -> ROOT.resolve(module.group(1))).toList();
    }

    private static List<JavaFileObject> sources() throws IOException {
        List<JavaFileObject> sources = new ArrayList<>();
        for (Path module : modules()) {
            Path code = module.resolve("src/main/java");
            if (Files.isDirectory(code)) {
                try (Stream<Path> files = Files.walk(code)) {
                    for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                        sources.add(source(file.toRealPath().toUri(), Files.readString(file)));
                    }
                }
            }
        }
        return sources;
    }

    private static JavaFileObject source(String code) {
        return source(URI.create("string:///A.java"), code);
    }

    private static JavaFileObject source(URI name, String code) {
        return new SimpleJavaFileObject(name, JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return code;
            }
        };
    }

    /** Only parses, so the code's own dependencies are not needed, and a comment is not taken for code. */
    private static List<String> findings(List<JavaFileObject> sources) {
        DiagnosticCollector<JavaFileObject> problems = new DiagnosticCollector<>();
        JavacTask parser = (JavacTask) ToolProvider.getSystemJavaCompiler()
                .getTask(null, null, problems, List.of("-proc:none"), null, sources);
        List<String> findings = new ArrayList<>();
        try {
            for (CompilationUnitTree file : parser.parse()) {
                new Reader(file, Trees.instance(parser).getSourcePositions(), findings).scan(file, null);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        assertThat(problems.getDiagnostics()).as("code that cannot be read").isEmpty();
        return findings;
    }

    private static final class Reader extends TreeScanner<Void, Void> {

        private final CompilationUnitTree file;
        private final SourcePositions positions;
        private final List<String> findings;

        Reader(CompilationUnitTree file, SourcePositions positions, List<String> findings) {
            this.file = file;
            this.positions = positions;
            this.findings = findings;
        }

        @Override
        public Void visitIdentifier(IdentifierTree name, Void nothing) {
            check(name, name.getName().toString());
            return super.visitIdentifier(name, nothing);
        }

        @Override
        public Void visitMemberSelect(MemberSelectTree name, Void nothing) {
            check(name, name.getIdentifier().toString());
            return super.visitMemberSelect(name, nothing);
        }

        @Override
        public Void visitLiteral(LiteralTree literal, Void nothing) {
            if (literal.getValue() instanceof String text && text.contains("text/event-stream")) {
                found(literal, text, "CVE-2026-47890");
            }
            return super.visitLiteral(literal, nothing);
        }

        @Override
        public Void visitMethod(MethodTree method, Void nothing) {
            if (annotations(method.getModifiers()).anyMatch(name -> name.endsWith("Mapping"))) {
                for (VariableTree parameter : method.getParameters()) {
                    // The caller comes from the token, by TokenCaller.
                    if (!simpleName(parameter.getType()).equals("Caller")
                            && annotations(parameter.getModifiers()).noneMatch(NOT_BOUND::contains)) {
                        found(parameter, "parameter " + parameter.getName() + " of " + method.getName(), BINDING);
                    }
                }
            }
            return super.visitMethod(method, nothing);
        }

        private void check(Tree where, String name) {
            if (UNUSED.containsKey(name)) {
                found(where, name, UNUSED.get(name));
            }
        }

        private void found(Tree where, String what, String vulnerability) {
            long line = file.getLineMap().getLineNumber(positions.getStartPosition(file, where));
            String path = file.getSourceFile().getName();
            findings.add(path.substring(path.lastIndexOf('/') + 1) + ":" + line + " " + what + " makes " + vulnerability + " reachable");
        }

        private static Stream<String> annotations(ModifiersTree modifiers) {
            return modifiers.getAnnotations().stream().map(AnnotationTree::getAnnotationType).map(Reader::simpleName);
        }

        private static String simpleName(Tree type) {
            String name = type.toString();
            return name.substring(name.lastIndexOf('.') + 1);
        }
    }
}
