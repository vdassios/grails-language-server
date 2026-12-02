package io.github.vdassios.grailsls.analysis;

import java.lang.reflect.Modifier;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.codehaus.groovy.ast.ClassNode;
import org.codehaus.groovy.ast.ImportNode;
import org.codehaus.groovy.ast.ModuleNode;
import org.codehaus.groovy.control.CompilationUnit;

import io.github.vdassios.grailsls.api.Completion;
import io.github.vdassios.grailsls.api.CompletionList;
import io.github.vdassios.grailsls.api.Range;
import io.github.vdassios.grailsls.api.SourceLookup;
import io.github.vdassios.grailsls.api.Symbol;

/**
 * Completion of the name on an import line, read from the line's text: a line being typed often does not parse, and on
 * Groovy 2.5 an import node may carry the next import's position. The names are the packages directly below the
 * package typed so far and its classes, of the project ({@link SourceLookup#types()}, nested ones too) and of the class
 * path's jars and the JDK, plus the project's classes deeper down or by simple name, as upstream offered them; a nested
 * class as source writes it ({@code import p.Outer.In}), as Groovy imports it. Each item replaces the whole name typed,
 * with its qualified name. On a static import naming a class the compile resolved, the class's static members instead
 * ({@link Completions#staticMembers}). A class only files of its package may import, of the project
 * ({@link Symbol#packageOnly}) or of the jars and the JDK ({@link PublicClasses}), is offered only there, and so is a
 * nested class of a jar or the JDK that is not public.
 */
final class Imports {
  /** {@code import a.b.C}, {@code import static a.b.C.m}: the line up to the position. */
  private static final Pattern LINE = Pattern.compile("^\\s*import\\s+(static\\s+)?([\\w$.]*)$");
  /** The file's {@code package} line. */
  private static final Pattern PACKAGE = Pattern.compile("^\\s*package\\s+([\\w.]+)", Pattern.MULTILINE);
  /** As many items as {@link Completions} offers at most. */
  private static final int MAX_ITEMS = 1000;

  final boolean isStatic;
  /** What is typed of the name. */
  final String name;
  /** The column the name starts at. */
  final int start;

  private Imports(boolean isStatic, String name, int start) {
    this.isStatic = isStatic;
    this.name = name;
    this.start = start;
  }

  /** The import being typed, from the text of the line before the position; null when the line is not an import's name. */
  static Imports of(String typed) {
    Matcher matcher = LINE.matcher(typed);
    return matcher.matches() ? new Imports(matcher.group(1) != null, matcher.group(2), matcher.start(2)) : null;
  }

  /** The name up to its last dot: the package whose names are offered, or a static import's class. */
  String qualifier() {
    int dot = name.lastIndexOf('.');
    return dot < 0 ? "" : name.substring(0, dot);
  }

  /** The name after its last dot. */
  String last() {
    return name.substring(name.lastIndexOf('.') + 1);
  }

  /**
   * Packages and classes continuing the name, replacing it from its start to the position. After a class of the jars
   * or the JDK, its nested classes that this file may import, loaded through {@code loader} (the compile's, or null
   * for none): the public ones anywhere, and in a file of the class's package also the package-private and protected
   * ones, as {@code groovyc} accepts those imports. A class that is not public, of the project
   * ({@link Symbol#packageOnly}) or of the jars and the JDK ({@code publicClasses}), only in a file of its package,
   * {@code filePackage} (null for the default package).
   */
  CompletionList names(SourceLookup lookup, ClassLoader loader, PublicClasses publicClasses, String filePackage, int line, int column) {
    String parent = qualifier();
    String part = last();
    String prefix = parent.isEmpty() ? "" : parent + ".";
    Range replace = new Range(line, start, line, column);
    Set<String> packages = new TreeSet<>();
    List<Completion> classes = new ArrayList<>();
    Set<String> seen = new LinkedHashSet<>();
    for (Symbol type : lookup.types()) {
      // the binary name tells where the package ends: p.Outer$In is the class Outer.In of p
      int dot = type.binaryName.lastIndexOf('.');
      if (dot < 0) {
        continue; // the default package cannot be imported from
      }
      String typePackage = type.binaryName.substring(0, dot);
      if (type.packageOnly && !typePackage.equals(filePackage)) {
        continue;
      }
      String simpleName = type.name.substring(type.name.lastIndexOf('.') + 1);
      if (typePackage.length() > prefix.length() && typePackage.startsWith(prefix)) {
        int end = typePackage.indexOf('.', prefix.length());
        packages.add(end < 0 ? typePackage : typePackage.substring(0, end));
      }
      // the project's classes also anywhere below the name, or by simple name: import Gad → other.Gadget
      if ((type.name.startsWith(name) || simpleName.startsWith(name)) && seen.add(type.name)) {
        classes.add(new Completion(type.name, kind(type.kind), null, simpleName.startsWith(part) ? simpleName : null, replace, List.of(), -1));
      }
    }
    packages.addAll(lookup.classpathPackages(parent));
    if (!parent.isEmpty()) {
      List<String> listed = lookup.classpathClasses(parent);
      for (String className : parent.equals(filePackage) ? listed : publicClasses.of(parent, listed)) {
        if (className.startsWith(prefix + part) && seen.add(className)) {
          classes.add(new Completion(className, Completion.Kind.CLASS, null, className.substring(prefix.length()), replace, List.of(), -1));
        }
      }
      for (Class<?> nested : nestedClasses(lookup, loader, filePackage, parent)) {
        String className = prefix + nested.getSimpleName();
        if (className.startsWith(prefix + part) && seen.add(className)) {
          classes.add(new Completion(className, nested.isInterface() ? Completion.Kind.INTERFACE : nested.isEnum() ? Completion.Kind.ENUM : Completion.Kind.CLASS,
              null, nested.getSimpleName(), replace, List.of(), -1));
        }
      }
    }
    List<Completion> items = new ArrayList<>();
    for (String found : packages) {
      if (found.startsWith(prefix + part)) {
        items.add(new Completion(found, Completion.Kind.PACKAGE, null, null, replace, List.of(), -1));
      }
    }
    items.addAll(classes);
    return items.size() > MAX_ITEMS ? new CompletionList(items.subList(0, MAX_ITEMS), true) : new CompletionList(items, false);
  }

  /**
   * The nested classes of a class of the jars or the JDK that this file may import
   * ({@code java.util.Map.Entry} of {@code java.util.Map}): the public ones of a public top-level class, or of a public
   * nested class at any depth ({@code java.lang.ProcessBuilder.Redirect.Type}), as Java code anywhere may name them;
   * in a file of the class's package ({@code filePackage}), also the package-private and protected ones, and those of a
   * top-level class that is not public, as {@code groovyc} accepts the import. Private nested classes are left out: only
   * code inside their top-level class reaches them. None when the name is no such class.
   */
  private static List<Class<?>> nestedClasses(SourceLookup lookup, ClassLoader loader, String filePackage, String className) {
    List<Class<?>> nested = new ArrayList<>();
    String binary = loader == null ? null : binaryName(lookup, className);
    if (binary == null) {
      return nested;
    }
    try {
      Class<?> outer = Class.forName(binary, false, loader);
      boolean samePackage = outer.getPackageName().equals(filePackage);
      for (Class<?> enclosing = outer; enclosing != null; enclosing = enclosing.getDeclaringClass()) {
        // a public class anywhere; in its own package a non-public top-level, or a non-private nested one
        boolean importable = Modifier.isPublic(enclosing.getModifiers())
            || samePackage && (enclosing.getDeclaringClass() == null || !Modifier.isPrivate(enclosing.getModifiers()));
        if (!importable) {
          return nested;
        }
      }
      for (Class<?> declared : outer.getDeclaredClasses()) {
        if (declared.isSynthetic()) {
          continue;
        }
        int modifiers = declared.getModifiers();
        if (Modifier.isPublic(modifiers) || samePackage && !Modifier.isPrivate(modifiers)) {
          nested.add(declared);
        }
      }
    } catch (ClassNotFoundException | LinkageError | SecurityException e) {
      // not on the compile's class path after all, or it does not link: nothing to offer
    }
    return nested;
  }

  /**
   * The binary name of a class of the jars or the JDK, by its qualified name: the longest start of the name that is a
   * top-level class of the class path, then the nested classes' names after a {@code $}
   * ({@code java.lang.ProcessBuilder$Redirect}). Null when no start of it is such a class.
   */
  private static String binaryName(SourceLookup lookup, String className) {
    for (int end = className.length(); end > 0; end = className.lastIndexOf('.', end - 1)) {
      String topLevel = className.substring(0, end);
      int dot = topLevel.lastIndexOf('.');
      if (dot > 0 && lookup.classpathClasses(topLevel.substring(0, dot)).contains(topLevel)) {
        return topLevel + className.substring(end).replace('.', '$');
      }
    }
    return null;
  }

  /** The class of a static import of the compile named {@code className}, as resolved; null when it imports none. */
  static ClassNode staticallyImported(CompilationUnit unit, String className) {
    for (ModuleNode module : unit.getAST().getModules()) {
      List<ImportNode> imports = new ArrayList<>(module.getStaticImports().values());
      imports.addAll(module.getStaticStarImports().values());
      for (ImportNode imported : imports) {
        if (imported.getType() != null && imported.getType().getName().equals(className)) {
          return imported.getType();
        }
      }
    }
    return null;
  }

  /** The package a file's text declares; null for the default package. */
  static String packageOf(String text) {
    Matcher matcher = PACKAGE.matcher(text);
    return matcher.find() ? matcher.group(1) : null;
  }

  /** The package of a document of a compile, as {@link ClassNode#getPackageName()} gives a class's: null for the default package. */
  static String packageOf(CompilationUnit unit, URI document) {
    for (ModuleNode module : unit.getAST().getModules()) {
      if (module.getContext() != null && document.equals(module.getContext().getSource().getURI())) {
        String name = module.getPackageName();
        return name == null || name.isEmpty() ? null : name.endsWith(".") ? name.substring(0, name.length() - 1) : name;
      }
    }
    return null;
  }

  private static Completion.Kind kind(Symbol.Kind kind) {
    return kind == Symbol.Kind.INTERFACE ? Completion.Kind.INTERFACE : kind == Symbol.Kind.ENUM ? Completion.Kind.ENUM : Completion.Kind.CLASS;
  }
}
