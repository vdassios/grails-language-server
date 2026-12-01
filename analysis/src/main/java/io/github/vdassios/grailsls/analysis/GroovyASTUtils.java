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

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.codehaus.groovy.ast.ASTNode;
import org.codehaus.groovy.ast.AnnotatedNode;
import org.codehaus.groovy.ast.AnnotationNode;
import org.codehaus.groovy.ast.ClassNode;
import org.codehaus.groovy.ast.ConstructorNode;
import org.codehaus.groovy.ast.FieldNode;
import org.codehaus.groovy.ast.GenericsType;
import org.codehaus.groovy.ast.ImportNode;
import org.codehaus.groovy.ast.MethodNode;
import org.codehaus.groovy.ast.Parameter;
import org.codehaus.groovy.ast.PropertyNode;
import org.codehaus.groovy.ast.Variable;
import org.codehaus.groovy.ast.ClassHelper;
import org.codehaus.groovy.ast.expr.AttributeExpression;
import org.codehaus.groovy.ast.expr.BinaryExpression;
import org.codehaus.groovy.ast.expr.ClassExpression;
import org.codehaus.groovy.ast.expr.ConstantExpression;
import org.codehaus.groovy.ast.expr.ClosureExpression;
import org.codehaus.groovy.ast.expr.ConstructorCallExpression;
import org.codehaus.groovy.ast.expr.DeclarationExpression;
import org.codehaus.groovy.ast.expr.Expression;
import org.codehaus.groovy.ast.expr.ListExpression;
import org.codehaus.groovy.ast.expr.MethodCall;
import org.codehaus.groovy.ast.expr.MapExpression;
import org.codehaus.groovy.ast.expr.MethodCallExpression;
import org.codehaus.groovy.ast.expr.PostfixExpression;
import org.codehaus.groovy.ast.expr.PrefixExpression;
import org.codehaus.groovy.ast.expr.PropertyExpression;
import org.codehaus.groovy.ast.expr.SpreadExpression;
import org.codehaus.groovy.ast.expr.SpreadMapExpression;
import org.codehaus.groovy.ast.expr.StaticMethodCallExpression;
import org.codehaus.groovy.ast.expr.TupleExpression;
import org.codehaus.groovy.ast.expr.VariableExpression;
import org.codehaus.groovy.ast.stmt.ExpressionStatement;
import org.codehaus.groovy.runtime.MetaClassHelper;
import org.codehaus.groovy.syntax.Types;
import org.codehaus.groovy.transform.sc.StaticCompilationVisitor;
import org.codehaus.groovy.transform.stc.ExtensionMethodNode;
import org.codehaus.groovy.transform.stc.StaticTypeCheckingSupport;
import org.codehaus.groovy.transform.stc.StaticTypeCheckingVisitor;
import org.codehaus.groovy.transform.stc.StaticTypesMarker;
import groovy.lang.GroovySystem;
import groovyjarjarasm.asm.Opcodes;

public class GroovyASTUtils {
    /**
     * Node metadata of a dynamically typed variable: the expression whose type it takes (a GSP page variable, the value
     * of its {@code g:set}).
     */
    public static final String VALUE_OF = "grailsls.valueOf";
    /** Node metadata of a dynamically typed variable: the expression whose elements it takes (a {@code g:each} variable). */
    public static final String ELEMENT_OF = "grailsls.elementOf";
    /** Variables whose {@link #VALUE_OF} or {@link #ELEMENT_OF} is being typed: {@code value="${x.next}"} names its own variable. */
    private static final ThreadLocal<Set<ASTNode>> TYPING = ThreadLocal.withInitial(HashSet::new);

    /**
     * Reads members of a class node, or {@code none}. A class from a jar or class directory loads its members on first
     * use, and Groovy throws when the type of one of them is missing from the classpath (e.g. stale build output).
     */
    public static <T> T members(Supplier<T> read, T none) {
        try {
            return read.get();
        } catch (LinkageError e) {
            return none;
        }
    }

    /**
     * The call whose argument list a node is, or null. For the call a node is an argument of, pass the node's parent:
     * {@code callWithArguments(ast.getParent(argument), ast)}.
     */
    public static MethodCall callWithArguments(ASTNode arguments, ASTNodeVisitor astVisitor) {
        ASTNode call = arguments instanceof TupleExpression ? astVisitor.getParent(arguments) : null;
        return call instanceof MethodCall && ((MethodCall) call).getArguments() == arguments ? (MethodCall) call : null;
    }

    /** The top-level class a class is nested in, or the class itself; null for null. */
    public static ClassNode topLevel(ClassNode type) {
        while (type != null && type.getOuterClass() != null) {
            type = type.getOuterClass();
        }
        return type;
    }

    /**
     * Whether only files of a class's own package may import it, as {@code javac} allows it: it, or a class that encloses
     * it, is not public. A parse leaves a {@code @PackageScope} class public, as the transform has not run yet: its
     * annotation tells ({@code @PackageScope(FIELDS)} leaves the class public).
     */
    public static boolean packageOnly(ClassNode type) {
        for (ClassNode enclosing = type; enclosing != null; enclosing = enclosing.getOuterClass()) {
            if ((enclosing.getModifiers() & Opcodes.ACC_PUBLIC) == 0 || packageScoped(enclosing)) {
                return true;
            }
        }
        return false;
    }

    private static boolean packageScoped(ClassNode type) {
        for (AnnotationNode annotation : type.getAnnotations()) {
            String name = annotation.getClassNode().getName();
            if (name.equals("PackageScope") || name.equals("groovy.transform.PackageScope")) {
                Expression value = annotation.getMember("value");
                return value == null || value.getText().contains("CLASS");
            }
        }
        return false;
    }

    public static ASTNode getEnclosingNodeOfType(ASTNode offsetNode, Class<? extends ASTNode> nodeType,
            ASTNodeVisitor astVisitor) {
        ASTNode current = offsetNode;
        while (current != null) {
            if (nodeType.isInstance(current)) {
                return current;
            }
            current = astVisitor.getParent(current);
        }
        return null;
    }

    /**
     * The class whose constructor a constructor call reaches: the one {@code new} names, the enclosing class's superclass
     * for {@code super(...)}, and the enclosing class for {@code this(...)}. Groovy gives those two a placeholder type,
     * which stands for {@code Object}; the static type checker reads them the same way.
     */
    public static ClassNode constructedType(ConstructorCallExpression call, ASTNodeVisitor astVisitor) {
        ClassNode enclosing = call.isSpecialCall() ? (ClassNode) getEnclosingNodeOfType(call, ClassNode.class, astVisitor) : null;
        if (enclosing == null) {
            return call.getType();
        }
        return call.isSuperCall() ? enclosing.getSuperClass() : enclosing;
    }

    public static ASTNode getDefinition(ASTNode node, boolean strict, ASTNodeVisitor astVisitor) {
        if (node == null) {
            return null;
        }
        ASTNode parentNode = astVisitor.getParent(node);
        if (node instanceof ExpressionStatement) {
            ExpressionStatement statement = (ExpressionStatement) node;
            node = statement.getExpression();
        }
        if (node instanceof ClassNode) {
            return tryToResolveOriginalClassNode((ClassNode) node, strict, astVisitor);
        } else if (node instanceof ConstructorCallExpression) {
            ConstructorCallExpression callExpression = (ConstructorCallExpression) node;
            MethodNode constructor = GroovyASTUtils.getMethodFromCallExpression(callExpression, astVisitor);
            // a class file's constructor has no position either: its source, when on disk, is found by ClassFileSource
            if (constructor != null && (constructor.getLineNumber() != -1 || constructor.getDeclaringClass().redirect().getModule() == null)) {
                return constructor;
            }
            // a default or generated constructor of the compile's sources has no source: the class instead
            return tryToResolveOriginalClassNode(constructedType(callExpression, astVisitor), strict, astVisitor);
        } else if (node instanceof DeclarationExpression) {
            DeclarationExpression declExpression = (DeclarationExpression) node;
            if (!declExpression.isMultipleAssignmentDeclaration()) {
                ClassNode originType = declExpression.getVariableExpression().getOriginType();
                return tryToResolveOriginalClassNode(originType, strict, astVisitor);
            }
        } else if (node instanceof ClassExpression) {
            ClassExpression classExpression = (ClassExpression) node;
            return tryToResolveOriginalClassNode(classExpression.getType(), strict, astVisitor);
        } else if (node instanceof ImportNode) {
            ImportNode importNode = (ImportNode) node;
            return tryToResolveOriginalClassNode(importNode.getType(), strict, astVisitor);
        } else if (node instanceof MethodNode) {
            return node;
        } else if (node instanceof StaticMethodCallExpression) {
            // a call without a receiver to a static method of the class, in dynamic code: it has no node for its name
            return GroovyASTUtils.getMethodFromCallExpression((StaticMethodCallExpression) node, astVisitor);
        } else if (node instanceof ConstantExpression && parentNode != null) {
            if (parentNode instanceof MethodCallExpression) {
                MethodCallExpression methodCallExpression = (MethodCallExpression) parentNode;
                PropertyNode accessed = methodCallExpression.getMethod() == node ? accessedProperty(methodCallExpression) : null;
                if (accessed != null) {
                    return accessed;
                }
                return GroovyASTUtils.getMethodFromCallExpression(methodCallExpression, astVisitor);
            } else if (parentNode instanceof PropertyExpression) {
                PropertyExpression propertyExpression = (PropertyExpression) parentNode;
                ASTNode member = readMember(propertyExpression, astVisitor);
                return member instanceof MethodNode && propertyExpression.getProperty() != node ? null : member;
            }
        } else if (node instanceof VariableExpression) {
            VariableExpression variableExpression = (VariableExpression) node;
            Variable accessedVariable = variableExpression.getAccessedVariable();
            if ((accessedVariable instanceof FieldNode || accessedVariable instanceof PropertyNode)
                    && (accessedVariable.getModifiers() & Opcodes.ACC_STATIC) == 0
                    && staticScope(variableExpression, astVisitor)) {
                // an instance member named in a closure of a static method reads the Class object's getter, if any
                return classObjectGetter(variableExpression.getName(), astVisitor);
            }
            if ((accessedVariable instanceof FieldNode || accessedVariable instanceof PropertyNode)
                    && (accessedVariable.getModifiers() & Opcodes.ACC_STATIC) == 0) {
                ClassNode owner = (ClassNode) getEnclosingNodeOfType(variableExpression, ClassNode.class, astVisitor);
                if (owner != null && members(() -> isMap(owner), false)) {
                    return mapVariable(variableExpression, accessedVariable, astVisitor);
                }
            }
            PropertyNode held = accessedVariable instanceof FieldNode ? classFileProperty((FieldNode) accessedVariable) : null;
            if (held != null) {
                return held;
            }
            if (accessedVariable instanceof ASTNode) {
                return (ASTNode) accessedVariable;
            }
            return getMemberOfDynamicVariable(variableExpression, astVisitor);
        } else if (node instanceof Variable) {
            return node;
        }
        return null;
    }

    /**
     * The member a bare name of an instance field or property reaches in a Map class, or null where it reads the key,
     * as each Groovy version reads it. Directly in a method it reads the member, but a name that only a getter answers
     * binds to a property the class doesn't hold. In a closure, and for such a name, it reads as through {@code this}
     * ({@link #mapMember}): from Groovy 5 a public member wins over the key, and a public getter over a field that isn't
     * public. Groovy 2.5 to 4 read the key, but static code reads the member (in a closure on 2.5 only, and there not
     * for a public or protected field, which stays a bare name), or the getter of a field that has one. In a closure, a
     * property's name binds to its field, and static code on Groovy 3 and 4 leaves it unbound
     * ({@link #getMemberOfDynamicVariable}).
     */
    private static ASTNode mapVariable(VariableExpression variable, Variable bound, ASTNodeVisitor astVisitor) {
        ClassNode declaring = bound instanceof FieldNode ? ((FieldNode) bound).getDeclaringClass() : ((PropertyNode) bound).getDeclaringClass();
        PropertyNode property = bound instanceof FieldNode ? members(() -> declaring.getProperty(bound.getName()), null) : null;
        Variable accessed = property != null && property.getField() == bound ? property : bound;
        boolean getterOnly = accessed instanceof PropertyNode && members(() -> declaring.getProperty(accessed.getName()) != accessed, false);
        boolean closure = inClosure(variable, astVisitor);
        if (!closure && !getterOnly) {
            return (ASTNode) accessed;
        }
        MethodNode getter = members(() -> getter(declaring, MetaClassHelper.capitalize(accessed.getName()), false, astVisitor), null);
        if (GROOVY >= 5) {
            if (getterOnly) {
                return getter != null && getter.isPublic() ? (ASTNode) accessed : null;
            }
            if (isPublic((ASTNode) accessed)) {
                return (ASTNode) accessed;
            }
            return getter != null && getter.isPublic() ? getter : null;
        }
        if (!staticallyCompiled(variable, astVisitor) || closure && (GROOVY >= 3 || accessed instanceof FieldNode && !((FieldNode) accessed).isPrivate())) {
            return null;
        }
        return accessed instanceof FieldNode && getter != null ? getter : (ASTNode) accessed;
    }

    /**
     * The member a property read reaches, or null, as Groovy reads it at run time, in dynamic code and in static code
     * that keeps the read: a property (a class file's too), else a getter (one that Groovy adds too), else a field. A
     * read through {@code this} of a field its own class declares reads the field, and a Map reads a key. A spread read,
     * {@code l*.name}, reads each element's ({@link #getTypeOfReceiver}), and so does a read through a collection that
     * has no member of the name ({@link #readType}).
     */
    private static ASTNode readMember(PropertyExpression expression, ASTNodeVisitor astVisitor) {
        if (rejectedMapSpread(expression, astVisitor)) {
            return null;
        }
        ClassNode receiver = getTypeOfReceiver(expression.getObjectExpression(), expression, astVisitor);
        return memberOf(expression, readType(expression, receiver, astVisitor), astVisitor);
    }

    /**
     * The member a property read reaches on a type, by the rule of {@link #readMember}; null for a null type. On a Map,
     * the member only where it wins over the key ({@link #mapMember}).
     */
    private static ASTNode memberOf(PropertyExpression expression, ClassNode receiver, ASTNodeVisitor astVisitor) {
        boolean map = receiver != null && !(expression.getObjectExpression() instanceof ClassExpression) && members(() -> isMap(receiver), false);
        boolean closure = map && inClosure(expression, astVisitor);
        ASTNode member = typeMember(expression, receiver, !closure, astVisitor);
        return map ? mapMember(expression, member, closure, astVisitor) : member;
    }

    /**
     * The member a property read reaches on a type, as on a type that is no Map. A read through {@code this} of a field
     * its own class declares reads the field, when {@code own} holds.
     */
    private static ASTNode typeMember(PropertyExpression expression, ClassNode receiver, boolean own, ASTNodeVisitor astVisitor) {
        String name = expression.getProperty().getText();
        Expression object = expression.getObjectExpression();
        // a class name reaches the class's static members, then its Class object's getters ({@link #classObjectGetter})
        boolean className = object instanceof ClassExpression;
        PropertyNode property = receiver == null ? null : members(() -> receiver.getProperty(name), null);
        if (property != null && (!className || property.isStatic())) {
            return property;
        }
        FieldNode field = receiver == null ? null : members(() -> {
            FieldNode found = receiver.getField(name);
            return found != null && (!className || found.isStatic()) ? found : null;
        }, null);
        PropertyNode held = field == null ? null : classFileProperty(field);
        if (held != null) {
            return held;
        }
        if (own && field != null && object instanceof VariableExpression && ((VariableExpression) object).isThisExpression()
                && field.getDeclaringClass().equals(getEnclosingNodeOfType(expression, ClassNode.class, astVisitor))) {
            return field;
        }
        MethodNode getter = getter(expression, receiver, astVisitor);
        if (getter != null || field != null) {
            return getter != null ? getter : field;
        }
        if (!className || expression instanceof AttributeExpression) {
            return null;
        }
        // static code on Groovy 2.5 and 3 keeps the read and calls the type checker's target: P.metaClass, DGM's getMetaClass(Object)
        Object target = staticallyCompiled(expression, astVisitor) ? expression.getNodeMetaData(StaticTypesMarker.DIRECT_METHOD_CALL_TARGET) : null;
        return target instanceof MethodNode ? (MethodNode) target : classObjectGetter(name, astVisitor);
    }

    /**
     * The member a read on a Map reaches, or null where it reads the key, as each Groovy version reads it. {@code class}
     * and an attribute read {@code m.@name} keep the member ({@link #classGetter}). From Groovy 5, a public member wins
     * over the key, except {@code empty}, and so does a field its own class reads through {@code this} outside a
     * closure. Groovy 2.5 to 4 read the key, except through {@code this}: a static field or property of the class, and
     * outside a closure its field, property, or {@code metaClass}; static code calls the getter, but no extension getter.
     * In a closure, static code calls a property's declared getter.
     */
    private static ASTNode mapMember(PropertyExpression expression, ASTNode member, boolean closure, ASTNodeVisitor astVisitor) {
        String name = expression.getPropertyAsString();
        if (member == null || "class".equals(name)) {
            return member;
        }
        if (expression instanceof AttributeExpression) {
            return member instanceof MethodNode ? null : member;
        }
        if (closure && member instanceof PropertyNode && !((PropertyNode) member).isStatic() && staticallyCompiled(expression, astVisitor)) {
            PropertyNode property = (PropertyNode) member;
            MethodNode getter = members(() -> getter(property.getDeclaringClass(), MetaClassHelper.capitalize(name), false, astVisitor), null);
            member = getter != null ? getter : member;
        }
        Expression object = expression.getObjectExpression();
        boolean self = object instanceof VariableExpression && ((VariableExpression) object).isThisExpression();
        if (GROOVY >= 5) {
            if ("empty".equals(name)) {
                return null;
            }
            if (self && !closure && member instanceof FieldNode
                    && ((FieldNode) member).getDeclaringClass().equals(getEnclosingNodeOfType(expression, ClassNode.class, astVisitor))) {
                return member;
            }
            return isPublic(member) ? member : null;
        }
        if (!self) {
            return null;
        }
        if (member instanceof FieldNode && ((FieldNode) member).isStatic() || member instanceof PropertyNode && ((PropertyNode) member).isStatic()
                || !closure && (member instanceof FieldNode || member instanceof PropertyNode || "metaClass".equals(name))) {
            return member;
        }
        if (!staticallyCompiled(expression, astVisitor) || member instanceof ExtensionMethodNode) {
            return null;
        }
        return member;
    }

    /**
     * Whether a field, property, or method is public. A property's field counts as the property: a property of a
     * superclass is found as its field.
     */
    private static boolean isPublic(ASTNode member) {
        if (member instanceof FieldNode) {
            FieldNode field = (FieldNode) member;
            PropertyNode property = members(() -> field.getDeclaringClass().getProperty(field.getName()), null);
            return property != null && property.getField() == field ? property.isPublic() : field.isPublic();
        }
        return member instanceof PropertyNode ? ((PropertyNode) member).isPublic() : member instanceof MethodNode && ((MethodNode) member).isPublic();
    }

    /** Whether a closure lies between a node and the method, field, or class around it. */
    private static boolean inClosure(ASTNode node, ASTNodeVisitor astVisitor) {
        for (ASTNode current = astVisitor.getParent(node); current != null && !(current instanceof MethodNode || current instanceof FieldNode
                || current instanceof PropertyNode || current instanceof ClassNode); current = astVisitor.getParent(current)) {
            if (current instanceof ClosureExpression) {
                return true;
            }
        }
        return false;
    }

    /**
     * The type whose member a property read reaches: its receiver's, or each element's when the receiver is a
     * collection or an array with no member of the name, and so on through nested collections ({@link #readElement}).
     */
    private static ClassNode readType(PropertyExpression expression, ClassNode receiver, ASTNodeVisitor astVisitor) {
        ClassNode element = readElement(expression, receiver, astVisitor);
        return element != null ? readType(expression, element, astVisitor) : receiver;
    }

    /**
     * The element type whose member a property read reaches through a type, or null when the read reaches the type's
     * own member. Groovy reads {@code l.name} as {@code l*.name} when the collection or array has no member of the
     * name: at run time in dynamic code, and static code makes it a spread read through a list; so does an element that
     * is itself a collection ({@code n.name} on a list of lists). An array has its {@code length}, a Map is no
     * collection, and {@code l.@name} reads no element's field. Dynamic code throws on a write through a collection
     * ({@link #written}), and the type checker accepts a read through a list only ({@link #typeChecked}); static code
     * marks a write through a list spread, so it reaches each element's member as a spread read.
     */
    private static ClassNode readElement(PropertyExpression expression, ClassNode receiver, ASTNodeVisitor astVisitor) {
        String name = expression.getPropertyAsString();
        ClassNode collection = ClassHelper.make(java.util.Collection.class);
        if (receiver == null || expression instanceof AttributeExpression
                || (receiver.isArray() ? "length".equals(name) : !members(() -> receiver.equals(collection) || receiver.implementsInterface(collection), false))
                || memberOf(expression, receiver, astVisitor) != null || written(expression, astVisitor) && !staticallyCompiled(expression, astVisitor)
                || (!members(() -> receiver.equals(ClassHelper.LIST_TYPE) || receiver.implementsInterface(ClassHelper.LIST_TYPE), false)
                        && typeChecked(expression, astVisitor))) {
            return null;
        }
        return elementType(receiver);
    }

    /** Whether an expression is what an assignment, {@code ++}, or {@code --} writes. */
    private static boolean written(Expression expression, ASTNodeVisitor astVisitor) {
        ASTNode parent = astVisitor.getParent(expression);
        return parent instanceof BinaryExpression && ((BinaryExpression) parent).getLeftExpression() == expression
                && Types.ofType(((BinaryExpression) parent).getOperation().getType(), Types.ASSIGNMENT_OPERATOR)
                || parent instanceof PostfixExpression || parent instanceof PrefixExpression;
    }

    /**
     * Whether the static type checker checks the code around a node: the method around it (or the class, for a field's
     * initializer) is statically compiled, or the nearest {@code @TypeChecked} or {@code @CompileStatic} on it, its
     * class, or what encloses them doesn't skip it. Only static compilation leaves a mark on the node.
     */
    static boolean typeChecked(ASTNode node, ASTNodeVisitor astVisitor) {
        AnnotatedNode current = scope(node, astVisitor);
        if (current == null || StaticCompilationVisitor.isStaticallyCompiled(current)) {
            return current != null;
        }
        for (AnnotatedNode scope = (AnnotatedNode) current; scope != null; scope = scope instanceof MethodNode ? ((MethodNode) scope).getDeclaringClass()
                : ((ClassNode) scope).getEnclosingMethod() != null ? ((ClassNode) scope).getEnclosingMethod() : ((ClassNode) scope).getOuterClass()) {
            for (AnnotationNode annotation : scope.getAnnotations()) {
                String name = annotation.getClassNode().getNameWithoutPackage();
                if (name.equals("CompileDynamic")) {
                    return false;
                }
                if (GroovyAnalyzer.CHECKED.contains(name)) {
                    Expression value = annotation.getMember("value");
                    return value == null || !value.getText().endsWith("SKIP");
                }
            }
        }
        return false;
    }

    /** Whether the code around a node is statically compiled: the method around it, or the class for a field's initializer. */
    static boolean staticallyCompiled(ASTNode node, ASTNodeVisitor astVisitor) {
        AnnotatedNode scope = scope(node, astVisitor);
        return scope != null && StaticCompilationVisitor.isStaticallyCompiled(scope);
    }

    /** The method around a node, or the class for a field's initializer; null outside both. */
    private static AnnotatedNode scope(ASTNode node, ASTNodeVisitor astVisitor) {
        ASTNode current = node;
        while (current != null && !(current instanceof MethodNode || current instanceof ClassNode)) {
            current = astVisitor.getParent(current);
        }
        return (AnnotatedNode) current;
    }

    /**
     * The getter a property read calls on its receiver's type, or null: {@code getName} or {@code isName}, a static one
     * through a class name, else one that Groovy adds ({@link #groovyGetter}). On a Map, {@link #mapMember} decides.
     */
    private static MethodNode getter(PropertyExpression expression, ClassNode receiver, ASTNodeVisitor astVisitor) {
        String name = expression.getPropertyAsString();
        if (name == null || name.isEmpty()) {
            return null;
        }
        if ("class".equals(name)) {
            return classGetter(expression, astVisitor);
        }
        if (receiver == null) {
            return null;
        }
        boolean statics = expression.getObjectExpression() instanceof ClassExpression;
        // getPlain for plain, getURL for URL, getaBC for aBC
        return getter(receiver, MetaClassHelper.capitalize(name), statics, astVisitor);
    }

    /** A type's getter by a capitalized name, a static one for a class name, else one that Groovy adds ({@link #groovyGetter}). */
    private static MethodNode getter(ClassNode type, String capitalized, boolean statics, ASTNodeVisitor astVisitor) {
        MethodNode own = members(() -> {
            for (String prefix : List.of("get", "is")) {
                MethodNode getter = type.getGetterMethod(prefix + capitalized);
                if (getter != null && (getter.isStatic() || !statics)) {
                    return getter;
                }
            }
            return null;
        }, null);
        return own != null ? own : groovyGetter(type, capitalized, statics, astVisitor);
    }

    /**
     * The getter that a read through a class name reaches on the {@code Class} object when the class has no static
     * member of the name: {@code Class}'s own, {@code P.name} ({@code getName()}), else its extension getter,
     * {@code P.metaClass} ({@code getMetaClass(Class)}). The class's instance members don't count: {@code Thread.name}
     * is {@code Class.getName()} too.
     */
    private static MethodNode classObjectGetter(String name, ASTNodeVisitor astVisitor) {
        return getter(ClassHelper.CLASS_Type, MetaClassHelper.capitalize(name), false, astVisitor);
    }

    /**
     * The getter Groovy adds to a type, or null: a Groovy class's {@code getMetaClass()} (Groovy adds
     * {@code GroovyObject} only when it generates the class), else an extension getter with no parameters, as the
     * metaclass and the type checker find it: {@code getIndices(Collection)} for {@code l.indices}, or {@code isName}
     * with a {@code boolean} return. The static ones for a class name.
     */
    private static MethodNode groovyGetter(ClassNode receiver, String capitalized, boolean statics, ASTNodeVisitor astVisitor) {
        MethodNode generated = statics ? null : members(() -> receiver.redirect().isPrimaryClassNode() && !receiver.isInterface()
                ? ClassHelper.GROOVY_OBJECT_TYPE.getGetterMethod("get" + capitalized) : null, null);
        if (generated != null) {
            return generated;
        }
        for (String prefix : List.of("get", "is")) {
            for (MethodNode extension : extensionMethods(receiver, prefix + capitalized, statics, Collections.emptyList(), astVisitor)) {
                if (extension.getParameters().length == 0 && ("get".equals(prefix) || ClassHelper.boolean_TYPE.equals(extension.getReturnType()))) {
                    return extension;
                }
            }
        }
        return null;
    }

    private static boolean isMap(ClassNode type) {
        return type.equals(ClassHelper.MAP_TYPE) || type.implementsInterface(ClassHelper.MAP_TYPE);
    }

    /**
     * The method {@code x.class} calls, or null. Groovy reads it as {@code x.getClass()}, on a primitive too, except on
     * a Map, where it reads the key {@code class}. Static code names the method it calls: Groovy 2.5 and 3 keep the
     * property read (on 2.5, a Map's too), and from Groovy 4 a call replaces it.
     */
    private static MethodNode classGetter(PropertyExpression expression, ASTNodeVisitor astVisitor) {
        if (!"class".equals(expression.getPropertyAsString())) {
            return null;
        }
        // the type checker marks a target on Groovy 2.5 in @TypeChecked code too, where a Map still reads the key
        Object target = staticallyCompiled(expression, astVisitor) ? expression.getNodeMetaData(StaticTypesMarker.DIRECT_METHOD_CALL_TARGET) : null;
        if (target instanceof MethodNode) {
            return (MethodNode) target;
        }
        ClassNode receiver = getTypeOfReceiver(expression.getObjectExpression(), expression, astVisitor);
        if (receiver != null && isMap(receiver)) {
            return null;
        }
        return ClassHelper.OBJECT_TYPE.getMethod("getClass", Parameter.EMPTY_ARRAY);
    }

    /**
     * The property that a call stands for, or null. From Groovy 4, static compilation makes a read of a property through
     * a class or another object, {@code A.COUNT}, a call to its getter, {@code A.getCOUNT()}, and a write a call to its
     * setter. A class compiled from source has neither accessor yet, so the type checker makes one: synthetic, with no
     * code, and not in its class. A getter the class declares is in its class, and stays that getter. A class file's
     * accessor is in its class too: the one Groovy generated for a property ({@link #classFileProperty}) stands for it
     * when the call's name spans the property's name, as a read or a write does, and not the accessor's.
     */
    private static PropertyNode accessedProperty(MethodCallExpression call) {
        Object target = call.getNodeMetaData(StaticTypesMarker.DIRECT_METHOD_CALL_TARGET);
        MethodNode accessor = target instanceof MethodNode ? (MethodNode) target : call.getMethodTarget();
        ClassNode declaring = accessor == null ? null : accessor.getDeclaringClass();
        if (declaring == null) {
            return null;
        }
        String name = accessor.getName();
        int prefix = name.startsWith("is") ? 2 : name.startsWith("get") || name.startsWith("set") ? 3 : -1;
        if (prefix < 0 || name.length() == prefix) {
            return null;
        }
        // getCOUNT for COUNT, getPlain for plain
        String capitalized = name.substring(prefix);
        String lowered = Character.toLowerCase(capitalized.charAt(0)) + capitalized.substring(1);
        if (accessor.isSynthetic() && accessor.getCode() == null
                && !members(() -> declaring.getDeclaredMethods(accessor.getName()).contains(accessor), true)) {
            PropertyNode property = declaring.getProperty(capitalized);
            return property != null ? property : declaring.getProperty(lowered);
        }
        // the property's name is shorter than the accessor's, by its get, is, or set (Groovy 2.5 ends a name one
        // column late)
        Expression written = call.getMethod();
        if (written.getLineNumber() != written.getLastLineNumber()
                || written.getLastColumnNumber() - written.getColumnNumber() >= name.length() || !generated(accessor)) {
            return null;
        }
        for (String field : List.of(capitalized, lowered)) {
            FieldNode held = members(() -> declaring.getDeclaredField(field), null);
            PropertyNode property = held == null ? null : classFileProperty(held);
            if (property != null) {
                return property;
            }
        }
        return null;
    }

    /**
     * The accessor Groovy generates for a property of a class compiled from source, called by name, or null:
     * {@code getPlain} for {@code plain}, also {@code isFlag} for a {@code boolean flag}, and {@code setPlain} unless the
     * property is final. Groovy adds it to the class only when it generates the class's code, which the compile never
     * reaches. So this makes it as the type checker does for static code: with the generated empty code, no position,
     * and not in its class.
     */
    private static MethodNode generatedAccessor(ClassNode type, String name) {
        PropertyNode property = accessorProperty(type, name);
        if (property == null) {
            return null;
        }
        int modifiers = Opcodes.ACC_PUBLIC | property.getModifiers() & Opcodes.ACC_STATIC;
        // Groovy names a setter's parameter value
        MethodNode accessor = name.equals("set" + MetaClassHelper.capitalize(property.getName()))
                ? new MethodNode(name, modifiers, ClassHelper.VOID_TYPE, new Parameter[] { new Parameter(property.getOriginType(), "value") },
                        ClassNode.EMPTY_ARRAY, StaticTypeCheckingVisitor.GENERATED_EMPTY_STATEMENT)
                : new MethodNode(name, modifiers, property.getOriginType(), Parameter.EMPTY_ARRAY, ClassNode.EMPTY_ARRAY,
                        StaticTypeCheckingVisitor.GENERATED_EMPTY_STATEMENT);
        accessor.setDeclaringClass(property.getDeclaringClass());
        return accessor;
    }

    /**
     * The property of a class or its superclasses that Groovy generates an accessor of this name for, or null:
     * {@code get} and the property's name capitalized as {@link MetaClassHelper#capitalize} does, also {@code is} for a
     * {@code boolean}, and {@code set} for a property that isn't final.
     */
    private static PropertyNode accessorProperty(ClassNode type, String name) {
        return members(() -> {
            for (ClassNode current = type; current != null; current = current.getSuperClass()) {
                for (PropertyNode property : current.getProperties()) {
                    String capitalized = MetaClassHelper.capitalize(property.getName());
                    if (name.equals("get" + capitalized) || name.equals("is" + capitalized) && ClassHelper.boolean_TYPE.equals(property.getType())
                            || name.equals("set" + capitalized) && !java.lang.reflect.Modifier.isFinal(property.getModifiers())) {
                        return property;
                    }
                }
            }
            return null;
        }, null);
    }

    /**
     * The property whose generated accessor a node is, or null: the accessor the type checker makes for a call by name
     * in static code, or {@link #generatedAccessor}'s in dynamic code. It has the generated empty code and no position,
     * and its class declares no method of its name. A call that leaves out a default argument has a method of its name
     * there ({@link #madeFrom}).
     */
    static PropertyNode generatedAccessorProperty(ASTNode node) {
        if (!(node instanceof MethodNode)) {
            return null;
        }
        MethodNode accessor = (MethodNode) node;
        ClassNode declaring = accessor.getDeclaringClass();
        if (declaring == null || accessor.getCode() != StaticTypeCheckingVisitor.GENERATED_EMPTY_STATEMENT || accessor.getLineNumber() != -1
                || !members(() -> declaring.getDeclaredMethods(accessor.getName()).isEmpty(), false)) {
            return null;
        }
        return accessorProperty(declaring, accessor.getName());
    }

    /**
     * The Groovy property a field of a class file holds, or null. A class file keeps no property: Groovy compiles one to
     * a private field and its accessors, and marks the accessors it generates {@code @Generated}. So a private field is
     * a property when its class has such an accessor for it. A property whose getter the class declares, and that has no
     * setter, can't be told from a field with a getter: it stays a field.
     */
    static PropertyNode classFileProperty(FieldNode field) {
        ClassNode declaring = field.getDeclaringClass();
        String name = field.getName();
        if (declaring == null || declaring.redirect().getModule() != null || !field.isPrivate() || field.isSynthetic() || name.isEmpty()) {
            return null;
        }
        // getCOUNT for COUNT, getPlain for plain; Groovy leaves a name such as pNAME as it is: getpNAME
        Set<String> suffixes = new HashSet<>(List.of(name, Character.toUpperCase(name.charAt(0)) + name.substring(1)));
        boolean held = members(() -> {
            for (MethodNode method : declaring.getMethods()) {
                String accessor = method.getName();
                int prefix = accessor.startsWith("is") ? 2 : accessor.startsWith("get") || accessor.startsWith("set") ? 3 : -1;
                if (prefix > 0 && suffixes.contains(accessor.substring(prefix)) && method.isStatic() == field.isStatic() && generated(method)) {
                    return true;
                }
            }
            return false;
        }, false);
        if (!held) {
            return null;
        }
        PropertyNode property = new PropertyNode(field, Opcodes.ACC_PUBLIC | field.getModifiers() & (Opcodes.ACC_STATIC | Opcodes.ACC_FINAL), null, null);
        // as ClassNode.addProperty does: definition finds the property's source through its class
        property.setDeclaringClass(declaring);
        return property;
    }

    /**
     * The property an accessor's name gives, with its {@code get}, {@code is}, or {@code set} cut off, as Groovy names
     * it by the JavaBeans rule: {@code Plain} is {@code plain}, and a name whose first two letters are capitals stays as
     * it is ({@code URL}, {@code VARCHAR_SIZE}).
     */
    static String propertyName(String capitalized) {
        return MetaClassHelper.convertPropertyName(capitalized);
    }

    /** Whether Groovy generated a method of a class file: it marks it {@code @groovy.transform.Generated}. */
    static boolean generated(MethodNode method) {
        return members(() -> {
            for (AnnotationNode annotation : method.getAnnotations()) {
                if (annotation.getClassNode().getName().equals("groovy.transform.Generated")) {
                    return true;
                }
            }
            return false;
        }, false);
    }

    /**
     * A name the scope visitor left unbound (a DynamicVariable): a member of the enclosing class added after it ran, by
     * a transformation (Grails's {@code log}) or a trait ({@code params}, {@code out}): a field or property of that
     * name, else its getter, else one that Groovy adds ({@link #groovyGetter}): {@code metaClass}, {@code properties}.
     * In a static scope ({@link #staticScope}), the class's static ones, else its {@code Class} object's getter.
     * Null when the class has none.
     */
    private static ASTNode getMemberOfDynamicVariable(VariableExpression variable, ASTNodeVisitor astVisitor) {
        String name = variable.getName();
        ClassNode owner = (ClassNode) getEnclosingNodeOfType(variable, ClassNode.class, astVisitor);
        if (owner == null || name.isEmpty() || variable.isThisExpression() || variable.isSuperExpression()) {
            return null;
        }
        boolean statics = staticScope(variable, astVisitor);
        return members(() -> {
            PropertyNode property = owner.getProperty(name);
            if (property != null && (!statics || property.isStatic())) {
                return property.isStatic() || !isMap(owner) ? property : mapVariable(variable, property, astVisitor);
            }
            FieldNode field = owner.getField(name);
            if (field != null && (!statics || field.isStatic())) {
                return field.isStatic() || !isMap(owner) ? field : mapVariable(variable, field, astVisitor);
            }
            MethodNode getter = getter(owner, MetaClassHelper.capitalize(name), statics, astVisitor);
            if (getter != null && !statics && isMap(owner) && mapKey(name, getter, variable, astVisitor)) {
                return null;
            }
            return getter != null || !statics ? getter : classObjectGetter(name, astVisitor);
        }, null);
    }

    /**
     * Whether a bare name in a Map class reads the key in place of the getter it names: from Groovy 5, for a getter
     * that isn't public, and for {@code class} and {@code empty}; on Groovy 2.5 to 4, except for {@code metaClass} and in
     * static code (on 3 and 4 not in a closure).
     */
    private static boolean mapKey(String name, MethodNode getter, VariableExpression variable, ASTNodeVisitor astVisitor) {
        if (GROOVY >= 5) {
            return !getter.isPublic() || "class".equals(name) || "empty".equals(name);
        }
        return !"metaClass".equals(name) && (!staticallyCompiled(variable, astVisitor) || GROOVY >= 3 && inClosure(variable, astVisitor));
    }

    /**
     * Whether a node is in a static method or a static field's initializer: a bare name there that is no variable, in a
     * closure, reads the class's static member, else a getter of its {@code Class} object ({@link #classObjectGetter}).
     */
    private static boolean staticScope(ASTNode node, ASTNodeVisitor astVisitor) {
        for (ASTNode current = node; current != null && !(current instanceof ClassNode); current = astVisitor.getParent(current)) {
            if (current instanceof MethodNode || current instanceof FieldNode || current instanceof PropertyNode) {
                return current instanceof MethodNode ? ((MethodNode) current).isStatic()
                        : current instanceof FieldNode ? ((FieldNode) current).isStatic() : ((PropertyNode) current).isStatic();
            }
        }
        return false;
    }

    private static ClassNode tryToResolveOriginalClassNode(ClassNode node, boolean strict, ASTNodeVisitor ast) {
        for (ClassNode originalNode : ast.getClassNodes()) {
            if (originalNode.equals(node)) {
                return originalNode;
            }
        }
        if (strict) {
            return null;
        }
        return node;
    }

    public static ClassNode getTypeOfReceiver(Expression receiver, ASTNode expression, ASTNodeVisitor astVisitor) {
        if (receiver instanceof VariableExpression && ((VariableExpression) receiver).isThisExpression()) {
            ClassNode enclosingClass = (ClassNode) getEnclosingNodeOfType(expression, ClassNode.class, astVisitor);
            if (enclosingClass != null) {
                return enclosingClass;
            }
        }
        // a class name, Book.: the class itself; the static type checker infers Class<Book> for it
        if (receiver instanceof ClassExpression) {
            return receiver.getType();
        }
        // a primitive, x in int x; x.intValue(), has the methods of its boxed type, as Groovy calls them; void has none
        ClassNode type = getTypeOfNode(receiver, astVisitor);
        // a spread read or call, l*.name: each element's, of a list or an array (unknown for a list with no type argument), or each entry's of a Map
        if (type != null && spreads(receiver, expression)) {
            type = elementType(type);
        }
        return type != null && ClassHelper.isPrimitiveType(type) && !ClassHelper.VOID_TYPE.equals(type) ? ClassHelper.getWrapper(type) : type;
    }

    /** The major version of the Groovy that compiles the code. */
    private static final int GROOVY = Integer.parseInt(GroovySystem.getVersion().split("\\.")[0]);

    /**
     * Whether the type checker rejects a spread read or call over a Map ({@code m*.name}, through its entries, see
     * {@link #elementType}) in code it checks ({@link #typeChecked}). It accepts a read of {@code key} or {@code value}.
     * Groovy 2.5 also accepts any read the Map answers, and Groovy 5 and later an extension getter such as
     * {@code metaClass}, but not {@code class}; a call only from Groovy 5. Completion still offers the entry's members.
     */
    private static boolean rejectedMapSpread(ASTNode access, ASTNodeVisitor astVisitor) {
        Expression receiver = access instanceof PropertyExpression ? ((PropertyExpression) access).getObjectExpression()
                : access instanceof MethodCallExpression ? ((MethodCallExpression) access).getObjectExpression() : null;
        if (receiver == null || !spreads(receiver, access)) {
            return false;
        }
        String name = access instanceof PropertyExpression ? ((PropertyExpression) access).getPropertyAsString() : null;
        boolean rejected = name == null ? GROOVY < 5
                : GROOVY >= 3 && !"key".equals(name) && !"value".equals(name) && (GROOVY < 5 || "class".equals(name));
        ClassNode type = rejected ? getTypeOfNode(receiver, astVisitor) : null;
        return type != null && members(() -> isMap(type), false) && typeChecked(access, astVisitor);
    }

    /**
     * Whether an access is a spread read or call on a receiver, {@code receiver*.name}: Groovy reads or calls it on each
     * element, and makes a list of the results.
     */
    static boolean spreads(Expression receiver, ASTNode access) {
        return access instanceof PropertyExpression ? ((PropertyExpression) access).isSpreadSafe() && ((PropertyExpression) access).getObjectExpression() == receiver
                : access instanceof MethodCallExpression && ((MethodCallExpression) access).isSpreadSafe() && ((MethodCallExpression) access).getObjectExpression() == receiver;
    }

    /** The type of a spread read or call ({@link #spreads}) whose elements each give a type: a list of it. */
    private static ClassNode listOf(ClassNode type) {
        ClassNode list = ClassHelper.LIST_TYPE.getPlainNodeReference();
        list.setGenericsTypes(new GenericsType[] { new GenericsType(ClassHelper.getWrapper(type)) });
        return list;
    }

    public static ClassNode getTypeOfNode(ASTNode node, ASTNodeVisitor astVisitor) {
        // statically compiled code: the type the static type checker inferred
        Object inferred = node.getNodeMetaData(StaticTypesMarker.INFERRED_TYPE);
        if (inferred instanceof ClassNode) {
            return (ClassNode) inferred;
        }
        if (node instanceof BinaryExpression) {
            BinaryExpression binaryExpr = (BinaryExpression) node;
            Expression leftExpr = binaryExpr.getLeftExpression();
            if (binaryExpr.getOperation().getText().equals("[") && leftExpr.getType().isArray()) {
                return leftExpr.getType().getComponentType();
            }
        } else if (node instanceof ClassExpression) {
            ClassExpression expression = (ClassExpression) node;
            // This means it's an expression like this: SomeClass.someProp
            return expression.getType();
        } else if (node instanceof ConstructorCallExpression) {
            ConstructorCallExpression expression = (ConstructorCallExpression) node;
            return expression.getType();
        } else if (node instanceof MethodCallExpression || node instanceof StaticMethodCallExpression) {
            MethodNode methodNode = GroovyASTUtils.getMethodFromCallExpression((MethodCall) node, astVisitor);
            ClassNode type = methodNode != null ? methodNode.getReturnType() : ((Expression) node).getType();
            return node instanceof MethodCallExpression && ((MethodCallExpression) node).isSpreadSafe() ? listOf(type) : type;
        } else if (node instanceof PropertyExpression) {
            PropertyExpression expression = (PropertyExpression) node;
            ClassNode receiver = getTypeOfReceiver(expression.getObjectExpression(), expression, astVisitor);
            // a spread read, l*.name, or a read of each element's, l.name: a list, and a list of lists through nested ones
            int lists = expression.isSpreadSafe() ? 1 : 0;
            ClassNode read = receiver;
            for (ClassNode element = readElement(expression, read, astVisitor); element != null; element = readElement(expression, read, astVisitor)) {
                read = element;
                lists++;
            }
            ASTNode member = memberOf(expression, read, astVisitor);
            ClassNode type = member instanceof MethodNode ? ((MethodNode) member).getReturnType()
                    : member != null ? getTypeOfNode(member, astVisitor) : expression.getType();
            for (int i = 0; i < lists && type != null; i++) {
                type = listOf(type);
            }
            return type;
        } else if (node instanceof Variable) {
            Variable var = (Variable) node;
            if (var.getName().equals("this")) {
                ClassNode enclosingClass = (ClassNode) getEnclosingNodeOfType(node, ClassNode.class, astVisitor);
                if (enclosingClass != null) {
                    return enclosingClass;
                }
            } else if (var.isDynamicTyped()) {
                // it in a GSP g:each without var: linked itself (PageVariables)
                ClassNode own = linkedType(node, astVisitor);
                if (own != null) {
                    return own;
                }
                ASTNode defNode = GroovyASTUtils.getDefinition(node, false, astVisitor);
                // def fooService in an artefact: the service Grails injects by name
                ClassNode injected = Injections.typeOf(defNode);
                if (injected != null) {
                    return injected;
                }
                ClassNode linked = linkedType(defNode, astVisitor);
                if (linked != null) {
                    return linked;
                }
                // a member added by a transformation: its getter, or a field or property with a declared type
                if (defNode instanceof MethodNode) {
                    return ((MethodNode) defNode).getReturnType();
                }
                if ((defNode instanceof FieldNode || defNode instanceof PropertyNode) && !((Variable) defNode).isDynamicTyped()) {
                    return ((Variable) defNode).getOriginType();
                }
                if (defNode instanceof Variable) {
                    Variable defVar = (Variable) defNode;
                    if (defVar.hasInitialExpression()) {
                        return getTypeOfNode(defVar.getInitialExpression(), astVisitor);
                    } else {
                        ASTNode declNode = astVisitor.getParent(defNode);
                        if (declNode instanceof DeclarationExpression) {
                            DeclarationExpression decl = (DeclarationExpression) declNode;
                            return getTypeOfNode(decl.getRightExpression(), astVisitor);
                        }
                    }
                }
            }
            if (var.getOriginType() != null) {
                return var.getOriginType();
            }
        }
        if (node instanceof Expression) {
            Expression expression = (Expression) node;
            return expression.getType();
        }
        return null;
    }

    /** The type a variable takes from its {@link #VALUE_OF} or {@link #ELEMENT_OF} expression; null without one. */
    private static ClassNode linkedType(ASTNode variable, ASTNodeVisitor astVisitor) {
        Object value = variable == null ? null : variable.getNodeMetaData(VALUE_OF);
        Object items = variable == null ? null : variable.getNodeMetaData(ELEMENT_OF);
        if (!(value instanceof Expression || items instanceof Expression) || !TYPING.get().add(variable)) {
            return null;
        }
        try {
            if (value instanceof Expression) {
                return getTypeOfNode((Expression) value, astVisitor);
            }
            ClassNode collection = getTypeOfNode((Expression) items, astVisitor);
            return collection == null ? null : elementType(collection);
        } finally {
            TYPING.get().remove(variable);
        }
    }

    /**
     * The element type of an array or of an {@code Iterable} with its type argument, null when unknown; a Map's is its
     * {@code Map.Entry}, which a spread or a loop goes through: with the Map's type arguments, raw without them.
     */
    static ClassNode elementType(ClassNode collection) {
        if (collection.isArray()) {
            return collection.getComponentType();
        }
        if (members(() -> isMap(collection), false)) {
            ClassNode entry = ClassHelper.make(Map.Entry.class).getPlainNodeReference();
            GenericsType[] generics = collection.getGenericsTypes();
            if (generics != null && generics.length == 2 && Arrays.stream(generics).noneMatch(generic -> generic.isPlaceholder() || generic.isWildcard())) {
                entry.setGenericsTypes(new GenericsType[] { new GenericsType(generics[0].getType()), new GenericsType(generics[1].getType()) });
            }
            return entry;
        }
        GenericsType[] generics = collection.getGenericsTypes();
        if (generics == null || generics.length != 1 || generics[0].isPlaceholder() || generics[0].isWildcard()) {
            return null;
        }
        return members(() -> collection.implementsInterface(ClassHelper.make(Iterable.class)) || collection.equals(ClassHelper.make(Iterable.class)), false) ? generics[0].getType() : null;
    }

    public static List<MethodNode> getMethodOverloadsFromCallExpression(MethodCall node, ASTNodeVisitor astVisitor) {
        if (node instanceof MethodCallExpression) {
            MethodCallExpression methodCallExpr = (MethodCallExpression) node;
            if (rejectedMapSpread(methodCallExpr, astVisitor)) {
                return Collections.emptyList();
            }
            ClassNode leftType = getTypeOfReceiver(methodCallExpr.getObjectExpression(), methodCallExpr, astVisitor);
            String name = methodCallExpr.getMethod().getText();
            // so does a call without a receiver in a closure of a static method, whose this is the Class object
            boolean className = methodCallExpr.getObjectExpression() instanceof ClassExpression
                    || methodCallExpr.isImplicitThis() && staticScope(methodCallExpr, astVisitor);
            // a class name reaches only the class's static methods, Thread.start() not start(), in static and dynamic code
            List<MethodNode> methods = leftType == null ? Collections.emptyList()
                    : withoutOverridden(members(() -> leftType.getMethods(name), Collections.<MethodNode>emptyList()).stream()
                            .filter(method -> !className || method.isStatic()).collect(Collectors.toList()));
            MethodNode accessor = methods.isEmpty() && leftType != null ? generatedAccessor(leftType, name) : null;
            if (accessor != null && (!className || accessor.isStatic())) {
                methods = Collections.singletonList(accessor);
            }
            // Groovy's extension methods: after the type's own, and after the delegates' for a call without a receiver
            List<MethodNode> extensions = leftType == null ? Collections.emptyList() : extensionMethods(leftType, name, className, methods, astVisitor);
            if (leftType != null && className) {
                // and the methods of its Class, with their extension methods: Thread.getSimpleName(), Thread.inspect()
                List<MethodNode> reached = new ArrayList<>(methods);
                reached.addAll(extensions);
                List<MethodNode> ofClass = members(() -> ClassHelper.CLASS_Type.getMethods(name), Collections.<MethodNode>emptyList()).stream()
                        .filter(method -> !method.isStatic() && reached.stream().noneMatch(other -> sameParameters(other, method))).collect(Collectors.toList());
                reached.addAll(withoutOverridden(ofClass));
                reached.addAll(extensionMethods(ClassHelper.CLASS_Type, name, false, reached, astVisitor));
                extensions = reached.subList(methods.size(), reached.size());
            }
            if (!methods.isEmpty()) {
                if (extensions.isEmpty()) {
                    return methods;
                }
                List<MethodNode> all = new ArrayList<>(methods);
                all.addAll(extensions);
                return all;
            }
            // a GORM dynamic finder: no class declares it
            Gorm.Finder finder = Gorm.finder(methodCallExpr, astVisitor);
            if (finder != null) {
                return Collections.singletonList(finder.method());
            }
            // a call without a receiver in a closure goes to the closure's delegate: Book.withCriteria { eq(...) }
            if (methodCallExpr.isImplicitThis()) {
                for (ClassNode delegate : delegates(methodCallExpr, astVisitor)) {
                    List<MethodNode> delegated = members(() -> delegate.getMethods(name), Collections.emptyList());
                    if (!delegated.isEmpty()) {
                        return delegated;
                    }
                }
            }
            return extensions;
        } else if (node instanceof StaticMethodCallExpression) {
            StaticMethodCallExpression call = (StaticMethodCallExpression) node;
            return members(() -> call.getOwnerType().getMethods(call.getMethod()).stream().filter(MethodNode::isStatic)
                    .collect(Collectors.toList()), Collections.emptyList());
        } else if (node instanceof ConstructorCallExpression) {
            ClassNode constructorType = constructedType((ConstructorCallExpression) node, astVisitor);
            if (constructorType != null) {
                return members(() -> constructorType.getDeclaredConstructors().stream().map(constructor -> (MethodNode) constructor)
                        .collect(Collectors.toList()), Collections.emptyList());
            }
        }
        return Collections.emptyList();
    }

    /**
     * Groovy's extension methods by a name that a receiver of a type has, as the static type checker finds them: those of
     * {@code DefaultGroovyMethods} and of the extension modules on the compile's class path, each without its first
     * parameter, which is the receiver. The static ones for a class name, the others for an instance. Of those with the
     * same parameters, only the one for the nearest type, and none that one of the type's own methods has.
     */
    private static List<MethodNode> extensionMethods(ClassNode type, String name, boolean statics, List<MethodNode> own, ASTNodeVisitor astVisitor) {
        ClassLoader loader = astVisitor.getClassLoader();
        if (loader == null) {
            return Collections.emptyList();
        }
        List<MethodNode> found = new ArrayList<>();
        for (MethodNode method : members(() -> Extensions.find(loader, type, name), Collections.<MethodNode>emptySet())) {
            if (!(method instanceof ExtensionMethodNode) || ((ExtensionMethodNode) method).isStaticExtension() != statics
                    || own.stream().anyMatch(other -> sameParameters(other, method))) {
                continue;
            }
            MethodNode same = found.stream().filter(other -> sameParameters(other, method)).findFirst().orElse(null);
            if (same == null) {
                found.add(method);
            } else if (nearer((ExtensionMethodNode) method, (ExtensionMethodNode) same)) {
                found.set(found.indexOf(same), method);
            }
        }
        return found;
    }

    /**
     * Methods without those a subclass overrides: {@link ClassNode#getMethods(String)} gives a class's own, then each
     * superclass's, so of those with the same parameters the first is the one a call reaches.
     */
    private static List<MethodNode> withoutOverridden(List<MethodNode> methods) {
        List<MethodNode> kept = new ArrayList<>();
        for (MethodNode method : methods) {
            if (kept.stream().noneMatch(other -> sameParameters(other, method))) {
                kept.add(method);
            }
        }
        return kept;
    }

    private static boolean sameParameters(MethodNode one, MethodNode other) {
        Parameter[] ones = one.getParameters();
        Parameter[] others = other.getParameters();
        if (ones.length != others.length) {
            return false;
        }
        for (int i = 0; i < ones.length; i++) {
            if (!ones[i].getType().equals(others[i].getType())) {
                return false;
            }
        }
        return true;
    }

    /** Whether an extension method is for a nearer type than another: {@code take(List, int)} than {@code take(Iterable, int)}. */
    private static boolean nearer(ExtensionMethodNode method, ExtensionMethodNode other) {
        ClassNode self = method.getExtensionMethodNode().getParameters()[0].getType();
        ClassNode otherSelf = other.getExtensionMethodNode().getParameters()[0].getType();
        return !self.equals(otherSelf) && StaticTypeCheckingSupport.implementsInterfaceOrIsSubclassOf(self, otherSelf);
    }

    /**
     * Every Groovy extension method that a receiver of a type has, by any name, as the static type checker finds them by
     * one ({@link #extensionMethods(ClassNode, String, boolean, List, ASTNodeVisitor)}): the static ones for a class name,
     * the others for an instance, each without its first parameter. In the type checker's order: those of the type, of its
     * interfaces, of a super type of an array, of its superclass, and of {@code Object} last. Overloads, and those for a
     * nearer type, are all kept, as are those one of the type's own methods has.
     */
    public static List<MethodNode> extensionMethods(ClassNode type, boolean statics, ASTNodeVisitor astVisitor) {
        ClassLoader loader = astVisitor.getClassLoader();
        if (loader == null) {
            return Collections.emptyList();
        }
        // the extension modules come from the class path, so the project's loader, which outlives the compile's own,
        // finds the same ones, and the type checker's cache builds their map once
        Map<String, List<MethodNode>> all = Extensions.all(loader.getParent() == null ? loader : loader.getParent());
        List<MethodNode> found = new ArrayList<>();
        if (!all.isEmpty()) {
            extensionMethods(type, statics, all, new HashSet<>(), found);
        }
        return found;
    }

    /** The walk of Groovy's {@code findDGMMethodsForClassNode}, for every name. */
    private static void extensionMethods(ClassNode type, boolean statics, Map<String, List<MethodNode>> all, Set<String> seen, List<MethodNode> found) {
        if (type == null || !seen.add(type.getName())) {
            return;
        }
        for (MethodNode method : all.getOrDefault(type.getName(), Collections.emptyList())) {
            if (method instanceof ExtensionMethodNode && ((ExtensionMethodNode) method).isStaticExtension() == statics) {
                found.add(method);
            }
        }
        for (ClassNode face : members(type::getInterfaces, new ClassNode[0])) {
            extensionMethods(face, statics, all, seen, found);
        }
        if (type.isArray()) {
            ClassNode component = type.getComponentType();
            if (!component.equals(ClassHelper.OBJECT_TYPE) && !ClassHelper.isPrimitiveType(component)) {
                ClassNode superClass = component.isInterface() ? ClassHelper.OBJECT_TYPE : members(component::getSuperClass, null);
                extensionMethods(superClass == null ? null : superClass.makeArray(), statics, all, seen, found);
            }
        }
        ClassNode superClass = members(type::getSuperClass, null);
        extensionMethods(superClass != null || type.equals(ClassHelper.OBJECT_TYPE) ? superClass : ClassHelper.OBJECT_TYPE, statics, all, seen, found);
    }

    /** Reaches {@code findDGMMethodsForClassNode}, which is protected on Groovy 2.5 and public later, and its cache. */
    private abstract static class Extensions extends StaticTypeCheckingSupport {
        /** The type checker's cache of extension methods by class loader, and its lookup; null when not found. */
        private static final Object CACHE;
        private static final Method READ;

        static {
            Object cache = null;
            Method read = null;
            try {
                Field field = StaticTypeCheckingSupport.class.getDeclaredField("EXTENSION_METHOD_CACHE");
                field.setAccessible(true);
                cache = field.get(null);
                // Groovy 4 and later declare get in a superclass
                for (Class<?> type = cache.getClass(); type != null && read == null; type = type.getSuperclass()) {
                    for (Method method : type.getDeclaredMethods()) {
                        if ((method.getName().equals("get") || method.getName().equals("getExtensionMethods"))
                                && Arrays.equals(method.getParameterTypes(), new Class<?>[] { ClassLoader.class })) {
                            method.setAccessible(true);
                            read = method;
                        }
                    }
                }
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                read = null;
            }
            CACHE = cache;
            READ = read;
        }

        static Set<MethodNode> find(ClassLoader loader, ClassNode type, String name) {
            return findDGMMethodsForClassNode(loader, type, name);
        }

        /**
         * The extension methods of a class loader's class path, by the name of the type each is for, from the type checker's
         * cache, which builds it once per loader; empty when it can't be read. Groovy has no public way to list them, so
         * it's read by reflection: the field is a private class's with {@code getExtensionMethods} on Groovy 2.5, and an
         * {@code ExtensionMethodCache} with {@code get}, its own or inherited, later.
         */
        @SuppressWarnings("unchecked")
        static Map<String, List<MethodNode>> all(ClassLoader loader) {
            if (READ == null) {
                return Collections.emptyMap();
            }
            try {
                Object all = READ.invoke(CACHE, loader);
                return all instanceof Map ? (Map<String, List<MethodNode>>) all : Collections.emptyMap();
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                return Collections.emptyMap();
            }
        }
    }

    /** The {@code @DelegatesTo} types of the closures around a node, innermost first. */
    public static List<ClassNode> delegates(ASTNode node, ASTNodeVisitor astVisitor) {
        List<ClassNode> delegates = new ArrayList<>();
        for (ASTNode current = astVisitor.getParent(node); current != null; current = astVisitor.getParent(current)) {
            if (current instanceof ClosureExpression) {
                ClassNode delegate = Gorm.delegateOf((ClosureExpression) current, astVisitor);
                if (delegate != null) {
                    delegates.add(delegate);
                }
            }
        }
        return delegates;
    }

    public static MethodNode getMethodFromCallExpression(MethodCall node, ASTNodeVisitor astVisitor) {
        // statically compiled code: the method the static type checker chose (a Groovy extension method shows as
        // static on Groovy 2.5)
        Object target = ((ASTNode) node).getNodeMetaData(StaticTypesMarker.DIRECT_METHOD_CALL_TARGET);
        if (target instanceof MethodNode) {
            return madeFrom((MethodNode) target);
        }
        return getMethodFromCallExpression(node, getMethodOverloadsFromCallExpression(node, astVisitor), astVisitor, -1);
    }

    /**
     * The method the type checker made a call's target from, or the target itself. For a call that leaves out a default
     * argument, the type checker makes an overload without those parameters: it has the generated empty code, no
     * position, and is not in its class, but it holds the method's own parameters. The method is the one in its class
     * that holds them all, in order, and has a default value for each other parameter.
     */
    private static MethodNode madeFrom(MethodNode target) {
        ClassNode declaring = target.getDeclaringClass();
        if (target.getCode() != StaticTypeCheckingVisitor.GENERATED_EMPTY_STATEMENT || declaring == null) {
            return target;
        }
        List<? extends MethodNode> methods = members(() -> target instanceof ConstructorNode ? declaring.getDeclaredConstructors()
                : declaring.getDeclaredMethods(target.getName()), Collections.emptyList());
        Parameter[] kept = target.getParameters();
        for (MethodNode method : methods) {
            int found = 0;
            for (Parameter parameter : method.getParameters()) {
                if (found < kept.length && parameter == kept[found]) {
                    found++;
                } else if (!parameter.hasInitialExpression()) {
                    found = -1;
                    break;
                }
            }
            if (method != target && found == kept.length) {
                return method;
            }
        }
        return target;
    }

    /**
     * The overload of a list of a call's overloads that it reaches. In statically compiled code, the one the type checker
     * chose, unless the argument being written is past those it saw. Otherwise (dynamic code, and an argument not written
     * yet) the one Groovy's runtime calls when the types of all the arguments are known ({@link #runtimeChoice}), or else
     * the best match by the arguments' declared types. A bridge method ({@link #isBridge}) is never picked.
     * {@code argIndex} is the argument being written, for signature help, or -1.
     */
    public static MethodNode getMethodFromCallExpression(MethodCall node, List<MethodNode> overloads, ASTNodeVisitor astVisitor, int argIndex) {
        // statically compiled code, at an argument already written: the type checker's choice, i(int) for i(3)
        Object target = ((ASTNode) node).getNodeMetaData(StaticTypesMarker.DIRECT_METHOD_CALL_TARGET);
        if (target instanceof MethodNode && node.getArguments() instanceof TupleExpression
                && argIndex < ((TupleExpression) node.getArguments()).getExpressions().size()) {
            MethodNode made = madeFrom((MethodNode) target);
            if (overloads.contains(made)) {
                return made;
            }
            // the same method found through another type: ArrayList's remove(int) for a List's
            MethodNode same = overloads.stream().filter(overload -> overload.getName().equals(made.getName()) && sameParameters(overload, made)).findFirst().orElse(null);
            if (same != null) {
                return same;
            }
        }
        List<MethodNode> possibleMethods = overloads.stream().filter(method -> !isBridge(method)).collect(Collectors.toList());
        if (possibleMethods.isEmpty()) {
            possibleMethods = overloads;
        }
        // named arguments, foo(a: 1), are a TupleExpression holding one map; an ArgumentListExpression is a tuple too
        if (!possibleMethods.isEmpty() && node.getArguments() instanceof TupleExpression) {
            TupleExpression actualArguments = (TupleExpression) node.getArguments();
            // an argument still being written past the last one: its type isn't known
            MethodNode chosen = argIndex < actualArguments.getExpressions().size() ? runtimeChoice(node, possibleMethods, astVisitor) : null;
            if (chosen != null) {
                return chosen;
            }
            MethodNode foundMethod = possibleMethods.stream().max(new Comparator<MethodNode>() {
                public int compare(MethodNode m1, MethodNode m2) {
                    Parameter[] p1 = m1.getParameters();
                    Parameter[] p2 = m2.getParameters();
                    int m1Value = calculateArgumentsScore(p1, actualArguments, argIndex);
                    int m2Value = calculateArgumentsScore(p2, actualArguments, argIndex);
                    if (m1Value > m2Value) {
                        return 1;
                    } else if (m1Value < m2Value) {
                        return -1;
                    }
                    return 0;
                }
            }).orElse(null);
            return foundMethod;
        }
        return null;
    }

    /**
     * Whether a method is a bridge that {@code javac} made in a class file, such as {@code Integer}'s
     * {@code compareTo(Object)} for {@code compareTo(Integer)}. A call never reaches one in place of the method it stands
     * for: Groovy's runtime leaves bridges out of a class's methods from Groovy 3, and the type checker out of its choice.
     */
    public static boolean isBridge(MethodNode method) {
        return (method.getModifiers() & Opcodes.ACC_BRIDGE) != 0;
    }

    /**
     * The overload Groovy's runtime calls with the call's arguments, by the type checker's own choice
     * ({@code StaticTypeCheckingSupport.chooseBestMethod}) for the arguments' types as the runtime sees them: an argument of
     * a primitive type is boxed, as Groovy passes it, and {@code null} is an {@code Object}, because the runtime gives it
     * the overload with the most general parameter. A method with default arguments also stands for each overload Groovy
     * makes from it, as the type checker's {@code findMethodsWithGenerated} does. Null when an argument's type isn't
     * known (dynamically typed: the type of its value decides at run time), or when no single overload is best.
     */
    private static MethodNode runtimeChoice(MethodCall call, List<MethodNode> methods, ASTNodeVisitor astVisitor) {
        // a call's argument can be typed by the call itself: def x = f(x)
        if (!TYPING.get().add((ASTNode) call)) {
            return null;
        }
        try {
            ClassNode[] types = runtimeArgumentTypes((TupleExpression) call.getArguments(), astVisitor);
            if (types == null) {
                return null;
            }
            Map<MethodNode, MethodNode> origin = new java.util.IdentityHashMap<>();
            List<MethodNode> candidates = new ArrayList<>();
            for (MethodNode method : methods) {
                candidates.add(method);
                origin.put(method, method);
                for (MethodNode generated : withoutDefaults(method)) {
                    candidates.add(generated);
                    origin.put(generated, method);
                }
            }
            ClassNode receiver = call instanceof MethodCallExpression
                    ? getTypeOfReceiver(((MethodCallExpression) call).getObjectExpression(), (ASTNode) call, astVisitor)
                    : call instanceof StaticMethodCallExpression ? ((StaticMethodCallExpression) call).getOwnerType()
                    : call instanceof ConstructorCallExpression ? constructedType((ConstructorCallExpression) call, astVisitor) : null;
            List<MethodNode> best;
            try {
                best = members(() -> StaticTypeCheckingSupport.chooseBestMethod(receiver, candidates, types), Collections.emptyList());
            } catch (RuntimeException e) {
                // the type checker's choice expects a resolved compile: in dynamic code a type can be missing
                return null;
            }
            Set<MethodNode> chosen = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            for (MethodNode method : best) {
                chosen.add(origin.get(method));
            }
            return chosen.size() == 1 ? chosen.iterator().next() : null;
        } finally {
            TYPING.get().remove((ASTNode) call);
        }
    }

    /** The types of a call's arguments as Groovy's runtime sees them ({@link #runtimeChoice}), or null when one isn't known. */
    private static ClassNode[] runtimeArgumentTypes(TupleExpression arguments, ASTNodeVisitor astVisitor) {
        List<Expression> expressions = arguments.getExpressions();
        ClassNode[] types = new ClassNode[expressions.size()];
        for (int i = 0; i < types.length; i++) {
            Expression argument = expressions.get(i);
            ClassNode type;
            if (argument instanceof ConstantExpression && ((ConstantExpression) argument).isNullExpression()) {
                type = ClassHelper.OBJECT_TYPE;
            } else if (argument instanceof MapExpression) {
                // a map literal, named arguments included, and a list literal: what Groovy makes of them
                type = ClassHelper.make(java.util.LinkedHashMap.class);
            } else if (argument instanceof ListExpression) {
                type = ClassHelper.make(ArrayList.class);
            } else if (argument instanceof ClassExpression) {
                // a class name passes the class
                type = ClassHelper.CLASS_Type;
            } else if (argument instanceof SpreadExpression || argument instanceof SpreadMapExpression) {
                return null;
            } else {
                type = getTypeOfNode(argument, astVisitor);
                if (type == null || ClassHelper.OBJECT_TYPE.equals(type) || ClassHelper.VOID_TYPE.equals(type)) {
                    return null;
                }
                if (ClassHelper.isPrimitiveType(type)) {
                    type = ClassHelper.getWrapper(type);
                }
            }
            types[i] = type;
        }
        return types;
    }

    /**
     * The overloads Groovy makes from a method with default arguments, as the type checker's
     * {@code addGeneratedMethods} makes them: the last default argument left out, then the last two, and so on. Each holds
     * the method's own parameters. Empty for a method without default arguments.
     */
    private static List<MethodNode> withoutDefaults(MethodNode method) {
        Parameter[] parameters = method.getParameters();
        int defaults = (int) Arrays.stream(parameters).filter(Parameter::hasInitialExpression).count();
        List<MethodNode> generated = new ArrayList<>();
        for (int left = 1; left <= defaults; left++) {
            List<Parameter> kept = new ArrayList<>();
            int seen = 0;
            for (Parameter parameter : parameters) {
                if (parameter.hasInitialExpression() && ++seen > defaults - left) {
                    continue;
                }
                kept.add(parameter);
            }
            Parameter[] keptParameters = kept.toArray(new Parameter[0]);
            MethodNode overload = method instanceof ConstructorNode
                    ? new ConstructorNode(method.getModifiers(), keptParameters, method.getExceptions(), StaticTypeCheckingVisitor.GENERATED_EMPTY_STATEMENT)
                    : new MethodNode(method.getName(), method.getModifiers(), method.getReturnType(), keptParameters, method.getExceptions(),
                            StaticTypeCheckingVisitor.GENERATED_EMPTY_STATEMENT);
            overload.setDeclaringClass(method.getDeclaringClass());
            generated.add(overload);
        }
        return generated;
    }

    /** A map literal, named arguments included, is typed Object in the AST: count it as a Map. */
    private static ClassNode argumentType(Expression argument) {
        return argument instanceof MapExpression ? ClassHelper.MAP_TYPE : argument.getType();
    }

    private static int calculateArgumentsScore(Parameter[] parameters, TupleExpression arguments, int argIndex) {
        int score = 0;
        int paramCount = parameters.length;
        int expressionsCount = arguments.getExpressions().size();
        int argsCount = expressionsCount;
        if (argIndex >= argsCount) {
            argsCount = argIndex + 1;
        }
        int minCount = Math.min(paramCount, argsCount);
        if (paramCount == argsCount) {
            // among overloads that match as well, the one with as many parameters as there are arguments
            score++;
        }
        for (int i = 0; i < minCount; i++) {
            ClassNode argType = (i < expressionsCount) ? argumentType(arguments.getExpression(i)) : null;
            ClassNode paramType = (i < paramCount) ? parameters[i].getType() : null;
            if (argType != null && paramType != null) {
                if (argType.equals(paramType)) {
                    // equal types are preferred
                    score += 1000;
                } else if (argType.isDerivedFrom(paramType)) {
                    // subtypes are nice, but less important
                    score += 100;
                } else {
                    // if a type doesn't match at all, it's not worth much
                    score++;
                }
            } else if (paramType != null) {
                // extra parameters are like a type not matching
                score++;
            }
        }
        return score;
    }
}
