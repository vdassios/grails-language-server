package io.github.vdassios.grailsls.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;

import org.junit.jupiter.api.Test;

class SourceTextTest {
  private static final String JAVA = String.join("\n",
      "package shop;",                                                  // 0
      "",
      "/** A cart. Not the {@link Basket}. */",
      "@SuppressWarnings({\"unchecked\"})",
      "public class Cart<T extends Comparable<T>> {",                  // 4
      "  // void add(String commented) {}",
      "  private static final String NAME = name(\"a } b\", 1);",      // 6
      "  private final List<T> items = create(items(), 2);",           // 7
      "",
      "  /** Makes an empty cart. */",
      "  public Cart() {}",                                             // 10
      "",
      "  Cart(int size) { this.items = new Cart(size).items(); }",      // 12
      "",
      "  /** Adds one. */",
      "  @Deprecated",
      "  public <U> Map<String, U> add(T item) { return add(item, 1); }", // 16
      "",
      "  /**",
      "   * Adds some.",
      "   */",
      "  public Map<String, T> add(T item, int count) {",              // 21
      "    int name = 3;",
      "    return null;",
      "  }",
      "",
      "  public void add(String label, Map<String, List<T>> byLabel) {}", // 26
      "",
      "  static String name(String a, int b) { return a; }",           // 28
      "",
      "  List<T> items() { return items; }",                            // 30
      "",
      "  /** How it is paid. */",
      "  public enum Payment {",                                        // 33
      "    /** Coins. */",
      "    CASH(1),",                                                   // 35
      "    CARD(2) {",                                                  // 36
      "      int fee() { return 1; }",
      "    };",
      "    final int code;",                                            // 39
      "    Payment(int code) { this.code = code; }",                    // 40
      "    int fee() { return 0; }",                                    // 41
      "  }",
      "",
      "  interface Priced { int price(); }",                            // 44
      "}",
      "");

  private static String at(String text, List<String> classes, String member, boolean method, List<String> types) {
    SourceText.Found found = new SourceText(text).find(classes, member, method, types);
    return found == null ? null : found.range.startLine + ":" + found.range.startColumn + (found.comment == null ? "" : " " + found.comment.replaceAll("\\s+", " "));
  }

  private static String java(List<String> classes, String member, boolean method, String... types) {
    return at(JAVA, classes, member, method, List.of(types));
  }

  @Test
  void aClassIsFoundByItsNamesWithItsComment() {
    assertEquals("4:13 /** A cart. Not the {@link Basket}. */", java(List.of("Cart"), null, false));
    assertEquals("33:14 /** How it is paid. */", java(List.of("Cart", "Payment"), null, false));
    assertEquals("44:12", java(List.of("Cart", "Priced"), null, false));
    assertNull(java(List.of("Basket"), null, false));
    assertNull(java(List.of("Payment"), null, false), "nested, not top-level");
  }

  @Test
  void anOverloadIsPickedByItsParameters() {
    assertEquals("16:28 /** Adds one. */", java(List.of("Cart"), "add", true, "Object"));
    assertEquals("21:24 /** * Adds some. */", java(List.of("Cart"), "add", true, "Object", "int"));
    assertEquals("26:14", java(List.of("Cart"), "add", true, "String", "Map"));
    assertEquals("10:9 /** Makes an empty cart. */", java(List.of("Cart"), "Cart", true));
    assertEquals("12:2", java(List.of("Cart"), "Cart", true, "int"));
  }

  @Test
  void callsCommentsAndLiteralsAreNotDeclarations() {
    assertEquals("28:16", java(List.of("Cart"), "name", true, "String", "int"), "not the call in NAME's initializer");
    assertEquals("30:10", java(List.of("Cart"), "items", true), "not the calls in initializers and bodies");
    assertEquals("4:13", java(List.of("Cart"), "create", true, "Object", "int"), "only called: the class, without its comment");
  }

  @Test
  void aMethodIsNotTheEndOfALongerName() {
    String text = String.join("\n",
        "class A {",
        "  int rename(int a) { return a; }",
        "  int re$name(int a) { return a; }",
        "  int re_name(int a) { return a; }",
        "  int name(int a) { return a; }", // 4
        "}",
        "");
    assertEquals("4:6", at(text, List.of("A"), "name", true, List.of("int")));
  }

  @Test
  void aFieldIsNotTheEndOfALongerNameNorAfterADot() {
    String text = String.join("\n",
        "class A {",
        "  static final int SOME_MAX_VALUE = 1;",
        "  static final int a$MAX_VALUE = 2;",
        "  static final int X = Integer.",
        "      MAX_VALUE;",
        "  static final int MAX_VALUE = 3;", // 5
        "}",
        "");
    assertEquals("5:19", at(text, List.of("A"), "MAX_VALUE", false, List.of()));
  }

  @Test
  void aClassIsNotTheEndOfALongerName() {
    String text = String.join("\n",
        "class A {",
        "  class SomeB {}",
        "  class $B {}",
        "  int classB = 1",
        "  def b = new B()",
        "  class B {}", // 5
        "}",
        "");
    assertEquals("5:8", at(text, List.of("A", "B"), null, false, List.of()));
  }

  @Test
  void fieldsAndEnumConstantsAreFoundInTheirOwnClass() {
    assertEquals("6:30", java(List.of("Cart"), "NAME", false));
    assertEquals("7:24", java(List.of("Cart"), "items", false));
    assertEquals("35:4 /** Coins. */", java(List.of("Cart", "Payment"), "CASH", false));
    assertEquals("36:4", java(List.of("Cart", "Payment"), "CARD", false));
    assertEquals("39:14", java(List.of("Cart", "Payment"), "code", false));
    assertEquals("41:8", java(List.of("Cart", "Payment"), "fee", true), "not the constant body's");
    assertEquals("4:13", java(List.of("Cart"), "code", false), "the nested class's field is not the outer's");
  }

  @Test
  void groovyDeclarationsAreFoundToo() {
    String groovy = String.join("\n",
        "package shop",
        "",
        "trait Renders {",
        "  String layout",                                               // 3
        "  def title = 'it''s {'",                                       // 4
        "  private static final PATTERN = ~/a'b/",                       // 5
        "",
        "  /** Renders a view. */",
        "  void render(Map args, Closure body = null) {",                // 8
        "    render(args)",
        "  }",
        "  def render(String text) { \"${text} }\" }",                   // 11
        "  static <T> T first(List<T> all) { all[0] }",                  // 12
        "}",
        "");
    assertEquals("2:6", at(groovy, List.of("Renders"), null, false, List.of()));
    assertEquals("3:9", at(groovy, List.of("Renders"), "layout", false, List.of()));
    assertEquals("4:6", at(groovy, List.of("Renders"), "title", false, List.of()));
    assertEquals("8:7 /** Renders a view. */", at(groovy, List.of("Renders"), "render", true, List.of("Map", "Closure")));
    assertEquals("8:7 /** Renders a view. */", at(groovy, List.of("Renders"), "render", true, List.of("Map")), "a default argument's overload");
    assertEquals("11:6", at(groovy, List.of("Renders"), "render", true, List.of("String")));
    assertEquals("12:15", at(groovy, List.of("Renders"), "first", true, List.of("List")));
  }

  @Test
  void aMethodsParameterNamesAreRead() {
    String java = String.join("\n",
        "class Ext {",
        "  static int[] sum(int[] self, final int... more) { return self; }",
        "  static <T> T fold(Iterable<T> self, @ClosureParams(value = FromString.class, options = \"T\") Closure<T> closure) { return null; }",
        "  static void old(String self, int cells[]) {}",
        "  static void each(Object self, @ClosureParams(value = FromString.class) Closure c) {}",
        "  static void each(Object self) {}",
        "}",
        "");
    assertEquals("5:14", at(java, List.of("Ext"), "each", true, List.of("Object")), "an annotation's value is no default: not the closure's overload");
    assertEquals(List.of("self", "more"), new SourceText(java).find(List.of("Ext"), "sum", true, List.of("int", "int")).parameters);
    assertEquals(List.of("self", "closure"), new SourceText(java).find(List.of("Ext"), "fold", true, List.of("Iterable", "Closure")).parameters,
        "not the annotation's value");
    assertEquals(List.of("self", "cells"), new SourceText(java).find(List.of("Ext"), "old", true, List.of("String", "int")).parameters);
    String groovy = String.join("\n",
        "class Ext {",
        "  static head(self, int n = 5, Closure c = { a, b -> a }) { self }",
        "  def size",
        "}",
        "");
    SourceText text = new SourceText(groovy);
    assertEquals(List.of("self", "n", "c"), text.find(List.of("Ext"), "head", true, List.of("Object", "int", "Closure")).parameters);
    assertEquals(List.of("self", "n"), text.find(List.of("Ext"), "head", true, List.of("Object", "int")).parameters,
        "a default argument's overload: from the right");
    assertEquals(List.of("self"), text.find(List.of("Ext"), "head", true, List.of("Object")).parameters);
    assertNull(text.find(List.of("Ext"), "head", true, List.of("Object", "int", "Closure", "int")).parameters, "more than declared");
    assertNull(text.find(List.of("Ext"), "size", false, List.of()).parameters, "no method");
  }

  /**
   * A Groovy declaration ends at its line's end, without a {@code ;}: a comment before an earlier declaration is not
   * the next one's. Annotations, modifiers, a return type and comments on lines of their own stay between a comment and
   * its declaration.
   */
  @Test
  void aCommentIsNotTheNextDeclarations() {
    String groovy = String.join("\n",
        "/** License. */",
        "package shop",
        "import java.util.List",
        "class Holder {",                                                 // 3
        "  /** Doc a. */",
        "  String a",                                                     // 5
        "  String b",                                                     // 6
        "  /** Doc c0. */",
        "  int c0 = 1",
        "  int c",                                                        // 9
        "  /** Doc d. */",
        "  @Deprecated",
        "  @SuppressWarnings([",
        "      'x'])",
        "  public",
        "  static String d",                                              // 15
        "  /** Doc g. */",
        "  // a note",
        "  /* a block note */",
        "  static List<String>",
        "  g() { null }",                                                 // 20
        "  /** Doc i. */",
        "  String i",
        "  def j() { 1 }",                                                // 23
        "  /** Doc o. */ Map<String,",
        "      Integer> o",                                               // 25
        "  /** Doc u0. */",
        "  final u0",
        "  final u",                                                      // 28
        "  /** Doc v0. */",
        "  String v0",
        "  Holder(int x) {}",                                             // 31
        "  /** Doc w. */",
        "  def <T> T w(Class<T> type) { null }",                          // 33
        "  /** Doc x. */",
        "  def x",                                                        // 35
        "  def y",                                                        // 36
        "}",
        "/** Doc I. */",
        "@groovy.transform.CompileStatic",
        "interface I {",                                                  // 40
        "  /** Doc k. */",
        "  String k()",                                                   // 42
        "  String l()",                                                   // 43
        "}",
        "");
    assertEquals("3:6", at(groovy, List.of("Holder"), null, false, List.of()), "not the license's");
    assertEquals("5:9 /** Doc a. */", at(groovy, List.of("Holder"), "a", false, List.of()));
    assertEquals("6:9", at(groovy, List.of("Holder"), "b", false, List.of()));
    assertEquals("9:6", at(groovy, List.of("Holder"), "c", false, List.of()));
    assertEquals("15:16 /** Doc d. */", at(groovy, List.of("Holder"), "d", false, List.of()));
    assertEquals("20:2 /** Doc g. */", at(groovy, List.of("Holder"), "g", true, List.of()));
    assertEquals("23:6", at(groovy, List.of("Holder"), "j", true, List.of()));
    assertEquals("25:15 /** Doc o. */", at(groovy, List.of("Holder"), "o", false, List.of()));
    assertEquals("28:8", at(groovy, List.of("Holder"), "u", false, List.of()));
    assertEquals("31:2", at(groovy, List.of("Holder"), "Holder", true, List.of("int")));
    assertEquals("33:12 /** Doc w. */", at(groovy, List.of("Holder"), "w", true, List.of("Class")), "def is a modifier");
    assertEquals("35:6 /** Doc x. */", at(groovy, List.of("Holder"), "x", false, List.of()));
    assertEquals("36:6", at(groovy, List.of("Holder"), "y", false, List.of()));
    assertEquals("40:10 /** Doc I. */", at(groovy, List.of("I"), null, false, List.of()));
    assertEquals("42:9 /** Doc k. */", at(groovy, List.of("I"), "k", true, List.of()));
    assertEquals("43:9", at(groovy, List.of("I"), "l", true, List.of()));
    String java = String.join("\n",
        "/** Doc S. */",
        "public sealed interface S permits N {",
        "  /** Doc N. */",
        "  public static non-sealed class N implements S {}",              // 3
        "}",
        "");
    assertEquals("1:24 /** Doc S. */", at(java, List.of("S"), null, false, List.of()));
    assertEquals("3:33 /** Doc N. */", at(java, List.of("S", "N"), null, false, List.of()));
  }

  @Test
  void aListLiteralsItemsAndASlashyStringHideNoDeclaration() {
    String groovy = String.join("\n",
        "class Lists {",
        "  def order = [",
        "    'a',",
        "    total,",
        "    2",
        "  ]",
        "  def path = /src\\/*.groovy/",
        "  int total",                                                    // 7
        "  /** Counts. */",
        "  int count",                                                    // 9
        "}",
        "");
    assertEquals("7:6", at(groovy, List.of("Lists"), "total", false, List.of()), "not the item of order's list");
    assertEquals("9:6 /** Counts. */", at(groovy, List.of("Lists"), "count", false, List.of()), "no comment opens in the slashy string");
    assertEquals("def half = total / 2 / count; ~      ; f(   ); return      ", SourceText.code("def half = total / 2 / count; ~/a\\/*/; f(/x/); return /\\d+/"));
    assertEquals("~              \n}", SourceText.code("~/.*\\\\/.*\\\\/.*/\n}"), "a backslash escapes a slash only");
  }
}
