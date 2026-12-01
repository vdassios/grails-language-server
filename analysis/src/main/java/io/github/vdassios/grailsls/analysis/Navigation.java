////////////////////////////////////////////////////////////////////////////////
// Copyright 2022 Prominic.NET, Inc.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License
//
// Author: Prominic.NET, Inc.
// No warranty of merchantability or fitness of any kind.
// Use this software at your own risk.
////////////////////////////////////////////////////////////////////////////////
package io.github.vdassios.grailsls.analysis;

import java.io.File;
import java.lang.reflect.Modifier;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.codehaus.groovy.ast.ASTNode;
import org.codehaus.groovy.ast.AnnotatedNode;
import org.codehaus.groovy.ast.ClassNode;
import org.codehaus.groovy.ast.FieldNode;
import org.codehaus.groovy.ast.MethodNode;
import org.codehaus.groovy.ast.Parameter;
import org.codehaus.groovy.ast.PropertyNode;
import org.codehaus.groovy.ast.Variable;

import io.github.vdassios.grailsls.api.Location;
import io.github.vdassios.grailsls.api.Range;
import io.github.vdassios.grailsls.api.SourceLookup;
import io.github.vdassios.grailsls.api.Symbol;

/**
 * Definition, hover and document symbols over a visited compile. Ported from groovy-language-server's
 * {@code DefinitionProvider}, {@code HoverProvider} and {@code DocumentSymbolProvider}, returning {@code api} types.
 */
public final class Navigation {
  /** A binary name with an anonymous class in it: {@code Outer$1}. */
  private static final Pattern ANONYMOUS = Pattern.compile("\\$\\d");

  private Navigation() {}

  public static Location definition(ASTNodeVisitor ast, URI document, SourceLookup lookup, Conventions conventions, String text, int line, int column) {
    ASTNode offsetNode = ast.getNodeAtLineAndColumn(document, line, column);
    if (offsetNode == null) {
      return null;
    }
    Conventions.Reference reference = conventions == null ? null : conventions.reference(offsetNode, ast);
    if (reference != null) {
      return conventions.definition(reference, ast);
    }
    Gorm.Target gorm = Gorm.target(offsetNode, ast, text, line, column);
    ASTNode definition = gorm != null ? gorm.node : GroovyASTUtils.getDefinition(offsetNode, true, ast);
    // an accessor that Groovy generates for a property, called by name, a.getPlain(): the property's declaration
    PropertyNode property = GroovyASTUtils.generatedAccessorProperty(definition);
    if (property != null) {
      definition = property;
    }
    if (definition == null || definition.getLineNumber() == -1 || definition.getColumnNumber() == -1) {
      // not declared in the compile's sources: a class file's source, when one is on disk
      ClassFileSource source = ClassFileSource.of(definition != null ? definition : GroovyASTUtils.getDefinition(offsetNode, false, ast), lookup);
      ClassNode owner = definition instanceof AnnotatedNode ? ((AnnotatedNode) definition).getDeclaringClass() : null;
      if (source != null || owner == null || owner.getLineNumber() == -1 || !Gorm.isDomain(owner)) {
        return source == null ? null : new Location(source.path, source.range);
      }
      // a member GORM adds with no position (id, version): the domain class's declaration
      definition = owner;
    }
    URI uri = ast.getURI(definition);
    if (uri == null && gorm != null) {
      // a key of hasMany: in the source of its class
      uri = ast.getURI(gorm.owner);
    }
    String path = path(uri == null ? document : uri);
    Range range = NodeRanges.of(definition);
    return path == null || range == null ? null : new Location(path, range);
  }

  public static String hover(ASTNodeVisitor ast, URI document, SourceLookup lookup, String text, int line, int column) {
    ASTNode offsetNode = ast.getNodeAtLineAndColumn(document, line, column);
    if (offsetNode == null) {
      return null;
    }
    ASTNode definition = GroovyASTUtils.getDefinition(offsetNode, false, ast);
    if (definition == null) {
      definition = Gorm.described(offsetNode, ast, text, line, column);
    }
    if (!(definition instanceof ClassNode || definition instanceof MethodNode || definition instanceof Variable)) {
      return null;
    }
    Described described = describe(definition, ast, lookup);
    StringBuilder markdown = new StringBuilder("```groovy\n").append(described.signature).append("\n```");
    if (described.documentation != null) {
      markdown.append("\n\n---\n\n").append(described.documentation);
    }
    return markdown.toString();
  }

  /** What hover, signature help and completion show of a declaration. */
  static final class Described {
    /** As source writes it, or null when it is no class, method or variable. */
    final String signature;
    /** A method's parameters as signature help labels them; empty for anything else. */
    final List<String> parameters;
    /** Markdown, or null. */
    final String documentation;

    private Described(String signature, List<String> parameters, String documentation) {
      this.signature = signature;
      this.parameters = parameters;
      this.documentation = documentation;
    }
  }

  /**
   * A declaration's signature, parameters and documentation. The documentation is the Groovydoc on its node (Groovy 3
   * and later, the compile's sources), what GORM documents, else the comment before it in its source text (class files
   * with a source on disk, and the compile's sources on Groovy 2.5). An accessor that Groovy generates for a property of
   * the compile's sources has the property's documentation. A method read from a class file, which names its
   * parameters {@code argN} or {@code paramN}, gets their names from that same source text.
   */
  static Described describe(ASTNode declaration, ASTNodeVisitor ast, SourceLookup lookup) {
    return describe(declaration, ast, lookup, new HashMap<>());
  }

  /** The same, with the source files read so far ({@link ClassFileSource#of(ASTNode, SourceLookup, Map)}). */
  static Described describe(ASTNode declaration, ASTNodeVisitor ast, SourceLookup lookup, Map<String, ClassFileSource.Source> sources) {
    // an accessor that Groovy generates for a property, called by name, a.getPlain(): the property's documentation
    PropertyNode property = GroovyASTUtils.generatedAccessorProperty(declaration);
    ASTNode documented = property != null ? property : declaration;
    String documentation = documented instanceof AnnotatedNode ? GroovydocUtils.markdown((AnnotatedNode) documented) : null;
    if (documentation == null) {
      documentation = Gorm.documentation(declaration);
    }
    ClassFileSource source = documentation == null ? ClassFileSource.of(documented, lookup, sources) : null;
    if (source != null) {
      documentation = source.documentation;
    }
    if (!(declaration instanceof MethodNode)) {
      return new Described(signature(declaration, ast), List.of(), documentation);
    }
    MethodNode method = (MethodNode) declaration;
    Parameter[] parameters = method.getParameters();
    List<String> names = source == null || source.parameters == null || source.parameters.size() != parameters.length ? null : source.parameters;
    List<String> labels = new ArrayList<>();
    for (int i = 0; i < parameters.length; i++) {
      labels.add(GroovyNodeToStringUtils.parameterToString(parameters, i, ast, names));
    }
    return new Described(GroovyNodeToStringUtils.methodToString(method, ast, names), labels, documentation);
  }

  public static List<Symbol> symbols(ASTNodeVisitor ast, URI document) {
    List<Symbol> symbols = new ArrayList<>();
    Set<ClassNode> declared = Collections.newSetFromMap(new IdentityHashMap<>());
    declared.addAll(ast.getClassNodes(document));
    for (ASTNode node : ast.getNodes(document)) {
      if (!(node instanceof ClassNode || node instanceof MethodNode || node instanceof FieldNode || node instanceof PropertyNode)) {
        continue;
      }
      Range range = NodeRanges.of(node);
      if (range == null) {
        continue;
      }
      if (node instanceof ClassNode) {
        ClassNode type = (ClassNode) node;
        if (declared.contains(type)) { // not a type it extends or implements
          ClassNode outer = type.getOuterClass();
          symbols.add(new Symbol(GroovyNodeToStringUtils.sourceName(type.getName()), type.getName(), kind(node),
              outer == null ? null : GroovyNodeToStringUtils.sourceName(outer.getName()), range,
              !type.isScript() && !ANONYMOUS.matcher(type.getName()).find(), Modifier.isPrivate(type.getModifiers()), GroovyASTUtils.packageOnly(type)));
        }
        continue;
      }
      ClassNode owner = (ClassNode) GroovyASTUtils.getEnclosingNodeOfType(node, ClassNode.class, ast);
      String name = node instanceof MethodNode ? ((MethodNode) node).getName() : ((Variable) node).getName();
      symbols.add(new Symbol(name, kind(node), owner == null ? null : GroovyNodeToStringUtils.sourceName(owner.getName()), range));
    }
    return symbols;
  }

  static String signature(ASTNode node, ASTNodeVisitor ast) {
    if (node instanceof ClassNode) {
      return GroovyNodeToStringUtils.classToString((ClassNode) node, ast);
    } else if (node instanceof MethodNode) {
      return GroovyNodeToStringUtils.methodToString((MethodNode) node, ast);
    } else if (node instanceof Variable) {
      return GroovyNodeToStringUtils.variableToString((Variable) node, ast);
    }
    return null;
  }

  private static Symbol.Kind kind(ASTNode node) {
    if (node instanceof ClassNode) {
      ClassNode type = (ClassNode) node;
      return type.isInterface() ? Symbol.Kind.INTERFACE : type.isEnum() ? Symbol.Kind.ENUM : Symbol.Kind.CLASS;
    } else if (node instanceof MethodNode) {
      return Symbol.Kind.METHOD;
    } else if (node instanceof FieldNode || node instanceof PropertyNode) {
      return Symbol.Kind.FIELD;
    }
    return Symbol.Kind.VARIABLE;
  }

  /** The file path of a source's URI, or null when it is not a file. */
  static String path(URI uri) {
    return "file".equals(uri.getScheme()) ? new File(uri).getPath() : null;
  }
}
