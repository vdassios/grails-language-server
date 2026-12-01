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

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.codehaus.groovy.ast.ASTNode;
import org.codehaus.groovy.ast.ClassHelper;
import org.codehaus.groovy.ast.ClassNode;
import org.codehaus.groovy.ast.MethodNode;
import org.codehaus.groovy.ast.expr.ArgumentListExpression;
import org.codehaus.groovy.ast.expr.ClassExpression;
import org.codehaus.groovy.ast.expr.ClosureExpression;
import org.codehaus.groovy.ast.expr.ConstructorCallExpression;
import org.codehaus.groovy.ast.expr.Expression;
import org.codehaus.groovy.ast.expr.MethodCall;
import org.codehaus.groovy.ast.expr.MethodCallExpression;
import org.codehaus.groovy.ast.expr.StaticMethodCallExpression;
import org.codehaus.groovy.ast.expr.TupleExpression;

import io.github.vdassios.grailsls.api.Range;
import io.github.vdassios.grailsls.api.SignatureHelp;
import io.github.vdassios.grailsls.api.SourceLookup;

/**
 * Signature help over a visited compile. Ported from groovy-language-server's {@code SignatureHelpProvider}, returning
 * {@code api} types. Change: the call is found from any node inside its arguments, not only from the argument list, and
 * named arguments ({@code render(view: 'x')}, one map) count as the first argument.
 */
public final class Signatures {
  private Signatures() {}

  /** The overloads of the call whose arguments hold the position, or null when there is none or no node there. */
  public static SignatureHelp at(ASTNodeVisitor ast, URI document, SourceLookup lookup, int line, int column) {
    ASTNode offsetNode = ast.getNodeAtLineAndColumn(document, line, column);
    TupleExpression arguments = null;
    MethodCall call = null;
    // the innermost argument list holding the position; a closure in between starts code of its own
    for (ASTNode current = offsetNode; current != null && !(current instanceof ClosureExpression); current = ast.getParent(current)) {
      call = GroovyASTUtils.callWithArguments(current, ast);
      if (call != null) {
        arguments = (TupleExpression) current;
        break;
      }
    }
    if (call == null) {
      return null;
    }
    // the overloads the call reaches: no bridge, and none the code may not access
    ClassNode receiver = receiver(call, ast);
    List<MethodNode> methods = new ArrayList<>();
    for (MethodNode method : GroovyASTUtils.getMethodOverloadsFromCallExpression(call, ast)) {
      // a class name reaches the methods of its Class: Thread.getSimpleName()
      ClassNode through = call instanceof MethodCallExpression && ((MethodCallExpression) call).getObjectExpression() instanceof ClassExpression && !method.isStatic()
          ? ClassHelper.CLASS_Type : receiver;
      if (!GroovyASTUtils.isBridge(method) && Completions.reaches((ASTNode) call, through, method, ast)) {
        methods.add(method);
      }
    }
    if (methods.isEmpty()) {
      return null;
    }
    List<SignatureHelp.Signature> signatures = new ArrayList<>();
    // the overloads' class is read once for them all
    Map<String, ClassFileSource.Source> sources = new HashMap<>();
    for (MethodNode method : methods) {
      Navigation.Described described = Navigation.describe(method, ast, lookup, sources);
      signatures.add(new SignatureHelp.Signature(described.signature, described.parameters, described.documentation));
    }
    int activeParameter = arguments instanceof ArgumentListExpression ? activeParameter(arguments.getExpressions(), line, column) : 0;
    MethodNode best = GroovyASTUtils.getMethodFromCallExpression(call, methods, ast, activeParameter);
    return new SignatureHelp(signatures, methods.indexOf(best), activeParameter);
  }

  /**
   * The type a call's methods are reached through: its receiver's, the class a static call names, or the constructed one.
   * {@code super(...)} and {@code this(...)} reach constructors as their own class does, a protected one of the superclass
   * too.
   */
  private static ClassNode receiver(MethodCall call, ASTNodeVisitor ast) {
    if (call instanceof MethodCallExpression) {
      return GroovyASTUtils.getTypeOfReceiver(((MethodCallExpression) call).getObjectExpression(), (ASTNode) call, ast);
    }
    if (call instanceof StaticMethodCallExpression) {
      return ((StaticMethodCallExpression) call).getOwnerType();
    }
    if (call instanceof ConstructorCallExpression && ((ConstructorCallExpression) call).isSpecialCall()) {
      ASTNode enclosing = GroovyASTUtils.getEnclosingNodeOfType((ASTNode) call, ClassNode.class, ast);
      return enclosing != null ? (ClassNode) enclosing : ((ConstructorCallExpression) call).getType();
    }
    return call instanceof ConstructorCallExpression ? ((ConstructorCallExpression) call).getType() : null;
  }

  /** The argument that ends at or after the position; past the last one, the next. */
  private static int activeParameter(List<Expression> expressions, int line, int column) {
    for (int i = 0; i < expressions.size(); i++) {
      Range range = NodeRanges.of(expressions.get(i));
      if (range == null) {
        continue;
      }
      if (line < range.endLine || (line == range.endLine && column <= range.endColumn)) {
        return i;
      }
    }
    return expressions.size();
  }
}
