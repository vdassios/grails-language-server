package io.github.vdassios.grailsls.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.codehaus.groovy.ast.ClassCodeVisitorSupport;
import org.codehaus.groovy.ast.ClassHelper;
import org.codehaus.groovy.ast.ClassNode;
import org.codehaus.groovy.ast.CompileUnit;
import org.codehaus.groovy.ast.GenericsType;
import org.codehaus.groovy.ast.MethodNode;
import org.codehaus.groovy.ast.ModuleNode;
import org.codehaus.groovy.ast.Parameter;
import org.codehaus.groovy.ast.expr.ClosureExpression;
import org.codehaus.groovy.control.Phases;
import org.codehaus.groovy.control.SourceUnit;
import org.codehaus.groovy.control.messages.SyntaxErrorMessage;
import org.codehaus.groovy.transform.sc.StaticCompilationMetadataKeys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import groovy.lang.GroovyClassLoader;
import io.github.vdassios.grailsls.api.CompileRequest;
import io.github.vdassios.grailsls.api.CompileResult;
import io.github.vdassios.grailsls.api.CompiledClass;
import io.github.vdassios.grailsls.api.Completion;
import io.github.vdassios.grailsls.api.CompletionDetail;
import io.github.vdassios.grailsls.api.CompletionList;
import io.github.vdassios.grailsls.api.Diagnostic;
import io.github.vdassios.grailsls.api.Location;
import io.github.vdassios.grailsls.api.Range;
import io.github.vdassios.grailsls.api.SignatureHelp;
import io.github.vdassios.grailsls.api.SourceLookup;
import io.github.vdassios.grailsls.api.Symbol;

/** Runs on Groovy 2.5 ({@code test}), 3, 4 and 5 ({@code testGroovy3}, {@code testGroovy4}, {@code testGroovy5}). */
class GroovyAnalyzerTest {
  /** String's class label, on the JDK the tests run on: JDK 12 added two interfaces. */
  private static final String STRING = "public final class String implements Serializable, Comparable<String>, CharSequence"
      + (Runtime.version().feature() >= 12 ? ", Constable, ConstantDesc" : "");

  @TempDir
  Path tmp;

  private final GroovyAnalyzer analyzer = new GroovyAnalyzer();
  /** The declaration index, as the server would build it. */
  private final Map<String, String> index = new HashMap<>();
  private final Map<String, String> open = new HashMap<>();
  private final SourceLookup lookup = new SourceLookup() {
    @Override
    public String fileOf(String className) {
      return index.get(className);
    }

    @Override
    public String openText(String path) {
      return open.get(path);
    }

    @Override
    public List<Symbol> types() {
      return types;
    }

    @Override
    public String classSource(String className) {
      classSourceCalls.add(className);
      return classSources.get(className);
    }

    @Override
    public List<String> classpathPackages(String parent) {
      return jarPackages.getOrDefault(parent, List.of());
    }

    @Override
    public List<String> classpathClasses(String packageName) {
      return jarClasses.getOrDefault(packageName, List.of());
    }

    @Override
    public List<String> grailsAppDirs() {
      return grailsApps;
    }
  };
  /** The modules' {@code grails-app} directories. */
  private final List<String> grailsApps = new ArrayList<>();
  /** The jars' packages below a package and classes in a package, as the server would list them. */
  private final Map<String, List<String>> jarPackages = new HashMap<>();
  private final Map<String, List<String>> jarClasses = new HashMap<>();
  /** Source files of classes that come from class files, as the server would find them in sources jars. */
  private final Map<String, String> classSources = new HashMap<>();
  /** The classes whose source was asked for, in order. */
  private final List<String> classSourceCalls = new ArrayList<>();
  /** The symbol index's classes, as the server would give them. */
  private final List<Symbol> types = new ArrayList<>();

  @AfterEach
  void close() {
    analyzer.close();
  }

  private String write(String relative, String text) throws IOException {
    Path file = tmp.resolve(relative);
    Files.createDirectories(file.getParent());
    Files.writeString(file, text);
    return file.toString();
  }

  private CompileResult compile(String path, String text) {
    return analyzer.compile(new CompileRequest(path, text, lookup, () -> false));
  }

  private static List<String> errors(CompileResult result) {
    return result.diagnostics.stream().filter(d -> d.severity == Diagnostic.ERROR).map(Diagnostic::toString).collect(Collectors.toList());
  }

  /** Each Groovy tested reads the class files of the JDKs the tests run on (11 and 17). */
  @Test
  void readsTheRunningJdksClassFiles() {
    assertNull(analyzer.jdkClassFileError());
  }

  @Test
  void validDocumentHasNoDiagnostics() {
    CompileResult result = compile(tmp.resolve("A.groovy").toString(), "class A { String name\n int size() { name.size() } }\n");
    assertEquals(List.of(), errors(result));
    assertFalse(result.cancelled);
    assertEquals(1, result.sources);
  }

  @Test
  void syntaxErrorHasItsPosition() {
    String path = tmp.resolve("A.groovy").toString();
    CompileResult result = compile(path, "class A {\n  void run() {\n    def x = \n  }\n}\n");
    assertEquals(1, result.diagnostics.size(), result.diagnostics.toString());
    Diagnostic error = result.diagnostics.get(0);
    assertEquals(path, error.path);
    assertEquals(Diagnostic.ERROR, error.severity);
    assertTrue(error.startLine >= 2 && error.startLine <= 3, error.toString());
    assertFalse(error.message.contains("@ line"), "the message without Groovy's position suffix: " + error.message);
  }

  /**
   * Groovy 3 and later keep no tree of a text that does not parse, and each later phase would parse it again: about
   * 45 ms a parse on a large file, with ANTLR's LL pass. Each parse adds its syntax error to the error collector.
   */
  @Test
  void aTextThatDoesNotParseIsParsedOnce() {
    String path = tmp.resolve("A.groovy").toString();
    for (String text : List.of("class A {\n  int run(String s) {\n    s.\n  }\n}\n",
        "@groovy.transform.CompileStatic\nclass A {\n  int run(String s) {\n    s.\n  }\n}\n")) {
      CompileResult result = compile(path, text);
      assertEquals(1, result.diagnostics.size(), result.diagnostics.toString());
      long syntaxErrors = analyzer.unit(path).getErrorCollector().getErrors().stream().filter(SyntaxErrorMessage.class::isInstance).count();
      assertEquals(1, syntaxErrors, "one parse, so one syntax error in the collector: " + text);
      assertEquals(Phases.CANONICALIZATION, analyzer.phase(path));
    }
  }

  @Test
  void aNameWithoutAClassFileIsNotLoadedAsAClass() {
    List<String> loaded = java.util.Collections.synchronizedList(new ArrayList<>());
    ClassLoader recording = new ClassLoader(GroovyAnalyzer.class.getClassLoader()) {
      @Override
      protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        loaded.add(name);
        return super.loadClass(name, resolve);
      }
    };
    GroovyAnalyzer recorded = new GroovyAnalyzer(recording);
    try {
      CompileResult result = recorded.compile(new CompileRequest(tmp.resolve("p/A.groovy").toString(), "package p\nclass A { Missing m\n List<String> names }\n", lookup, () -> false));
      assertEquals(1, errors(result).size(), errors(result).toString());
      assertTrue(errors(result).get(0).contains("unable to resolve class Missing"), errors(result).toString());
      assertEquals(List.of(), loaded.stream().filter(name -> name.endsWith("Missing")).collect(Collectors.toList()),
          "each candidate name of Missing was found to have no class file; loading it would search the classpath again");
    } finally {
      recorded.close();
    }
  }

  @Test
  void unresolvedClassIsReportedAndLaterPhasesStillRun() {
    String path = tmp.resolve("A.groovy").toString();
    CompileResult result = compile(path, "@groovy.transform.ToString\nclass A { Missing m\n String name }\n");
    assertEquals(1, errors(result).size(), errors(result).toString());
    assertTrue(errors(result).get(0).contains("unable to resolve class Missing"));
    // canonicalization ran: @ToString added its method
    assertTrue(analyzer.compiledClass(path, "A").methods.contains("toString"));
  }

  @Test
  void classesInAFileOfAnotherNameResolveThroughTheIndex() throws IOException {
    String formatting = write("src/p/Formatting.groovy", "package p\nclass TitleCase { static String of(String s) { s } }\n");
    String document = tmp.resolve("src/q/User.groovy").toString();
    String text = "package q\nimport p.TitleCase\nclass User { String t = TitleCase.of('x') }\n";

    List<String> withoutIndex = errors(compile(document, text));
    assertTrue(withoutIndex.stream().anyMatch(e -> e.contains("unable to resolve class p.TitleCase")), "control: Groovy's own lookup finds p/TitleCase.groovy only");
    index.put("p.TitleCase", formatting);
    CompileResult result = compile(document, text);
    assertEquals(List.of(), errors(result));
    assertEquals(2, result.sources);
  }

  @Test
  void aPackageThatDiffersFromItsDirectoryResolves() throws IOException {
    index.put("storage.Shelf", write("src/misc/Shelf.groovy", "package storage\nclass Shelf { String label }\n"));
    CompileResult result = compile(tmp.resolve("src/q/User.groovy").toString(), "package q\nimport storage.Shelf\nclass User { Shelf shelf }\n");
    assertEquals(List.of(), errors(result));
  }

  @Test
  void nestedTypesResolveThroughTheIndex() throws IOException {
    String book = write("src/lib/Book.groovy", "package lib\nclass Book {\n  enum Format { HARDCOVER, EBOOK }\n  Format format\n}\n");
    index.put("lib.Book", book);
    index.put("lib.Book$Format", book);
    String document = tmp.resolve("src/web/Shop.groovy").toString();
    CompileResult result = compile(document, "package web\nimport lib.Book\nclass Shop { Book.Format format = Book.Format.EBOOK }\n");
    assertEquals(List.of(), errors(result));
    assertEquals(2, result.sources, "Book.groovy added once");
  }

  @Test
  void pulledInSourcesKeepTheirFilePath() throws IOException {
    String author = write("src/lib/Author.groovy", "package lib\nclass Author { String name }\n");
    index.put("lib.Author", author);
    String document = tmp.resolve("src/lib/Book.groovy").toString();
    compile(document, "package lib\nclass Book { Author author }\n");
    CompiledClass compiled = analyzer.compiledClass(document, "lib.Author");
    assertNotNull(compiled);
    assertEquals(author, compiled.sourcePath, "a file path, not a file: URL (Grails decides artefacts from it)");
    assertEquals(document, analyzer.compiledClass(document, "lib.Book").sourcePath);
  }

  /** Groovy's static cache of parameterized types keeps class nodes, and with them the whole compile, in its keys. */
  @Test
  void compilesLeaveNoParameterizedTypeInGroovysCache() throws Exception {
    String document = tmp.resolve("src/lib/Shelf.groovy").toString();
    assertEquals(List.of(), errors(compile(document, "package lib\n@groovy.transform.CompileStatic\nclass Shelf<T extends Comparable<T>> {\n"
        + "  List<T> items = new ArrayList<T>()\n  Map<String, List<T>> byName(Map<String, T> named) {\n"
        + "    named.collectEntries { String k, T v -> [(k): [v]] } as Map<String, List<T>>\n  }\n"
        + "  T first() { items.sort { T a, T b -> a <=> b }.first() }\n}\n")));
    Field field = Class.forName("org.codehaus.groovy.ast.tools.GenericsUtils").getDeclaredField("PARAMETERIZED_TYPE_CACHE");
    field.setAccessible(true);
    assertTrue(((Map<?, ?>) field.get(null)).isEmpty());
  }

  /**
   * Micronaut 4's global transformation reads annotation members through the annotation type's methods; Grails 7's
   * {@code @GrailsCompileStatic(TypeCheckingMode.SKIP)} is an alias with none until Groovy expands it, after the global
   * transformations of the same phase. The server runs that transformation after the expansion.
   */
  @Test
  void aGlobalTransformThatReadsAliasMembersRunsAfterTheAliasIsExpanded() throws Exception {
    Path services = tmp.resolve("services");
    Files.writeString(services, io.micronaut.ast.groovy.TypeElementVisitorTransform.class.getName() + "\n");
    String name = "META-INF/services/org.codehaus.groovy.transform.ASTTransformation";
    ClassLoader registering = new ClassLoader(GroovyAnalyzer.class.getClassLoader()) {
      @Override
      protected Enumeration<URL> findResources(String resource) throws IOException {
        return resource.equals(name) ? Collections.enumeration(List.of(services.toUri().toURL())) : super.findResources(resource);
      }
    };
    String source = "import groovy.transform.AnnotationCollector\nimport groovy.transform.CompileStatic\nimport groovy.transform.TypeCheckingMode\n"
        + "@AnnotationCollector([CompileStatic])\n@interface Fast {}\n"
        + "class A {\n  @Fast(TypeCheckingMode.SKIP)\n  def b(x) { x.foo }\n}\n";
    GroovyAnalyzer registered = new GroovyAnalyzer(registering);
    try {
      int before = io.micronaut.ast.groovy.TypeElementVisitorTransform.METHODS_READ.get();
      CompileResult result = registered.compile(new CompileRequest(tmp.resolve("A.groovy").toString(), source, lookup, () -> false));
      assertEquals(List.of(), errors(result));
      assertTrue(io.micronaut.ast.groovy.TypeElementVisitorTransform.METHODS_READ.get() > before, "the transformation ran");
    } finally {
      registered.close();
    }
  }

  /** Groovy 3 and 4 empty the parser's prediction cache after every 64 parsed files: mid-compile for a large closure. */
  @Test
  void theParserCacheOutlivesManyParsedFiles() {
    ParserCache cache = new ParserCache(GroovyAnalyzer.class.getClassLoader());
    compile(tmp.resolve("src/lib/Rich.groovy").toString(), "package lib\nclass Rich {\n  Map<String, List<Integer>> byName = [:]\n"
        + "  int total(String name) {\n    int sum = 0\n    for (int n in byName[name] ?: []) { if (n > 0) { sum += n } else { sum -= 1 } }\n"
        + "    try { return byName.values().flatten().findAll { it != null }.size() + sum } finally { byName.clear() }\n  }\n}\n");
    int afterRich = cache.states();
    for (int i = 0; i < 70; i++) {
      compile(tmp.resolve("src/lib/Plain" + i + ".groovy").toString(), "package lib\nclass Plain" + i + " {}\n");
    }
    assertTrue(cache.states() >= afterRich, cache.states() + " states left of " + afterRich);
  }

  /** The server empties the cache itself, between compiles, once it is over a limit. */
  @Test
  void aParserCacheOverItsLimitIsEmptied() {
    compile(tmp.resolve("src/lib/Shelf.groovy").toString(), "package lib\nclass Shelf {\n  List<String> items = []\n}\n");
    ClassLoader loader = GroovyAnalyzer.class.getClassLoader();
    ParserCache cache = new ParserCache(loader);
    int filled = cache.states();
    new ParserCache(loader, Integer.MAX_VALUE).trim();
    assertEquals(filled, cache.states());
    new ParserCache(loader, 1).trim();
    assertTrue(cache.states() <= 0, cache.states() + " states left"); // -1: Groovy 2.5 has no such cache
  }

  /**
   * Groovy checks type argument bounds before the trait transformation turns a trait's {@code extends} into
   * {@code implements}: against compiled traits the check passes, with the traits pulled in as sources it failed.
   */
  @Test
  void aTypeArgumentMeetsABoundThroughATraitThatExtendsATrait() throws IOException {
    index.put("lib.Diffable", write("src/lib/Diffable.groovy", "package lib\ntrait Diffable<T extends Diffable> {}\n"));
    index.put("lib.Catalogued", write("src/lib/Catalogued.groovy", "package lib\ntrait Catalogued<D extends Diffable> implements Diffable<D> {}\n"));
    index.put("lib.Item", write("src/lib/Item.groovy", "package lib\ntrait Item<D extends Diffable> extends Catalogued<D> {}\n"));
    String document = tmp.resolve("src/lib/Part.groovy").toString();
    CompileResult result = compile(document, "package lib\nclass Part implements Item<Part> {\n  List<Item<Part>> parts\n}\n");
    assertEquals(List.of(), errors(result));
    assertEquals(4, result.sources);
  }

  /**
   * Groovy 4 restarts resolving when a type names a source not yet in the unit, as each one the index adds does. A
   * restart from inside a declaration's type left the resolver checking the type of every variable the next class
   * reads, and a property typed by a superclass's type parameter failed (rundeck: "unable to resolve class ID").
   */
  @Test
  void aSourceAddedForADeclarationsTypeLeavesOtherClassesVariablesUnchecked() throws IOException {
    index.put("p.Helper", write("src/p/Helper.groovy", "package p\nclass Helper {\n  def run() { q.Other other = null }\n}\n"));
    index.put("q.Other", write("src/q/Other.groovy", "package q\nclass Other {}\n"));
    String document = tmp.resolve("src/p/Entry.groovy").toString();
    CompileResult result = compile(document, "package p\nclass Entry extends AbstractMap.SimpleEntry<String, String> {\n  Entry() { super('k', 'v') }\n"
        + "  Helper helper\n  int length() { key.length() }\n}\n");
    assertEquals(List.of(), errors(result));
    assertEquals(3, result.sources);
  }

  /**
   * A class file's member types resolve through Groovy's reader of class files, which throws {@code NoClassDefFoundError}
   * for a class whose source is added but not converted yet. Here the static import reads {@code Module}'s methods
   * before anything else named {@code Settings} (rundeck: a spec's Spock transformation read the methods of a built
   * Java class that returns a service; "internal compiler error in phase 4").
   */
  @Test
  void aClassFileMayReferToAClassStillInSource() throws Exception {
    Path java = Files.createDirectories(tmp.resolve("java/app"));
    Files.writeString(java.resolve("Module.java"), "package app;\npublic class Module {\n  public static Settings settings() { return null; }\n"
        + "  public static int port() { return 1; }\n}\n");
    Files.writeString(java.resolve("Settings.java"), "package app;\npublic class Settings {}\n");
    Path classes = tmp.resolve("classes");
    assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", classes.toString(),
        java.resolve("Module.java").toString(), java.resolve("Settings.java").toString()));
    Files.delete(classes.resolve("app/Settings.class"));
    index.put("app.Settings", write("src/app/Settings.groovy", "package app\nclass Settings {\n  String host\n}\n"));

    try (java.net.URLClassLoader loader = new java.net.URLClassLoader(new URL[] { classes.toUri().toURL() }, getClass().getClassLoader())) {
      GroovyAnalyzer built = new GroovyAnalyzer(loader);
      try {
        String document = tmp.resolve("src/app/Entry.groovy").toString();
        String text = "package app\nimport static app.Module.port\nclass Entry {\n  int run() { port() }\n  def host() { Module.settings().host }\n}\n";
        CompileResult result = built.compile(new CompileRequest(document, text, lookup, () -> false));
        assertEquals(List.of(), errors(result));
        assertEquals(2, result.sources);
        org.codehaus.groovy.control.CompilationUnit unit = built.unit(document);
        MethodNode settings = unit.getClassNodeResolver().resolveName("app.Module", unit).getClassNode().getMethods("settings").get(0);
        assertEquals(List.of("host"), settings.getReturnType().getFields().stream().map(f -> f.getName()).collect(Collectors.toList()),
            "the class from source");
      } finally {
        built.close();
      }
    }
  }

  /** A bound that does not hold stays an error. */
  @Test
  void aTypeArgumentOutsideItsBoundIsStillAnError() throws IOException {
    index.put("lib.Diffable", write("src/lib/Diffable.groovy", "package lib\ntrait Diffable<T extends Diffable> {}\n"));
    index.put("lib.Item", write("src/lib/Item.groovy", "package lib\ntrait Item<D extends Diffable> extends Diffable<D> {}\n"));
    String document = tmp.resolve("src/lib/Part.groovy").toString();
    List<String> errors = errors(compile(document, "package lib\nclass Part implements Item<String> {}\n"));
    assertEquals(1, errors.size(), errors.toString());
    assertTrue(errors.get(0).contains("The type String is not a valid substitute for the bounded parameter"), errors.toString());
  }

  @Test
  void keptCompilesHoldNoParseTree() throws IOException {
    boolean records = !groovy.lang.GroovySystem.getVersion().matches("[23]\\..*");
    String author = write("src/lib/Author.groovy", "package lib\nclass Author {\n  String name\n  Author(String name) { this.name = name }\n"
        + "  String greet(String other) { [other].collect { String s -> s + name }.join() }\n}\n");
    index.put("lib.Author", author);
    String document = tmp.resolve("src/lib/Book.groovy").toString();
    compile(document, "package lib\nclass Book {\n  Closure sort = { a, b -> a <=> b }\n  Author author(String name) { new Author(name) }\n"
        + "  Runnable task(int n) { new Runnable() { void run() { [n].each { int i -> i } } } }\n}\n"
        + (records ? "record Rec(int a, String b) {}\n" : ""));
    List<Parameter> parameters = new ArrayList<>();
    for (ModuleNode module : analyzer.unit(document).getAST().getModules()) {
      for (ClassNode type : module.getClasses()) {
        // Groovy 4 and later keep a record's header, which later phases read, and its parameters held the tree too
        Parameter[] header = type.getNodeMetaData("_RECORD_HEADER");
        assertEquals(type.getName().equals("lib.Rec"), header != null, type.getName());
        if (header != null) {
          parameters.addAll(List.of(header));
        }
        new ClassCodeVisitorSupport() {
          @Override
          protected SourceUnit getSourceUnit() {
            return module.getContext();
          }

          @Override
          protected void visitConstructorOrMethod(MethodNode node, boolean isConstructor) {
            parameters.addAll(List.of(node.getParameters()));
            super.visitConstructorOrMethod(node, isConstructor);
          }

          @Override
          public void visitClosureExpression(ClosureExpression expression) {
            parameters.addAll(List.of(expression.getParameters()));
            super.visitClosureExpression(expression);
          }
        }.visitClass(type);
      }
    }
    assertTrue(parameters.size() >= 7, "parameters found: " + parameters.size());
    // Groovy 4 and 5 put each parameter's parse tree context, whose parents hold the file's whole tree, on the node
    for (Parameter parameter : parameters) {
      assertNull(parameter.getNodeMetaData("_PARAMETER_CONTEXT"), parameter.getName());
      assertNull(parameter.getNodeMetaData("_PARAMETER_MODIFIER_MANAGER"), parameter.getName());
    }
  }

  @Test
  void anOpenDocumentIsReadFromItsTextNotTheFile() throws IOException {
    String author = write("src/lib/Author.groovy", "package lib\nclass Author { String name }\n");
    index.put("lib.Author", author);
    open.put(author, "package lib\nclass Author { String name\n String initials() { name[0] } }\n");
    String document = tmp.resolve("src/lib/Book.groovy").toString();
    assertEquals(List.of(), errors(compile(document, "package lib\nclass Book { Author author\n def i() { author.initials() } }\n")));
    assertTrue(analyzer.compiledClass(document, "lib.Author").methods.contains("initials"));
  }

  @Test
  void theDocumentsOwnClassesAreNotAddedAgain() {
    String document = tmp.resolve("src/lib/Book.groovy").toString();
    index.put("lib.Book", document);
    index.put("lib.Book$Format", document);
    CompileResult result = compile(document, "package lib\nclass Book {\n enum Format { A }\n Format f\n Book other\n}\n");
    assertEquals(List.of(), errors(result));
    assertEquals(1, result.sources);
  }

  @Test
  void syntaxErrorInOneFileLeavesAnotherFileClean() throws IOException {
    String broken = write("src/Broken.groovy", "class Broken { void x( }\n");
    assertEquals(1, errors(compile(broken, Files.readString(Path.of(broken)))).size());
    String other = tmp.resolve("src/Other.groovy").toString();
    assertEquals(List.of(), errors(compile(other, "class Other { int n }\n")));
  }

  @Test
  void astTestClosuresDoNotRun() throws Exception {
    Path marker = tmp.resolve("marker");
    String source = "import groovy.transform.ASTTest\n@ASTTest(value = { new File('" + marker + "').text = 'ran' })\nclass A {}\n";
    compile(tmp.resolve("A.groovy").toString(), source);
    assertFalse(Files.exists(marker), "@ASTTest ran in the server");

    try (GroovyClassLoader plain = new GroovyClassLoader()) {
      plain.parseClass(source);
    }
    assertTrue(Files.exists(marker), "control: a plain compile runs it");
  }

  @Test
  void aliasedAstTestClosuresDoNotRun() throws Exception {
    Path marker = tmp.resolve("marker");
    String source = "import groovy.transform.ASTTest as T\n@T(value = { new File('" + marker + "').text = 'ran' })\nclass A {}\n";
    compile(tmp.resolve("A.groovy").toString(), source);
    assertFalse(Files.exists(marker), "an aliased @ASTTest ran in the server");

    try (GroovyClassLoader plain = new GroovyClassLoader()) {
      plain.parseClass(source);
    }
    assertTrue(Files.exists(marker), "control: a plain compile runs it");
  }

  @Test
  void astTestClosuresInAnAnnotationCollectorDoNotRun() throws Exception {
    Path marker = tmp.resolve("marker");
    String source = "import groovy.transform.*\n@ASTTest(value = { new File('" + marker + "').text = 'ran' })\n@AnnotationCollector\n@interface Probe {}\n"
        + "@Probe\nclass A {}\n";
    compile(tmp.resolve("A.groovy").toString(), source);
    assertFalse(Files.exists(marker), "@ASTTest collected by an annotation collector ran in the server");
  }

  @Test
  void grapeIsDisabled() {
    CompileResult result = compile(tmp.resolve("A.groovy").toString(), "@Grab('org.example:nothing:1.0')\nimport groovy.lang.Grab\nclass A {}\n");
    assertEquals(List.of(), errors(result));
    assertEquals("false", System.getProperty("groovy.grape.enable"));
  }

  @Test
  void aCancelledCompileStopsAndKeepsNothing() {
    String path = tmp.resolve("A.groovy").toString();
    CompileResult result = analyzer.compile(new CompileRequest(path, "class A {}\n", lookup, () -> true));
    assertTrue(result.cancelled);
    assertNull(analyzer.compiledClass(path, "A"));
  }

  /**
   * After a typed dot completion compiles a copy of the text; a cancelled request (the server sets the flag on
   * {@code $/cancelRequest}) stops that compile before its first phase and gives nothing.
   */
  @Test
  void aCancelledCompletionStopsItsCompileOfACopy() {
    String path = tmp.resolve("A.groovy").toString();
    String text = "class A {\n  def run(String s) {\n    s.\n  }\n}\n";
    compile(path, text);
    AtomicInteger polls = new AtomicInteger();
    CompletionList cancelled = analyzer.completion(new CompileRequest(path, text, lookup, () -> {
      polls.incrementAndGet();
      return true;
    }), 2, 6);
    assertEquals(List.of(), labels(cancelled));
    assertEquals(1, polls.get(), "stopped at its first check, and no second copy was compiled");
    assertTrue(labels(complete(path, text, 2, 6)).contains("substring"), "not cancelled: String's methods");
  }

  /**
   * Reading the tags walks the taglib directories and reads every project taglib: a request's tag lookups ({@code g.},
   * page tags, a tag's attributes) read them once.
   */
  @Test
  void aRequestsTagLookupsReadTheTaglibsOnce() throws IOException {
    write("app/grails-app/taglib/demo/XTagLib.groovy", "package demo\nclass XTagLib {\n  static namespace = 'x'\n  def one = { attrs -> }\n}\n");
    grailsApps.add(tmp.resolve("app/grails-app").toString());
    AtomicInteger reads = new AtomicInteger();
    SourceLookup counting = new SourceLookup() {
      @Override
      public String fileOf(String className) {
        return null;
      }

      @Override
      public String openText(String path) {
        return null;
      }

      @Override
      public List<String> grailsAppDirs() {
        reads.incrementAndGet();
        return grailsApps;
      }
    };
    Function<String, Map<String, Taglibs.Tag>> namespaces = analyzer.namespaces(counting);
    assertEquals(List.of("one"), new ArrayList<>(namespaces.apply("x").keySet()));
    assertNull(namespaces.apply("y"));
    assertEquals(1, reads.get());
  }

  @Test
  void forgetDropsTheKeptCompile() {
    String path = tmp.resolve("A.groovy").toString();
    compile(path, "class A {}\n");
    assertNotNull(analyzer.compiledClass(path, "A"));
    analyzer.forget(path);
    assertNull(analyzer.compiledClass(path, "A"));
  }

  /** A page's model variables read a controller's text, parse and compile: kept for the next page, dropped when the controller is closed. */
  @Test
  void forgetDropsWhatPagesKeepOfAFile() throws IOException {
    String controller = write("grails-app/controllers/BookController.groovy", "class BookController {\n  def index() { render view: 'index', model: [count: size()] }\n  int size() { 1 }\n}\n");
    index.put("BookController", controller);
    grailsApps.add(tmp.resolve("grails-app").toString());
    compile(tmp.resolve("grails-app/views/book/index.gsp").toString(), "<p>${count}</p>\n");
    assertTrue(analyzer.pagesKeep(controller), "the page's model read the controller");
    analyzer.forget(controller);
    assertFalse(analyzer.pagesKeep(controller));
  }

  /** Controllers of every module with a {@code grails-app} (a plugin's and the app's) are named, defined and completed. */
  @Test
  void controllersOfEveryModuleAreNamed() throws IOException {
    String admin = write("plugin/grails-app/controllers/admin/AdminController.groovy", "package admin\n\nclass AdminController {\n  def list() {}\n}\n");
    write("app/grails-app/controllers/demo/ShopController.groovy", "package demo\n\nclass ShopController {\n  def index() {}\n}\n");
    index.put("admin.AdminController", admin);
    grailsApps.add(tmp.resolve("app/grails-app").toString());
    grailsApps.add(tmp.resolve("plugin/grails-app").toString());
    // not saved yet: completion offers the controllers on disk
    String path = tmp.resolve("app/grails-app/controllers/demo/HomeController.groovy").toString();
    String text = "package demo\n\nclass HomeController {\n  def index() { redirect(controller: 'admin', action: 'list') }\n}\n";
    compile(path, text);
    Location controller = analyzer.definition(path, 3, 38); // on 'admin'
    assertEquals(admin + ":2", controller == null ? null : controller.path + ":" + controller.range.startLine);
    Location action = analyzer.definition(path, 3, 56); // on 'list'
    assertEquals(admin + ":3", action == null ? null : action.path + ":" + action.range.startLine);
    String typing = text.replace("controller: 'admin'", "controller: ''");
    assertEquals(List.of("admin", "shop"), labels(complete(path, typing, 3, 38)).stream().sorted().collect(Collectors.toList()));
  }

  @Test
  void definitionOfAClassPulledInFromSourceIsItsFile() throws IOException {
    String book = write("src/lib/Book.groovy", "package lib\n\nclass Book {\n  String title\n}\n");
    index.put("lib.Book", book);
    String path = tmp.resolve("src/A.groovy").toString();
    compile(path, "import lib.Book\nclass A {\n  def run() { Book.newInstance() }\n}\n");
    Location location = analyzer.definition(path, 2, 15); // on Book
    assertNotNull(location);
    assertEquals(book, location.path);
    assertEquals(2, location.range.startLine);
  }

  @Test
  void definitionOfAMemberOfAnOpenUnsavedSourceIsThatFile() {
    String book = tmp.resolve("src/Book.groovy").toString(); // not on disk
    index.put("Book", book);
    open.put(book, "class Book {\n  String title() { 'x' }\n}\n");
    String path = tmp.resolve("src/A.groovy").toString();
    compile(path, "class A {\n  def run(Book b) { b.title() }\n}\n");
    Location location = analyzer.definition(path, 1, 23); // on title
    assertNotNull(location);
    assertEquals(book, location.path);
    assertEquals(1, location.range.startLine);
  }

  @Test
  void definitionFromAnImportIsTheImportedClass() throws IOException {
    String shelf = write("src/misc/Shelf.groovy", "package storage\n\nclass Shelf {\n  Shelf(String label) {}\n}\n");
    index.put("storage.Shelf", shelf);
    String path = tmp.resolve("src/A.groovy").toString();
    compile(path, "import storage.Shelf\nclass A {\n  def run() { new Shelf('x') }\n}\n");
    Location location = analyzer.definition(path, 0, 15); // on Shelf
    assertNotNull(location);
    assertEquals(shelf, location.path);
    assertEquals(2, location.range.startLine);
  }

  @Test
  void definitionOfALocalVariableIsInTheDocument() {
    String path = tmp.resolve("A.groovy").toString();
    compile(path, "class A {\n  def run() {\n    def count = 1\n    count + 1\n  }\n}\n");
    Location location = analyzer.definition(path, 3, 5);
    assertNotNull(location);
    assertEquals(path, location.path);
    assertEquals(2, location.range.startLine);
  }

  /** {@code new P()}: the constructor when the class declares it, else the class (no source for a default one). */
  /**
   * Groovy 3 and later count columns in code points; LSP positions count UTF-16 units, two for an emoji. The document,
   * a file read from disk and a comment's text all keep their emoji.
   */
  @Test
  void columnsAfterAnEmojiCountUtf16Units() throws IOException {
    String other = write("src/Other.groovy", "class Other {\n  def s = '\uD83D\uDE00'; def target = 1\n}\n");
    index.put("Other", other);
    String path = tmp.resolve("src/A.groovy").toString();
    CompileResult result = compile(path, "class A {\n  /** Counts \uD83D\uDE00 things. */\n  def run(Other other) {\n"
        + "    def count = 1; ['\uD83D\uDE00', count, new Missing(), other.target]\n  }\n}\n");
    assertEquals(List.of(path + ":4:34: unable to resolve class Missing"), errors(result));
    assertEquals("4:9-4:14", definitionRange(path, 3, 26)); // on count, after the emoji
    assertEquals("4:9-4:14", definitionRange(path, 3, 30));
    Location target = analyzer.definition(path, 3, 56);
    assertNotNull(target);
    assertEquals(other + ":2:17", target.path + ":" + target.range.toString().split("-")[0]);
    assertTrue(analyzer.hover(path, 2, 7).endsWith("---\n\nCounts \uD83D\uDE00 things."), analyzer.hover(path, 2, 7));
  }

  /** A letter outside the BMP in a name (mathematical italic x): the name still parses, and columns after it are right. */
  @Test
  void aNameWithALetterOutsideTheBmpResolves() {
    String path = tmp.resolve("A.groovy").toString();
    CompileResult result = compile(path, "class A {\n  def run() {\n    def \uD835\uDC65 = 1; [\uD835\uDC65, new Missing()]\n  }\n}\n");
    assertEquals(List.of(path + ":3:22: unable to resolve class Missing"), errors(result));
    assertEquals("3:9-3:11", definitionRange(path, 2, 17)); // on the name's use
  }

  @Test
  void definitionOfAConstructorCallWithoutADeclaredConstructorIsTheClass() {
    String path = tmp.resolve("A.groovy").toString();
    compile(path, "class P {}\nclass Q {\n  Q(int n) {}\n}\nclass A {\n  def run() { [new P(), new Q(1)] }\n}\n");
    Location p = analyzer.definition(path, 5, 18); // on P
    assertNotNull(p);
    assertEquals(0, p.range.startLine);
    Location q = analyzer.definition(path, 5, 27); // on Q
    assertNotNull(q);
    assertEquals(2, q.range.startLine);
  }

  @Test
  void definitionOfAJdkMethodIsNull() {
    String path = tmp.resolve("A.groovy").toString();
    compile(path, "class A {\n  def run() { 'x'.toUpperCase() }\n}\n");
    assertNull(analyzer.definition(path, 1, 19)); // on toUpperCase
  }

  /** The range of the definition at a position in the document, as {@link Range#toString()} gives it (1-based), or null. */
  private String definitionRange(String path, int line, int column) {
    Location location = analyzer.definition(path, line, column);
    if (location == null) {
      return null;
    }
    assertEquals(path, location.path);
    return location.range.toString();
  }

  @Test
  void definitionOfAParameterIsItsDeclaration() {
    String path = tmp.resolve("A.groovy").toString();
    compile(path, "class A {\n  A(int param) {\n  }\n  void run(int param) {\n    param\n  }\n}\n");
    assertEquals("2:5-2:14", definitionRange(path, 1, 10), "on a constructor's parameter");
    assertEquals("4:12-4:21", definitionRange(path, 3, 16), "on a method's parameter");
    assertEquals("4:12-4:21", definitionRange(path, 4, 6), "on a use of it");
  }

  @Test
  void definitionOfAMemberOfAnArrayItemIsTheMember() {
    String path = tmp.resolve("A.groovy").toString();
    compile(path, "class A {\n  A() {\n    A[] items\n    items[0].hello\n  }\n  public String hello\n}\n");
    assertEquals("6:3-6:22", definitionRange(path, 3, 15));
  }

  /** A field, a method and a class of the document: from their declarations, an assignment, a call, a type, a class expression. */
  @Test
  void definitionOfTheDocumentsMembersAndClasses() {
    String path = tmp.resolve("A.groovy").toString();
    compile(path, "class A {\n  public int memberVar\n  public void memberMethod() {}\n  public static void staticMethod() {}\n  A() {\n"
        + "    memberVar = 123\n    memberMethod()\n    A a\n    A.staticMethod()\n  }\n}\n");
    assertEquals("2:3-2:23", definitionRange(path, 1, 18), "on the field's declaration");
    assertEquals("2:3-2:23", definitionRange(path, 5, 6), "on an assignment to the field");
    assertEquals("3:3-3:32", definitionRange(path, 2, 16), "on the method's declaration");
    assertEquals("3:3-3:32", definitionRange(path, 6, 6), "on a call of the method");
    assertEquals("1:1-11:2", definitionRange(path, 0, 6), "on the class's declaration");
    assertEquals("1:1-11:2", definitionRange(path, 7, 4), "on a variable's type");
    assertEquals("1:1-11:2", definitionRange(path, 8, 4), "on a class expression");
  }

  /** A class read from a class file: its source file, when the lookup has one, and the comment there. */
  @Test
  void definitionAndHoverOfAJdkMemberUseItsSourceFile() throws IOException {
    String source = write("jdk/java/lang/String.java", "package java.lang;\n\n/** A string. */\npublic final class String {\n"
        + "  /**\n   * Upper case, by the rules of {@code locale}.\n   * @param locale the rules\n   */\n  public String toUpperCase(Locale locale) { return this; }\n\n"
        + "  /** Upper case, by the default locale's rules. */\n  public String toUpperCase() {\n    return toUpperCase(Locale.getDefault());\n  }\n}\n");
    classSources.put("java.lang.String", source);
    String path = tmp.resolve("A.groovy").toString();
    compile(path, "class A {\n  def run() { 'x'.toUpperCase() }\n  def all() { String.valueOf(1) }\n}\n");

    Location method = analyzer.definition(path, 1, 19); // on toUpperCase
    assertNotNull(method);
    assertEquals(source + ":11:16", method.path + ":" + method.range.startLine + ":" + method.range.startColumn);
    String hover = analyzer.hover(path, 1, 19);
    assertTrue(hover.endsWith("---\n\nUpper case, by the default locale's rules."), hover);

    Location type = analyzer.definition(path, 2, 15); // on String
    assertNotNull(type);
    assertEquals(source + ":3", type.path + ":" + type.range.startLine);
    Location missing = analyzer.definition(path, 2, 22); // valueOf: not in that file, so its class
    assertNotNull(missing);
    assertEquals(3, missing.range.startLine);
  }

  /**
   * A constructor call of a class read from a class file: hover shows the constructor it calls, with the comment in its
   * source, and definition goes to it there. A constructor its source does not write (Java's default one) goes to the
   * class; one of a class with no source shows its label and has no definition.
   */
  @Test
  void aConstructorCallOfAClassFileShowsTheConstructor() throws IOException {
    String file = write("jdk/java/io/File.java", "package java.io;\n\n/** A file. */\npublic class File {\n"
        + "  /** A file of a path. */\n  public File(String pathname) {}\n  /** A file in a folder. */\n  public File(File parent, String child) {}\n}\n");
    classSources.put("java.io.File", file);
    String object = write("jdk/java/lang/Object.java", "package java.lang;\n\n/** The root. */\npublic class Object {\n}\n");
    classSources.put("java.lang.Object", object);
    String path = tmp.resolve("A.groovy").toString();
    String body = "class A {\n  def run(File f) {\n    [new File('a'), new File(f, 'b'), new Object(), new StringBuilder()]\n  }\n}\n";
    for (String text : List.of(body, "@groovy.transform.CompileStatic " + body)) {
      String where = text == body ? "dynamic" : "static";
      assertEquals(List.of(), errors(compile(path, text)), where);
      assertEquals("public File(String pathname)\n```\n\n---\n\nA file of a path.", analyzer.hover(path, 2, 10).split("\n", 2)[1], where);
      assertEquals(file + ":5:9", location(analyzer.definition(path, 2, 10)), where);
      assertEquals("public File(File parent, String child)\n```\n\n---\n\nA file in a folder.", analyzer.hover(path, 2, 25).split("\n", 2)[1], where);
      assertEquals(file + ":7:9", location(analyzer.definition(path, 2, 25)), where);
      assertEquals("public Object()\n```", analyzer.hover(path, 2, 43).split("\n", 2)[1], where);
      assertEquals(object + ":3:13", location(analyzer.definition(path, 2, 43)), where);
      assertEquals("public StringBuilder()\n```", analyzer.hover(path, 2, 57).split("\n", 2)[1], where);
      assertNull(analyzer.definition(path, 2, 57), where);
    }
  }

  /**
   * {@code super(...)} reaches a constructor of the superclass, and {@code this(...)} one of the class itself, chosen by
   * the arguments, in dynamic code as in static code: a source superclass, a class file one, a protected one in another
   * package, and a superclass that writes no constructor, which shows the class.
   */
  @Test
  void superAndThisCallsReachTheConstructorsOfTheSuperclassAndTheClass() {
    String path = tmp.resolve("A.groovy").toString();
    String body = "package p\nclass B {\n  /** The int one. */\n  protected B(int a) {}\n  /** The String one. */\n  B(String s) {}\n}\n"
        + "class P {}\nclass A extends B {\n  A() {\n    super(1)\n  }\n  A(String s) {\n    super(s)\n  }\n  A(long l) {\n    this()\n  }\n}\n"
        + "class L extends ArrayList {\n  L(int n) {\n    super(n)\n  }\n}\nclass Q extends P {\n  Q() {\n    super()\n  }\n}\n"
        + "class W extends FilterWriter {\n  W(Writer w) {\n    super(w)\n  }\n}\n";
    // on Groovy 2.5 the call's position starts at its parenthesis, not at the keyword (issue 68)
    boolean groovy25 = groovy.lang.GroovySystem.getVersion().startsWith("2.");
    int onSuper = groovy25 ? 9 : 5;
    int onThis = groovy25 ? 8 : 5;
    for (String mode : List.of("", "@groovy.transform.CompileStatic ")) {
      String where = mode.isEmpty() ? "dynamic" : "static";
      String text = body.replace("class ", mode + "class ");
      assertEquals(List.of(), errors(compile(path, text)), where);
      List<String> lines = List.of(text.split("\n"));
      int superInt = lines.indexOf("    super(1)");
      assertEquals("protected B(int a)\n```\n\n---\n\nThe int one.", analyzer.hover(path, superInt, onSuper).split("\n", 2)[1], where);
      assertEquals(path + ":3:2", location(analyzer.definition(path, superInt, onSuper)), where);
      int superString = lines.indexOf("    super(s)");
      assertEquals("B(String s)\n```\n\n---\n\nThe String one.", analyzer.hover(path, superString, onSuper).split("\n", 2)[1], where);
      assertEquals(path + ":5:2", location(analyzer.definition(path, superString, onSuper)), where);
      int thisCall = lines.indexOf("    this()");
      assertEquals("A()\n```", analyzer.hover(path, thisCall, onThis).split("\n", 2)[1], where);
      assertEquals(path + ":" + lines.indexOf("  A() {") + ":2", location(analyzer.definition(path, thisCall, onThis)), where);
      int superList = lines.indexOf("    super(n)");
      assertEquals("public ArrayList(int ", analyzer.hover(path, superList, onSuper).split("\n", 2)[1].substring(0, 21), where);
      int superNone = lines.indexOf("    super()");
      assertEquals("class P\n```", analyzer.hover(path, superNone, onSuper).split("\n", 3)[2], where);
      assertEquals(path + ":" + lines.indexOf(mode + "class P {}") + ":0", location(analyzer.definition(path, superNone, onSuper)), where);

      SignatureHelp help = analyzer.signatureHelp(new CompileRequest(path, text, lookup, () -> false), superInt, 10);
      assertEquals(List.of("protected B(int a)", "B(String s)"), labels(help), where);
      assertEquals(0, help.activeSignature, where);
      help = analyzer.signatureHelp(new CompileRequest(path, text, lookup, () -> false), superString, 10);
      assertEquals(1, help.activeSignature, where);
      help = analyzer.signatureHelp(new CompileRequest(path, text, lookup, () -> false), superList, 10);
      assertTrue(labels(help).get(help.activeSignature).startsWith("public ArrayList(int "), where + ": " + labels(help));
      help = analyzer.signatureHelp(new CompileRequest(path, text, lookup, () -> false), thisCall, 9);
      assertTrue(labels(help).contains("A()"), where + ": " + labels(help));
      help = analyzer.signatureHelp(new CompileRequest(path, text, lookup, () -> false), lines.indexOf("    super(w)"), 10);
      assertEquals(1, labels(help).size(), where + ": " + labels(help));
      assertTrue(labels(help).get(0).startsWith("protected FilterWriter(Writer "), where + ": " + labels(help));
    }
  }

  private static String location(Location location) {
    return location == null ? null : location.path + ":" + location.range.startLine + ":" + location.range.startColumn;
  }

  /** Grails's render and save: the class of the compile has only a generated bridge; the trait's source declares it. */
  @Test
  void definitionOfAMethodFromACompiledTraitIsInTheTraitsSource() throws Exception {
    String trait = write("lib/lib/Greets.groovy", "package lib\n\ntrait Greets {\n  /** Says hello. */\n  String greet(String name) { 'hello ' + name }\n}\n");
    Path classes = tmp.resolve("classes");
    org.codehaus.groovy.control.CompilerConfiguration config = new org.codehaus.groovy.control.CompilerConfiguration();
    config.setTargetDirectory(classes.toFile());
    org.codehaus.groovy.control.CompilationUnit compiled = new org.codehaus.groovy.control.CompilationUnit(config);
    compiled.addSource(new java.io.File(trait));
    compiled.compile();
    classSources.put("lib.Greets", trait);

    try (java.net.URLClassLoader loader = new java.net.URLClassLoader(new URL[] { classes.toUri().toURL() }, getClass().getClassLoader())) {
      GroovyAnalyzer built = new GroovyAnalyzer(loader);
      try {
        String document = tmp.resolve("src/A.groovy").toString();
        CompileResult result = built.compile(new CompileRequest(document, "class A implements lib.Greets {\n  def run() { greet('x') }\n}\n", lookup, () -> false));
        assertEquals(List.of(), errors(result));
        Location location = built.definition(document, 1, 15); // on greet
        assertNotNull(location);
        assertEquals(trait + ":4", location.path + ":" + location.range.startLine);
        assertTrue(built.hover(document, 1, 15).endsWith("Says hello."), built.hover(document, 1, 15));
      } finally {
        built.close();
      }
    }
  }

  @Test
  void hoverShowsTheSignatureAndTheDocumentationComment() {
    String path = tmp.resolve("A.groovy").toString();
    compile(path, "class A {\n  /**\n   * Counts things.\n   * Each {@code what} once, see {@link #run}.\n   * @param what the thing\n   */\n"
        + "  int count(String what) { 1 }\n  def run() { count('x') }\n}\n");
    String hover = analyzer.hover(path, 7, 15);
    assertNotNull(hover);
    assertTrue(hover.startsWith("```groovy\nint count(String what)\n```"), hover);
    // Groovy 3 and later attach the comment to the node; on 2.5 it is read from the document's text. Either way a line
    // with an inline tag stays, and the block tags go.
    assertTrue(hover.endsWith("---\n\nCounts things.\nEach `what` once, see `run`."), hover);
  }

  /** The comment is read from the text each source was compiled from: a pulled-in file's, and the open document's own. */
  @Test
  void documentationOfProjectDeclarationsIsReadOnEveryGroovy() throws IOException {
    index.put("app.Tally", write("src/app/Tally.groovy", "package app\n\n/** Keeps a tally. */\nclass Tally {\n  /** How many so far. */\n  int total\n\n"
        + "  /**\n   * Adds to the tally.\n   * @param amount how much\n   */\n  @Deprecated\n  void add(int amount) { total += amount }\n  void reset() {}\n}\n"));
    String path = tmp.resolve("src/app/A.groovy").toString();
    String text = "package app\n\nclass A {\n  /** Not saved yet. */\n  int fresh() { 1 }\n  def run(Tally tally) {\n    tally.add(1)\n    tally.reset()\n    tally.total\n    fresh()\n    Tally.name\n  }\n}\n";
    assertEquals(List.of(), errors(compile(path, text)));
    assertTrue(analyzer.hover(path, 10, 5).endsWith("---\n\nKeeps a tally."), analyzer.hover(path, 10, 5)); // Tally
    assertTrue(analyzer.hover(path, 6, 11).contains("---\n\nAdds to the tally."), analyzer.hover(path, 6, 11)); // add
    assertFalse(analyzer.hover(path, 7, 11).contains("---"), analyzer.hover(path, 7, 11)); // reset has no comment
    assertTrue(analyzer.hover(path, 8, 11).endsWith("---\n\nHow many so far."), analyzer.hover(path, 8, 11)); // total
    assertTrue(analyzer.hover(path, 9, 5).endsWith("---\n\nNot saved yet."), analyzer.hover(path, 9, 5)); // fresh
    SignatureHelp help = analyzer.signatureHelp(new CompileRequest(path, text, lookup, () -> false), 6, 14);
    assertTrue(help.signatures.get(0).documentation.startsWith("Adds to the tally."), help.signatures.get(0).documentation);
  }

  /** A trait of the project: the class has only a generated bridge without a position, the trait's source declares the method. */
  @Test
  void aMethodFromATraitOfTheProjectIsFoundInTheTraitsSource() throws IOException {
    String trait = write("src/app/Greets.groovy", "package app\n\ntrait Greets {\n  /** Who is greeted. */\n  String greeted\n\n  /** Says hello. */\n  String greet(String name) { 'hello ' + name }\n}\n");
    index.put("app.Greets", trait);
    String path = tmp.resolve("src/app/A.groovy").toString();
    String text = "package app\n\nclass A implements Greets {\n  def run() {\n    greet('x')\n    getGreeted()\n  }\n}\n";
    assertEquals(List.of(), errors(compile(path, text)));
    Location method = analyzer.definition(path, 4, 6); // on greet
    assertNotNull(method);
    assertEquals(trait + ":7:9", method.path + ":" + method.range.startLine + ":" + method.range.startColumn);
    assertTrue(analyzer.hover(path, 4, 6).endsWith("---\n\nSays hello."), analyzer.hover(path, 4, 6));
    Location getter = analyzer.definition(path, 5, 6); // on getGreeted: the property
    assertNotNull(getter);
    assertEquals(trait + ":4:9", getter.path + ":" + getter.range.startLine + ":" + getter.range.startColumn);
    assertTrue(analyzer.hover(path, 5, 6).endsWith("---\n\nWho is greeted."), analyzer.hover(path, 5, 6));
    SignatureHelp help = analyzer.signatureHelp(new CompileRequest(path, text, lookup, () -> false), 4, 11);
    assertEquals("Says hello.", help.signatures.get(0).documentation);
  }

  /** Completion resolve and signature help read the same comment as hover for a member that comes from a class file. */
  @Test
  void resolveAndSignatureHelpShowTheCommentOfAClassFilesMember() throws IOException {
    classSources.put("java.lang.String", write("jdk/java/lang/String.java", "package java.lang;\n\npublic final class String {\n"
        + "  /** Whether it starts with {@code prefix}. */\n  public boolean startsWith(String prefix) { return true; }\n\n"
        + "  /** The same, from an offset. */\n  public boolean startsWith(String prefix, int offset) { return true; }\n}\n"));
    String path = tmp.resolve("A.groovy").toString();
    String text = "class A {\n  def run(String s) {\n    s.startsWith('x')\n    s.startsW\n  }\n}\n";
    CompletionList list = complete(path, text, 3, 13);
    Completion startsWith = list.items.stream().filter(c -> c.label.equals("startsWith")).findFirst().orElseThrow();
    String documentation = analyzer.resolveCompletion(path, startsWith.id).documentation;
    assertTrue(documentation != null && (documentation.startsWith("Whether it starts with") || documentation.startsWith("The same, from an offset.")), documentation);
    SignatureHelp help = analyzer.signatureHelp(new CompileRequest(path, text.replace("    s.startsW\n", ""), lookup, () -> false), 2, 18);
    List<String> documented = new ArrayList<>();
    for (SignatureHelp.Signature signature : help.signatures) {
      documented.add(signature.label + ": " + signature.documentation);
    }
    assertEquals(2, documented.size(), documented.toString());
    assertTrue(documented.contains("public boolean startsWith(String prefix): Whether it starts with `prefix`."), documented.toString());
    assertTrue(documented.contains("public boolean startsWith(String prefix, int offset): The same, from an offset."), documented.toString());
  }

  /** Signature help reads a class file's source once for all the overloads it lists, not once for each. */
  @Test
  void signatureHelpReadsTheSourceOfAClassFileOnceForAllItsOverloads() throws IOException {
    classSources.put("java.lang.Math", write("jdk/java/lang/Math.java", "package java.lang;\n\npublic final class Math {\n"
        + "  /** The greater of two ints. */\n  public static int max(int a, int b) { return a; }\n"
        + "  /** The greater of two longs. */\n  public static long max(long a, long b) { return a; }\n"
        + "  /** The greater of two floats. */\n  public static float max(float a, float b) { return a; }\n"
        + "  /** The greater of two doubles. */\n  public static double max(double a, double b) { return a; }\n}\n"));
    String path = tmp.resolve("A.groovy").toString();
    String text = "class A {\n  def run() {\n    Math.max(1, 2)\n  }\n}\n";
    assertEquals(List.of(), errors(compile(path, text)));
    classSourceCalls.clear();
    SignatureHelp help = analyzer.signatureHelp(new CompileRequest(path, text, lookup, () -> false), 2, 14);
    List<String> documented = new ArrayList<>();
    for (SignatureHelp.Signature signature : help.signatures) {
      documented.add(signature.label + ": " + signature.documentation);
    }
    Collections.sort(documented);
    assertEquals(List.of("public static double max(double a, double b): The greater of two doubles.", "public static float max(float a, float b): The greater of two floats.",
        "public static int max(int a, int b): The greater of two ints.", "public static long max(long a, long b): The greater of two longs."), documented);
    assertEquals(List.of("java.lang.Math"), classSourceCalls);
  }

  /**
   * A Groovy extension method, read from the type checker's cache, names its parameters {@code argN}. Signature help,
   * hover and completion name them as the extension class's source does, without its first.
   */
  @Test
  void anExtensionMethodShowsTheParameterNamesOfItsSource() throws IOException {
    classSources.put("org.codehaus.groovy.runtime.DefaultGroovyMethods", write("groovy/org/codehaus/groovy/runtime/DefaultGroovyMethods.java",
        "package org.codehaus.groovy.runtime;\n\npublic class DefaultGroovyMethods {\n"
        + "  /** The first {@code num} elements. */\n  public static <T> List<T> take(List<T> self, int num) { return null; }\n"
        + "  public static <T, U, V> U inject(Collection<T> self, U initialValue,\n"
        + "      @ClosureParams(value = FromString.class, options = \"U,T\") Closure<V> closure) { return null; }\n}\n"));
    String path = tmp.resolve("A.groovy").toString();
    String body = "class A {\n  def run(List<Integer> nums) {\n    nums.take(1)\n    nums.inject(0, { a, b -> a })\n  }\n}\n";
    for (String text : List.of(body, "@groovy.transform.CompileStatic " + body)) {
      String where = text == body ? "dynamic" : "static";
      compile(path, text);
      SignatureHelp take = analyzer.signatureHelp(new CompileRequest(path, text, lookup, () -> false), 2, 14);
      assertEquals(List.of("public <T> List<T> take(int num)"), labels(take), where);
      assertEquals(List.of("int num"), take.signatures.get(0).parameters, where);
      assertEquals("public <T> List<T> take(int num)", analyzer.hover(path, 2, 10).split("\n")[1], where);
      SignatureHelp inject = analyzer.signatureHelp(new CompileRequest(path, text, lookup, () -> false), 3, 18);
      assertTrue(inject.signatures.get(inject.activeSignature).label.matches(".* inject\\(U initialValue, Closure<V> closure\\)"), where + ": " + labels(inject));
      String completed = (text == body ? "" : "@groovy.transform.CompileStatic ") + "class A {\n  def run(List<Integer> nums) {\n    nums.ta\n  }\n}\n";
      Completion item = complete(path, completed, 2, 11).items.stream().filter(c -> c.label.equals("take")).findFirst().orElseThrow();
      assertEquals("public <T> List<T> take(int num)", analyzer.resolveCompletion(path, item.id).detail, where);
    }
  }

  /**
   * A Groovy extension method, such as {@code DefaultGroovyMethods.take(List, int)}, is called without its first
   * parameter. Signature help lists it as it is called, once for each parameter list (the overload for the nearest
   * type), after the type's own methods, and a class name gets the static ones ({@code Thread.start}), not the class's
   * instance methods. Hover shows it the same way, and its comment and definition come from the extension class's source.
   */
  @Test
  void signatureHelpListsGroovyExtensionMethodsAsTheyAreCalled() throws IOException {
    String dgm = write("groovy/org/codehaus/groovy/runtime/DefaultGroovyMethods.java", "package org.codehaus.groovy.runtime;\n\n"
        + "public class DefaultGroovyMethods {\n  /** The first {@code num} elements. */\n  public static <T> List<T> take(List<T> self, int num) { return null; }\n}\n");
    classSources.put("org.codehaus.groovy.runtime.DefaultGroovyMethods", dgm);
    String path = tmp.resolve("A.groovy").toString();
    String body = "class A {\n  def run(List<Integer> nums) {\n    nums.take(1)\n    nums.inject(0, { a, b -> a })\n    Thread.start('t') { }\n"
        + "    nums.size()\n  }\n}\n";
    for (String text : List.of(body, "@groovy.transform.CompileStatic " + body)) {
      String where = text == body ? "dynamic" : "static";
      compile(path, text);
      SignatureHelp take = analyzer.signatureHelp(new CompileRequest(path, text, lookup, () -> false), 2, 14);
      assertNotNull(take, where + ": nums.take(");
      assertEquals(1, take.signatures.size(), where + ": the List overload only, not Iterable's too: " + labels(take));
      assertTrue(take.signatures.get(0).label.matches("public <T> List<T> take\\(int \\w+\\)"), where + ": " + labels(take));
      assertEquals("The first `num` elements.", take.signatures.get(0).documentation, where);
      assertEquals(0, take.activeParameter, where);
      String hover = analyzer.hover(path, 2, 10);
      assertNotNull(hover, where + ": hover on take");
      assertTrue(hover.split("\n")[1].matches("public <T> List<T> take\\(int \\w+\\)"), where + ": " + hover);
      assertTrue(hover.endsWith("The first `num` elements."), where + ": " + hover);
      assertEquals(dgm, analyzer.definition(path, 2, 10).path, where);
      assertEquals(4, analyzer.definition(path, 2, 10).range.startLine, where);

      SignatureHelp inject = analyzer.signatureHelp(new CompileRequest(path, text, lookup, () -> false), 3, 18);
      assertNotNull(inject, where + ": nums.inject(0, ");
      assertEquals(inject.signatures.size(), labels(inject).stream().distinct().count(), where + ": each parameter list once: " + labels(inject));
      assertEquals(1, inject.activeParameter, where);
      assertTrue(inject.signatures.get(inject.activeSignature).label.matches(".* inject\\(U \\w+, Closure<V> \\w+\\)"), where + ": " + labels(inject));

      SignatureHelp start = analyzer.signatureHelp(new CompileRequest(path, text, lookup, () -> false), 4, 17);
      assertNotNull(start, where + ": Thread.start(");
      assertFalse(labels(start).contains("public void start()"), where + ": an instance method, not on a class name: " + labels(start));
      assertTrue(start.signatures.get(start.activeSignature).label.matches("public static Thread start\\(String \\w+, Closure \\w+\\)"), where + ": " + labels(start));
      assertNull(start.signatures.get(start.activeSignature).documentation, where + ": not Thread's own start");

      SignatureHelp size = analyzer.signatureHelp(new CompileRequest(path, text, lookup, () -> false), 5, 14);
      assertEquals(List.of("public int size()"), labels(size), where + ": List's own size, not also DefaultGroovyMethods.size(Iterable)");
    }
  }

  /**
   * A project's own extension class, such as matrix-core's {@code RowExtension}, comes to the compile from its class
   * file, as Groovy finds extension methods through the class loader. Its comment and definition come from the source the
   * workspace declares it in.
   */
  @Test
  void anExtensionMethodOfTheWorkspaceGoesToItsSource() throws IOException {
    String extension = write("src/org/codehaus/groovy/runtime/DefaultGroovyMethods.groovy", "package org.codehaus.groovy.runtime\n\n"
        + "class DefaultGroovyMethods {\n  /** The first {@code num} elements. */\n  static <T> List<T> take(List<T> self, int num) { null }\n}\n");
    index.put("org.codehaus.groovy.runtime.DefaultGroovyMethods", extension);
    String path = tmp.resolve("A.groovy").toString();
    String body = "class A {\n  def run(List<Integer> nums) {\n    nums.take(1)\n  }\n}\n";
    for (String text : List.of(body, "@groovy.transform.CompileStatic " + body)) {
      String where = text == body ? "dynamic" : "static";
      compile(path, text);
      SignatureHelp take = analyzer.signatureHelp(new CompileRequest(path, text, lookup, () -> false), 2, 14);
      assertNotNull(take, where + ": nums.take(");
      assertEquals("The first `num` elements.", take.signatures.get(0).documentation, where);
      assertTrue(analyzer.hover(path, 2, 10).endsWith("The first `num` elements."), where);
      assertEquals(extension, analyzer.definition(path, 2, 10).path, where);
      assertEquals(4, analyzer.definition(path, 2, 10).range.startLine, where);
    }
  }

  private static List<String> labels(SignatureHelp help) {
    return help == null ? null : help.signatures.stream().map(signature -> signature.label).collect(Collectors.toList());
  }

  /** Grails's idiom: render(view: 'x'), save(flush: true). Named arguments arrive as one map. */
  @Test
  void hoverOnACallWithNamedArgumentsPicksTheMapOverload() {
    String path = tmp.resolve("A.groovy").toString();
    compile(path, "class A {\n  void show(String text) {}\n  void show(Map options, Closure body) {}\n  void show(Map options) {}\n"
        + "  def run() { show(view: 'x') }\n}\n");
    String hover = analyzer.hover(path, 4, 15);
    assertNotNull(hover);
    assertEquals("void show(Map options)", hover.split("\n")[1]);
  }

  /** Signatures keep their types' arguments, wildcards and bounds: declared, read from a class file, and inferred. */
  @Test
  void hoverShowsTypeArguments() {
    String path = tmp.resolve("A.groovy").toString();
    String text = "class Box<T extends Number> extends ArrayList<T> {\n"
        + "  static List<Map<String, Integer>> rows(List<? extends Number> index, Map<String, ? super Integer> sink) { [] }\n"
        + "  T first(List<T> items) { items[0] }\n"
        + "  def run() {\n    List<String> names = ['a']\n    first(names)\n    Collections.emptyList()\n  }\n}\n"
        + "@groovy.transform.CompileStatic\nclass C {\n  def run(List<String> names) {\n    def sizes = names.collect { it.size() }\n  }\n}\n";
    assertEquals(List.of(), errors(compile(path, text)));
    Function<int[], String> signature = at -> analyzer.hover(path, at[0], at[1]).split("\n")[1];
    assertEquals("class Box<T extends Number> extends ArrayList<T>", signature.apply(new int[] { 0, 7 }));
    assertEquals("static List<Map<String, Integer>> rows(List<? extends Number> index, Map<String, ? super Integer> sink)",
        signature.apply(new int[] { 1, 37 }));
    assertEquals("T first(List<T> items)", signature.apply(new int[] { 5, 5 }));
    assertEquals("List<String> names", signature.apply(new int[] { 4, 19 }));
    assertEquals("public static final <T> List<T> emptyList()", signature.apply(new int[] { 6, 18 }));
    assertEquals("List<Integer> sizes", signature.apply(new int[] { 12, 9 }), "the type the checker infers");
  }

  /**
   * Hover, signature help, and completion details write a nested class as source does ({@code Map.Entry}), not by its
   * binary name ({@code Map$Entry}): from a class file and from the compile, nested twice, and with type arguments. An
   * anonymous class has no name to write, so it keeps its binary one.
   */
  @Test
  void nestedClassesShowAsSourceWritesThem() {
    String path = tmp.resolve("A.groovy").toString();
    String text = "package p\n@groovy.transform.CompileStatic\nclass A {\n  static class Outer {\n    static class In<T> {\n"
        + "      In<T> self(Map.Entry<String, T> entry) { this }\n    }\n  }\n"
        + "  Map.Entry<String, Integer> first(Map<String, Integer> map) {\n    Outer.In<Integer> deep = new Outer.In<Integer>()\n"
        + "    deep.self(null)\n    def simple = new AbstractMap.SimpleEntry<String, Integer>('a', 1)\n    def anon = new Runnable() { void run() {} }\n"
        + "    map.entrySet().first()\n  }\n}\n";
    assertEquals(List.of(), errors(compile(path, text)));
    Function<int[], String> signature = at -> analyzer.hover(path, at[0], at[1]).split("\n")[1];
    assertEquals("Map.Entry<String, Integer> first(Map<String, Integer> map)", signature.apply(new int[] { 8, 30 }));
    assertEquals("A.Outer.In<Integer> deep", signature.apply(new int[] { 9, 23 }));
    assertEquals("A.Outer.In<T> self(Map.Entry<String, T> entry)", signature.apply(new int[] { 10, 10 }));
    assertEquals("static class A.Outer.In<T>", analyzer.hover(path, 4, 18).split("\n")[2], "the class, after its package");
    assertEquals("AbstractMap.SimpleEntry<String, Integer> simple", signature.apply(new int[] { 11, 9 }));
    assertEquals("A$1 anon", signature.apply(new int[] { 12, 9 }));
    SignatureHelp help = analyzer.signatureHelp(new CompileRequest(path, text, lookup, () -> false), 11, 62);
    List<String> labels = help.signatures.stream().map(s -> s.label).collect(Collectors.toList());
    assertTrue(labels.stream().anyMatch(label -> label.startsWith("public AbstractMap.SimpleEntry(Map.Entry<?, ?> ")), labels.toString());
    CompletionList list = complete(path, text, 13, 8);
    Completion entrySet = list.items.stream().filter(c -> c.label.equals("entrySet")).findFirst().orElseThrow();
    assertEquals("public Set<Map.Entry<K, V>> entrySet()", analyzer.resolveCompletion(path, entrySet.id).detail);
  }

  /**
   * A property shows {@code static} and {@code final} as a field does, in the same order as a method. It shows no
   * visibility, as source writes none: Groovy makes the property public and its field private. A use in the class binds
   * to the field, and shows the property too.
   */
  @Test
  void aPropertyShowsItsModifiersAsAFieldDoes() {
    String path = tmp.resolve("A.groovy").toString();
    String text = "class A {\n  static int COUNT = 1\n  final int FIN = 2\n  static final String SF = 'x'\n  int plain\n"
        + "  private static int FIELD = 3\n  public static final int PFIELD = 4\n  def run() { COUNT + FIN + plain + FIELD }\n}\n"
        + "@groovy.transform.CompileStatic\nclass B {\n  static final int TOTAL = 1\n  def run() { TOTAL + A.PFIELD }\n}\n"
        + "class C {\n  def run() { A.COUNT + A.SF }\n}\n";
    assertEquals(List.of(), errors(compile(path, text)));
    Function<int[], String> signature = at -> analyzer.hover(path, at[0], at[1]).split("\n")[1];
    assertEquals("static int COUNT", signature.apply(new int[] { 1, 14 }));
    assertEquals("final int FIN", signature.apply(new int[] { 2, 13 }));
    assertEquals("static final String SF", signature.apply(new int[] { 3, 23 }));
    assertEquals("int plain", signature.apply(new int[] { 4, 7 }));
    assertEquals("private static int FIELD", signature.apply(new int[] { 5, 22 }));
    assertEquals("public static final int PFIELD", signature.apply(new int[] { 6, 27 }));
    assertEquals("static int COUNT", signature.apply(new int[] { 7, 15 }), "a use in the class, which binds to the field");
    assertEquals("final int FIN", signature.apply(new int[] { 7, 23 }), "a use in the class, which binds to the field");
    assertEquals("static final int TOTAL", signature.apply(new int[] { 11, 20 }));
    assertEquals("static final int TOTAL", signature.apply(new int[] { 12, 15 }), "a use in static code");
    assertEquals("public static final int PFIELD", signature.apply(new int[] { 12, 25 }), "a use in static code");
    assertEquals("static int COUNT", signature.apply(new int[] { 15, 17 }), "a use from another class");
    assertEquals("static final String SF", signature.apply(new int[] { 15, 27 }), "a use from another class");
    CompletionList list = complete(path, text, 15, 16);
    Completion count = list.items.stream().filter(c -> c.label.equals("COUNT")).findFirst().orElseThrow();
    assertEquals("static int COUNT", analyzer.resolveCompletion(path, count.id).detail);
  }

  /**
   * A label shows the visibility its declaration writes. A Groovy declaration that writes none shows none, though Groovy
   * makes it public: a method with only its return type, as one with {@code static}, and a constructor. One that writes
   * {@code public} after an annotation or another modifier shows it. A class file's declaration shows its own visibility.
   */
  @Test
  void aLabelShowsTheVisibilityItsDeclarationWrites() {
    String path = tmp.resolve("A.groovy").toString();
    // each key is a text on one line, with ^ before the character hovered
    Map<String, String> expected = new java.util.LinkedHashMap<>();
    expected.put("a.^n(", "int n(int x)");
    expected.put("a.^v(", "void v()");
    expected.put("i.^im(", "int im()");
    expected.put("a.^pn(", "public int pn()");
    expected.put("a.^ml(", "public int ml()");
    expected.put("a.^pr(", "protected int pr()");
    expected.put("a.^an(", "public int an()");
    expected.put("a.^sp(", "public static int sp()");
    expected.put("a.^toString(", "public String toString()");
    expected.put("A.^m(", "static int m(int x)");
    expected.put("A.^ps(", "public static int ps()");
    expected.put("a.^pf", "public int pf");
    expected.put("new ^A()", "A()");
    expected.put("new ^A(1)", "protected A(int a)");
    expected.put("new ^A('s')", "public A(String s)");
    expected.put("new ^A(1L)", "private A(long a)");
    expected.put("class ^A ", "class A");
    expected.put("class ^P ", "private static class A.P");
    expected.put("'x'.^trim(", "public String trim()");
    for (String mode : List.of("// dynamic", "@groovy.transform.CompileStatic")) {
      String text = mode + "\nclass A {\n  int n(int x) { x }\n  void v() {}\n  public int pn() { 1 }\n  public\n  int ml() { 1 }\n"
          + "  protected int pr() { 1 }\n  @Deprecated\n  public int an() { 1 }\n  static public int sp() { 1 }\n"
          + "  @Override public String toString() { '' }\n  static int m(int x) { x }\n  public static int ps() { 1 }\n  public int pf\n"
          + "  A() {}\n  protected A(int a) {}\n  public A(String s) {}\n  private A(long a) {}\n  def own() { new A(1L) }\n"
          + "  private static class P {}\n}\ninterface I {\n  int im()\n}\n" + mode + "\nclass B {\n  def run(A a, I i) {\n"
          + "    a.n(1)\n    a.v()\n    i.im()\n    a.pn()\n    a.ml()\n    a.pr()\n    a.an()\n    a.sp()\n    a.toString()\n"
          + "    A.m(1)\n    A.ps()\n    a.pf\n"
          + "    new A()\n    new A(1)\n    new A('s')\n    'x'.trim()\n    new StringBuilder('x')\n  }\n}\n";
      assertEquals(List.of(), errors(compile(path, text)), mode);
      List<String> lines = List.of(text.split("\n"));
      Map<String, String> found = new java.util.LinkedHashMap<>();
      for (String key : expected.keySet()) {
        String needle = key.replace("^", "");
        String at = lines.stream().filter(l -> l.contains(needle)).findFirst().orElseThrow();
        String hover = analyzer.hover(path, lines.indexOf(at), at.indexOf(needle) + key.indexOf('^'));
        found.put(key, hover == null ? null : hover.split("\n")[1]);
      }
      assertEquals(expected, found, mode);
      int line = lines.indexOf("    new StringBuilder('x')");
      SignatureHelp help = analyzer.signatureHelp(new CompileRequest(path, text, lookup, () -> false), line, 22);
      assertTrue(labels(help).stream().anyMatch(label -> label.startsWith("public StringBuilder(String ")), mode + ": " + labels(help));
    }
  }

  /**
   * A constructor label names its class as a class label does, without its package and with a nested class after its
   * outer class ({@code A.In}), in static and dynamic code and from a class file. An inner class that writes no
   * constructor shows the class. A class label shows {@code abstract}, {@code static}, and {@code final}, but not those
   * its kind implies: an interface is abstract, and a nested interface or enum is static.
   */
  @Test
  void aConstructorLabelNamesItsClassAsAClassLabelDoes() {
    String path = tmp.resolve("A.groovy").toString();
    // each key is a text on one line, with ^ before the character hovered; a label that ends with ( is compared up to it
    Map<String, String> expected = new java.util.LinkedHashMap<>();
    expected.put("new ^A(1)", "A(int a)");
    expected.put("new ^In(2)", "A.In(int x)");
    expected.put("new A.^In(3)", "A.In(int x)");
    expected.put("new ^Inner()", "class A.Inner");
    expected.put("new ^G<", "G(T t)");
    expected.put("new ^StringBuilder('x')", "public StringBuilder(");
    expected.put("new AbstractMap.^SimpleEntry('k', 1)", "public AbstractMap.SimpleEntry(");
    expected.put("new ^HashMap<", "public HashMap()");
    expected.put("class ^A ", "class A");
    expected.put("class ^In ", "static class A.In");
    expected.put("class ^Inner ", "class A.Inner");
    expected.put("class ^SF ", "static final class A.SF");
    expected.put("class ^P ", "private static class A.P");
    expected.put("enum ^E2 ", "enum A.E2");
    expected.put("enum ^SE ", "enum A.SE");
    expected.put("class ^G<", "class G<T>");
    expected.put("class ^F ", "final class F");
    expected.put("class ^Ab ", "abstract class Ab");
    expected.put("interface ^I ", "interface I");
    expected.put("enum ^E ", "enum E");
    expected.put("AbstractMap.^SimpleEntry se", "public static class AbstractMap.SimpleEntry<K, V> implements Map.Entry<K, V>, Serializable");
    expected.put("Character.^UnicodeBlock ub", "public static final class Character.UnicodeBlock extends Character.Subset");
    expected.put("Thread.^State ts", "public enum Thread.State");
    expected.put("Map.^Entry me", "public interface Map.Entry<K, V>");
    expected.put("^String s", STRING);
    expected.put("^AbstractMap am", "public abstract class AbstractMap<K, V> implements Map<K, V>");
    for (String mode : List.of("// dynamic", "@groovy.transform.CompileStatic")) {
      String text = "package p\n" + mode + "\nclass A {\n  A(int a) {}\n  static class In {\n    In(int x) {}\n  }\n  class Inner {}\n"
          + "  static final class SF {}\n  private static class P {}\n  enum E2 { X }\n  static enum SE { Y }\n  def run() {\n"
          + "    new A(1)\n    new In(2)\n    new A.In(3)\n    new Inner()\n    new G<String>('t')\n    new StringBuilder('x')\n"
          + "    new AbstractMap.SimpleEntry('k', 1)\n    new HashMap<String, Integer>()\n    AbstractMap.SimpleEntry se = null\n"
          + "    Character.UnicodeBlock ub = null\n    Thread.State ts = null\n    Map.Entry me = null\n    String s = null\n"
          + "    AbstractMap am = null\n  }\n}\nclass G<T> {\n  G(T t) {}\n}\nfinal class F {}\nabstract class Ab {}\n"
          + "interface I {}\nenum E { Z }\n";
      assertEquals(List.of(), errors(compile(path, text)), mode);
      List<String> lines = List.of(text.split("\n"));
      Map<String, String> found = new java.util.LinkedHashMap<>();
      for (Map.Entry<String, String> e : expected.entrySet()) {
        String needle = e.getKey().replace("^", "");
        String at = lines.stream().filter(l -> l.contains(needle)).findFirst().orElseThrow();
        String hover = analyzer.hover(path, lines.indexOf(at), at.indexOf(needle) + e.getKey().indexOf('^'));
        // a class's label comes after its package
        String label = hover == null ? null : List.of(hover.split("\n")).stream().skip(1).filter(l -> !l.startsWith("package ")).findFirst().orElse(null);
        found.put(e.getKey(), label != null && e.getValue().endsWith("(") && label.contains("(") ? label.substring(0, label.indexOf('(') + 1) : label);
      }
      assertEquals(expected, found, mode);
      int line = lines.indexOf("    new In(2)");
      assertEquals(List.of("A.In(int x)"), labels(analyzer.signatureHelp(new CompileRequest(path, text, lookup, () -> false), line, 11)), mode);
      line = lines.indexOf("    new AbstractMap.SimpleEntry('k', 1)");
      List<String> entries = labels(analyzer.signatureHelp(new CompileRequest(path, text, lookup, () -> false), line, 32));
      assertTrue(entries.stream().allMatch(label -> label.startsWith("public AbstractMap.SimpleEntry(")), mode + ": " + entries);
    }
  }

  /**
   * A class label names the class's kind as its declaration writes it: {@code enum}, {@code trait}, {@code record}
   * (Groovy 4 and later, native or emulated), {@code @interface}, {@code interface}, or {@code class}. It shows no
   * superclass that the kind implies ({@code Enum}, {@code Record}), and no modifier: a record is final, and a class
   * nested in an interface in source is static. It names the interfaces the class implements, or an interface extends,
   * but not those Groovy adds: {@code GroovyObject} to a class, {@code Annotation} to an annotation type.
   */
  @Test
  void aClassLabelNamesItsKindAsItsDeclarationWrites() {
    String path = tmp.resolve("A.groovy").toString();
    boolean records = !groovy.lang.GroovySystem.getVersion().matches("[23]\\..*");
    // each key is a text on one line, with ^ before the character hovered
    Map<String, String> expected = new java.util.LinkedHashMap<>();
    expected.put("enum ^E2 ", "enum A.E2");
    expected.put("enum ^SE ", "enum A.SE");
    expected.put("enum ^E ", "enum E implements I, Runnable");
    expected.put("enum ^EB ", "enum EB");
    expected.put("trait ^T ", "trait T");
    expected.put("trait ^TI ", "trait TI implements T, I");
    // the AST keeps no keyword for a super trait, and lists it after the others
    expected.put("trait ^TE ", "trait TE implements I, T");
    expected.put("@interface ^Ann ", "@interface Ann");
    expected.put("interface ^IE ", "interface IE extends I, Comparable<IE>");
    expected.put("class ^InI ", "class O.InI");
    expected.put("class ^SInI ", "class O.SInI");
    expected.put("enum ^EnI ", "enum O.EnI");
    expected.put("interface ^IfI ", "interface O.IfI");
    expected.put("class ^C ", "class C implements I, Comparable<C>");
    expected.put("class ^S ", "class S extends C implements Serializable");
    // an interface a transform adds stays, as the class file shows it
    expected.put("class ^Srt ", "class Srt implements Comparable<Srt>");
    // Groovy adds GroovyObject to every other class
    expected.put("class ^W ", "class W implements I, GroovyObject");
    expected.put("Thread.^State ts", "public enum Thread.State");
    expected.put("^Deprecated d", "public @interface Deprecated");
    expected.put("^ArrayList al", "public class ArrayList<E> extends AbstractList<E> implements List<E>, RandomAccess, Cloneable, Serializable");
    // a Groovy class file implements GroovyObject, and Groovy generated its methods; a Java class writes them
    expected.put("^ConfigSlurper cs", "public class ConfigSlurper");
    expected.put("^GroovyObjectSupport gs", "public abstract class GroovyObjectSupport implements GroovyObject");
    expected.put("^GroovyInterceptable gi", "public interface GroovyInterceptable extends GroovyObject");
    // a class file's node doesn't know its outer class, so it shows static as compiled, as Javadoc does
    expected.put("HttpResponse.^BodyHandlers bh", "public static class HttpResponse.BodyHandlers");
    if (records) {
      expected.put("record ^NR(", "record A.NR");
      expected.put("record ^R(", "record R");
      expected.put("record ^RI(", "record RI implements I");
    }
    for (String mode : List.of("// dynamic", "@groovy.transform.CompileStatic")) {
      String text = "package p\n" + mode + "\nclass A {\n  enum E2 { X }\n  static enum SE { Y }\n"
          + (records ? "  record NR(int n) {}\n" : "") + "  def run() {\n    Thread.State ts = null\n    Deprecated d = null\n    ArrayList al = null\n"
          + "    ConfigSlurper cs = null\n    GroovyObjectSupport gs = null\n    GroovyInterceptable gi = null\n"
          + "    java.net.http.HttpResponse.BodyHandlers bh = null\n  }\n}\nenum E implements I, Runnable {\n  Z\n  void run() {}\n}\n"
          + "enum EB {\n  A { int g() { 1 } }\n  int g() { 0 }\n}\ntrait T {}\ntrait TI implements T, I {}\ntrait TE extends T implements I {}\n@interface Ann {}\n"
          + "interface I {}\ninterface IE extends I, Comparable<IE> {}\n"
          + "interface O {\n  class InI {}\n  static class SInI {}\n  enum EnI { V }\n  interface IfI {}\n}\n"
          + "class C implements I, Comparable<C> {\n  int compareTo(C o) { 0 }\n}\nclass S extends C implements Serializable {}\n"
          + "class W implements I, GroovyObject {}\n"
          + "@groovy.transform.Sortable class Srt { int a }\n" + (records ? "record R(int a) {}\nrecord RI(int a) implements I {}\n" : "");
      assertEquals(List.of(), errors(compile(path, text)), mode);
      List<String> lines = List.of(text.split("\n"));
      Map<String, String> found = new java.util.LinkedHashMap<>();
      for (Map.Entry<String, String> e : expected.entrySet()) {
        String needle = e.getKey().replace("^", "");
        String at = lines.stream().filter(l -> l.contains(needle)).findFirst().orElseThrow();
        String hover = analyzer.hover(path, lines.indexOf(at), at.indexOf(needle) + e.getKey().indexOf('^'));
        // a class's label comes after its package
        found.put(e.getKey(), hover == null ? null : List.of(hover.split("\n")).stream().skip(1).filter(l -> !l.startsWith("package ")).findFirst().orElse(null));
      }
      assertEquals(expected, found, mode);
    }
  }

  /**
   * From Groovy 4, static compilation makes a property read through a class or another object a call to its getter,
   * and a write a call to its setter. The class compiled from source has neither yet: the type checker makes one, with
   * no position. Hover and definition show the property, as in dynamic code and on Groovy 2.5 and 3. A getter the
   * class declares stays that getter.
   */
  @Test
  void aPropertyReadInStaticCodeShowsTheProperty() {
    String path = tmp.resolve("A.groovy").toString();
    String text = "class A {\n  static int COUNT = 1\n  int plain\n  boolean flag\n  String label\n  String getLabel() { label }\n}\n"
        + "class Sub extends A {}\n@groovy.transform.CompileStatic\nclass B {\n  def run(A a, Sub s) {\n"
        + "    A.COUNT + a.plain + s.plain\n    boolean f = a.flag\n    String l = a.label\n    A.COUNT = 2\n    a.plain = 3\n  }\n}\n";
    assertEquals(List.of(), errors(compile(path, text)));
    Map<String, int[]> at = new java.util.LinkedHashMap<>();
    at.put("A.COUNT", new int[] { 11, 8 });
    at.put("a.plain", new int[] { 11, 17 });
    at.put("s.plain, a subclass", new int[] { 11, 27 });
    at.put("a.flag", new int[] { 12, 19 });
    at.put("a.label, with a declared getter", new int[] { 13, 18 });
    at.put("A.COUNT = 2", new int[] { 14, 8 });
    at.put("a.plain = 3", new int[] { 15, 7 });
    Map<String, String> found = new java.util.LinkedHashMap<>();
    for (Map.Entry<String, int[]> e : at.entrySet()) {
      String hover = analyzer.hover(path, e.getValue()[0], e.getValue()[1]);
      Location definition = analyzer.definition(path, e.getValue()[0], e.getValue()[1]);
      found.put(e.getKey(), (hover == null ? null : hover.split("\n")[1]) + " @" + (definition == null ? null : definition.range.startLine));
    }
    Map<String, String> expected = new java.util.LinkedHashMap<>();
    expected.put("A.COUNT", "static int COUNT @1");
    expected.put("a.plain", "int plain @2");
    expected.put("s.plain, a subclass", "int plain @2");
    expected.put("a.flag", "boolean flag @3");
    // Groovy 2.5 and 3 keep the property read, so it shows the property
    expected.put("a.label, with a declared getter", groovy.lang.GroovySystem.getVersion().matches("[23]\\..*") ? "String label @4"
        : "String getLabel() @5");
    expected.put("A.COUNT = 2", "static int COUNT @1");
    expected.put("a.plain = 3", "int plain @2");
    assertEquals(expected, found);
  }

  /**
   * A class file keeps no property: Groovy compiles one to a private field and accessors it marks {@code @Generated}.
   * Hover, definition, and completion show it as the property, in dynamic and static code, as one from source. A getter
   * the class declares stays that getter where static code calls it (Groovy 4 and later), and a private field with
   * accessors the class declares shows its getter, which Groovy calls.
   */
  @Test
  void aPropertyFromAClassFileShowsAsTheProperty() throws Exception {
    String props = write("lib/lib/Props.groovy", "package lib\n\nclass Props {\n  /** The count. */\n  static int COUNT = 1\n  static final String SF = 'x'\n"
        + "  int plain\n  boolean flag\n  String label\n  String getLabel() { label }\n  private String bare\n  String getBare() { bare }\n}\n");
    Path classes = tmp.resolve("classes");
    org.codehaus.groovy.control.CompilerConfiguration config = new org.codehaus.groovy.control.CompilerConfiguration();
    config.setTargetDirectory(classes.toFile());
    org.codehaus.groovy.control.CompilationUnit compiled = new org.codehaus.groovy.control.CompilationUnit(config);
    compiled.addSource(new java.io.File(props));
    compiled.compile();
    classSources.put("lib.Props", props);
    boolean groovy4 = !groovy.lang.GroovySystem.getVersion().matches("[23]\\..*");

    try (java.net.URLClassLoader loader = new java.net.URLClassLoader(new URL[] { classes.toUri().toURL() }, getClass().getClassLoader())) {
      GroovyAnalyzer built = new GroovyAnalyzer(loader);
      try {
        String path = tmp.resolve("src/D.groovy").toString();
        String body = "class D {\n  def run(Props a, Sub s) {\n    Props.COUNT + a.plain + s.plain\n    boolean f = a.flag\n    String l = a.label\n"
            + "    String b = a.bare\n    Props.COUNT = 2\n    a.plain = 3\n    a.getPlain()\n    Props.getCOUNT()\n  }\n}\n";
        Map<String, int[]> at = new java.util.LinkedHashMap<>();
        at.put("Props.COUNT", new int[] { 6, 11 });
        at.put("a.plain", new int[] { 6, 21 });
        at.put("s.plain, a subclass", new int[] { 6, 31 });
        at.put("a.flag", new int[] { 7, 19 });
        at.put("a.label, with a declared getter", new int[] { 8, 18 });
        at.put("a.bare, a field with a declared getter", new int[] { 9, 18 });
        at.put("Props.COUNT = 2", new int[] { 10, 11 });
        at.put("a.plain = 3", new int[] { 11, 7 });
        at.put("a.getPlain(), the getter called", new int[] { 12, 8 });
        at.put("Props.getCOUNT(), a getter with two leading capitals", new int[] { 13, 12 });
        at.put("plain in a subclass", new int[] { 2, 0 });
        for (String mode : List.of("// dynamic", "@groovy.transform.CompileStatic")) {
          String sub = (mode.startsWith("@") ? mode + " " : "") + "class Sub extends Props { def own() { plain } }";
          at.get("plain in a subclass")[1] = sub.indexOf("plain") + 1;
          String text = "import lib.Props\n\n" + sub + "\n" + mode + "\n" + body;
          assertEquals(List.of(), errors(built.compile(new CompileRequest(path, text, lookup, () -> false))), mode);
          Map<String, String> found = new java.util.LinkedHashMap<>();
          for (Map.Entry<String, int[]> e : at.entrySet()) {
            String hover = built.hover(path, e.getValue()[0], e.getValue()[1]);
            Location definition = built.definition(path, e.getValue()[0], e.getValue()[1]);
            found.put(e.getKey(), (hover == null ? null : hover.split("\n")[1]) + " @" + (definition == null ? null : definition.range.startLine));
          }
          boolean calls = groovy4 && mode.startsWith("@");
          Map<String, String> expected = new java.util.LinkedHashMap<>();
          expected.put("Props.COUNT", "static int COUNT @4");
          expected.put("a.plain", "int plain @6");
          expected.put("s.plain, a subclass", "int plain @6");
          expected.put("a.flag", "boolean flag @7");
          // static code on Groovy 4 and later calls the getter, as for a class from source
          expected.put("a.label, with a declared getter", calls ? "public String getLabel() @9" : "String label @8");
          // a private field is read through the getter the class declares, in dynamic and static code
          expected.put("a.bare, a field with a declared getter", "public String getBare() @11");
          expected.put("Props.COUNT = 2", "static int COUNT @4");
          expected.put("a.plain = 3", "int plain @6");
          expected.put("a.getPlain(), the getter called", "public int getPlain() @6");
          expected.put("Props.getCOUNT(), a getter with two leading capitals", "public static int getCOUNT() @4");
          expected.put("plain in a subclass", "int plain @6");
          assertEquals(expected, found, mode);
          assertTrue(built.hover(path, 6, 11).endsWith("---\n\nThe count."), mode + ": " + built.hover(path, 6, 11));
        }

        // a property is offered once, by its name; a getter with two leading capitals by the name Groovy reads, SF
        String text = "import lib.Props\n\nclass E {\n  def run(Props a) {\n    a.pl\n    a.la\n    a.ba\n    Props.S\n    Props.s\n  }\n}\n";
        built.compile(new CompileRequest(path, text, lookup, () -> false));
        Map<String, String> offered = new java.util.LinkedHashMap<>();
        for (int[] position : new int[][] { { 4, 8 }, { 5, 8 }, { 6, 8 }, { 7, 11 }, { 8, 11 } }) {
          CompletionList list = built.completion(new CompileRequest(path, text, lookup, () -> false), position[0], position[1]);
          for (Completion item : list.items) {
            if (item.kind == Completion.Kind.FIELD) {
              offered.put(item.label, built.resolveCompletion(path, item.id).detail);
            }
          }
        }
        Map<String, String> expected = new java.util.LinkedHashMap<>();
        expected.put("plain", "int plain");
        expected.put("label", "String label");
        expected.put("bare", "public String getBare()");
        expected.put("SF", "static final String SF");
        assertEquals(expected, offered);
      } finally {
        built.close();
      }
    }
  }

  /**
   * Groovy reads {@code x.class} as {@code x.getClass()}, on a primitive too, except on a Map, where it reads the key
   * {@code class}: in dynamic code, and in static code from Groovy 3. Static code on Groovy 2.5 calls {@code getClass()}
   * on a Map as well. {@code String.class} is a class literal.
   */
  @Test
  void xDotClassShowsGetClass() {
    String path = tmp.resolve("C.groovy").toString();
    String call = "    def a = [s.class, x.class, m.class, l.class, o.class, this.class, s?.class, String.class, lhm.class]";
    List<String> needles = List.of("s.class", "x.class", "m.class", "l.class", "o.class", "this.class", "s?.class", "String.class", "lhm.class");
    boolean groovy25 = groovy.lang.GroovySystem.getVersion().startsWith("2.");
    for (String mode : List.of("// dynamic", "@groovy.transform.CompileStatic")) {
      String text = mode + "\nclass C {\n  def run(String s, int x, Map m, List l, Object o) {\n    def lhm = new LinkedHashMap()\n" + call + "\n  }\n}\n";
      assertEquals(List.of(), errors(compile(path, text)), mode);
      Map<String, String> found = new java.util.LinkedHashMap<>();
      for (String needle : needles) {
        String hover = analyzer.hover(path, 4, call.indexOf(needle) + needle.length() - 1);
        found.put(needle, hover == null ? null
            : java.util.Arrays.stream(hover.split("\n")).skip(1).filter(line -> !line.startsWith("package ")).findFirst().orElse(null));
      }
      Map<String, String> expected = new java.util.LinkedHashMap<>();
      for (String needle : needles) {
        expected.put(needle, "public final Class<?> getClass()");
      }
      expected.put("String.class", STRING);
      // a Map reads the key class, but static code on Groovy 2.5 calls getClass()
      if (!(groovy25 && mode.startsWith("@"))) {
        expected.put("m.class", null);
        expected.put("lhm.class", null);
      }
      assertEquals(expected, found, mode);
    }
  }

  /**
   * Groovy reads a property through its getter when the class has no property of that name: a getter with no field, a
   * JDK getter ({@code s.bytes}), and a field with a getter, public or private. Only a read through {@code this} in the
   * field's own class reads the field. A Map reads a key. Static code calls the same members, on every version.
   */
  @Test
  void aPropertyReadThroughAGetterShowsTheGetter() {
    String path = tmp.resolve("A.groovy").toString();
    String own = "  def own(A o) { [this.priv, o.priv, this.pub, priv] }";
    String run = "    [a.only, A.STAT, a.priv, a.pub, s.bytes, s.class.simpleName, m.empty]";
    Map<String, String> expected = new java.util.LinkedHashMap<>();
    expected.put("a.only", "String getOnly() @6");
    expected.put("A.STAT", "static String getSTAT() @7");
    expected.put("a.priv", "String getPriv() @3");
    expected.put("a.pub", "String getPub() @5");
    expected.put("s.bytes", "public byte[] getBytes()");
    expected.put("s.class", "public final Class<?> getClass()");
    expected.put("class.simpleName", "public String getSimpleName()");
    expected.put("m.empty", null);
    expected.put("this.priv", "private String priv @2");
    expected.put("o.priv", "String getPriv() @3");
    expected.put("this.pub", "public String pub @4");
    expected.put(", priv", "private String priv @2");
    for (String mode : List.of("// dynamic", "@groovy.transform.CompileStatic")) {
      String text = mode + "\nclass A {\n  private String priv = 'p'\n  String getPriv() { priv }\n  public String pub = 'q'\n"
          + "  String getPub() { pub }\n  String getOnly() { 'o' }\n  static String getSTAT() { 's' }\n" + own + "\n}\n"
          + mode + "\nclass B {\n  def run(A a, String s, Map m) {\n" + run + "\n  }\n}\n";
      assertEquals(List.of(), errors(compile(path, text)), mode);
      Map<String, String> found = new java.util.LinkedHashMap<>();
      for (String needle : expected.keySet()) {
        int line = run.contains(needle) ? 13 : 8;
        int column = (line == 13 ? run : own).indexOf(needle) + needle.length() - 1;
        String hover = analyzer.hover(path, line, column);
        Location definition = analyzer.definition(path, line, column);
        String shown = hover == null ? null
            : java.util.Arrays.stream(hover.split("\n")).skip(1).filter(l -> !l.startsWith("package ")).findFirst().orElse(null);
        boolean inFile = definition != null && definition.path.endsWith("A.groovy");
        found.put(needle, shown == null ? null : inFile ? shown + " @" + definition.range.startLine : shown);
      }
      assertEquals(expected, found, mode);
    }

    // the type of x.class is Class, so completion after it offers Class's members
    String text = "class C {\n  def run(String s) {\n    s.class.\n  }\n}\n";
    assertTrue(labels(complete(path, text, 2, 12)).contains("simpleName"), labels(complete(path, text, 2, 12)).toString());
  }

  /**
   * A spread read, {@code l*.plain}, reads the property of each element of a list or an array, as a read through the
   * element would: its property, getter, or field ({@link #aPropertyReadThroughAGetterShowsTheGetter}). A spread call
   * calls each element's method. Either gives a list of what each element gives, and completion after {@code l*.}
   * offers the element's members. Static code keeps the spread read on every version.
   */
  @Test
  void aSpreadReadReachesEachElementsMember() {
    String path = tmp.resolve("A.groovy").toString();
    String run = "    [l*.plain, l*.own, l*.only, l*.pub, arr*.plain, ss*.bytes, ss*.empty, l*.class, ss*.trim(), l*.own.size()]";
    String write = "    l*.plain";
    Map<String, String> expected = new java.util.LinkedHashMap<>();
    expected.put("l*.plain", "int plain @2");
    expected.put("l*.own", "String own @3");
    expected.put("l*.only", "String getOnly() @5");
    expected.put("l*.pub", "String getPub() @7");
    expected.put("arr*.plain", "int plain @2");
    expected.put("ss*.bytes", "public byte[] getBytes()");
    expected.put("ss*.empty", "public boolean isEmpty()");
    expected.put("l*.class", "public final Class<?> getClass()");
    expected.put("ss*.trim", "public String trim()");
    expected.put("size", "public int size()");
    expected.put(write, "int plain @2");
    for (String mode : List.of("// dynamic", "@groovy.transform.CompileStatic")) {
      String text = mode + "\nclass A {\n  int plain\n  String own\n  String getOwn() { own }\n  String getOnly() { 'o' }\n"
          + "  public String pub = 'q'\n  String getPub() { pub }\n}\n" + mode + "\nclass B {\n  def run(List<A> l, A[] arr, List<String> ss) {\n"
          + run + "\n" + write + " = 3\n  }\n}\n";
      assertEquals(List.of(), errors(compile(path, text)), mode);
      Map<String, String> found = new java.util.LinkedHashMap<>();
      for (String needle : expected.keySet()) {
        String written = run.contains(needle) ? run : write;
        int line = written == run ? 12 : 13;
        int column = written.indexOf(needle) + needle.length() - 1;
        String hover = analyzer.hover(path, line, column);
        Location definition = analyzer.definition(path, line, column);
        String shown = hover == null ? null
            : java.util.Arrays.stream(hover.split("\n")).skip(1).filter(l -> !l.startsWith("package ")).findFirst().orElse(null);
        boolean inFile = definition != null && definition.path.endsWith("A.groovy");
        found.put(needle, shown == null ? null : inFile ? shown + " @" + definition.range.startLine : shown);
      }
      assertEquals(expected, found, mode);
    }

    // completion offers the element's members: after a prefix, after a dot typed after the list, and after the read
    String template = "class C {\n  int plain\n  String own\n  def run(List<C> l) {\n    %s\n  }\n}\n";
    List<String> prefixed = labels(complete(path, String.format(template, "l*.pl"), 4, 9));
    assertTrue(prefixed.contains("plain"), prefixed.toString());
    Answer typedDot = afterTypedDot(path, String.format(template, "l"), String.format(template, "l*."), 4);
    assertTrue(typedDot.labels.containsAll(List.of("plain", "own")) && !typedDot.labels.contains("subList"), typedDot.labels.toString());
    assertEquals(fromACopy(path, String.format(template, "l*."), 4), typedDot.labels);
    List<String> ofList = labels(complete(path, String.format(template, "l*.own."), 4, 11));
    assertTrue(ofList.contains("subList") && !ofList.contains("trim"), ofList.toString());
  }

  /**
   * A read through a collection or an array of a name its class has no member of, {@code l.plain}: Groovy reads each
   * element's, as for {@code l*.plain}, in dynamic code at run time, and static code makes it a spread read through a
   * list. A member of the list wins ({@code l.empty} is {@code isEmpty()}), an array keeps its {@code length}, a Map
   * reads a key, and an {@code Iterable} that is no collection reads nothing.
   */
  @Test
  void aReadThroughACollectionReachesEachElementsMember() {
    String path = tmp.resolve("A.groovy").toString();
    String type = "class A {\n  int plain\n  String own\n  String getOwn() { own }\n  String getOnly() { 'o' }\n"
        + "  public String pub = 'q'\n  String getPub() { pub }\n  boolean empty\n  String length\n}\n";
    String run = "    [l.plain, l?.own, l.only, l.pub, ss.bytes, l.empty, l.class, m.plain, l.plain.size()]";
    Map<String, String> expected = new java.util.LinkedHashMap<>();
    expected.put("l.plain", "int plain @2");
    expected.put("l?.own", "String own @3");
    expected.put("l.only", "String getOnly() @5");
    expected.put("l.pub", "String getPub() @7");
    expected.put("ss.bytes", "public byte[] getBytes()");
    expected.put("l.empty", "public boolean isEmpty()");
    expected.put("l.class", "public final Class<?> getClass()");
    expected.put("m.plain", null);
    expected.put("size", "public int size()");
    for (String mode : List.of("// dynamic", "@groovy.transform.CompileStatic")) {
      String text = mode + "\n" + type + mode + "\nclass B {\n  def run(List<A> l, List<String> ss, Map<String, A> m) {\n" + run + "\n  }\n}\n";
      assertEquals(List.of(), errors(compile(path, text)), mode);
      assertEquals(expected, hoversWithDefinitions(path, 14, run, expected.keySet()), mode);
    }
    // static code rejects these; dynamic code reads each element's of a set or an array
    String dynamic = "    [s.plain, arr.plain, arr.length, iter.plain]";
    Map<String, String> each = new java.util.LinkedHashMap<>();
    each.put("s.plain", "int plain @2");
    each.put("arr.plain", "int plain @2");
    each.put("arr.length", null);
    each.put("iter.plain", null);
    String text = "// dynamic\n" + type + "class B {\n  def run(Set<A> s, A[] arr, Iterable<A> iter) {\n" + dynamic + "\n  }\n}\n";
    assertEquals(List.of(), errors(compile(path, text)));
    assertEquals(each, hoversWithDefinitions(path, 13, dynamic, each.keySet()));

    // completion after the read offers a list's members; after a prefix, the list's own
    String template = "class C {\n  int plain\n  def run(List<C> l) {\n    %s\n  }\n}\n";
    List<String> ofList = labels(complete(path, String.format(template, "l.plain."), 3, 12));
    assertTrue(ofList.contains("subList") && !ofList.contains("intValue"), ofList.toString());
    List<String> prefixed = labels(complete(path, String.format(template, "l.si"), 3, 8));
    assertTrue(prefixed.contains("size"), prefixed.toString());
  }

  /**
   * A read or write through a collection or an array shows each element's member only where Groovy reaches it. Dynamic
   * code reads each element's at run time, and throws on every write. The static type checker accepts a read or a write
   * through a list only, and static code makes it a spread read; a compile error on the assignment's types (a list's
   * {@code +=}, {@code ++}, or an {@code Object} property) still shows the member, as for {@code a.plain = 's'}.
   * {@code @TypeChecked} code runs dynamically, so a list read reads each element's, a list write throws, and a read
   * through a set or an array is a compile error.
   */
  @Test
  void aReadOrWriteThroughACollectionShowsAMemberOnlyWhereGroovyReachesIt() {
    String path = tmp.resolve("A.groovy").toString();
    String type = "class A {\n  int plain\n  Object any\n}\n";
    List<String> body = List.of("def r1 = l.plain", "def r2 = s.plain", "def r3 = arr.plain", "def r4 = { -> s.plain }",
        "l.plain = 3", "s.plain = 3", "arr.plain = 3", "l?.plain = 3", "l.plain += 1", "l.plain++", "--l.plain",
        "l.any = 3", "def w = { -> arr.plain = 3 }");
    String plain = "int plain @1";
    String any = "Object any @2";
    Map<String, String> dynamic = new java.util.LinkedHashMap<>();
    Map<String, String> statics = new java.util.LinkedHashMap<>();
    Map<String, String> checked = new java.util.LinkedHashMap<>();
    for (String line : body) {
      boolean list = line.contains("l.") || line.contains("l?.");
      boolean write = !line.startsWith("def r");
      dynamic.put(line, write ? null : plain);
      statics.put(line, !list ? null : line.contains("any") ? any : plain);
      checked.put(line, list && !write ? plain : null);
    }
    // the class's annotation, the method's, and what each line shows there
    List<List<Object>> modes = List.of(
        List.of("", "", dynamic),
        List.of("@groovy.transform.CompileStatic", "", statics),
        List.of("@groovy.transform.TypeChecked", "", checked),
        List.of("", "@groovy.transform.TypeChecked", checked),
        List.of("@groovy.transform.CompileStatic", "@groovy.transform.CompileDynamic", dynamic),
        List.of("@groovy.transform.TypeChecked", "@groovy.transform.TypeChecked(groovy.transform.TypeCheckingMode.SKIP)", dynamic));
    for (List<Object> mode : modes) {
      String text = type + mode.get(0) + "\nclass B {\n  " + mode.get(1) + "\n  def run(List<A> l, Set<A> s, A[] arr) {\n    "
          + String.join("\n    ", body) + "\n  }\n}\n";
      compile(path, text);
      Map<String, String> found = new java.util.LinkedHashMap<>();
      for (int i = 0; i < body.size(); i++) {
        String line = body.get(i);
        String name = line.contains(".any") ? ".any" : ".plain";
        int column = 4 + line.indexOf(name) + name.length() - 1;
        String hover = analyzer.hover(path, 8 + i, column);
        Location definition = analyzer.definition(path, 8 + i, column);
        String shown = hover == null ? null : hover.split("\n")[1];
        boolean inFile = definition != null && definition.path.endsWith("A.groovy");
        found.put(line, shown == null ? null : inFile ? shown + " @" + definition.range.startLine : shown);
      }
      assertEquals(mode.get(2), found, mode.get(0) + " " + mode.get(1));
    }
  }

  /**
   * A read through nested collections, {@code n.plain} on a list of lists, reads each inner collection's, and so each
   * innermost element's member, in dynamic code at run time and where the type checker accepts it: through lists at
   * every level. Static code marks the outer read spread, and a write's compile error is on its types, as for
   * {@code l.plain += 1}. The outer list's own member wins, an inner array keeps its {@code length}.
   */
  @Test
  void aReadThroughNestedCollectionsReachesTheInnermostElementsMember() {
    String path = tmp.resolve("A.groovy").toString();
    String type = "class A {\n  int plain\n}\n";
    List<String> body = List.of("def r1 = n.plain", "def r2 = n?.plain", "def r3 = n*.plain", "def r4 = d.plain", "def r5 = ls.plain",
        "def r6 = sl.plain", "def r7 = la.plain", "def r8 = aa.plain", "def r9 = { -> n.plain }", "def r10 = n.empty",
        "def r11 = la.length", "n.plain = 3", "n*.plain = 3", "def r12 = n.@plain");
    String plain = "int plain @1";
    Map<String, String> dynamic = new java.util.LinkedHashMap<>();
    Map<String, String> statics = new java.util.LinkedHashMap<>();
    Map<String, String> checked = new java.util.LinkedHashMap<>();
    for (String line : body) {
      boolean lists = !line.matches(".* (ls|sl|la|aa)\\..*");
      boolean write = !line.startsWith("def r");
      String shown = line.contains("empty") ? "public boolean isEmpty()" : line.contains("length") || line.contains("@") ? null : plain;
      dynamic.put(line, write ? null : shown);
      statics.put(line, lists || write ? shown : null);
      checked.put(line, lists && !write ? shown : null);
    }
    List<List<Object>> modes = List.of(
        List.of("", "", dynamic),
        List.of("@groovy.transform.CompileStatic", "", statics),
        List.of("@groovy.transform.TypeChecked", "", checked),
        List.of("@groovy.transform.CompileStatic", "@groovy.transform.CompileDynamic", dynamic));
    for (List<Object> mode : modes) {
      String text = type + mode.get(0) + "\nclass B {\n  " + mode.get(1) + "\n  def run(List<List<A>> n, List<List<List<A>>> d, "
          + "List<Set<A>> ls, Set<List<A>> sl, List<A[]> la, A[][] aa) {\n    " + String.join("\n    ", body) + "\n  }\n}\n";
      compile(path, text);
      Map<String, String> found = new java.util.LinkedHashMap<>();
      for (int i = 0; i < body.size(); i++) {
        String line = body.get(i);
        String name = line.contains("empty") ? "empty" : line.contains("length") ? "length" : "plain";
        int column = 4 + line.indexOf(name) + name.length() - 1;
        String hover = analyzer.hover(path, 7 + i, column);
        Location definition = analyzer.definition(path, 7 + i, column);
        String shown = hover == null ? null : hover.split("\n")[1];
        boolean inFile = definition != null && definition.path.endsWith("A.groovy");
        found.put(line, shown == null ? null : inFile ? shown + " @" + definition.range.startLine : shown);
      }
      assertEquals(mode.get(2), found, mode.get(0) + " " + mode.get(1));
    }
  }

  /**
   * A spread over a Map, {@code m*.key}, goes through its entries: it reads or calls each {@code Map.Entry}'s member, in
   * dynamic code at run time and where the type checker accepts it. The type checker accepts a read of {@code key} and
   * {@code value}; on Groovy 2.5 also any read the Map answers, and from 5 an extension getter such as
   * {@code metaClass}; a spread call only from 5. A read without the star reads the key.
   */
  @Test
  void aSpreadOverAMapReachesEachEntrysMember() {
    String version = groovy.lang.GroovySystem.getVersion();
    boolean groovy25 = version.startsWith("2."), groovy5 = !version.matches("[234]\\..*");
    String path = tmp.resolve("A.groovy").toString();
    String type = "class A {\n  int plain\n}\n";
    List<String> body = List.of("def r1 = m*.key", "def r2 = m*.value", "def r3 = { -> m*.key }", "def r4 = m*.getValue()",
        "def r5 = m*.class", "def r6 = m*.metaClass", "def r7 = m*.plain", "def r8 = m.key", "def r9 = raw*.value", "def r10 = m*.empty",
        "def r11 = sub*.key");
    List<String> names = List.of("key", "value", "key", "getValue", "class", "metaClass", "plain", "key", "value", "empty", "key");
    Map<String, String> dynamic = new java.util.LinkedHashMap<>();
    Map<String, String> checked = new java.util.LinkedHashMap<>();
    for (int i = 0; i < body.size(); i++) {
      String name = names.get(i);
      String shown = body.get(i).contains("m.key") ? null : name.equals("key") ? "public K getKey()" : name.contains("alue") ? "public V getValue()"
          : name.equals("class") ? "public final Class<?> getClass()" : name.equals("metaClass") ? "public MetaClass getMetaClass()" : null;
      dynamic.put(body.get(i), shown);
      boolean accepted = name.equals("getValue") ? groovy5 : name.equals("class") ? groovy25 : name.equals("metaClass") ? groovy25 || groovy5 : true;
      checked.put(body.get(i), accepted ? shown : null);
    }
    List<List<Object>> modes = List.of(
        List.of("", "", dynamic),
        List.of("@groovy.transform.CompileStatic", "", checked),
        List.of("@groovy.transform.TypeChecked", "", checked),
        List.of("@groovy.transform.CompileStatic", "@groovy.transform.CompileDynamic", dynamic));
    for (List<Object> mode : modes) {
      String text = type + "class S extends LinkedHashMap<String, A> {}\n" + mode.get(0) + "\nclass B {\n  " + mode.get(1)
          + "\n  def run(Map<String, A> m, Map raw, S sub) {\n    " + String.join("\n    ", body) + "\n  }\n}\n";
      compile(path, text);
      Map<String, String> found = new java.util.LinkedHashMap<>();
      for (int i = 0; i < body.size(); i++) {
        String line = body.get(i);
        String name = names.get(i);
        int column = 4 + line.lastIndexOf(name) + name.length() - 1;
        String hover = analyzer.hover(path, 8 + i, column);
        found.put(line, hover == null ? null : hover.split("\n")[1]);
      }
      assertEquals(mode.get(2), found, mode.get(0) + " " + mode.get(1));
      // completion after the star keeps the entry's members, also where the type checker accepts key and value only
      String typed = text.replace("def r1 = m*.key", "def r1 = m*.ke");
      List<String> labels = labels(complete(path, typed, 8, 18));
      assertTrue(labels.contains("key") || labels.contains("getKey"), mode.get(0) + " " + mode.get(1) + ": " + labels);
    }
  }

  /**
   * A read on a Map reads a key in place of most of its members, as each Groovy version reads it at run time. From
   * Groovy 5, a public getter (the class's own, inherited, static, {@code getMetaClass()}, or an extension getter) or a
   * public field wins over the key, except for {@code class} and {@code empty}; a field that isn't public, or a getter
   * that isn't public, reads the key. Groovy 2.5 to 4 read the key, except through {@code this} in the class: a field
   * or property of the class, {@code metaClass}, and in static code a getter of the class. In a closure, a read through
   * {@code this}, or of a bare instance member, reads as from outside the class, but static code on 2.5 and 3 reads
   * the member.
   */
  @Test
  void aReadOnAMapShowsTheMemberThatWinsOverTheKey() {
    String version = groovy.lang.GroovySystem.getVersion();
    boolean groovy25 = version.startsWith("2."), groovy5 = !version.matches("[234]\\..*");
    String path = tmp.resolve("A.groovy").toString();
    String inside = "    [this.only, only, this.prop, prop, this.priv, this.metaClass, this.hidden, this.empty, { -> this.only },"
        + " { -> this.prop }, { -> this.priv }, { -> prop }, { -> priv }, { -> privg }, { -> this.sprop }, properties, { -> this.metaClass },"
        + " { -> pub }, { -> prot }, { -> this.pub }, { -> only }, { -> this.own }, { -> own }, { -> sprop }]";
    String outside = "    [m.prop, m.only, m.pub, m.priv, m.privg, m.prot, m.flag, m.sprop, m.sget, m.sfield, m.own, m.hidden, m.empty, m.class,"
        + " m.metaClass, m.properties, m.missing, m2.sub, m2.prop, h.metaClass, h.properties, h.empty, h.class, h.missing]";
    String properties = groovy5 ? "public Map<String, Object> getProperties()" : "public Map getProperties()";
    for (String mode : List.of("// dynamic", "@groovy.transform.CompileStatic", "@groovy.transform.TypeChecked")) {
      boolean compiled = mode.contains("CompileStatic");
      String text = mode + "\nclass M extends HashMap<String, Object> {\n  String prop\n  String getOnly() { 'g' }\n  public String pub\n"
          + "  private String priv\n  private String privg\n  String getPrivg() { 'g' }\n  protected String prot\n  boolean isFlag() { true }\n"
          + "  static String sprop\n  static String getSget() { 's' }\n  public static String sfield\n  String own\n  String getOwn() { 'o' }\n"
          + "  protected String getHidden() { 'h' }\n  def inner() {\n" + inside + "\n  }\n}\nclass M2 extends M { String sub }\n"
          + mode + "\nclass B {\n  def run(M m, M2 m2, Map h) {\n" + outside + "\n  }\n}\n";
      assertEquals(List.of(), errors(compile(path, text)), mode);
      // Groovy 5 and later: the public getter or field; earlier, the key
      Map<String, String> out = new java.util.LinkedHashMap<>();
      out.put("[m.prop", groovy5 ? "String prop @2" : null);
      out.put("m.only", groovy5 ? "String getOnly() @3" : null);
      out.put("m.pub", groovy5 ? "public String pub @4" : null);
      out.put("m.priv", null);
      out.put("m.privg", groovy5 ? "String getPrivg() @7" : null);
      out.put("m.prot", null);
      out.put("m.flag", groovy5 ? "boolean isFlag() @9" : null);
      out.put("m.sprop", groovy5 ? "static String sprop @10" : null);
      out.put("m.sget", groovy5 ? "static String getSget() @11" : null);
      out.put("m.sfield", groovy5 ? "public static String sfield @12" : null);
      out.put("m.own", groovy5 ? compiled ? "String getOwn() @14" : "String own @13" : null);
      out.put("m.hidden", null);
      out.put("m.empty", null);
      out.put("m.class", groovy25 && compiled ? "public final Class<?> getClass()" : null);
      out.put("m.metaClass", groovy5 ? "public MetaClass getMetaClass()" : null);
      out.put("m.properties", groovy5 ? properties : null);
      out.put("m.missing", null);
      out.put("m2.sub", groovy5 ? "String sub @20" : null);
      out.put("m2.prop", groovy5 ? "String prop @2" : null);
      out.put("h.metaClass", groovy5 ? "public MetaClass getMetaClass()" : null);
      out.put("h.properties", groovy5 ? properties : null);
      out.put("h.empty", null);
      out.put("h.class", groovy25 && compiled ? "public final Class<?> getClass()" : null);
      out.put("h.missing", null);
      if (groovy25 && compiled) {
        // issue 82: static code on Groovy 2.5 calls an extension getter on a Map parameter
        List.of("m.metaClass", "m.properties", "h.metaClass", "h.properties").forEach(out::remove);
      }
      assertEquals(out, hoversWithDefinitions(path, 24, outside, out.keySet()), mode);
      // through this in the class: its field or property, metaClass, and in static code before Groovy 5 a getter
      Map<String, String> in = new java.util.LinkedHashMap<>();
      boolean getters = groovy5 || compiled;
      in.put("[this.only", getters ? "String getOnly() @3" : null);
      in.put(", only", getters ? "String getOnly() @3" : null);
      in.put("this.prop", "String prop @2");
      in.put(", prop", "String prop @2");
      in.put("this.priv", "private String priv @5");
      in.put("this.metaClass", "public MetaClass getMetaClass()");
      in.put("this.hidden", !groovy5 && compiled ? "protected String getHidden() @15" : null);
      in.put("this.empty", !groovy5 && compiled ? "public boolean isEmpty()" : null);
      // in a closure, as from outside, but static code on 2.5 to 4 reads through this, and on 2.5 a bare name too
      in.put("{ -> this.only", getters ? "String getOnly() @3" : null);
      in.put("{ -> this.prop", getters ? "String prop @2" : null);
      in.put("{ -> this.priv", !groovy5 && compiled ? "private String priv @5" : null);
      in.put("{ -> prop", groovy5 || groovy25 && compiled ? "String prop @2" : null);
      in.put("{ -> priv", !groovy5 && groovy25 && compiled ? "private String priv @5" : null);
      in.put("{ -> privg", groovy5 || groovy25 && compiled ? "String getPrivg() @7" : null);
      in.put("{ -> this.sprop", "static String sprop @10");
      in.put(", properties", getters ? properties : null);
      in.put("{ -> this.metaClass", getters ? "public MetaClass getMetaClass()" : null);
      // a field that isn't a property's stays a bare name in static code on 2.5 too, which reads the key
      in.put("{ -> pub", groovy5 ? "public String pub @4" : null);
      in.put("{ -> prot", null);
      in.put("{ -> this.pub", groovy5 || compiled ? "public String pub @4" : null);
      in.put("{ -> only", groovy5 || groovy25 && compiled ? "String getOnly() @3" : null);
      in.put("{ -> this.own", groovy5 && !compiled ? "String own @13" : groovy5 || compiled ? "String getOwn() @14" : null);
      in.put("{ -> own", groovy5 && !compiled ? "String own @13" : groovy5 || groovy25 && compiled ? "String getOwn() @14" : null);
      in.put("{ -> sprop", "static String sprop @10");
      if (groovy5 && !compiled) {
        // issue 83: a bare getter name in dynamic code shows Object only
        in.remove(", only");
        in.remove("{ -> only");
      }
      if (groovy5 && compiled) {
        // issue 84: static code in a closure on Groovy 5 and later calls the declared getter, and hover shows the property
        in.remove("{ -> this.own");
        in.remove("{ -> own");
      }
      assertEquals(in, hoversWithDefinitions(path, 17, inside, in.keySet()), mode);
    }

    // dynamic code: the getter's type, from Groovy 5
    String chain = "class M extends HashMap<String, Object> {\n  String getOnly() { 'g' }\n}\nclass B {\n  def run(M m) {\n    m.only.trim()\n  }\n}\n";
    compile(path, chain);
    assertEquals(groovy5 ? "public String trim()" : null, hoversWithDefinitions(path, 5, "    m.only.trim()", List.of("trim")).get("trim"));
    List<String> labels = labels(complete(path, chain.replace("m.only.trim()", "m.only.tr"), 5, 13));
    assertEquals(groovy5, labels.contains("trim"), labels.toString());
  }

  /**
   * A read that Groovy answers through one of its extension getters, {@code l.indices} ({@code getIndices(Collection)}),
   * shows it and goes to it, in dynamic, static, and type-checked code, on any receiver and through a bare name. The
   * collection's getter wins over each element's member of the name, and a type's own property or getter wins over the
   * extension getter. A Groovy class's {@code metaClass} is its own {@code getMetaClass()}, from {@code GroovyObject}.
   */
  @Test
  void aReadThatGroovyAnswersWithAnExtensionGetterShowsIt() throws IOException {
    String groovyObject = write("groovy/groovy/lang/GroovyObject.java", "package groovy.lang;\n\npublic interface GroovyObject {\n"
        + "  MetaClass getMetaClass();\n}\n");
    classSources.put("groovy.lang.GroovyObject", groovyObject);
    String dgm = write("groovy/org/codehaus/groovy/runtime/DefaultGroovyMethods.java", "package org.codehaus.groovy.runtime;\n\n"
        + "public class DefaultGroovyMethods {\n  public static MetaClass getMetaClass(Object obj) {}\n"
        + "  public static IntRange getIndices(Collection self) {}\n}\n");
    classSources.put("org.codehaus.groovy.runtime.DefaultGroovyMethods", dgm);
    boolean groovy5 = !groovy.lang.GroovySystem.getVersion().matches("[234]\\..*");
    String path = tmp.resolve("A.groovy").toString();
    String type = "class A {\n  int plain\n  String indices\n  String properties\n  String metaPropertyValues\n  String text\n}\n";
    String run = "    [metaClass, properties, l.indices, s.indices, arr.indices, l.properties, l.metaClass, l.metaPropertyValues,"
        + " iter.empty, f.text, str.metaClass, a.metaClass, a.properties, l.empty, l.plain, l.indices.from]";
    Map<String, String> expected = new java.util.LinkedHashMap<>();
    expected.put("[metaClass", "public MetaClass getMetaClass()");
    expected.put("metaClass, properties", groovy5 ? "public Map<String, Object> getProperties()" : "public Map getProperties()");
    expected.put("l.indices", "public IntRange getIndices()");
    expected.put("s.indices", "public IntRange getIndices()");
    expected.put("arr.indices", "public <T> IntRange getIndices()");
    expected.put("l.properties", groovy5 ? "public Map<String, Object> getProperties()" : "public Map getProperties()");
    expected.put("l.metaClass", "public MetaClass getMetaClass()");
    expected.put("l.metaPropertyValues", "public List<PropertyValue> getMetaPropertyValues()");
    expected.put("iter.empty", "public boolean isEmpty()");
    expected.put("f.text", "public String getText()");
    expected.put("str.metaClass", "public MetaClass getMetaClass()");
    expected.put("a.metaClass", "public MetaClass getMetaClass()");
    expected.put("a.properties", "String properties @4");
    expected.put("l.empty", "public boolean isEmpty()");
    expected.put("l.plain", "int plain @2");
    expected.put("from", "public Integer getFrom()");
    Map<String, String> definitions = new java.util.LinkedHashMap<>();
    definitions.put("[metaClass", groovyObject + ":3:12");
    definitions.put("a.metaClass", groovyObject + ":3:12");
    definitions.put("l.metaClass", dgm + ":3:26");
    definitions.put("str.metaClass", dgm + ":3:26");
    definitions.put("l.indices", dgm + ":4:25");
    for (String mode : List.of("// dynamic", "@groovy.transform.CompileStatic", "@groovy.transform.TypeChecked")) {
      String text = "// " + mode + "\n" + type + mode + "\nclass B {\n  def run(List<A> l, Set<A> s, A[] arr, Iterable<A> iter, File f,"
          + " String str, A a) {\n" + run + "\n  }\n}\n";
      assertEquals(List.of(), errors(compile(path, text)), mode);
      assertEquals(expected, hoversWithDefinitions(path, 11, run, expected.keySet()), mode);
      Map<String, String> found = new java.util.LinkedHashMap<>();
      for (String needle : definitions.keySet()) {
        found.put(needle, location(analyzer.definition(path, 11, run.indexOf(needle) + needle.length() - 1)));
      }
      // static code calls what the type checker chose for a bare name: DGM's getMetaClass(Object), which asks the object
      Map<String, String> reached = new java.util.LinkedHashMap<>(definitions);
      if (mode.contains("CompileStatic")) {
        reached.put("[metaClass", dgm + ":3:26");
      }
      assertEquals(reached, found, mode);
    }
  }

  /**
   * A read through a class name, {@code P.name}, reaches the class's static property, getter, or field of the name,
   * else {@code Class}'s getter ({@code getName()}), else {@code Class}'s extension getter ({@code getMetaClass(Class)}),
   * never the class's instance members, in dynamic, static, and type-checked code. Static code on Groovy 2.5 and 3 keeps
   * the read and calls the type checker's target, DGM's {@code getMetaClass(Object)} for {@code P.metaClass}.
   */
  @Test
  void aReadThroughAClassNameShowsClasssGetter() throws IOException {
    String cls = write("jdk/java/lang/Class.java", "package java.lang;\n\npublic final class Class<T> {\n  public String getName() {}\n"
        + "  public String getSimpleName() {}\n  public boolean isInterface() {}\n}\n");
    classSources.put("java.lang.Class", cls);
    String dgm = write("groovy/org/codehaus/groovy/runtime/DefaultGroovyMethods.java", "package org.codehaus.groovy.runtime;\n\n"
        + "public class DefaultGroovyMethods {\n  public static MetaClass getMetaClass(Object obj) {}\n"
        + "  public static MetaClass getMetaClass(Class c) {}\n  public static URL getLocation(Class self) {}\n"
        + "  public static Map getProperties(Object self) {}\n}\n");
    classSources.put("org.codehaus.groovy.runtime.DefaultGroovyMethods", dgm);
    String version = groovy.lang.GroovySystem.getVersion();
    boolean groovy5 = !version.matches("[234]\\..*");
    boolean keepsRead = version.matches("[23]\\..*");
    String path = tmp.resolve("A.groovy").toString();
    String type = "class P {}\nclass SP { static String name = 'sp' }\nclass SG { static String getName() { 'sg' } }\n"
        + "class SF { public static String name = 'sf' }\nclass IP { String name = 'ip' }\nclass IG { String getName() { 'ig' } }\n"
        + "class SPR { static String properties = 'spr' }\n";
    Map<String, String> expected = new java.util.LinkedHashMap<>();
    expected.put("[P.name", "public String getName()");
    expected.put("P.simpleName", "public String getSimpleName()");
    expected.put("P.interface", "public boolean isInterface()");
    expected.put("P.class.name", "public String getName()");
    expected.put("P.metaClass", "public MetaClass getMetaClass()");
    expected.put("P.properties", groovy5 ? "public Map<String, Object> getProperties()" : "public Map getProperties()");
    expected.put("P.location", "public URL getLocation()");
    expected.put("String.name", "public String getName()");
    expected.put("Thread.name", "public String getName()");
    expected.put("IP.name", "public String getName()");
    expected.put("IG.name", "public String getName()");
    expected.put("Math.metaClass", "public MetaClass getMetaClass()");
    expected.put("SP.name", "static String name @2");
    expected.put("SG.name", "static String getName() @3");
    expected.put("SF.name", "public static String name @4");
    expected.put("SPR.properties", "static String properties @7");
    expected.put("System.properties", "public static Properties getProperties()");
    expected.put("trim", "public String trim()");
    expected.put("SP.class.name", "static String name @2");
    expected.put("{ P.simpleName", "public String getSimpleName()");
    Map<String, String> definitions = new java.util.LinkedHashMap<>();
    definitions.put("[P.name", cls + ":3:16");
    definitions.put("P.simpleName", cls + ":4:16");
    definitions.put("P.interface", cls + ":5:17");
    definitions.put("Thread.name", cls + ":3:16");
    definitions.put("IG.name", cls + ":3:16");
    definitions.put("P.metaClass", dgm + ":4:26");
    definitions.put("Math.metaClass", dgm + ":4:26");
    definitions.put("P.location", dgm + ":5:20");
    definitions.put("P.properties", dgm + ":6:20");
    for (String mode : List.of("// dynamic", "@groovy.transform.CompileStatic", "@groovy.transform.TypeChecked")) {
      // static code on Groovy 2.5 and 3 rejects P.location: "Access to P#location is forbidden"
      boolean rejectsLocation = keepsRead && mode.contains("CompileStatic");
      String run = "    [P.name, P.simpleName, P.interface, P.class.name, P.metaClass, P.properties," + (rejectsLocation ? "" : " P.location,")
          + " String.name, Thread.name, IP.name, IG.name, Math.metaClass, SP.name, SG.name, SF.name, SPR.properties, System.properties,"
          + " P.name.trim(), SP.class.name, { P.simpleName }]";
      String text = "// " + mode + "\n" + type + mode + "\nclass B {\n  def run() {\n" + run + "\n  }\n}\n";
      assertEquals(List.of(), errors(compile(path, text)), mode);
      Map<String, String> wanted = new java.util.LinkedHashMap<>(expected);
      Map<String, String> reached = new java.util.LinkedHashMap<>(definitions);
      if (rejectsLocation) {
        wanted.remove("P.location");
        reached.remove("P.location");
      }
      assertEquals(wanted, hoversWithDefinitions(path, 11, run, wanted.keySet()), mode);
      Map<String, String> found = new java.util.LinkedHashMap<>();
      for (String needle : reached.keySet()) {
        found.put(needle, location(analyzer.definition(path, 11, run.indexOf(needle) + needle.length() - 1)));
      }
      if (keepsRead && mode.contains("CompileStatic")) {
        // static code calls the type checker's target, DGM's getMetaClass(Object), on the Class object
        reached.put("P.metaClass", dgm + ":3:26");
        reached.put("Math.metaClass", dgm + ":3:26");
      }
      assertEquals(reached, found, mode);
    }
  }

  /**
   * In a closure of a static method or of a static field's initializer, {@code this} is the Class object: a bare name
   * reads the class's static member, else {@code Class}'s getter, and a call without a receiver reaches the class's
   * static methods, else {@code Class}'s, never the class's instance members. Static code makes such a read a call.
   */
  @Test
  void aBareNameInAClosureOfAStaticMethodReadsTheClassObject() {
    String path = tmp.resolve("A.groovy").toString();
    for (String mode : List.of("// dynamic", "@groovy.transform.CompileStatic", "@groovy.transform.TypeChecked")) {
      boolean dynamic = mode.startsWith("//");
      // the type checker rejects iname, im(), and an instance closure's simpleName; Groovy 2.5's a Class method call
      String run = "    [{ -> name }, { -> simpleName }, { -> sname }, { -> location }, { -> { -> simpleName } }"
          + (dynamic ? ", { -> iname }, { -> getSimpleName() }, { -> sm() }, { -> im() }]" : "]");
      String text = mode + "\nclass Q {\n  static String sname\n  String iname\n  static Object sm() { 1 }\n  Object im() { 2 }\n"
          + "  static s() {\n" + run + "\n  }\n  static c = { -> simpleName }\n" + (dynamic ? "  def i() { { -> simpleName } }\n" : "") + "}\n";
      assertEquals(List.of(), errors(compile(path, text)), mode);
      Map<String, String> expected = new java.util.LinkedHashMap<>();
      expected.put("{ -> name", "public String getName()");
      expected.put("{ -> simpleName", "public String getSimpleName()");
      expected.put("{ -> sname", "static String sname @2");
      expected.put("{ -> location", "public URL getLocation()");
      expected.put("{ -> { -> simpleName", "public String getSimpleName()");
      if (dynamic) {
        expected.put("{ -> iname", null);
        expected.put("{ -> getSimpleName", "public String getSimpleName()");
        expected.put("{ -> sm", "static Object sm() @4");
        expected.put("{ -> im", null);
      }
      assertEquals(expected, hoversWithDefinitions(path, 7, run, expected.keySet()), mode);
      String field = text.split("\n")[9];
      assertEquals("public String getSimpleName()", hoversWithDefinitions(path, 9, field, List.of("simpleName")).get("simpleName"), mode);
      if (dynamic) {
        String instance = text.split("\n")[10];
        assertEquals(null, hoversWithDefinitions(path, 10, instance, List.of("simpleName")).get("simpleName"), mode);
      }
    }
  }

  /** Hover at the last character of each needle in a line: its label, and the line of its definition in the file. */
  private Map<String, String> hoversWithDefinitions(String path, int line, String written, java.util.Collection<String> needles) {
    Map<String, String> found = new java.util.LinkedHashMap<>();
    for (String needle : needles) {
      int column = written.indexOf(needle) + needle.length() - 1;
      String hover = analyzer.hover(path, line, column);
      Location definition = analyzer.definition(path, line, column);
      String shown = hover == null ? null
          : java.util.Arrays.stream(hover.split("\n")).skip(1).filter(l -> !l.startsWith("package ")).findFirst().orElse(null);
      boolean inFile = definition != null && definition.path.endsWith("A.groovy");
      found.put(needle, shown == null ? null : inFile ? shown + " @" + definition.range.startLine : shown);
    }
    return found;
  }

  /**
   * A call by name of an accessor that Groovy generates for a property, {@code a.getPlain()}: the class compiled from
   * source has no such method yet. Hover shows the accessor and definition goes to the property, in dynamic and static
   * code, as for a class file. The call is typed by the accessor. An accessor the class declares, and a call that leaves
   * out a default argument, keep their methods.
   */
  @Test
  void aCallOfAGeneratedAccessorGoesToItsProperty() {
    String path = tmp.resolve("A.groovy").toString();
    String self = "  def self() { [getPlain(), this.getPlain()] }";
    String run = "    [a.getPlain(), a.isFlag(), A.getCOUNT(), s.getPlain(), a.getURL(), a.getOwn(), a.opt(), a.getLabel().trim()]";
    Map<String, String> expected = new java.util.LinkedHashMap<>();
    expected.put("a.getPlain", "public int getPlain() @3");
    expected.put("a.isFlag", "public boolean isFlag() @4");
    expected.put("A.getCOUNT", "public static int getCOUNT() @2");
    expected.put("s.getPlain", "public int getPlain() @3");
    expected.put("a.getURL", "public String getURL() @6");
    expected.put("a.getOwn", "String getOwn() @8");
    expected.put("a.opt", "int opt(int x) @9");
    expected.put("getLabel", "public String getLabel() @5");
    expected.put("trim", "public String trim()");
    expected.put("[getPlain", "public int getPlain() @3");
    expected.put("this.getPlain", "public int getPlain() @3");
    expected.put("a.setPlain", "public void setPlain @3");
    for (String mode : List.of("// dynamic", "@groovy.transform.CompileStatic")) {
      String text = mode + "\nclass A {\n  static int COUNT = 1\n  int plain\n  boolean flag\n  String label\n  String URL\n  String own\n"
          + "  String getOwn() { own }\n  int opt(int x = 1) { x }\n" + self + "\n}\nclass Sub extends A {}\n"
          + mode + "\nclass B {\n  def run(A a, Sub s) {\n" + run + "\n    a.setPlain(3)\n  }\n}\n";
      assertEquals(List.of(), errors(compile(path, text)), mode);
      Map<String, String> found = new java.util.LinkedHashMap<>();
      for (String needle : expected.keySet()) {
        String written = needle.equals("a.setPlain") ? "    a.setPlain(3)" : run.contains(needle) ? run : self;
        int line = written == run ? 16 : written == self ? 10 : 17;
        int column = written.indexOf(needle) + needle.length() - 1;
        String hover = analyzer.hover(path, line, column);
        Location definition = analyzer.definition(path, line, column);
        // the type checker names a setter's parameter as the setter, Groovy's own setter names it value
        String shown = hover == null ? null : hover.split("\n")[1].replaceAll("^(public void setPlain)\\(int \\w+\\)$", "$1");
        boolean inFile = definition != null && definition.path.endsWith("A.groovy");
        found.put(needle, shown == null ? null : inFile ? shown + " @" + definition.range.startLine : shown);
      }
      assertEquals(expected, found, mode);
    }

    // the call has the accessor's type, so completion after it offers String's members
    String text = "class C {\n  String label\n  def run(C c) {\n    c.getLabel().\n  }\n}\n";
    assertTrue(labels(complete(path, text, 3, 17)).contains("trim"), labels(complete(path, text, 3, 17)).toString());
  }

  /**
   * A call of an accessor that Groovy generates for a property of a source class: hover and signature help show the
   * property's documentation, in dynamic and static code, as a class file's accessor does. An accessor the class
   * declares keeps its own, even when it has none.
   */
  @Test
  void aCallOfAGeneratedAccessorShowsItsPropertysDocumentation() {
    String path = tmp.resolve("A.groovy").toString();
    String run = "    [a.getPlain(), a.isFlag(), A.getCOUNT(), s.getPlain(), a.getOwn(), a.getBare(), a.getNodoc()]";
    Map<String, String> expected = new java.util.LinkedHashMap<>();
    expected.put("a.getPlain", "The plain value.");
    expected.put("a.isFlag", "Whether it is flagged.");
    expected.put("A.getCOUNT", "The count.");
    expected.put("s.getPlain", "The plain value.");
    expected.put("a.getOwn", "The own getter.");
    expected.put("a.getBare", null);
    expected.put("a.getNodoc", null);
    expected.put("a.setPlain", "The plain value.");
    expected.put("signature help", "The plain value.");
    for (String mode : List.of("// dynamic", "@groovy.transform.CompileStatic")) {
      String text = mode + "\nclass A {\n  String nodoc\n  /** The count. */\n  static int COUNT = 1\n  /** The plain value. */\n  int plain\n"
          + "  /** Whether it is flagged. */\n  boolean flag\n  /** The own value. */\n  String own\n  /** The bare value. */\n  String bare\n"
          + "  /** The own getter. */\n  String getOwn() { own }\n  String getBare() { bare }\n}\nclass Sub extends A {}\n"
          + mode + "\nclass B {\n  def run(A a, Sub s) {\n" + run + "\n    a.setPlain(3)\n  }\n}\n";
      assertEquals(List.of(), errors(compile(path, text)), mode);
      Map<String, String> found = new java.util.LinkedHashMap<>();
      for (String needle : expected.keySet()) {
        if (needle.equals("signature help")) {
          SignatureHelp help = analyzer.signatureHelp(new CompileRequest(path, text, lookup, () -> false), 21, run.indexOf("a.getPlain(") + 11);
          found.put(needle, help == null || help.signatures.isEmpty() ? "no signature" : help.signatures.get(0).documentation);
          continue;
        }
        boolean setter = needle.equals("a.setPlain");
        String hover = analyzer.hover(path, setter ? 22 : 21, (setter ? "    a.setPlain(3)" : run).indexOf(needle) + needle.length() - 1);
        int rule = hover == null ? -1 : hover.indexOf("---\n\n");
        found.put(needle, hover == null ? "no hover" : rule < 0 ? null : hover.substring(rule + 5));
      }
      assertEquals(expected, found, mode);
    }
  }

  /**
   * A declaration without a doc comment, after one with a comment and no {@code ;} between: hover shows no
   * documentation, on Groovy 2.5 (which attaches none, so every doc comes from the source text) and later (where the
   * source text is read for a node the parser attached none to). The documented ones keep theirs.
   */
  @Test
  void anUndocumentedDeclarationShowsNoEarlierDocumentation() {
    String path = tmp.resolve("A.groovy").toString();
    String run = "    [a.plain, a.nodoc, a.getNodoc(), a.counted, a.run(), new A(1), A.ONE, A.TWO, a.annotated]";
    Map<String, String> expected = new java.util.LinkedHashMap<>();
    expected.put("a.plain", "The plain value.");
    expected.put("a.nodoc", null);
    expected.put("a.getNodoc", null);
    expected.put("a.counted", null);
    expected.put("a.run", null);
    expected.put("new A", null);
    expected.put("A.ONE", "The first.");
    expected.put("A.TWO", null);
    expected.put("a.annotated", "Annotated.");
    for (String mode : List.of("// dynamic", "@groovy.transform.CompileStatic")) {
      String text = mode + "\nclass A {\n  /** The first. */\n  static final int ONE = 1\n  static final int TWO = 2\n  /** The plain value. */\n"
          + "  int plain\n  String nodoc\n  /** The count. */\n  int count = 1\n  int counted\n  /** The label. */\n  String label\n"
          + "  def run() { 1 }\n  /** The size. */\n  int size\n  A(int n) {}\n  /** Annotated. */\n  @Deprecated\n  public\n  String annotated\n}\n"
          + mode + "\nclass B {\n  def run(A a) {\n" + run + "\n  }\n}\n";
      assertEquals(List.of(), errors(compile(path, text)), mode);
      Map<String, String> found = new java.util.LinkedHashMap<>();
      for (String needle : expected.keySet()) {
        String hover = analyzer.hover(path, 25, run.indexOf(needle) + needle.length() - 1);
        int rule = hover == null ? -1 : hover.indexOf("---\n\n");
        found.put(needle, hover == null ? "no hover" : rule < 0 ? null : hover.substring(rule + 5));
      }
      assertEquals(expected, found, mode);
    }
  }

  /**
   * Groovy 3 and later attach an enum's first constant's doc comment to the first member after the constants too, when
   * that member has none: a field, a method, or a nested class, with or without a {@code ;} after the constants (which
   * Groovy 2.5 needs before a nested class). Hover shows no documentation for it. A member whose own comment reads the
   * same as the first constant's keeps it.
   */
  @Test
  void theFirstMemberAfterAnEnumsConstantsShowsNoConstantsDocumentation() {
    String path = tmp.resolve("A.groovy").toString();
    String run = "    [E.ONE, E.F, K.ONE.count(), N.Inner, G.F]";
    Map<String, String> expected = new java.util.LinkedHashMap<>();
    expected.put("E.ONE", "The first.");
    expected.put("E.F", null);
    expected.put("K.ONE.count", null);
    expected.put("N.Inner", null);
    expected.put("G.F", "Same.");
    for (String mode : List.of("// dynamic", "@groovy.transform.CompileStatic")) {
      String text = mode + "\nenum E {\n  /** The first. */\n  ONE,\n  TWO\n\n  static final int F = 1\n}\n"
          + "enum K {\n  /** K one. */\n  ONE\n  int count() { 1 }\n}\n"
          + "enum N {\n  /** N one. */\n  ONE;\n  static class Inner {}\n}\n"
          + "enum G {\n  /** Same. */\n  ONE\n  /** Same. */\n  static final int F = 1\n}\n"
          + mode + "\nclass B {\n  def run() {\n" + run + "\n  }\n}\n";
      assertEquals(List.of(), errors(compile(path, text)), mode);
      Map<String, String> found = new java.util.LinkedHashMap<>();
      for (String needle : expected.keySet()) {
        String hover = analyzer.hover(path, 27, run.indexOf(needle) + needle.length() - 1);
        int rule = hover == null ? -1 : hover.indexOf("---\n\n");
        found.put(needle, hover == null ? "no hover" : rule < 0 ? null : hover.substring(rule + 5));
      }
      assertEquals(expected, found, mode);
    }
  }

  /**
   * An anonymous class has no name to find in the source text, so its declaration and its members' are looked up as
   * its enclosing class's: they show no documentation, not the enclosing class's comment.
   */
  @Test
  void anAnonymousClassShowsNoDocumentationOfItsEnclosingClass() {
    String path = tmp.resolve("A.groovy").toString();
    for (String mode : List.of("// dynamic", "@groovy.transform.CompileStatic")) {
      String text = mode + "\n/** The holder. */\nclass A {\n  Runnable task() {\n    new Runnable() {\n      int count = 1\n"
          + "      void run() { count }\n    }\n  }\n}\n";
      assertEquals(List.of(), errors(compile(path, text)), mode);
      Map<String, String> found = new java.util.LinkedHashMap<>();
      for (String[] at : new String[][] {{"6", "      void run() { cou"}, {"6", "      void ru"}, {"2", "class "}}) {
        String hover = analyzer.hover(path, Integer.parseInt(at[0]), at[1].length());
        int rule = hover == null ? -1 : hover.indexOf("---\n\n");
        found.put(at[1].trim(), hover == null ? "no hover" : rule < 0 ? null : hover.substring(rule + 5));
      }
      Map<String, String> expected = new java.util.LinkedHashMap<>();
      expected.put("void run() { cou", null);
      expected.put("void ru", null);
      expected.put("class", "The holder.");
      assertEquals(expected, found, mode);
    }
  }

  /**
   * Groovy 2.5 parses {@code this} to one shared node, also used by the {@code previous()} and {@code next()} it
   * generates for every enum (and, in a Grails controller, by every implicit-this call in an action). Its parent in
   * the node lookup is wherever it was visited last: here the enum after the class.
   */
  @Test
  void anImplicitThisCallResolvesInItsOwnClassWhenAnEnumFollows() {
    String path = tmp.resolve("A.groovy").toString();
    compile(path, "class A {\n  int count() { 1 }\n  def run() { this.count() }\n}\nenum Kind { ONE }\n");
    String hover = analyzer.hover(path, 2, 20);
    assertNotNull(hover);
    assertEquals("int count()", hover.split("\n")[1]);
    Location definition = analyzer.definition(path, 2, 20);
    assertNotNull(definition);
    assertEquals(1, definition.range.startLine);
  }

  /**
   * A call without a receiver to a static method of the class: dynamic Groovy makes it a
   * {@code StaticMethodCallExpression}, and static compilation a call on the class. Hover, definition, signature help,
   * and the call's type find the method in both, from an instance method, a static one, and as another call's receiver.
   */
  @Test
  void anImplicitThisStaticCallFindsItsMethod() {
    String path = tmp.resolve("A.groovy").toString();
    String body = "class A {\n  /** Repeats. */\n  static String count(int n) { 'x' * n }\n  String size() { count(1) }\n  static String twice() {\n"
        + "    def d = count(2)\n    count(3).trim()\n  }\n}\n";
    BiFunction<Integer, Integer, String> hover = (line, column) -> {
      String markdown = analyzer.hover(path, line, column);
      return markdown == null ? null : markdown.split("\n")[1];
    };
    BiFunction<Integer, Integer, String> definition = (line, column) -> {
      Location location = analyzer.definition(path, line, column);
      return location == null ? null : String.valueOf(location.range.startLine);
    };
    Map<String, String> expected = new java.util.LinkedHashMap<>();
    expected.put("hover in an instance method", "static String count(int n)");
    expected.put("hover in a static method", "static String count(int n)");
    expected.put("hover on the first letter of a receiver", "static String count(int n)");
    expected.put("hover on the last letter of a receiver", "static String count(int n)");
    expected.put("hover on the variable it sets", "String d");
    expected.put("hover on the method called on its result", "public String trim()");
    expected.put("definition in an instance method", "2");
    expected.put("definition of a receiver", "2");
    expected.put("signature help", "static String count(int n)");
    for (String annotation : List.of("", "@groovy.transform.CompileStatic ")) {
      String text = annotation + body;
      assertEquals(List.of(), errors(compile(path, text)), annotation);
      Map<String, String> found = new java.util.LinkedHashMap<>();
      found.put("hover in an instance method", hover.apply(3, 19));
      found.put("hover in a static method", hover.apply(5, 14));
      found.put("hover on the first letter of a receiver", hover.apply(6, 4));
      found.put("hover on the last letter of a receiver", hover.apply(6, 8));
      found.put("hover on the variable it sets", hover.apply(5, 8));
      found.put("hover on the method called on its result", hover.apply(6, 14));
      found.put("definition in an instance method", definition.apply(3, 19));
      found.put("definition of a receiver", definition.apply(6, 4));
      SignatureHelp help = analyzer.signatureHelp(new CompileRequest(path, text, lookup, () -> false), 5, 18);
      found.put("signature help", help == null ? null : help.signatures.get(help.activeSignature).label);
      assertEquals(expected, found, annotation.isEmpty() ? "dynamic" : annotation);
    }
  }

  /**
   * A receiver of primitive type, a variable, a call's result, or a literal, has the methods of its boxed type, as
   * Groovy calls them: its own ({@code intValue}) and its extension methods ({@code upto}). Hover, the call's type,
   * signature help, and completion find them, in dynamic and static code. The receiver itself keeps its primitive type.
   */
  @Test
  void aPrimitiveReceiverHasTheMethodsOfItsBoxedType() {
    String path = tmp.resolve("A.groovy").toString();
    String body = "class A {\n  static int count(int n) { n }\n  void run() {\n    int x = 1\n    def d = x.intValue()\n"
        + "    count(3).byteValue()\n    5.shortValue()\n    true.booleanValue()\n    x.equals(2)\n    7.upto(9) { }\n  }\n}\n";
    BiFunction<Integer, Integer, String> hover = (line, column) -> {
      String markdown = analyzer.hover(path, line, column);
      return markdown == null ? null : markdown.split("\n")[1];
    };
    Map<String, String> expected = new java.util.LinkedHashMap<>();
    expected.put("a variable", "public int intValue()");
    expected.put("a call's result", "public byte byteValue()");
    expected.put("an int literal", "public short shortValue()");
    expected.put("a boolean literal", "public boolean booleanValue()");
    expected.put("the receiver", "int x");
    expected.put("the variable the call sets", "int d");
    expected.put("signature help", "public boolean equals(Object");
    expected.put("signature help of an extension method", "public void upto(Number");
    for (String annotation : List.of("", "@groovy.transform.CompileStatic ")) {
      String text = annotation + body;
      assertEquals(List.of(), errors(compile(path, text)), annotation);
      Map<String, String> found = new java.util.LinkedHashMap<>();
      found.put("a variable", hover.apply(4, 15));
      found.put("a call's result", hover.apply(5, 14));
      found.put("an int literal", hover.apply(6, 7));
      found.put("a boolean literal", hover.apply(7, 10));
      found.put("the receiver", hover.apply(4, 12));
      found.put("the variable the call sets", hover.apply(4, 8));
      SignatureHelp equals = analyzer.signatureHelp(new CompileRequest(path, text, lookup, () -> false), 8, 13);
      found.put("signature help", equals == null ? null : equals.signatures.get(equals.activeSignature).label.replaceAll(" \\w+\\)$", ""));
      SignatureHelp upto = analyzer.signatureHelp(new CompileRequest(path, text, lookup, () -> false), 9, 11);
      found.put("signature help of an extension method", upto == null ? null : upto.signatures.get(upto.activeSignature).label.replaceAll(" \\w+, .*", ""));
      assertEquals(expected, found, annotation.isEmpty() ? "dynamic" : annotation);
      for (String receiver : List.of("x.", "count(2).", "9.int")) {
        String typed = text.replace("    7.upto", "    " + receiver + "\n    7.upto");
        assertTrue(labels(complete(path, typed, 9, 4 + receiver.length())).contains("intValue"), annotation + receiver);
      }
    }
  }

  /**
   * After a dot, completion offers the Groovy extension methods that apply to the receiver, as the call writes them: those
   * of {@code DefaultGroovyMethods} and of the extension modules on the class path, the project's own included. They
   * sort after the type's own members, and a name the type has stays its own member. A class name gets the static ones.
   */
  @Test
  void completionOffersGroovyExtensionMethods() throws Exception {
    String extension = write("lib/lib/Twice.groovy", "package lib\n\nclass Twice {\n  static int twice(Integer self) { self * 2 }\n}\n");
    Path classes = tmp.resolve("classes");
    org.codehaus.groovy.control.CompilerConfiguration config = new org.codehaus.groovy.control.CompilerConfiguration();
    config.setTargetDirectory(classes.toFile());
    org.codehaus.groovy.control.CompilationUnit compiled = new org.codehaus.groovy.control.CompilationUnit(config);
    compiled.addSource(new java.io.File(extension));
    compiled.compile();
    Path module = classes.resolve("META-INF/groovy/org.codehaus.groovy.runtime.ExtensionModule");
    Files.createDirectories(module.getParent());
    Files.writeString(module, "moduleName=twice\nmoduleVersion=1.0\nextensionClasses=lib.Twice\n");

    try (java.net.URLClassLoader loader = new java.net.URLClassLoader(new URL[] { classes.toUri().toURL() }, getClass().getClassLoader())) {
      GroovyAnalyzer built = new GroovyAnalyzer(loader);
      try {
        String path = tmp.resolve("src/A.groovy").toString();
        String body = "class A {\n  def run(List<Integer> nums, String s, int x, int[] arr) {\n    TYPED\n  }\n}\n";
        for (String annotation : List.of("", "@groovy.transform.CompileStatic ")) {
          String where = annotation.isEmpty() ? "dynamic" : "static";
          Function<String, CompletionList> complete = typed -> {
            String text = annotation + body.replace("TYPED", typed);
            built.compile(new CompileRequest(path, text, lookup, () -> false));
            return built.completion(new CompileRequest(path, text, lookup, () -> false), 2, 4 + typed.length());
          };
          List<Completion> ta = complete.apply("nums.ta").items;
          assertTrue(ta.stream().map(item -> item.label).collect(Collectors.toList()).containsAll(List.of("take", "takeWhile", "tail")), where);
          Completion take = ta.stream().filter(item -> item.label.equals("take")).findFirst().orElseThrow();
          assertEquals("~take", take.sortText, where);
          String detail = built.resolveCompletion(path, take.id).detail;
          assertTrue(detail.matches("public <T> List<T> take\\(int \\w+\\)"), where + ": " + detail);

          List<String> all = labels(complete.apply("nums."));
          assertTrue(all.containsAll(List.of("each", "collect", "inject", "take")), where + ": " + all);
          assertEquals(1, all.stream().filter("size"::equals).count(), where + ": size once: " + all);
          assertTrue(all.indexOf("size") < all.indexOf("take"), where + ": the type's own members first: " + all);

          CompletionList size = complete.apply("nums.si");
          Completion own = size.items.stream().filter(item -> item.label.equals("size")).findFirst().orElseThrow();
          assertNull(own.sortText, where);
          assertEquals("public int size()", built.resolveCompletion(path, own.id).detail, where);

          assertTrue(labels(complete.apply("nums.metaC")).contains("metaClass"), where + ": an extension getter as a property");
          assertEquals(List.of("size"), labels(complete.apply("s.siz")), where);
          assertTrue(labels(complete.apply("x.ti")).contains("times"), where + ": a primitive gets its boxed type's");
          assertTrue(labels(complete.apply("arr.ea")).contains("each"), where + ": an array");
          assertEquals(List.of("twice"), labels(complete.apply("x.twi")), where + ": the project's extension module");
          assertEquals(List.of(), labels(complete.apply("nums.twi")), where + ": not for another type");
          assertTrue(labels(complete.apply("Thread.st")).contains("start"), where + ": a static extension after a class name");
          assertFalse(labels(complete.apply("Thread.")).contains("each"), where + ": no instance extension after a class name");
        }
      } finally {
        built.close();
      }
    }
  }

  /** A name without a receiver is also one of the enclosing class's extension methods, after the class's own members. */
  @Test
  void completionOffersGroovyExtensionMethodsByBareName() {
    String path = tmp.resolve("src/A.groovy").toString();
    String body = "class A {\n  int size() { 1 }\n  def run() {\n    INSTANCE\n  }\n  static void go() {\n    STATIC\n  }\n}\n";
    for (String annotation : List.of("", "@groovy.transform.CompileStatic ")) {
      String where = annotation.isEmpty() ? "dynamic" : "static";
      // typed in run, or in the static go; completed at the end of its name
      BiFunction<String, Boolean, CompletionList> complete = (typed, statics) -> {
        String text = annotation + body.replace(statics ? "STATIC" : "INSTANCE", typed).replace("INSTANCE", "").replace("STATIC", "");
        compile(path, text);
        int name = typed.indexOf(' ') < 0 ? typed.length() : typed.indexOf(' ');
        return analyzer.completion(new CompileRequest(path, text, lookup, () -> false), statics ? 6 : 3, 4 + name);
      };
      CompletionList prin = complete.apply("prin", false);
      assertTrue(labels(prin).contains("println"), where + ": " + labels(prin));
      assertEquals("~println", prin.items.stream().filter(c -> c.label.equals("println")).findFirst().orElseThrow().sortText, where);
      assertTrue(labels(complete.apply("prin 'x'", true)).contains("println"), where + ": a call, in a static method");
      assertTrue(labels(complete.apply("wit { }", false)).contains("with"), where + ": a call with a closure");
      CompletionList size = complete.apply("siz", false);
      assertEquals(List.of("size"), labels(size), where);
      assertNull(size.items.get(0).sortText, where + ": the class's own size");
    }
  }

  @Test
  void symbolsAreTheDocumentsDeclarationsOnly() throws IOException {
    String other = write("src/Other.groovy", "class Other { String x }\n");
    index.put("Other", other);
    String path = tmp.resolve("src/A.groovy").toString();
    compile(path, "class A {\n  String name\n  Other other\n  void run() {}\n  enum Kind { ONE }\n}\n");
    List<String> symbols = analyzer.symbols(path).stream().map(s -> s.kind + " " + s.container + " " + s.name).collect(Collectors.toList());
    assertEquals(List.of("CLASS null A", "FIELD A name", "FIELD A other", "METHOD A run", "ENUM A A.Kind", "FIELD A.Kind ONE"), symbols);
    Symbol run = analyzer.symbols(path).get(3);
    assertEquals(3, run.range.startLine);
  }

  /**
   * A nested class and a member's container are named as source writes them, as hover shows them; the binary name stays
   * for the indexes. An anonymous class keeps its {@code $1}: source has no name for it. A nested or anonymous class's
   * container is its enclosing class, as a member's is its class, so an outline can put it under that class.
   */
  @Test
  void symbolsNameNestedClassesAsSourceWritesThem() {
    String path = tmp.resolve("A.groovy").toString();
    compile(path, "package p\nclass A {\n  static class Outer {\n    static class In {\n      void deep() {}\n    }\n  }\n"
        + "  Runnable anon = new Runnable() { void run() {} }\n}\n");
    List<String> symbols = analyzer.symbols(path).stream().map(s -> s.kind + " " + s.container + " " + s.name + " " + s.binaryName + " " + s.named)
        .sorted().collect(Collectors.toList());
    assertEquals(List.of("CLASS null p.A p.A true", "CLASS p.A p.A$1 p.A$1 false", "CLASS p.A p.A.Outer p.A$Outer true", "CLASS p.A.Outer p.A.Outer.In p.A$Outer$In true",
        "FIELD p.A anon anon true", "METHOD p.A$1 run run true", "METHOD p.A.Outer.In deep deep true"), symbols);
  }

  /** A page declares a nested class as source writes it, and keeps an anonymous class's {@code $1}, which a dot would make a syntax error. */
  @Test
  void pageVariablesDeclareNestedClassesAsSourceWritesThem() {
    ClassNode entry = ClassHelper.make(Map.Entry.class).getPlainNodeReference();
    entry.setGenericsTypes(new GenericsType[] { new GenericsType(ClassHelper.STRING_TYPE), new GenericsType(ClassHelper.Integer_TYPE) });
    assertEquals("java.util.Map.Entry<java.lang.String, java.lang.Integer>", PageVariables.declared(entry, name -> true));
    assertEquals("p.A$1", PageVariables.declared(new ClassNode("p.A$1", 0, ClassHelper.OBJECT_TYPE), name -> true));
  }

  @Test
  void queriesWithoutACompileFindNothing() {
    String path = tmp.resolve("A.groovy").toString();
    assertNull(analyzer.definition(path, 0, 0));
    assertNull(analyzer.hover(path, 0, 0));
    assertEquals(List.of(), analyzer.symbols(path));
  }

  private CompletionList complete(String path, String text, int line, int column) {
    compile(path, text);
    return analyzer.completion(new CompileRequest(path, text, lookup, () -> false), line, column);
  }

  private static List<String> labels(CompletionList list) {
    return list.items.stream().map(c -> c.label).collect(Collectors.toList());
  }

  /** "a." does not parse: the answer comes from a compile of a copy, and the kept compile stays that of the text. */
  @Test
  void completionAfterADotUsesACopyWithAPlaceholderName() {
    String path = tmp.resolve("A.groovy").toString();
    String text = "class A {\n  String name\n  def run() {\n    name.\n  }\n}\n";
    List<String> labels = labels(complete(path, text, 3, 9));
    assertTrue(labels.contains("toUpperCase"), labels.toString());
    assertEquals(List.of(), analyzer.symbols(path), "the copy is not kept");
  }

  /**
   * The copy is repaired once, as the line needs: in a string the line leaves open the string is closed too, else only
   * a name is typed. Counted with a cancelling flag: each copy compiled checks it once, then stops.
   */
  @Test
  void completionCompilesOneCopy() {
    String path = tmp.resolve("A.groovy").toString();
    for (String line : List.of("    render(view: 'sh", "    def s = \"sh", "    name.", "    def s = 'a' + name.", "    render(view: 'a' + name.")) {
      String text = "class A {\n  String name\n  def run() {\n" + line + "\n  }\n}\n";
      compile(path, text);
      AtomicInteger polls = new AtomicInteger();
      analyzer.completion(new CompileRequest(path, text, lookup, () -> {
        polls.incrementAndGet();
        return true;
      }), 3, line.length());
      assertEquals(1, polls.get(), line);
    }
    String closed = "class A {\n  String name\n  def run() {\n    def s = \"${name.}\" + 'x'\n  }\n}\n";
    int column = closed.split("\n")[3].indexOf('}');
    assertTrue(labels(complete(path, closed, 3, column)).contains("toUpperCase"), "a string the line closes later is not closed again");
  }

  /**
   * A block, bracket or parenthesis opened before the position and left open (a method being written before its
   * closing brace) is closed in the copy, on a line after the position's; braces in strings and comments do not count.
   */
  @Test
  void completionInABlockLeftOpenClosesItInTheCopy() {
    String path = tmp.resolve("A.groovy").toString();
    String start = "class A {\n  String name\n  def run() {\n";
    for (String rest : List.of("    name.\n}\n", "    name.", "    name.\n  def other() {}\n}\n", "    name.\n    int x = 1\n}\n", "    [1].each { n ->\n      name.\n  }\n}\n",
        "    def x = [name.\n  }\n}\n", "    println(name.)\n}\n", "    def s = '{' // {\n    /* { */ name.\n}\n")) {
      String text = start + rest;
      String[] lines = text.split("\n", -1);
      int line = 3;
      while (!lines[line].contains("name.")) {
        line++;
      }
      CompletionList list = complete(path, text, line, lines[line].indexOf("name.") + 5);
      assertTrue(labels(list).contains("toUpperCase"), rest + ": " + labels(list));
    }
  }

  /** A list left empty because no copy parses asks again as more is typed: the next text may parse. */
  @Test
  void anEmptyCompletionOfATextThatDoesNotParseIsIncomplete() {
    String path = tmp.resolve("A.groovy").toString();
    CompletionList list = complete(path, "class A {\n  String name\n  def run() {\n    name.\n  }\n  def x = )\n}\n", 3, 9);
    assertEquals(List.of(), list.items);
    assertTrue(list.incomplete);
    assertFalse(complete(path, "class A {\n  String name\n  def run() {\n    name.\n  }\n}\n", 3, 9).incomplete, "a list of a copy that parses is complete");
  }

  /** A completion's labels, and whether it compiled: the flag is checked before each compile phase. */
  private static final class Answer {
    final List<String> labels;
    final boolean compiled;
    final CompletionList list;

    Answer(CompletionList list, boolean compiled) {
      this.list = list;
      this.labels = labels(list);
      this.compiled = compiled;
    }
  }

  /** Compiles {@code before}, then {@code typed} (as the server does before a query on it), and completes at the end of a line of {@code typed}. */
  private Answer afterTypedDot(String path, String before, String typed, int line) {
    compile(path, before);
    compile(path, typed);
    AtomicInteger polls = new AtomicInteger();
    CompletionList list = analyzer.completion(new CompileRequest(path, typed, lookup, () -> polls.incrementAndGet() < 0), line, typed.split("\n", -1)[line].length());
    return new Answer(list, polls.get() > 0);
  }

  /** What a compile of a copy answers: with no earlier compile to answer from. */
  private List<String> fromACopy(String path, String typed, int line) {
    analyzer.forget(path);
    Answer answer = afterTypedDot(path, typed, typed, line);
    assertTrue(answer.compiled);
    return answer.labels;
  }

  /**
   * A dot just typed does not parse: the receiver's members come from the last compile that parsed, without a compile,
   * the same as a compile of a copy gives; for a member deleted after the dot, and for a dot typed after a receiver.
   */
  @Test
  void completionAfterATypedDotIsAnsweredFromTheLastCompileThatParsed() {
    String path = tmp.resolve("A.groovy").toString();
    String template = "class A {\n  String name\n  static int count() { 1 }\n  String[] items\n  String upper() { name }\n  def run() {\n    %s\n  }\n}\n";
    // receiver, dot, member
    List<String[]> accesses = List.of(new String[] { "name", ".", "toUpperCase()" }, new String[] { "name", "?.", "size()" }, new String[] { "this", ".", "name" },
        new String[] { "items[0]", ".", "size()" }, new String[] { "A", ".", "count()" }, new String[] { "upper()", ".", "size()" },
        new String[] { "name.toUpperCase()", ".", "trim()" }, new String[] { "name.substring(1)", ".", "trim()" }, new String[] { "this.name", ".", "trim()" });
    for (String[] access : accesses) {
      String typed = String.format(template, access[0] + access[1]);
      for (String before : List.of(String.format(template, access[0] + access[1] + access[2]), String.format(template, access[0]))) {
        Answer answer = afterTypedDot(path, before, typed, 6);
        assertFalse(answer.compiled, before + " then " + typed);
        assertFalse(answer.labels.isEmpty(), access[0]);
        assertEquals(fromACopy(path, typed, 6), answer.labels, access[0]);
      }
    }
    Answer answer = afterTypedDot(path, String.format(template, "name.trim()"), String.format(template, "name."), 6);
    Completion trim = answer.list.items.stream().filter(c -> c.label.equals("trim")).findFirst().orElseThrow();
    assertTrue(analyzer.resolveCompletion(path, trim.id).detail.contains("trim()"), "resolved on that compile");
  }

  /** The receiver's type changed since the compile that parsed: answered from a compile of a copy. */
  @Test
  void aTypedDotAfterAChangeToTheReceiversTypeCompilesACopy() throws IOException {
    String path = tmp.resolve("src/A.groovy").toString();
    // in the document
    Answer retyped = afterTypedDot(path, "class A {\n  String name\n  def run() {\n    name.trim()\n  }\n}\n", "class A {\n  Integer name\n  def run() {\n    name.\n  }\n}\n", 3);
    assertTrue(retyped.compiled);
    assertTrue(retyped.labels.contains("intValue") && !retyped.labels.contains("trim"), retyped.labels.toString());

    // in the source of its class: open text, the file, and which file declares the class
    String book = write("src/Book.groovy", "class Book {\n  String title\n}\n");
    index.put("Book", book);
    String before = "class A {\n  def run(Book book) {\n    book.title\n  }\n}\n";
    String typed = "class A {\n  def run(Book book) {\n    book.\n  }\n}\n";
    assertFalse(afterTypedDot(path, before, typed, 2).compiled, "control");
    compile(path, before);
    open.put(book, "class Book {\n  String title\n  String author\n}\n");
    compile(path, typed);
    assertTrue(labels(analyzer.completion(new CompileRequest(path, typed, lookup, () -> false), 2, 9)).contains("author"), "open text changed");
    open.remove(book);

    compile(path, before);
    Files.writeString(Path.of(book), "class Book {\n  String title\n  String isbn\n}\n");
    compile(path, typed);
    assertTrue(labels(analyzer.completion(new CompileRequest(path, typed, lookup, () -> false), 2, 9)).contains("isbn"), "file changed");

    compile(path, before);
    index.put("Book", write("src/other/Book.groovy", "class Book {\n  String publisher\n}\n"));
    compile(path, typed);
    assertTrue(labels(analyzer.completion(new CompileRequest(path, typed, lookup, () -> false), 2, 9)).contains("publisher"), "declared by another file");
  }

  /** Where the dot makes the text read differently, or more than names changed, the copy is compiled. */
  @Test
  void aTypedDotThatChangesMoreThanAMemberCompilesACopy() {
    String path = tmp.resolve("A.groovy").toString();
    String template = "class A {\n  String name\n  def run() {\n    %s\n  }\n}\n";
    // the dot ends a class name of instanceof: no member access in the copy
    assertTrue(afterTypedDot(path, String.format(template, "name instanceof String"), String.format(template, "name instanceof String."), 3).compiled);
    // a call deleted after the dot: an argument could declare or retype
    assertTrue(afterTypedDot(path, String.format(template, "name.trim(); def x = 1"), String.format(template, "name."), 3).compiled);
    // another line edited too
    assertTrue(afterTypedDot(path, "class A {\n  String name\n  def run() {\n    name.trim()\n  }\n  def other() {}\n}\n", "class A {\n  String name\n  def run() {\n    name.\n  }\n}\n", 3).compiled);
    // the receiver's span was a method's name: count(1), then count.
    Answer call = afterTypedDot(path, "class A {\n  Integer count\n  def run() {\n    count(1)\n  }\n}\n", "class A {\n  Integer count\n  def run() {\n    count.\n  }\n}\n", 3);
    assertTrue(call.compiled);
    assertTrue(call.labels.contains("intValue") && !call.labels.contains("toUpperCase"), call.labels.toString());
  }

  /** groovy-language-server #94: members of superclasses and traits were missing. */
  @Test
  void membersComeFromTheWholeTypeHierarchyTraitsIncluded() throws IOException {
    index.put("Greets", write("src/Greets.groovy", "trait Greets {\n  String greet() { 'hi' }\n}\n"));
    index.put("Base", write("src/Base.groovy", "class Base implements Greets {\n  String baseName\n  void fromBase() {}\n  private void grow() {}\n}\n"));
    String path = tmp.resolve("src/A.groovy").toString();
    List<String> labels = labels(complete(path, "class A extends Base {\n  void own() {}\n  def run(A a) {\n    a.\n  }\n}\n", 3, 6));
    assertTrue(labels.containsAll(List.of("own", "fromBase", "baseName", "greet", "hashCode")), labels.toString());
    assertTrue(labels.stream().noneMatch(label -> label.contains("$")), "no generated names: " + labels);

    List<String> bare = labels(complete(path, "class A extends Base {\n  void own() {}\n  def run() {\n    gr\n  }\n}\n", 3, 6));
    assertEquals(List.of("greet", "grep"), bare, "a name in a method: the enclosing class and its supertypes, not their private members, then Groovy's grep");
  }

  /**
   * A class's private members are offered only in code of the top-level class that declares it, nested classes
   * included: where the static type checker accepts them ({@code No such property} from any other class).
   */
  @Test
  void privateMembersAreOfferedOnlyInsideTheirTopLevelClass() throws IOException {
    index.put("Book", write("src/Book.groovy", "class Book {\n  String title\n  private int pages\n  private static int count\n  private void grow() {}\n  static int total() { 1 }\n}\n"));
    String path = tmp.resolve("src/A.groovy").toString();
    List<String> fromOutside = labels(complete(path, "class A {\n  def run(Book b) {\n    b.\n  }\n}\n", 2, 6));
    assertTrue(fromOutside.contains("title"), fromOutside.toString());
    assertFalse(fromOutside.contains("pages") || fromOutside.contains("grow"), "another class's private members: " + fromOutside);
    List<String> statics = labels(complete(path, "class A {\n  def run() {\n    Book.\n  }\n}\n", 2, 9));
    assertTrue(statics.contains("total"), statics.toString());
    assertFalse(statics.contains("count"), "another class's private static members: " + statics);
    Answer typedDot = afterTypedDot(path, "class A {\n  def run(Book b) {\n    b.title\n  }\n}\n", "class A {\n  def run(Book b) {\n    b.\n  }\n}\n", 2);
    assertFalse(typedDot.compiled);
    assertTrue(typedDot.labels.contains("title") && !typedDot.labels.contains("pages"), "answered from the last compile that parsed: " + typedDot.labels);

    String own = "class A {\n  private int secret\n  private void hide() {}\n  def run(A a, Inner i) {\n    %s\n  }\n  static class Inner {\n    private int nested\n    def run(A a) {\n      %s\n    }\n  }\n}\n";
    List<String> sameClass = labels(complete(path, String.format(own, "a.", "a"), 4, 6));
    assertTrue(sameClass.containsAll(List.of("secret", "hide")), "the class's own: " + sameClass);
    List<String> nestedClass = labels(complete(path, String.format(own, "i.", "a"), 4, 6));
    assertTrue(nestedClass.contains("nested"), "a nested class's, from the outer class: " + nestedClass);
    List<String> outerClass = labels(complete(path, String.format(own, "a", "a."), 9, 8));
    assertTrue(outerClass.containsAll(List.of("secret", "hide")), "the outer class's, from a nested class: " + outerClass);
  }

  /**
   * Package-private and protected members are offered where Java's rules allow them, as {@code groovyc} applies them
   * under static compilation: package-private ones in the declaring class's package, protected ones there and in its
   * subclasses, an instance member in a subclass only through a receiver of that subclass. Dynamic code too.
   */
  @Test
  void packagePrivateAndProtectedMembersAreOfferedOnlyWhereTheyAreAccessible() throws IOException {
    index.put("p1.Lib", write("src/p1/Lib.groovy", "package p1\nimport groovy.transform.PackageScope\nclass Lib {\n  String title\n  @PackageScope int pf\n  @PackageScope int pm() { 1 }\n"
        + "  protected int prf\n  protected int prm() { 1 }\n  @PackageScope static int spm() { 1 }\n  protected static int sprm() { 1 }\n  int open() { 1 }\n}\n"));
    List<String> hidden = List.of("pf", "pm", "prf", "prm", "spm", "sprm");
    for (String mode : List.of("", "@groovy.transform.CompileStatic\n")) {
      String same = tmp.resolve("src/p1/Same.groovy").toString();
      String sameText = "package p1\n" + mode + "class Same {\n  def run(Lib l) {\n    %s\n  }\n}\n";
      int line = mode.isEmpty() ? 3 : 4;
      List<String> samePackage = labels(complete(same, String.format(sameText, "l."), line, 6));
      assertTrue(samePackage.containsAll(List.of("pf", "pm", "prf", "prm", "open")), mode + "the same package: " + samePackage);
      List<String> samePackageStatics = labels(complete(same, String.format(sameText, "Lib."), line, 8));
      assertTrue(samePackageStatics.containsAll(List.of("spm", "sprm")), mode + "the same package: " + samePackageStatics);

      String other = tmp.resolve("src/p2/Other.groovy").toString();
      String otherText = "package p2\nimport p1.Lib\n" + mode + "class Other {\n  def run(Lib l) {\n    %s\n  }\n}\n";
      List<String> otherPackage = labels(complete(other, String.format(otherText, "l."), line + 1, 6));
      assertTrue(otherPackage.contains("open") && otherPackage.stream().noneMatch(hidden::contains), mode + "another package: " + otherPackage);
      List<String> otherPackageStatics = labels(complete(other, String.format(otherText, "Lib."), line + 1, 8));
      assertTrue(otherPackageStatics.stream().noneMatch(hidden::contains), mode + "another package: " + otherPackageStatics);
      Answer typedDot = afterTypedDot(other, String.format(otherText, "l.title"), String.format(otherText, "l."), line + 1);
      assertFalse(typedDot.compiled);
      assertTrue(typedDot.labels.contains("open") && typedDot.labels.stream().noneMatch(hidden::contains), mode + "answered from the last compile that parsed: " + typedDot.labels);

      String sub = tmp.resolve("src/p2/Sub.groovy").toString();
      String subText = "package p2\nimport p1.Lib\n" + mode + "class Sub extends Lib {\n  def run(Lib l, Sub s) {\n    %s\n  }\n  static class Nested {\n    def run(Sub s) {\n      %s\n    }\n  }\n}\n";
      List<String> throughSubclass = labels(complete(sub, String.format(subText, "s.", "s"), line + 1, 6));
      assertTrue(throughSubclass.containsAll(List.of("prf", "prm", "open")), mode + "a subclass, through itself: " + throughSubclass);
      assertFalse(throughSubclass.contains("pf") || throughSubclass.contains("pm"), mode + "a subclass in another package: " + throughSubclass);
      List<String> throughSuperclass = labels(complete(sub, String.format(subText, "l.", "s"), line + 1, 6));
      assertTrue(throughSuperclass.contains("open") && throughSuperclass.stream().noneMatch(hidden::contains), mode + "a subclass, through the superclass: " + throughSuperclass);
      List<String> subclassStatics = labels(complete(sub, String.format(subText, "Lib.", "s"), line + 1, 8));
      assertTrue(subclassStatics.contains("sprm") && !subclassStatics.contains("spm"), mode + "a subclass, static: " + subclassStatics);
      List<String> inherited = labels(complete(sub, String.format(subText, "p", "s"), line + 1, 5));
      assertTrue(inherited.containsAll(List.of("prf", "prm")) && !inherited.contains("pf") && !inherited.contains("pm"), mode + "a subclass, without a receiver: " + inherited);
      List<String> fromNested = labels(complete(sub, String.format(subText, "s", "s."), line + 5, 8));
      assertTrue(fromNested.contains("prm") && !fromNested.contains("pm"), mode + "a subclass's nested class: " + fromNested);
    }
  }

  @Test
  void afterAClassNameOnlyStaticMembers() {
    String path = tmp.resolve("A.groovy").toString();
    List<String> labels = labels(complete(path, "class A {\n  static int count() { 1 }\n  int size() { 2 }\n  def run() {\n    A.\n  }\n}\n", 4, 6));
    assertTrue(labels.contains("count"), labels.toString());
    assertFalse(labels.contains("size"), labels.toString());
  }

  /** The kind of the item with a label at a position, or null when there is no such item. */
  private Completion.Kind kindOf(String path, String text, int line, int column, String label) {
    return complete(path, text, line, column).items.stream().filter(c -> c.label.equals(label)).map(c -> c.kind).findFirst().orElse(null);
  }

  @Test
  void membersAfterADotOnALocalVariableThisAndAnArrayItem() {
    String path = tmp.resolve("A.groovy").toString();
    assertEquals(Completion.Kind.METHOD, kindOf(path, "class A {\n  A() {\n    String local\n    local.\n  }\n}\n", 3, 10, "charAt"));
    assertEquals(Completion.Kind.FIELD, kindOf(path, "class A {\n  String field\n  A() {\n    this.\n  }\n}\n", 3, 9, "field"));
    assertEquals(Completion.Kind.METHOD, kindOf(path, "class A {\n  A() {\n    String[] items\n    items[0].\n  }\n}\n", 3, 13, "charAt"));
  }

  /** "a." followed by a statement parses as one expression ({@code a.b}, {@code a.m()}): still the members of a. */
  @Test
  void aDotBeforeAnotherStatementCompletesTheReceiversMembers() {
    String path = tmp.resolve("A.groovy").toString();
    assertEquals(Completion.Kind.METHOD, kindOf(path, "class A {\n  A() {\n    String local\n    local.\n    local\n  }\n}\n", 3, 10, "charAt"));
    assertEquals(Completion.Kind.METHOD, kindOf(path, "class A {\n  A() {\n    String local\n    local.\n    run()\n  }\n}\n", 3, 10, "charAt"));
  }

  @Test
  void aMemberNameTypedInPartNarrowsTheMembersToThoseItStarts() {
    String path = tmp.resolve("A.groovy").toString();
    List<String> labels = labels(complete(path, "class A {\n  A() {\n    String local\n    local.charA\n  }\n}\n", 3, 15));
    assertEquals(List.of("charAt"), labels);
    String text = "class A {\n  A() {\n    this.abcde\n  }\n  def abc() {}\n  def abcdef() {}\n}\n";
    assertEquals(List.of("abc", "abcdef"), labels(complete(path, text, 2, 11)).stream().sorted().collect(Collectors.toList()), "on \"ab\"");
    assertEquals(List.of("abcdef"), labels(complete(path, text, 2, 13)), "on \"abcd\"");
  }

  /** A field, a method, a parameter and a local variable, on a name typed in part and on a whole name. */
  @Test
  void namesInScopeCompleteFromAPartOrAllOfTheName() {
    String path = tmp.resolve("A.groovy").toString();
    String field = "class A {\n  String memberVar\n  A() {\n    %s\n  }\n}\n";
    assertEquals(Completion.Kind.FIELD, kindOf(path, String.format(field, "mem"), 3, 7, "memberVar"));
    assertEquals(Completion.Kind.FIELD, kindOf(path, String.format(field, "memberVar"), 3, 7, "memberVar"));
    String method = "class A {\n  String memberMethod() {}\n  A() {\n    %s\n  }\n}\n";
    assertEquals(Completion.Kind.METHOD, kindOf(path, String.format(method, "mem"), 3, 7, "memberMethod"));
    assertEquals(Completion.Kind.METHOD, kindOf(path, String.format(method, "memberMethod"), 3, 7, "memberMethod"));
    String parameter = "class A {\n  void run(String paramName) {\n    %s\n  }\n}\n";
    assertEquals(Completion.Kind.VARIABLE, kindOf(path, String.format(parameter, "par"), 2, 7, "paramName"));
    assertEquals(Completion.Kind.VARIABLE, kindOf(path, String.format(parameter, "paramName"), 2, 13, "paramName"));
    String local = "class A {\n  void run() {\n    String localVar\n    %s\n  }\n}\n";
    assertEquals(Completion.Kind.VARIABLE, kindOf(path, String.format(local, "loc"), 3, 7, "localVar"));
    assertEquals(Completion.Kind.VARIABLE, kindOf(path, String.format(local, "localVar"), 3, 12, "localVar"));
    String inBlock = "class A {\n  void run() {\n    String localVar\n    if (true) {\n      loc\n    }\n  }\n}\n";
    assertEquals(Completion.Kind.VARIABLE, kindOf(path, inBlock, 4, 9, "localVar"));
  }

  @Test
  void theDocumentsOwnClassCompletesWithItsPackage() {
    String path = tmp.resolve("src/com/example/Completion.groovy").toString();
    CompletionList list = complete(path, "package com.example\nclass Completion {\n  Completion() {\n    Completio\n  }\n}\n", 3, 13);
    Completion own = list.items.stream().filter(c -> c.label.equals("Completion")).findFirst().orElseThrow();
    assertEquals(Completion.Kind.CLASS, own.kind);
    assertEquals("com.example", own.detail);
    assertEquals(List.of(), own.additionalEdits, "no import for the document's own class");
  }

  @Test
  void resolveGivesTheSignatureAndDocumentationUntilACompileOfAnotherText() {
    String path = tmp.resolve("A.groovy").toString();
    String text = "class A {\n  /** Counts things. */\n  int count(String what) { 1 }\n  def run() {\n    cou\n  }\n}\n";
    CompletionList list = complete(path, text, 4, 7);
    Completion count = list.items.stream().filter(c -> c.label.equals("count")).findFirst().orElseThrow();
    assertEquals(Completion.Kind.METHOD, count.kind);
    assertNull(count.detail, "left to resolve");
    CompletionDetail detail = analyzer.resolveCompletion(path, count.id);
    assertEquals("int count(String what)", detail.detail);
    assertEquals("Counts things.", detail.documentation);
    compile(path, text);
    assertEquals("int count(String what)", analyzer.resolveCompletion(path, count.id).detail, "a compile of the same text");
    compile(path, text.replace("cou\n", "coun\n"));
    assertNull(analyzer.resolveCompletion(path, count.id));
  }

  /**
   * Completion right after a dot answers before the compile of its text (CompileService), whose text does not parse.
   * The client still shows the items after that compile, so they still resolve.
   */
  @Test
  void aCompletionAnsweredBeforeTheCompileOfItsTextResolvesAfterIt() {
    String path = tmp.resolve("A.groovy").toString();
    String template = "class A {\n  String name\n  def run() {\n    %s\n  }\n}\n";
    compile(path, String.format(template, "name"));
    String typed = String.format(template, "name.");
    CompletionList list = analyzer.completion(new CompileRequest(path, typed, lookup, () -> false), 3, 9);
    Completion upper = list.items.stream().filter(c -> c.label.equals("toUpperCase")).findFirst().orElseThrow();
    assertTrue(analyzer.resolveCompletion(path, upper.id).detail.startsWith("public String toUpperCase("));
    compile(path, typed);
    CompletionDetail detail = analyzer.resolveCompletion(path, upper.id);
    assertNotNull(detail, "the compile of the completion's text keeps it");
    assertTrue(detail.detail.startsWith("public String toUpperCase("), detail.detail);
    compile(path, String.format(template, "name.t"));
    assertNull(analyzer.resolveCompletion(path, upper.id), "the compile of another text drops it");
  }

  @Test
  void aClassOfAnotherPackageComesWithItsImport() throws IOException {
    index.put("other.Widget", write("src/other/Widget.groovy", "package other\nclass Widget {}\n"));
    String path = tmp.resolve("src/app/A.groovy").toString();
    CompletionList list = complete(path, "package app\n\nclass A {\n  other.Widget widget\n  def run() {\n    Wid\n  }\n}\n", 5, 7);
    Completion widget = list.items.stream().filter(c -> c.label.equals("Widget")).findFirst().orElseThrow();
    assertEquals("other", widget.detail);
    assertEquals("[2:1-2:1 import other.Widget\n]", widget.additionalEdits.toString());
  }

  /** Classes the compile does not contain yet (the symbol index's) are offered too, with their import. */
  @Test
  void aClassNotImportedYetComesFromTheLookupsTypes() {
    types.add(new Symbol("other.Gadget", Symbol.Kind.ENUM, null, new Range(1, 0, 1, 10)));
    types.add(new Symbol("TopLevel", Symbol.Kind.CLASS, null, new Range(0, 0, 0, 10)));
    String path = tmp.resolve("src/app/A.groovy").toString();
    CompletionList list = complete(path, "package app\n\nclass A {\n  def run() {\n    Gad\n  }\n}\n", 4, 7);
    Completion gadget = list.items.stream().filter(c -> c.label.equals("Gadget")).findFirst().orElseThrow();
    assertEquals(Completion.Kind.ENUM, gadget.kind);
    assertEquals("other", gadget.detail);
    assertEquals("[2:1-2:1 import other.Gadget\n]", gadget.additionalEdits.toString());

    CompletionList imports = complete(path, "package app\nimport oth\nclass A {}\n", 1, 10);
    assertTrue(labels(imports).containsAll(List.of("other", "other.Gadget")), labels(imports).toString());
  }

  /** The item labelled {@code label}, as {@code label|filterText|detail|import edits}; null when none is offered. */
  private static String item(CompletionList list, String label) {
    return list.items.stream().filter(c -> c.label.equals(label)).findFirst()
        .map(c -> c.label + "|" + c.filterText + "|" + c.detail + "|" + c.additionalEdits).orElse(null);
  }

  /**
   * A nested class is offered by its simple name, written as source writes it: after its package, with the import of
   * its top-level class; inside a class that encloses it, or after an imported class that encloses it, after that class;
   * by its simple name once imported, not through an import alias. Private
   * nested classes of another class, anonymous classes, and a trait's generated helpers are left out.
   */
  @Test
  void aNestedClassComesAsSourceWritesIt() throws IOException {
    index.put("other.Shelf", write("src/other/Shelf.groovy",
        "package other\nclass Shelf {\n  static class Outer {\n    static class In {}\n  }\n  private static class Priv {}\n  enum Kind { ONE }\n}\n"));
    types.add(new Symbol("far.Box", "far.Box", Symbol.Kind.CLASS, null, new Range(1, 0, 1, 10), true));
    types.add(new Symbol("far.Box.Lid", "far.Box$Lid", Symbol.Kind.CLASS, null, new Range(2, 0, 2, 10), true));
    String path = tmp.resolve("src/app/A.groovy").toString();
    String template = "package app\n%s\nclass A {\n  other.Shelf shelf\n  static class Own {\n    static class Deep {}\n  }\n  def run() {\n"
        + "    def r = new Runnable() { void run() {} }\n    %s\n  }\n}\ntrait T {\n  def x() { 1 }\n}\n";
    Map<String, String> found = new TreeMap<>();
    String[][] cases = {
      { "", "In", "Shelf.Outer.In" },
      { "", "Kin", "Shelf.Kind" },
      { "", "Dee", "Own.Deep" },
      { "", "Lid", "Box.Lid" },
      { "import other.Shelf.Outer", "Out", "Outer" },
      { "import far.Box.Lid", "Li", "Lid" },
    };
    for (String[] c : cases) {
      found.put(c[1], item(complete(path, String.format(template, c[0], c[1]), 9, 4 + c[1].length()), c[2]));
    }
    Map<String, String> expected = new TreeMap<>();
    expected.put("In", "Shelf.Outer.In|In|other|[2:1-2:1 import other.Shelf\n]");
    expected.put("Kin", "Shelf.Kind|Kind|other|[2:1-2:1 import other.Shelf\n]");
    expected.put("Dee", "Own.Deep|Deep|app|[]");
    expected.put("Lid", "Box.Lid|Lid|far|[2:1-2:1 import far.Box\n]");
    expected.put("Out", "Outer|null|other|[]");
    expected.put("Li", "Lid|null|far|[]");
    assertEquals(expected, found);
    assertEquals("Outer.In|In|other|[]", item(complete(path, String.format(template, "import other.Shelf.Outer", "In"), 9, 6), "Outer.In"),
        "after the imported class that encloses it");
    assertEquals("Shelf.Outer.In|In|other|[3:1-3:1 import other.Shelf\n]",
        item(complete(path, String.format(template, "import other.Shelf.Outer as Box", "In"), 9, 6), "Shelf.Outer.In"), "an alias names no class by its own name");
    assertEquals("Shelf.Kind|Kind|other|[3:1-3:1 import other.Shelf\n]",
        item(complete(path, String.format(template, "import other.Shelf as Sh", "Kin"), 9, 7), "Shelf.Kind"), "an alias names no class by its own name");
    assertEquals(Completion.Kind.ENUM, complete(path, String.format(template, "", "Kin"), 9, 7).items.stream()
        .filter(c -> c.label.equals("Shelf.Kind")).findFirst().orElseThrow().kind);

    for (String prefix : List.of("Pri", "Hel", "A", "T")) {
      List<String> labels = labels(complete(path, String.format(template, "", prefix), 9, 4 + prefix.length()));
      assertFalse(labels.stream().anyMatch(l -> l.contains("Priv") || l.contains("Helper") || l.contains("$")), prefix + ": " + labels);
    }
    String inShelf = "package other\nclass Shelf2 extends Shelf {\n  def run() {\n    Pri\n  }\n}\n";
    assertFalse(labels(complete(tmp.resolve("src/other/Shelf2.groovy").toString(), inShelf, 3, 7)).contains("Shelf.Priv"),
        "a subclass does not reach a private nested class");
    String inPriv = "package other\nclass Shelf {\n  private static class Priv {}\n  def run() {\n    Pri\n  }\n}\n";
    assertEquals("Priv|null|other|[]", item(complete(tmp.resolve("src/other/Shelf.groovy").toString(), inPriv, 4, 7), "Priv"),
        "its own top-level class reaches it");
  }

  /**
   * After a class name and a dot, the class's own nested classes come with its statics, by their simple names, in
   * dynamic and static code: a private one only inside its top-level class.
   */
  @Test
  void completionAfterAClassNameOffersItsNestedClasses() throws IOException {
    index.put("other.Shelf", write("src/other/Shelf.groovy",
        "package other\nclass Shelf {\n  static class Outer {\n    static class In {}\n  }\n  private static class Priv {}\n  enum Kind { ONE }\n  static int size\n}\n"));
    String path = tmp.resolve("src/app/A.groovy").toString();
    for (String mode : List.of("", "@groovy.transform.CompileStatic\n")) {
      String where = mode.isEmpty() ? "dynamic" : "static";
      String template = "package app\n" + mode + "class A {\n  static class Outer {\n    static class Mid {}\n    private static class Priv {}\n"
          + "    static int count\n  }\n  def run() {\n    %s\n  }\n}\n";
      int line = mode.isEmpty() ? 8 : 9;
      Map<String, List<String>> found = new java.util.LinkedHashMap<>();
      // the position is at the end, or at the |
      for (String statement : List.of("Map.", "Map.En", "Map.Entry", "Map.En|try.toString()", "Thread.", "Thread.St", "Thread.|State.NEW", "Outer.", "other.Shelf.",
          "other.Shelf.Ou")) {
        int at = statement.indexOf('|') < 0 ? statement.length() : statement.indexOf('|');
        found.put(statement, labels(complete(path, String.format(template, statement.replace("|", "")), line, 4 + at)));
      }
      assertTrue(found.get("Map.").containsAll(List.of("Entry", "entry")), where + ": " + found.get("Map."));
      assertEquals(List.of("Entry"), found.get("Map.En"), where);
      assertEquals(List.of("Entry"), found.get("Map.Entry"), where);
      assertTrue(found.get("Thread.").containsAll(List.of("State", "UncaughtExceptionHandler", "currentThread")), where + ": " + found.get("Thread."));
      assertEquals(List.of("State"), found.get("Thread.St"), where);
      assertEquals(List.of("Entry"), found.get("Map.En|try.toString()"), where);
      List<String> beforeState = found.get("Thread.|State.NEW");
      assertTrue(beforeState.containsAll(List.of("State", "currentThread")) && !beforeState.contains("NEW"), where + ": " + beforeState);
      assertTrue(found.get("Outer.").containsAll(List.of("Mid", "Priv", "count")), where + ": " + found.get("Outer."));
      assertTrue(found.get("other.Shelf.").containsAll(List.of("Outer", "Kind", "size")), where + ": " + found.get("other.Shelf."));
      assertFalse(found.get("other.Shelf.").contains("Priv"), where + ": " + found.get("other.Shelf."));
      assertEquals(List.of("Outer"), found.get("other.Shelf.Ou"), where);
      CompletionList kinds = complete(path, String.format(template, "other.Shelf."), line, 16);
      assertEquals(Completion.Kind.ENUM, kinds.items.stream().filter(c -> c.label.equals("Kind")).findFirst().orElseThrow().kind, where);
    }
  }

  /**
   * In a type that the compile resolved, after a class name and a dot, only that class's nested classes come: no
   * statics, and no class names of the file's scope.
   */
  @Test
  void completionInATypeOffersOnlyNestedClasses() {
    String path = tmp.resolve("src/app/A.groovy").toString();
    for (String mode : List.of("", "@groovy.transform.CompileStatic\n")) {
      String where = mode.isEmpty() ? "dynamic" : "static";
      String text = "package app\n" + mode + "class A {\n  static class Outer {\n    static class Mid {\n      static class In<T> {}\n    }\n    static int count\n  }\n"
          + "  Map.Entry<String, Integer> field\n"
          + "  Map.Entry<String, Integer> ret(Map<String, Integer> map, Map.Entry<String, Integer> pe) {\n"
          + "    Map.Entry<String, Integer> e = pe\n"
          + "    Outer.Mid.In<Integer> deep = new Outer.Mid.In<Integer>()\n"
          + "    List<Map.Entry<String, Integer>> list = [e]\n"
          + "    def c = (Map.Entry) e\n"
          + "    boolean b = e instanceof Map.Entry\n"
          + "    Thread.State st = Thread.State.NEW\n"
          + "    e\n  }\n}\nclass B extends A.Outer.Mid {}\n";
      Map<String, List<String>> found = new java.util.LinkedHashMap<>();
      for (String needle : List.of("Map.|Entry<String, Integer> field", "Map.|Entry<String, Integer> ret", "Map.En|try<String, Integer> pe", "Map.|Entry<String, Integer> e =",
          "Outer.|Mid.In<Integer> deep", "Outer.Mid.|In<Integer> deep", "new Outer.|Mid", "new Outer.Mid.I|n", "List<Map.|Entry", "(Map.|Entry)", "instanceof Map.|Entry",
          "Thread.|State st", "extends A.Outer.|Mid")) {
        int offset = text.indexOf(needle.replace("|", ""));
        assertTrue(offset >= 0 && text.indexOf(needle.replace("|", ""), offset + 1) < 0, needle);
        String before = text.substring(0, offset + needle.indexOf('|'));
        int line = before.split("\n", -1).length - 1;
        found.put(needle, labels(complete(path, text, line, before.length() - before.lastIndexOf('\n') - 1)));
      }
      Map<String, List<String>> expected = new java.util.LinkedHashMap<>();
      for (String needle : found.keySet()) {
        expected.put(needle, needle.contains("Outer.|Mid") ? List.of("Mid") : needle.contains("Mid.") ? List.of("In") : List.of("Entry"));
      }
      // Thread's nested classes depend on the JDK
      List<String> thread = found.remove("Thread.|State st");
      expected.remove("Thread.|State st");
      assertEquals(expected, found, where);
      assertTrue(thread.containsAll(List.of("State", "UncaughtExceptionHandler")) && !thread.contains("currentThread"), where + ": " + thread);
    }
  }

  /**
   * In a type the compile leaves unresolved, because its name is still being typed ({@code new Outer.}, {@code Map.En e}),
   * the class written before the dot is found as Groovy would find it, and only its nested classes are offered. After a
   * package, nothing.
   */
  @Test
  void completionInATypeThatDoesNotResolveOffersItsNestedClasses() {
    String path = tmp.resolve("src/app/A.groovy").toString();
    for (String mode : List.of("", "@groovy.transform.CompileStatic\n")) {
      String where = mode.isEmpty() ? "dynamic" : "static";
      Map<String, List<String>> found = new java.util.LinkedHashMap<>();
      Map<String, List<String>> expected = new java.util.LinkedHashMap<>();
      for (String line : List.of("def x = new Outer.|", "def x = new Outer.Mi|", "def x = new Outer.Mid.|", "Map.En| e = null", "java.util.Map.En| e = null",
          "Dict.En| e = null", "Outer.Mid.I| d = null", "def x = new java.util.|")) {
        String text = "package app\nimport java.util.Map as Dict\n" + mode + "class A {\n  static class Outer {\n    static class Mid {\n      static class In<T> {}\n    }\n"
            + "    static int count\n  }\n  void run() {\n    " + line.replace("|", "") + "\n  }\n}\n";
        found.put(line, labels(complete(path, text, mode.isEmpty() ? 10 : 11, 4 + line.indexOf('|'))));
        expected.put(line, line.contains("Outer.Mi") ? List.of(line.contains("Mid.") ? "In" : "Mid")
            : line.contains("Outer.") ? List.of("Mid") : line.contains("util.|") ? List.of() : List.of("Entry"));
      }
      assertEquals(expected, found, where);
    }
  }

  /**
   * A class of the file's package that another file declares, named nowhere else in the document, is found when a type
   * still being typed names it ({@code new Box.}), and its nested classes come from the symbol index: the compile never
   * pulled that file in. Not a private one.
   */
  @Test
  void completionInATypeThatDoesNotResolveFindsAClassOfAnotherFile() throws IOException {
    index.put("app.Box", write("src/app/Box.groovy", "package app\nclass Box {\n  static class Lid {}\n  private static class Hidden {}\n}\n"));
    types.add(new Symbol("app.Box", Symbol.Kind.CLASS, null, new Range(1, 0, 4, 1)));
    types.add(new Symbol("app.Box.Lid", "app.Box$Lid", Symbol.Kind.CLASS, null, new Range(2, 2, 2, 21), true));
    types.add(new Symbol("app.Box.Hidden", "app.Box$Hidden", Symbol.Kind.CLASS, null, new Range(3, 2, 3, 31), true, true));
    String path = tmp.resolve("src/app/A.groovy").toString();
    for (String mode : List.of("", "@groovy.transform.CompileStatic\n")) {
      String where = mode.isEmpty() ? "dynamic" : "static";
      Map<String, List<String>> found = new java.util.LinkedHashMap<>();
      Map<String, List<String>> expected = new java.util.LinkedHashMap<>();
      for (String line : List.of("def x = new Box.|", "def x = new Box.Li|", "Box.Li| l = null")) {
        String text = "package app\n" + mode + "class A {\n  void run() {\n    " + line.replace("|", "") + "\n  }\n}\n";
        found.put(line, labels(complete(path, text, mode.isEmpty() ? 3 : 4, 4 + line.indexOf('|'))));
        expected.put(line, List.of("Lid"));
      }
      assertEquals(expected, found, where);
    }
  }

  /** On an import line, a nested class of the project is named as Groovy imports it, below its package and its class. */
  @Test
  void importCompletionOffersTheProjectsNestedClasses() {
    types.add(new Symbol("far.Box", "far.Box", Symbol.Kind.CLASS, null, new Range(1, 0, 1, 10), true));
    types.add(new Symbol("far.Box.Lid", "far.Box$Lid", Symbol.Kind.ENUM, null, new Range(2, 0, 2, 10), true));
    String path = tmp.resolve("src/app/A.groovy").toString();
    String rest = "\nclass A {}\n";
    assertEquals(List.of("far.Box", "far.Box.Lid"), labels(complete(path, "package app\nimport far." + rest, 1, 11)), "far.Box is no package");
    assertEquals(List.of("far.Box.Lid"), labels(complete(path, "package app\nimport far.Box." + rest, 1, 15)));
    CompletionList bySimpleName = complete(path, "package app\nimport Li" + rest, 1, 9);
    assertEquals(List.of("far.Box.Lid"), labels(bySimpleName));
    assertEquals(Completion.Kind.ENUM, bySimpleName.items.get(0).kind);
    assertEquals(List.of("far", "far.Box", "far.Box.Lid"), labels(complete(path, "package app\nimport fa" + rest, 1, 9)), "one package");
  }

  /** The import edit of each class whose name starts with {@code Gad} at a position, by qualified name. */
  private Map<String, String> importEdits(String path, String text, int line, int column) {
    Map<String, String> edits = new TreeMap<>();
    for (Completion item : complete(path, text, line, column).items) {
      if (item.label.startsWith("Gad")) {
        edits.put(item.detail == null || item.detail.isEmpty() ? item.label : item.detail + "." + item.label, item.additionalEdits.toString());
      }
    }
    return edits;
  }

  /** No import for a class the file sees already: its own package, a star import, a Groovy default import, the default package. */
  @Test
  void aClassTheFileSeesAlreadyComesWithoutAnImport() {
    for (String name : List.of("app.Gadget", "other.Gadgets", "java.util.GadgetList", "groovy.lang.GadgetMeta", "GadgetTop", "far.Gadgetry")) {
      types.add(new Symbol(name, Symbol.Kind.CLASS, null, new Range(0, 0, 0, 10)));
    }
    String path = tmp.resolve("src/app/A.groovy").toString();
    Map<String, String> expected = new TreeMap<>();
    for (String name : List.of("app.Gadget", "other.Gadgets", "java.util.GadgetList", "groovy.lang.GadgetMeta", "GadgetTop")) {
      expected.put(name, "[]");
    }
    expected.put("far.Gadgetry", "[3:1-3:1 import far.Gadgetry\n]");
    assertEquals(expected, importEdits(path, "package app\nimport other.*\n\nclass A {\n  def run() {\n    Gad\n  }\n}\n", 5, 7));
  }

  /**
   * The import goes on the line after the last import, else after the package line, else below a shebang and a header
   * comment, never above them; a doc comment right above the class stays with it. Groovy 2.5 may give an import node
   * the next import's position: every Groovy runs this.
   */
  @Test
  void anImportGoesBelowTheImportsThePackageOrTheFilesHeader() {
    types.add(new Symbol("far.Gadget", Symbol.Kind.CLASS, null, new Range(0, 0, 0, 10)));
    String path = tmp.resolve("src/A.groovy").toString();
    String body = "class A {\n  def run() {\n    Gad\n  }\n}\n";
    Map<String, String> found = new TreeMap<>();
    Map<String, String> expected = new TreeMap<>();
    String[][] cases = {
      { "imports", "package app\nimport java.io.File\nimport java.net.URL\n\n", "4:1" },
      { "one import", "package app\n\nimport java.io.File\n", "4:1" },
      { "static and star imports", "package app\nimport java.io.File\nimport static java.util.Collections.emptyList\nimport java.nio.file.*\n\n", "5:1" },
      { "package", "package app\n\n", "2:1" },
      { "nothing", "", "1:1" },
      { "shebang", "#!/usr/bin/env groovy\n", "2:1" },
      { "licence", "/*\n * Licensed under the Apache License.\n */\n\n", "4:1" },
      { "line comments", "// Copyright someone\n// SPDX-License-Identifier: MIT\n", "3:1" },
      { "shebang and licence", "#!/usr/bin/env groovy\n/* Licensed under the Apache License. */\n\n", "3:1" },
      { "doc comment", "/** An A. */\n", "1:1" },
      { "licence and doc comment", "/* Licensed under the Apache License. */\n\n/**\n * An A.\n */\n", "3:1" },
    };
    for (String[] c : cases) {
      int line = (int) c[1].chars().filter(ch -> ch == '\n').count() + 2;
      found.put(c[0], importEdits(path, c[1] + body, line, 7).get("far.Gadget"));
      expected.put(c[0], "[" + c[2] + "-" + c[2] + " import far.Gadget\n]");
    }
    assertEquals(expected, found);
  }

  /**
   * After a class of the jars or the JDK, its public nested classes anywhere; in a file of its own package also the
   * package-private and protected ones, as {@code groovyc} accepts those imports, and never a private one.
   */
  @Test
  void importCompletionOffersThePublicNestedClassesOfAJarsClass() {
    jarClasses.put("java.util", List.of("java.util.Collections", "java.util.Map"));
    jarClasses.put("java.lang", List.of("java.lang.Thread", "java.lang.ProcessBuilder"));
    String path = tmp.resolve("src/app/A.groovy").toString();
    String rest = "\nimport java.io.File\nclass A {}\n";
    compile(path, "package app" + rest); // a line being typed does not parse: the class loader is the last parse's
    CompletionList entry = complete(path, "package app\nimport java.util.Map." + rest, 1, 21);
    assertEquals(List.of("java.util.Map.Entry"), labels(entry));
    assertEquals(Completion.Kind.INTERFACE, entry.items.get(0).kind);
    CompletionList state = complete(path, "package app\nimport java.lang.Thread.St" + rest, 1, 26);
    assertEquals(List.of("java.lang.Thread.State"), labels(state));
    assertEquals(Completion.Kind.ENUM, state.items.get(0).kind);
    assertEquals(List.of(), labels(complete(path, "package app\nimport java.util.Collections." + rest, 1, 29)), "all private or package-private");
    assertEquals(List.of(), labels(complete(path, "package app\nimport java.util.Lost." + rest, 1, 22)), "no class of the jars");
    // and below a nested class
    CompletionList type = complete(path, "package app\nimport java.lang.ProcessBuilder.Redirect." + rest, 1, 41);
    assertEquals(List.of("java.lang.ProcessBuilder.Redirect.Type"), labels(type));
    assertEquals(Completion.Kind.ENUM, type.items.get(0).kind);
    assertEquals(List.of("java.lang.ProcessBuilder.Redirect.Type"), labels(complete(path, "package app\nimport java.lang.ProcessBuilder.Redirect.Ty" + rest, 1, 43)));
    assertEquals(List.of(), labels(complete(path, "package app\nimport java.util.Map.Entry." + rest, 1, 27)), "Map.Entry has no nested class");
    assertEquals(List.of(), labels(complete(path, "package app\nimport java.util.Map.Lost." + rest, 1, 26)), "no nested class of the jars");

    // in the class's own package: package-private nested classes too, not private ones
    for (String mode : List.of("", "@groovy.transform.CompileStatic\n")) {
      String same = tmp.resolve("src/java/util/Same.groovy").toString();
      String sameRest = "\n" + mode + "class Same {}\n";
      compile(same, "package java.util" + sameRest);
      List<String> ofCollections = labels(complete(same, "package java.util\nimport java.util.Collections." + sameRest, 1, 29));
      assertTrue(ofCollections.contains("java.util.Collections.UnmodifiableCollection"), mode + "package-private: " + ofCollections);
      assertTrue(ofCollections.contains("java.util.Collections.AsLIFOQueue"), mode + "package-private: " + ofCollections);
      assertFalse(ofCollections.contains("java.util.Collections.UnmodifiableMap"), mode + "private: " + ofCollections);
      assertFalse(ofCollections.contains("java.util.Collections.EmptyList"), mode + "private: " + ofCollections);
      assertEquals(List.of("java.util.Collections.UnmodifiableCollection"),
          labels(complete(same, "package java.util\nimport java.util.Collections.UnmodifiableC" + sameRest, 1, 45)), mode + "typed");

      String lang = tmp.resolve("src/java/lang/Same.groovy").toString();
      String langRest = "\n" + mode + "class Same {}\n";
      compile(lang, "package java.lang" + langRest);
      List<String> ofProcessBuilder = labels(complete(lang, "package java.lang\nimport java.lang.ProcessBuilder." + langRest, 1, 36));
      assertTrue(ofProcessBuilder.contains("java.lang.ProcessBuilder.Redirect"), mode + "public: " + ofProcessBuilder);
      assertTrue(ofProcessBuilder.contains("java.lang.ProcessBuilder.RedirectPipeImpl"), mode + "package-private: " + ofProcessBuilder);
      assertTrue(ofProcessBuilder.contains("java.lang.ProcessBuilder.NullOutputStream"), mode + "package-private: " + ofProcessBuilder);
    }
  }

  /**
   * The name on an import line is read from the text: it does not parse after a dot, and a star import has no type.
   * The line after it is another import, the case where Groovy 2.5 gives an import node the next one's position.
   */
  @Test
  void importCompletionOffersThePackagesAndClassesOfTheJarsBelowTheNameTyped() {
    jarPackages.put("", List.of("java", "javax"));
    jarPackages.put("java", List.of("java.io", "java.util"));
    jarPackages.put("java.util", List.of("java.util.concurrent"));
    jarClasses.put("java.util", List.of("java.util.ArrayList", "java.util.Arrays", "java.util.List"));
    types.add(new Symbol("lib.shelf.Book", Symbol.Kind.CLASS, null, new Range(1, 0, 1, 10)));
    String path = tmp.resolve("src/app/A.groovy").toString();
    String rest = "\nimport java.io.File\nclass A {}\n";

    assertEquals(List.of("java.util"), labels(complete(path, "package app\nimport java.ut" + rest, 1, 14)));
    CompletionList below = complete(path, "package app\nimport java.util." + rest, 1, 17);
    assertEquals(List.of("java.util.concurrent", "java.util.ArrayList", "java.util.Arrays", "java.util.List"), labels(below));
    assertEquals(Completion.Kind.PACKAGE, below.items.get(0).kind);
    assertEquals("1:7-1:17", below.items.get(1).replace.startLine + ":" + below.items.get(1).replace.startColumn + "-" + below.items.get(1).replace.endLine + ":"
        + below.items.get(1).replace.endColumn, "the whole name typed is replaced");
    assertEquals(List.of("java.util.ArrayList", "java.util.Arrays"), labels(complete(path, "package app\nimport java.util.Ar" + rest, 1, 19)));
    assertEquals(List.of("lib.shelf", "lib.shelf.Book"), labels(complete(path, "package app\nimport lib." + rest, 1, 11)));
    assertEquals(List.of("java.util.ArrayList"), labels(complete(path, "package app\nimport    java.util.ArrayL" + rest, 1, 26)));
    assertEquals(List.of(), labels(complete(path, "package app\nimport java.util.*" + rest, 1, 18)), "nothing to offer after a star, and no failure");
  }

  /** {@code import static a.B.m}: the class as the compile resolved it, its static members that another class sees. */
  @Test
  void aStaticImportOffersTheStaticMembersOfItsClass() {
    jarClasses.put("java.util", List.of("java.util.Collections"));
    String path = tmp.resolve("src/app/A.groovy").toString();
    String rest = "\nimport java.io.File\nclass A {}\n";
    List<String> members = labels(complete(path, "package app\nimport static java.util.Collections.emptyL" + rest, 1, 42));
    assertEquals(List.of("emptyList", "emptyListIterator"), members.stream().sorted().collect(Collectors.toList()));
    List<String> afterDot = labels(complete(path, "package app\nimport static java.util.Collections." + rest, 1, 36));
    assertTrue(afterDot.containsAll(List.of("EMPTY_LIST", "emptyList", "sort")), afterDot.toString());
    assertFalse(afterDot.contains("r") || afterDot.contains("BINARYSEARCH_THRESHOLD"), "private members: " + afterDot);
    assertFalse(afterDot.contains("toString"), "instance members: " + afterDot);
    assertEquals(List.of("java.util.Collections"), labels(complete(path, "package app\nimport static java.util.Coll" + rest, 1, 28)), "the class is still being typed");
  }

  /**
   * {@code import static a.B.m} names only the statics the file's package reaches, as {@code javac} allows them: public
   * ones, and package-private and protected ones of a class in the same package. A subclass in another package
   * inherits the protected ones but may not import them. Dynamic code too.
   */
  @Test
  void aStaticImportOffersOnlyTheStaticsTheFilesPackageReaches() throws IOException {
    index.put("p1.Lib", write("src/p1/Lib.groovy", "package p1\nimport groovy.transform.PackageScope\nclass Lib {\n  public static int puf\n  static int pum() { 1 }\n"
        + "  @PackageScope static int pkf\n  @PackageScope static int pkm() { 1 }\n  protected static int prf\n  protected static int prm() { 1 }\n"
        + "  private static int pvf\n  private static int pvm() { 1 }\n}\n"));
    jarClasses.put("java.util", List.of("java.util.Collections"));
    List<String> all = List.of("pkf", "pkm", "prf", "prm", "puf", "pum");
    List<String> publics = List.of("puf", "pum");
    for (String mode : List.of("", "@groovy.transform.CompileStatic\n")) {
      String same = tmp.resolve("src/p1/Same.groovy").toString();
      String sameRest = "\n" + mode + "class Same {}\n";
      assertEquals(all, sorted(labels(complete(same, "package p1\nimport static p1.Lib." + sameRest, 1, 22))), mode + "the same package");
      assertEquals(all, sorted(labels(complete(same, "package p1\nimport static p1.Lib.p" + sameRest, 1, 23))), mode + "the same package, typed");

      String other = tmp.resolve("src/p2/Other.groovy").toString();
      String otherRest = "\n" + mode + "class Other {}\n";
      assertEquals(publics, sorted(labels(complete(other, "package p2\nimport static p1.Lib." + otherRest, 1, 22))), mode + "another package");
      assertEquals(publics, sorted(labels(complete(other, "package p2\nimport static p1.Lib.p" + otherRest, 1, 23))), mode + "another package, typed");
      List<String> jar = labels(complete(other, "package p2\nimport static java.util.Collections.e" + otherRest, 1, 38));
      assertTrue(jar.contains("emptyList") && !jar.contains("eq"), mode + "a package-private static of a class in a jar: " + jar);

      String sub = tmp.resolve("src/p2/Sub.groovy").toString();
      String subRest = "\n" + mode + "class Sub extends p1.Lib {}\n";
      assertEquals(publics, sorted(labels(complete(sub, "package p2\nimport static p1.Lib." + subRest, 1, 22))), mode + "a subclass in another package");
    }
  }

  /**
   * A class that is not public, such as a {@code @PackageScope} one, and the classes nested in it, are offered only in
   * files of its own package, as {@code javac} lets a file import them: on an import line, in code with an import, and
   * as the class of {@code import static}. {@code @PackageScope(FIELDS)} leaves its class public. Dynamic code too.
   */
  @Test
  void aClassThatIsNotPublicIsOfferedOnlyInItsOwnPackage() throws IOException {
    Map<String, List<Symbol>> declared = analyzer.declarations(List.of(
        write("src/p1/Hid.groovy", "package p1\nimport groovy.transform.PackageScope\n@PackageScope\nclass Hid {\n  static int hm() { 1 }\n  static class HidIn {}\n}\n"),
        write("src/p1/HidList.groovy", "package p1\n@groovy.transform.PackageScope([groovy.transform.PackageScopeTarget.CLASS])\nclass HidList {}\n"),
        write("src/p1/HidFields.groovy", "package p1\nimport groovy.transform.PackageScope\nimport static groovy.transform.PackageScopeTarget.FIELDS\n"
            + "@PackageScope(FIELDS)\nclass HidFields {\n  int x\n}\n"),
        write("src/p1/Lib.groovy", "package p1\nclass Lib {\n  static int lm() { 1 }\n  @groovy.transform.PackageScope static class HidNested {}\n}\n")));
    declared.forEach((file, symbols) -> symbols.stream().filter(s -> s.kind == Symbol.Kind.CLASS).forEach(s -> {
      types.add(s);
      index.put(s.binaryName, file);
    }));
    assertEquals(List.of("p1.Hid", "p1.Hid.HidIn", "p1.HidList", "p1.Lib.HidNested"),
        sorted(types.stream().filter(s -> s.packageOnly).map(s -> s.name).collect(Collectors.toList())), "the index's symbols");
    String code = "  void run() {\n    Hi\n  }\n}\n";
    for (String mode : List.of("", "@groovy.transform.CompileStatic\n")) {
      String other = tmp.resolve("src/p2/Other.groovy").toString();
      String otherRest = "\n" + mode + "class Other {\n" + code;
      assertEquals(List.of("p1.HidFields", "p1.Lib"), sorted(labels(complete(other, "package p2\nimport p1." + otherRest, 1, 10))), mode + "another package");
      assertEquals(List.of("p1.HidFields"), sorted(labels(complete(other, "package p2\nimport Hid" + otherRest, 1, 10))), mode + "by simple name");
      assertEquals(List.of(), labels(complete(other, "package p2\nimport static p1.Hid." + otherRest, 1, 21)), mode + "import static");
      assertEquals(List.of(), labels(complete(other, "package p2\nimport static p1.Hid.h" + otherRest, 1, 22)), mode + "import static, typed");
      List<String> inCode = labels(complete(other, "package p2\n" + otherRest, 4, 6)).stream().filter(l -> l.startsWith("Hid")).collect(Collectors.toList());
      assertEquals(List.of("HidFields"), inCode, mode + "in code");

      String same = tmp.resolve("src/p1/Same.groovy").toString();
      String sameRest = "\n" + mode + "class Same {\n" + code;
      assertEquals(List.of("p1.Hid", "p1.Hid.HidIn", "p1.HidFields", "p1.HidList", "p1.Lib", "p1.Lib.HidNested"),
          sorted(labels(complete(same, "package p1\nimport p1." + sameRest, 1, 10))), mode + "the same package");
      assertEquals(List.of("hm"), labels(complete(same, "package p1\nimport static p1.Hid.h" + sameRest, 1, 22)), mode + "import static, the same package");
      List<String> sameCode = labels(complete(same, "package p1\n" + sameRest, 4, 6));
      assertTrue(sameCode.containsAll(List.of("Hid", "Hid.HidIn", "HidList", "HidFields", "Lib.HidNested")), mode + "in code, the same package: " + sameCode);
    }
    String hid = tmp.resolve("src/p1/Hid.groovy").toString();
    compile(hid, Files.readString(Path.of(hid)));
    assertTrue(analyzer.symbols(hid).stream().filter(s -> s.name.equals("p1.Hid")).findFirst().orElseThrow().packageOnly, "a compiled document's symbols, after @PackageScope removed ACC_PUBLIC");
  }

  /**
   * On an import line, a file of another package gets only the public classes of a jar or the JDK, by their class
   * files' access flags, and no nested class of one that is not public.
   */
  @Test
  void anImportOffersOnlyThePublicClassesOfAJarsPackage() {
    // real JDK classes: EnumSet and Thread are public, JumboEnumSet and LiveStackFrame are not
    jarClasses.put("java.util", List.of("java.util.EnumSet", "java.util.JumboEnumSet"));
    jarClasses.put("java.lang", List.of("java.lang.LiveStackFrame", "java.lang.Thread"));
    for (String mode : List.of("", "@groovy.transform.CompileStatic\n")) {
      String other = tmp.resolve("src/p2/Other.groovy").toString();
      String rest = "\n" + mode + "class Other {}\n";
      compile(other, "package p2" + rest); // the class loader for nested classes is the last parse's
      assertEquals(List.of("java.util.EnumSet"), labels(complete(other, "package p2\nimport java.util." + rest, 1, 17)), mode + "another package");
      assertEquals(List.of(), labels(complete(other, "package p2\nimport java.util.Jum" + rest, 1, 20)), mode + "another package, typed");
      assertEquals(List.of(), labels(complete(other, "package p2\nimport java.lang.LiveStackFrame." + rest, 1, 32)), mode + "the public nested class of a class that is not");
      assertTrue(labels(complete(other, "package p2\nimport java.lang.Thread." + rest, 1, 24)).contains("java.lang.Thread.State"), mode + "a public class's");

      String same = tmp.resolve("src/java/util/Same.groovy").toString();
      assertEquals(List.of("java.util.EnumSet", "java.util.JumboEnumSet"), labels(complete(same, "package java.util\nimport java.util." + rest, 1, 17)),
          mode + "the same package");
    }
  }

  private static List<String> sorted(List<String> labels) {
    return labels.stream().sorted().collect(Collectors.toList());
  }

  /**
   * Statically compiled code goes on to instruction selection: the type checker's errors are reported, and the types
   * it infers (closure parameters, flow typing) are what completion and hover use. The other queries still answer.
   */
  @Test
  void staticallyCompiledCodeUsesTheTypesTheCheckerInfers() {
    String path = tmp.resolve("A.groovy").toString();
    String text = "@groovy.transform.CompileStatic\nclass A {\n  String name\n  int run(List<String> names) {\n    names.each { it.toUpperCase() }\n"
        + "    def x\n    x = 'text'\n    x.length() + name.size()\n  }\n}\n";
    assertEquals(List.of(), errors(compile(path, text)));
    assertEquals(Phases.INSTRUCTION_SELECTION, analyzer.phase(path));
    String hover = analyzer.hover(path, 4, 21);
    assertNotNull(hover, "it.toUpperCase(): it is a String");
    assertEquals("public String toUpperCase()", hover.split("\n")[1]);
    assertEquals("public int length()", analyzer.hover(path, 7, 7).split("\n")[1], "flow typing: x holds a String");
    // String.size() is a Groovy extension method: the checker's target shows as static on 2.5
    assertTrue(analyzer.hover(path, 7, 22).split("\n")[1].matches("public (static )?int size\\(\\)"), analyzer.hover(path, 7, 22));
    assertEquals(2, analyzer.definition(path, 7, 18).range.startLine, "name: the property");

    String typed = text.replace("it.toUpperCase()", "it.");
    List<String> labels = labels(complete(path, typed, 4, 20));
    assertTrue(labels.contains("toUpperCase"), labels.toString());

    CompileResult wrong = compile(path, "@groovy.transform.CompileStatic\nclass A {\n  int run() { 'x'.nope() }\n}\n");
    assertEquals(1, errors(wrong).size(), "the static type checker ran: " + wrong.diagnostics);
    assertTrue(errors(wrong).get(0).contains("nope"), errors(wrong).toString());
  }

  /**
   * In statically compiled code the type checker infers {@code Class<A>} for a class name. As a receiver, the class
   * name still stands for the class: {@code A.} offers its static members, and hover, definition, and signature help
   * find them.
   */
  @Test
  void aClassNameInStaticallyCompiledCodeIsItsClass() {
    String path = tmp.resolve("A.groovy").toString();
    String text = "@groovy.transform.CompileStatic\nclass A {\n  static int COUNT = 1\n  static int count(int n) { n }\n  int size() { 2 }\n"
        + "  def run() {\n    A.count(A.COUNT)\n  }\n}\n";
    assertEquals(List.of(), errors(compile(path, text)));
    assertEquals(Phases.INSTRUCTION_SELECTION, analyzer.phase(path));
    assertNotNull(analyzer.hover(path, 6, 15), "hover on COUNT");
    assertEquals("static int COUNT", analyzer.hover(path, 6, 15).split("\n")[1]);
    assertEquals(2, analyzer.definition(path, 6, 15).range.startLine, "definition of COUNT");
    SignatureHelp help = analyzer.signatureHelp(new CompileRequest(path, text, lookup, () -> false), 6, 12);
    assertNotNull(help, "signature help in A.count(");
    assertEquals("static int count(int n)", help.signatures.get(0).label);

    List<String> labels = labels(complete(path, text.replace("    A.count", "    A.\n    A.count"), 6, 6));
    assertTrue(labels.containsAll(List.of("COUNT", "count")), labels.toString());
    assertFalse(labels.contains("size") || labels.contains("forName"), "instance members and Class's statics: " + labels);
  }

  /**
   * In statically compiled code, a call that leaves out a default argument targets an overload the type checker makes
   * for it, with no position and no doc. Hover and definition show the method it was made from, as in dynamic code.
   */
  @Test
  void aCallThatLeavesOutADefaultArgumentFindsTheMethodItWasMadeFrom() {
    String path = tmp.resolve("A.groovy").toString();
    String text = "@groovy.transform.CompileStatic\nclass A {\n  /** Reads a file. */\n  static int read(Map options = [:], File file) { 1 }\n"
        + "  static int read(Map options = [:], String name) { 2 }\n  /** Shifts. */\n  int shift(int periods = 1, int step = 2) { periods }\n"
        + "  /** Makes one. */\n  A(int size = 1) {}\n  def run(File file) {\n"
        + "    A.read(file) + read('x') + new A().shift() + new A().shift(3)\n  }\n}\n";
    assertEquals(List.of(), errors(compile(path, text)));
    String hover = analyzer.hover(path, 10, 7);
    assertNotNull(hover, "hover on read in A.read(file)");
    assertTrue(hover.split("\n")[1].endsWith("int read(Map options, File file)"), hover);
    assertTrue(hover.contains("Reads a file."), hover);
    assertEquals(3, analyzer.definition(path, 10, 7).range.startLine, "definition of read in A.read(file)");
    assertEquals(4, analyzer.definition(path, 10, 20).range.startLine, "definition of read in read('x')");
    hover = analyzer.hover(path, 10, 40);
    assertTrue(hover.split("\n")[1].endsWith("int shift(int periods, int step)"), hover);
    assertTrue(hover.contains("Shifts."), hover);
    assertEquals(6, analyzer.definition(path, 10, 40).range.startLine, "definition of shift in shift()");
    assertEquals(6, analyzer.definition(path, 10, 58).range.startLine, "definition of shift in shift(3)");
    assertEquals(8, analyzer.definition(path, 10, 32).range.startLine, "definition of new A()");
    SignatureHelp help = analyzer.signatureHelp(new CompileRequest(path, text, lookup, () -> false), 10, 11);
    assertEquals(2, help.signatures.size(), "signature help in A.read(");
  }

  /**
   * In dynamic code, hover and definition pick the overload Groovy's runtime calls when the arguments' types are known:
   * an argument is boxed, as Groovy passes it, and {@code null} takes the most general parameter. A call that leaves out
   * a default argument is matched against the overload Groovy makes for it, and a class file's bridge method is never
   * picked. An argument of unknown type keeps the best match by the declared types.
   */
  @Test
  void dynamicCodePicksTheOverloadTheRuntimeCalls() {
    String path = tmp.resolve("A.groovy").toString();
    String text = "class A {\n  static int read(Map options = [:], File file) { 1 }\n  static int read(Map options = [:], String name) { 2 }\n"
        + "  static int read(Map options = [:], URL url) { 3 }\n  static String f(Integer x) { 'Integer' }\n  static String f(Object x) { 'Object' }\n"
        + "  static String k(String x) { 'String' }\n  static String k(Object x) { 'Object' }\n  static Object some() { 1 }\n"
        + "  static String c(Class x) { 'Class' }\n  static String c(String x) { 'String' }\n  static String l(Object x) { 'Object' }\n  static String l(List x) { 'List' }\n"
        + "  def run(String name, File file) {\n    int x = 3\n    Integer y = 1\n    List<Integer> nums = [1, 2]\n"
        + "    A.read(name)\n    A.read(new URL('http://x'))\n    read(file)\n    read([:], name)\n"
        + "    f(3)\n    f(x)\n    f(some())\n    k(null)\n    y.compareTo(3)\n    x.compareTo(y)\n    nums.remove(0)\n    Math.max(1, 2L)\n    c(String)\n    l([1])\n  }\n}\n";
    assertEquals(List.of(), errors(compile(path, text)));
    String[] lines = text.split("\n");
    Map<String, String> expected = new java.util.LinkedHashMap<>();
    expected.put("A.read(name)", "static int read(Map options, String name)");
    expected.put("A.read(new URL", "static int read(Map options, URL url)");
    expected.put("read(file)", "static int read(Map options, File file)");
    expected.put("read([:], name)", "static int read(Map options, String name)");
    expected.put("f(3)", "static String f(Integer x)");
    expected.put("f(x)", "static String f(Integer x)");
    expected.put("f(some())", "static String f(Object x)");
    expected.put("k(null)", "static String k(Object x)");
    expected.put("y.compareTo(3)", "public int compareTo(Integer arg0)");
    expected.put("x.compareTo(y)", "public int compareTo(Integer arg0)");
    expected.put("nums.remove(0)", "public E remove(int arg0)");
    expected.put("Math.max(1, 2L)", "public static long max(long param0, long param1)");
    expected.put("c(String)", "static String c(Class x)");
    expected.put("l([1])", "static String l(List x)");
    Map<String, String> found = new java.util.LinkedHashMap<>();
    for (String call : expected.keySet()) {
      int line = java.util.stream.IntStream.range(0, lines.length).filter(i -> lines[i].contains(call)).findFirst().getAsInt();
      // on the last letter of the method's name
      String markdown = analyzer.hover(path, line, lines[line].indexOf(call) + call.indexOf('(') - 1);
      found.put(call, markdown == null ? null : markdown.split("\n")[1]);
    }
    assertEquals(expected, found);
    assertEquals(3, analyzer.definition(path, 18, 8).range.startLine, "definition of read in A.read(new URL(...))");
    SignatureHelp help = analyzer.signatureHelp(new CompileRequest(path, text, lookup, () -> false), 25, 17);
    assertEquals("public int compareTo(Integer arg0)", help.signatures.get(help.activeSignature).label, "signature help in y.compareTo(3)");
  }

  /**
   * Signature help lists the overloads a call reaches. On a class name, the class's static methods and those of its
   * {@code Class} ({@code A.getSimpleName()}), not its instance methods. Only methods the code reaches by the rules
   * completion offers members by, no bridge method, and a method that a subclass overrides once. The active one is the
   * type checker's choice in static code ({@code i(int)} for {@code i(3)}), and the runtime's in dynamic code.
   */
  @Test
  void signatureHelpListsOnlyTheOverloadsTheCallReaches() throws IOException {
    index.put("p1.Lib", write("src/p1/Lib.groovy", "package p1\nimport groovy.transform.PackageScope\nclass Lib {\n  static int m(int x) { 1 }\n"
        + "  @PackageScope static int m(String x) { 2 }\n  protected static int m(List x) { 3 }\n  private static int m(Map x) { 4 }\n  int m(long x) { 5 }\n"
        + "  String getName() { 'lib' }\n  int n(int x) { 6 }\n}\n"));
    index.put("p1.Sub", write("src/p1/Sub.groovy", "package p1\nclass Sub extends Lib {\n  int n(int x) { 7 }\n}\n"));
    for (String mode : List.of("", "@groovy.transform.CompileStatic\n")) {
      String where = mode.isEmpty() ? "dynamic" : "static";
      String other = tmp.resolve("src/p2/Other.groovy").toString();
      String text = "package p2\nimport p1.Lib\nimport p1.Sub\n" + mode + "class Other {\n  static String i(int x) { 'int' }\n  static String i(Integer x) { 'Integer' }\n"
          + "  def run(Integer y, Sub s) {\n    Lib.m(1)\n    Lib.getSimpleName()\n    Lib.getName()\n    y.compareTo(3)\n    s.n(1)\n    Other.i(3)\n  }\n}\n";
      int line = mode.isEmpty() ? 7 : 8;
      // Groovy 2.5 and 3 reject Lib.getName() in static code: they take it for Lib's instance method, as 4 and later don't
      List<String> errors = errors(compile(other, text));
      assertTrue(errors.isEmpty() || !mode.isEmpty() && errors.size() == 1 && errors.get(0).contains("getName"), where + ": " + errors);
      SignatureHelp m = analyzer.signatureHelp(new CompileRequest(other, text, lookup, () -> false), line, 10);
      assertEquals(List.of("static int m(int x)"), labels(m), where + ": Lib.m( from another package");
      SignatureHelp simpleName = analyzer.signatureHelp(new CompileRequest(other, text, lookup, () -> false), line + 1, 22);
      assertEquals(List.of("public String getSimpleName()"), labels(simpleName), where + ": Lib.getSimpleName(");
      SignatureHelp name = analyzer.signatureHelp(new CompileRequest(other, text, lookup, () -> false), line + 2, 16);
      assertEquals(List.of("public String getName()"), labels(name), where + ": Lib.getName( is Class's, not Lib's instance method");
      SignatureHelp compareTo = analyzer.signatureHelp(new CompileRequest(other, text, lookup, () -> false), line + 3, 17);
      assertFalse(labels(compareTo).contains("public int compareTo(Object arg0)"), where + ": no bridge: " + labels(compareTo));
      assertEquals("public int compareTo(Integer arg0)", compareTo.signatures.get(compareTo.activeSignature).label, where);
      SignatureHelp overridden = analyzer.signatureHelp(new CompileRequest(other, text, lookup, () -> false), line + 4, 8);
      assertEquals(List.of("int n(int x)"), labels(overridden), where + ": s.n( once");
      SignatureHelp i = analyzer.signatureHelp(new CompileRequest(other, text, lookup, () -> false), line + 5, 13);
      assertEquals(mode.isEmpty() ? "static String i(Integer x)" : "static String i(int x)", i.signatures.get(i.activeSignature).label, where + ": Other.i(3)");

      String same = tmp.resolve("src/p1/Same.groovy").toString();
      String sameText = "package p1\n" + mode + "class Same {\n  def run() {\n    Lib.m(1)\n  }\n}\n";
      compile(same, sameText);
      SignatureHelp samePackage = analyzer.signatureHelp(new CompileRequest(same, sameText, lookup, () -> false), mode.isEmpty() ? 3 : 4, 10);
      assertEquals(List.of("static int m(int x)", "static int m(String x)", "protected static int m(List x)"), labels(samePackage), where + ": Lib.m( from the same package");
    }
  }

  /**
   * The type checker runs for every annotation that runs it ({@code @TypeChecked}, Grails's {@code @GrailsTypeChecked}
   * and {@code @GrailsCompileStatic} too), under an aliased import, and on a constructor.
   */
  @Test
  void typeCheckedCodeGoesToTheTypeChecker() {
    String path = tmp.resolve("A.groovy").toString();
    Map<String, String> sources = new java.util.LinkedHashMap<>();
    sources.put("TypeChecked", "@groovy.transform.TypeChecked\nclass A {\n  int run() { 'x'.nope() }\n}\n");
    sources.put("aliased", "import groovy.transform.CompileStatic as Checked\n@Checked\nclass A {\n  int run() { 'x'.nope() }\n}\n");
    sources.put("aliased TypeChecked", "import groovy.transform.TypeChecked as TC\nclass A {\n  @TC int run() { 'x'.nope() }\n}\n");
    sources.put("constructor", "class A {\n  @groovy.transform.CompileStatic\n  A() { 'x'.nope() }\n}\n");
    Map<String, Integer> found = new java.util.LinkedHashMap<>();
    for (Map.Entry<String, String> source : sources.entrySet()) {
      found.put(source.getKey(), errors(compile(path, source.getValue())).size());
    }
    assertEquals(Map.of("TypeChecked", 1, "aliased", 1, "aliased TypeChecked", 1, "constructor", 1), found);
    // Grails's annotations, by name (no Grails here: an annotation of that name stands in)
    compile(path, "@interface GrailsTypeChecked {}\n@GrailsTypeChecked\nclass A {}\n");
    assertEquals(Phases.INSTRUCTION_SELECTION, analyzer.phase(path));
  }

  /**
   * A source set's configuration script (Gradle's {@code groovyOptions.configurationScript}) runs on each compile, as
   * {@code groovyc --configscript} runs it: {@code ast(CompileStatic)} makes the document statically compiled without
   * an annotation. Its imports apply to the classes pulled in from source too, but its type checker does not.
   */
  @Test
  void aConfigurationScriptRunsOnEachCompile() throws IOException {
    String script = write("config/compileStatic.groovy", "import groovy.transform.CompileStatic\nwithConfig(configuration) {\n  ast(CompileStatic)\n"
        + "  imports {\n    normal 'java.util.concurrent.TimeUnit'\n  }\n}\n");
    index.put("B", write("src/B.groovy", "class B {\n  TimeUnit unit() { TimeUnit.SECONDS }\n  def count() { this.nope() }\n}\n"));
    String path = tmp.resolve("src/A.groovy").toString();
    String text = "class A {\n  long run(B b) {\n    List<String> names = []\n    int cols = names\n    b.unit().toSeconds(1)\n  }\n}\n";
    try (GroovyAnalyzer configured = new GroovyAnalyzer(getClass().getClassLoader(), (show, message) -> System.err.println(message), script)) {
      List<String> errors = errors(configured.compile(new CompileRequest(path, text, lookup, () -> false)));
      assertEquals(1, errors.size(), errors.toString());
      // flow typing: names holds an ArrayList, written java.util.ArrayList <String> before Groovy 4
      assertTrue(errors.get(0).matches(".*:4:16: \\[Static type checking\\] - Cannot assign value of type java.util.ArrayList ?<(java.lang.)?String> to variable of type int"), errors.get(0));
      assertEquals(Phases.INSTRUCTION_SELECTION, configured.phase(path));
      CompileUnit classes = configured.unit(path).getAST();
      assertEquals(Boolean.TRUE, classes.getClass("A").getNodeMetaData(StaticCompilationMetadataKeys.STATIC_COMPILE_NODE));
      assertNull(classes.getClass("B").getNodeMetaData(StaticCompilationMetadataKeys.STATIC_COMPILE_NODE), "B is pulled in, not checked");
    }
    // without the script, the same text is dynamic (B's TimeUnit does not resolve then)
    assertEquals(List.of(), errors(compile(path, text)).stream().filter(e -> e.startsWith(path)).collect(Collectors.toList()));
    assertEquals(Phases.CANONICALIZATION, analyzer.phase(path));
  }

  /**
   * A transformation that adds statically compiled members (Grails's controller traits, here a trait's) does not make
   * the class statically compiled: it stops at canonicalization, as the document's own annotations say.
   */
  @Test
  void membersAddedStaticallyCompiledDoNotMakeTheDocumentStaticallyCompiled() throws IOException {
    index.put("Greets", write("src/Greets.groovy", "@groovy.transform.CompileStatic\ntrait Greets {\n  String name\n  String greet() { 'hi ' + name }\n}\n"));
    String path = tmp.resolve("src/A.groovy").toString();
    assertEquals(List.of(), errors(compile(path, "class A implements Greets {\n  def run() { greet() }\n}\n")));
    assertEquals(Phases.CANONICALIZATION, analyzer.phase(path));
  }

  /** The symbol index's parse: declarations only, no class resolved, no transformation run. */
  @Test
  void declarationsComeFromAParseOfEachFile() throws IOException {
    String a = write("src/p/A.groovy", "package p\n@groovy.transform.ToString\nclass A {\n  Missing m\n  void run() {}\n  static class In {}\n}\n");
    String broken = write("src/p/B.groovy", "class B {\n  void run( {\n}\n");
    String missing = tmp.resolve("src/p/Gone.groovy").toString();
    Map<String, List<Symbol>> found = analyzer.declarations(List.of(a, broken, missing));
    List<String> symbols = found.get(a).stream().map(s -> s.kind + " " + s.container + " " + s.name).collect(Collectors.toList());
    assertEquals(List.of("CLASS null p.A", "FIELD p.A m", "METHOD p.A run", "CLASS p.A p.A.In"), symbols, "no toString: @ToString did not run");
    assertEquals(4, found.get(a).get(2).range.startLine);
    assertEquals(List.of(), found.get(broken));
    assertEquals(List.of(), found.get(missing));
  }

  /**
   * Only the classes a file declares are class symbols, not the types it extends or implements; a script's class and
   * an anonymous class are not declared by name.
   */
  @Test
  void classSymbolsAreTheClassesAFileDeclares() throws IOException {
    String script = write("src/p/Run.groovy", "package p\nprintln 'hi'\ndef helper() {}\n");
    String types = write("src/p/C.groovy", "package p\nclass C {\n  def r = new Runnable() { void run() {} }\n}\n"
        + "enum E { X { void f() {} } }\nclass D extends C implements Runnable, Serializable { void run() {} }\n");
    Map<String, List<Symbol>> found = analyzer.declarations(List.of(script, types));
    Function<String, List<String>> classes = path -> found.get(path).stream().filter(s -> Set.of(Symbol.Kind.CLASS, Symbol.Kind.INTERFACE, Symbol.Kind.ENUM).contains(s.kind))
        .map(s -> s.name + (s.named ? "" : " (unnamed)")).sorted().collect(Collectors.toList());
    assertEquals(List.of("p.Run (unnamed)"), classes.apply(script));
    assertEquals(List.of("p.C", "p.C$1 (unnamed)", "p.D", "p.E", "p.E$1 (unnamed)"), classes.apply(types));
  }

  @Test
  void signatureHelpOnAnUnfinishedCallListsTheOverloads() {
    String path = tmp.resolve("A.groovy").toString();
    String text = "class A {\n  void show(Map options) {}\n  void show(String text, int times) {}\n  def run() {\n    show(\n  }\n}\n";
    compile(path, text);
    SignatureHelp help = analyzer.signatureHelp(new CompileRequest(path, text, lookup, () -> false), 4, 9);
    assertNotNull(help);
    assertEquals("[void show(Map options), void show(String text, int times)]", help.signatures.toString());
    assertEquals(List.of("String text", "int times"), help.signatures.get(1).parameters);
    assertEquals(0, help.activeParameter);
  }

  @Test
  void signatureHelpPicksTheOverloadAndArgumentAtThePosition() {
    String path = tmp.resolve("A.groovy").toString();
    String text = "class A {\n  void show(Map options) {}\n  void show(String text, int times) {}\n  def run() {\n    show('x', 2)\n    show(view: 'x')\n  }\n}\n";
    compile(path, text);
    SignatureHelp positional = analyzer.signatureHelp(new CompileRequest(path, text, lookup, () -> false), 4, 14);
    assertEquals(1, positional.activeSignature);
    assertEquals(1, positional.activeParameter);
    SignatureHelp named = analyzer.signatureHelp(new CompileRequest(path, text, lookup, () -> false), 5, 17);
    assertEquals(0, named.activeSignature, "named arguments are one map");
    assertEquals(0, named.activeParameter);
  }

  /** After {@code show('x', }, with or without a statement on the next line, signature help is of the copy {@code show('x', )}. */
  @Test
  void signatureHelpAfterAnArgumentAndAComma() {
    String path = tmp.resolve("A.groovy").toString();
    String text = "class A {\n  void show(Map options) {}\n  void show(String text, int times) {}\n  def run() {\n    show('x', \n  }\n}\n";
    compile(path, text);
    SignatureHelp help = analyzer.signatureHelp(new CompileRequest(path, text, lookup, () -> false), 4, 14);
    assertNotNull(help);
    assertEquals(1, help.activeSignature);
    assertEquals(1, help.activeParameter);
    String next = text.replace("show('x', \n", "show('x',\n    println 'y'\n");
    compile(path, next); // Groovy 2.5 keeps a partial AST of what it could not parse: a list, not the call
    SignatureHelp before = analyzer.signatureHelp(new CompileRequest(path, next, lookup, () -> false), 4, 13);
    assertNotNull(before, "a statement on the next line");
    assertEquals(1, before.activeParameter);
  }

  /**
   * Groovy reports the static type checker's errors and unresolved classes as syntax errors too, after the text
   * parsed: signature help answers from the compile of such a text, as from one without errors.
   */
  @Test
  void signatureHelpInATextWithATypeCheckerErrorOrAnUnresolvedClass() {
    String path = tmp.resolve("A.groovy").toString();
    for (String error : List.of("    int n = 'x'.toList()\n", "    Nope nope = null\n")) {
      String text = "@groovy.transform.CompileStatic\nclass A {\n  void show(String text, int times) {}\n  def run() {\n    show('x', 2)\n"
          + error + "  }\n}\n";
      assertEquals(1, errors(compile(path, text)).size(), error);
      SignatureHelp help = analyzer.signatureHelp(new CompileRequest(path, text, lookup, () -> false), 4, 14);
      assertNotNull(help, error);
      assertEquals(1, help.activeParameter);
    }
  }

  /** A class of the document's kept compile, by name: its own or pulled in. */
  private ClassNode keptClass(String path, String className) {
    return analyzer.unit(path).getAST().getClass(className);
  }

  /**
   * A compile reuses the sources the document's last compile pulled in, when they have not changed: with the same
   * diagnostics (a pulled-in file's included), completion and hover as a compile that reads them again.
   */
  @Test
  void aCompileReusesTheUnchangedSourcesTheLastCompilePulledIn() throws IOException {
    index.put("lib.Book", write("src/lib/Book.groovy", "package lib\nclass Book {\n  String title\n  Unknown unknown\n  /** Its pages. */\n  int pages() { 1 }\n}\n"));
    String path = tmp.resolve("src/web/Shop.groovy").toString();
    String text = "package web\nimport lib.Book\nclass Shop {\n  Missing m\n  def run(Book book) {\n    book.pages()\n  }\n}\n";
    compile(path, text);
    ClassNode book = keptClass(path, "lib.Book");
    String edited = text.replace("book.pages()\n", "book.pages()\n    book.ti\n");
    CompileResult second = compile(path, edited);
    assertSame(book, keptClass(path, "lib.Book"), "Book.groovy reused");

    try (GroovyAnalyzer fresh = new GroovyAnalyzer()) {
      CompileResult expected = fresh.compile(new CompileRequest(path, edited, lookup, () -> false));
      assertEquals(2, expected.diagnostics.size(), expected.diagnostics.toString());
      assertEquals(expected.diagnostics.toString(), second.diagnostics.toString());
      assertEquals(expected.sources, second.sources);
      assertTrue(fresh.hover(path, 5, 10).contains("Its pages."), fresh.hover(path, 5, 10));
      assertEquals(fresh.hover(path, 5, 10), analyzer.hover(path, 5, 10));
      for (int column : new int[] { 9, 11 }) {
        CompileRequest request = new CompileRequest(path, edited, lookup, () -> false);
        List<String> labels = labels(fresh.completion(request, 6, column));
        assertTrue(labels.contains("title"), labels.toString());
        assertEquals(labels, labels(analyzer.completion(request, 6, column)));
      }
    }
  }

  /** A pulled-in file changed since the last compile, in its open text or on disk, is compiled again. */
  @Test
  void anEditedPulledInFileIsCompiledAgain() throws IOException {
    String book = write("src/lib/Book.groovy", "package lib\nclass Book {\n  String title\n}\n");
    index.put("lib.Book", book);
    String path = tmp.resolve("src/web/Shop.groovy").toString();
    String text = "package web\nimport lib.Book\nclass Shop {\n  Book book\n}\n";
    compile(path, text);
    ClassNode first = keptClass(path, "lib.Book");

    open.put(book, "package lib\nclass Book {\n  String title\n  String author\n}\n");
    compile(path, text);
    ClassNode opened = keptClass(path, "lib.Book");
    assertNotSame(first, opened);
    assertNotNull(opened.getProperty("author"), "open text");
    compile(path, text);
    assertSame(opened, keptClass(path, "lib.Book"), "control: unchanged");

    open.remove(book);
    compile(path, text);
    ClassNode closed = keptClass(path, "lib.Book");
    assertNotSame(opened, closed);
    assertNull(closed.getProperty("author"), "closed: from disk");

    Files.writeString(Path.of(book), "package lib\nclass Book {\n  String title\n  String isbn\n}\n");
    Files.setLastModifiedTime(Path.of(book), FileTime.fromMillis(Files.getLastModifiedTime(Path.of(book)).toMillis() + 10_000));
    compile(path, text);
    assertNotNull(keptClass(path, "lib.Book").getProperty("isbn"), "file changed");
  }

  /**
   * A pulled-in file that names a class the document declares (or declared in the last compile) is compiled again:
   * its references point at the document's classes of the compile that converted it.
   */
  @Test
  void aPulledInFileThatNamesADocumentClassIsCompiledAgain() throws IOException {
    String path = tmp.resolve("src/web/Shop.groovy").toString();
    index.put("lib.Book", write("src/lib/Book.groovy", "package lib\nclass Book {\n  web.Shop shop\n}\n"));
    index.put("web.Shop", path);
    String text = "package web\nimport lib.Book\nclass Shop {\n  Book book\n}\n";
    compile(path, text);
    ClassNode first = keptClass(path, "lib.Book");
    compile(path, text.replace("Book book", "Book book\n  int count"));
    ClassNode book = keptClass(path, "lib.Book");
    assertNotSame(first, book);
    assertSame(keptClass(path, "web.Shop"), book.getProperty("shop").getType().redirect(), "the document's class of this compile");
  }

  /** Completion's compile of a repaired copy reuses the sources of the document's compile. */
  @Test
  void aCopyCompiledForCompletionReusesThePulledInSources() throws IOException {
    index.put("lib.Book", write("src/lib/Book.groovy", "package lib\nclass Book {\n  String title\n}\n"));
    String path = tmp.resolve("src/web/Shop.groovy").toString();
    String text = "package web\nimport lib.Book\nclass Shop {\n  def run(Book book) {\n    \n  }\n}\n";
    compile(path, text);
    ClassNode book = keptClass(path, "lib.Book");
    String typed = text.replace("    \n", "    book.\n");
    compile(path, typed);
    List<String> labels = labels(analyzer.completion(new CompileRequest(path, typed, lookup, () -> false), 4, 9));
    assertTrue(labels.contains("title"), labels.toString());
    GroovyAnalyzer.Kept copy = analyzer.completions.get(path).compile;
    assertNotSame(analyzer.units.get(path), copy, "answered from a copy");
    assertSame(book, copy.unit.getAST().getClass("lib.Book"));
  }

  /**
   * Sources compiled to another last phase are compiled again: a compile to instruction selection would run its
   * phase on the reused classes, and one to canonicalization would keep what that phase added to them.
   */
  @Test
  void aCompileToAnotherLastPhaseCompilesThePulledInSourcesAgain() throws IOException {
    index.put("lib.Book", write("src/lib/Book.groovy", "package lib\nclass Book {\n  String title\n}\n"));
    String path = tmp.resolve("src/web/Shop.groovy").toString();
    String dynamic = "package web\nimport lib.Book\nclass Shop {\n  Book book\n}\n";
    String checked = dynamic.replace("class Shop", "@groovy.transform.CompileStatic\nclass Shop");
    compile(path, dynamic);
    ClassNode first = keptClass(path, "lib.Book");
    compile(path, checked);
    assertEquals(Phases.INSTRUCTION_SELECTION, analyzer.phase(path));
    ClassNode second = keptClass(path, "lib.Book");
    assertNotSame(first, second);
    compile(path, checked);
    assertSame(second, keptClass(path, "lib.Book"), "control: the same phase");
    compile(path, dynamic);
    assertNotSame(second, keptClass(path, "lib.Book"));
  }

  /** The configuration script's imports apply to the pulled-in sources: when the script changes, they are compiled again. */
  @Test
  void aChangedConfigurationScriptCompilesThePulledInSourcesAgain() throws IOException {
    String script = write("config/imports.groovy", "withConfig(configuration) {\n  imports {\n    normal 'java.util.concurrent.TimeUnit'\n  }\n}\n");
    String b = write("src/B.groovy", "class B {\n  TimeUnit unit() { TimeUnit.SECONDS }\n}\n");
    index.put("B", b);
    String path = tmp.resolve("src/A.groovy").toString();
    String text = "class A {\n  def run(B b) {\n    b.unit()\n  }\n}\n";
    try (GroovyAnalyzer configured = new GroovyAnalyzer(getClass().getClassLoader(), (show, message) -> System.err.println(message), script)) {
      assertEquals(List.of(), errors(configured.compile(new CompileRequest(path, text, lookup, () -> false))));
      Files.writeString(Path.of(script), "withConfig(configuration) {\n}\n");
      Files.setLastModifiedTime(Path.of(script), FileTime.fromMillis(Files.getLastModifiedTime(Path.of(script)).toMillis() + 10_000));
      List<String> errors = errors(configured.compile(new CompileRequest(path, text, lookup, () -> false)));
      assertTrue(errors.stream().anyMatch(e -> e.startsWith(b) && e.contains("TimeUnit")), errors.toString());
    }
  }
}
