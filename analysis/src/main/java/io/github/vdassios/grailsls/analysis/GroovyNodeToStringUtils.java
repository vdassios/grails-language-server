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

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.codehaus.groovy.ast.ASTNode;
import org.codehaus.groovy.ast.ClassNode;
import org.codehaus.groovy.ast.ConstructorNode;
import org.codehaus.groovy.ast.FieldNode;
import org.codehaus.groovy.ast.GenericsType;
import org.codehaus.groovy.ast.MethodNode;
import org.codehaus.groovy.ast.ModuleNode;
import org.codehaus.groovy.ast.Parameter;
import org.codehaus.groovy.ast.PropertyNode;
import org.codehaus.groovy.ast.Variable;
import org.codehaus.groovy.transform.stc.ExtensionMethodNode;
import org.codehaus.groovy.transform.trait.Traits;

public class GroovyNodeToStringUtils {
	private static final String JAVA_OBJECT = "java.lang.Object";
	private static final String JAVA_RECORD = "java.lang.Record";
	private static final String GROOVY_OBJECT = "groovy.lang.GroovyObject";
	/** The node metadata key under which Groovy's parser (4 and later) keeps a record's header. */
	private static final String RECORD_HEADER = "_RECORD_HEADER";
	/** The words a method declaration can start with, before its return type. */
	private static final Set<String> MODIFIERS = Set.of("public", "protected", "private", "static", "final", "abstract",
			"synchronized", "native", "strictfp", "default", "def");

	public static String classToString(ClassNode classNode, ASTNodeVisitor ast) {
		StringBuilder builder = new StringBuilder();
		String packageName = classNode.getPackageName();
		if (packageName != null && packageName.length() > 0) {
			builder.append("package ");
			builder.append(packageName);
			builder.append("\n");
		}
		// Groovy marks a class that writes no visibility synthetic public
		int modifiers = classNode.getModifiers();
		appendVisibility(builder, modifiers, !classNode.isSyntheticPublic());
		ClassNode superClass = null;
		try {
			// unlike getSuperClass(), keeps the type arguments it is extended with
			superClass = classNode.redirect().getUnresolvedSuperClass();
		} catch (NoClassDefFoundError e) {
			// this is fine, we'll just treat it as null
		}
		String kind = kind(classNode, superClass);
		// every kind but a class implies its modifiers: an interface (a trait and an annotation type too) is abstract, an
		// enum is final when no constant has a body, a record is final, and a nested interface, enum, or record is
		// static. A class nested in an interface is static too; a class file's node doesn't know its outer class.
		boolean plain = kind.equals("class");
		ClassNode outer = classNode.getOuterClass();
		if (Modifier.isAbstract(modifiers) && plain) {
			builder.append("abstract ");
		}
		if (Modifier.isStatic(modifiers) && plain && (outer == null || !outer.isInterface())) {
			builder.append("static ");
		}
		if (Modifier.isFinal(modifiers) && plain) {
			builder.append("final ");
		}
		builder.append(kind).append(" ");
		builder.append(sourceName(classNode.getNameWithoutPackage()));
		appendGenerics(builder, classNode.redirect().getGenericsTypes(), true);

		// an enum extends Enum, and a record Record, though its declaration doesn't write it
		if (plain && superClass != null && !superClass.getName().equals(JAVA_OBJECT)) {
			builder.append(" extends ");
			builder.append(typeToString(superClass));
		}
		List<String> interfaces = interfaces(classNode, kind);
		if (!interfaces.isEmpty()) {
			// an interface extends the interfaces it names, and a trait may write extends for one super trait; the AST
			// keeps no keyword for a trait's, and implements means the same
			builder.append(kind.equals("interface") ? " extends " : " implements ");
			builder.append(String.join(", ", interfaces));
		}
		return builder.toString();
	}

	/**
	 * The interfaces a class implements, or an interface extends, as its declaration writes them. An annotation type
	 * writes none, though it extends {@code Annotation}. An interface a transform adds ({@code Comparable} for
	 * {@code @Sortable}, a delegate's for {@code @Delegate}) stays, as a class file shows it.
	 */
	private static List<String> interfaces(ClassNode classNode, String kind) {
		List<String> written = new ArrayList<>();
		if (kind.equals("@interface")) {
			return written;
		}
		ClassNode node = classNode.redirect();
		ClassNode[] interfaces = GroovyASTUtils.members(node::getUnresolvedInterfaces, new ClassNode[0]);
		for (int i = 0; i < interfaces.length; i++) {
			if (i < interfaces.length - 1 || !addedGroovyObject(node, interfaces[i])) {
				written.add(typeToString(interfaces[i]));
			}
		}
		return written;
	}

	/**
	 * Whether a class's last interface is {@code GroovyObject} that Groovy added, as it does to a class that doesn't
	 * implement it. From Groovy 4 it adds it to a class compiled from source before the server's last phase (2.5 and 3
	 * later), with no position. A Groovy class file has it too, and Groovy generated its {@code getMetaClass()}; a Java
	 * class that implements it ({@code GroovyObjectSupport}) writes that method.
	 */
	private static boolean addedGroovyObject(ClassNode node, ClassNode type) {
		if (!type.getName().equals(GROOVY_OBJECT) || node.isInterface()) {
			return false;
		}
		if (node.isPrimaryClassNode()) {
			return type.getLineNumber() < 1;
		}
		return GroovyASTUtils.members(() -> {
			MethodNode getMetaClass = node.getDeclaredMethod("getMetaClass", Parameter.EMPTY_ARRAY);
			return getMetaClass != null && GroovyASTUtils.generated(getMetaClass);
		}, false);
	}

	/**
	 * The word a class's declaration starts with: {@code @interface}, {@code trait}, {@code interface}, {@code enum},
	 * {@code record}, or {@code class}. A record extends {@code java.lang.Record}, as Groovy's {@code isRecord()} (4 and
	 * later) has it, except when Groovy emulates the record for a target before Java 16: then only the header that
	 * Groovy's parser keeps tells it from a class.
	 */
	private static String kind(ClassNode classNode, ClassNode superClass) {
		if (classNode.isAnnotationDefinition()) {
			return "@interface";
		}
		if (GroovyASTUtils.members(() -> Traits.isTrait(classNode), false)) {
			return "trait";
		}
		if (classNode.isInterface()) {
			return "interface";
		}
		if (classNode.isEnum()) {
			return "enum";
		}
		if (superClass != null && superClass.getName().equals(JAVA_RECORD)
				|| classNode.redirect().getNodeMetaData(RECORD_HEADER) != null) {
			return "record";
		}
		return "class";
	}

	public static String constructorToString(ConstructorNode constructorNode, ASTNodeVisitor ast) {
		return constructorToString(constructorNode, ast, null);
	}

	private static String constructorToString(ConstructorNode constructorNode, ASTNodeVisitor ast, List<String> names) {
		StringBuilder builder = new StringBuilder();
		appendVisibility(builder, constructorNode.getModifiers(), writesPublic(constructorNode));
		// named as a class label names its class
		builder.append(sourceName(constructorNode.getDeclaringClass().getNameWithoutPackage()));
		builder.append("(");
		builder.append(parametersToString(constructorNode.getParameters(), ast, names));
		builder.append(")");
		return builder.toString();
	}

	public static String methodToString(MethodNode methodNode, ASTNodeVisitor ast) {
		return methodToString(methodNode, ast, null);
	}

	/**
	 * A method as hover shows it, with its parameters named {@code names} (one for each, as its source names them) when
	 * not null, rather than as its node names them.
	 */
	static String methodToString(MethodNode methodNode, ASTNodeVisitor ast, List<String> names) {
		if (methodNode instanceof ConstructorNode) {
			return constructorToString((ConstructorNode) methodNode, ast, names);
		}
		StringBuilder builder = new StringBuilder();
		appendVisibility(builder, methodNode.getModifiers(), writesPublic(methodNode));

		// a Groovy extension method is static in its class, and called on an instance unless it is a static extension
		if (methodNode.isStatic() && !(methodNode instanceof ExtensionMethodNode && !((ExtensionMethodNode) methodNode).isStaticExtension())) {
			builder.append("static ");
		}

		if (methodNode.isFinal()) {
			builder.append("final ");
		}
		if (methodNode.getGenericsTypes() != null && methodNode.getGenericsTypes().length > 0) {
			appendGenerics(builder, methodNode.getGenericsTypes(), true);
			builder.append(" ");
		}
		builder.append(typeToString(methodNode.getReturnType()));
		builder.append(" ");
		builder.append(methodNode.getName());
		builder.append("(");
		builder.append(parametersToString(methodNode.getParameters(), ast, names));
		builder.append(")");
		return builder.toString();
	}

	public static String parametersToString(Parameter[] params, ASTNodeVisitor ast) {
		return parametersToString(params, ast, null);
	}

	private static String parametersToString(Parameter[] params, ASTNodeVisitor ast, List<String> names) {
		StringBuilder builder = new StringBuilder();
		for (int i = 0; i < params.length; i++) {
			if (i > 0) {
				builder.append(", ");
			}
			builder.append(parameterToString(params, i, ast, names));
		}
		return builder.toString();
	}

	/** A method's parameter as signature help labels it: named as in {@code names} when not null. */
	static String parameterToString(Parameter[] params, int index, ASTNodeVisitor ast, List<String> names) {
		return variableToString(params[index], ast, names == null ? params[index].getName() : names.get(index));
	}

	public static String variableToString(Variable variable, ASTNodeVisitor ast) {
		return variableToString(variable, ast, variable.getName());
	}

	private static String variableToString(Variable variable, ASTNodeVisitor ast, String name) {
		StringBuilder builder = new StringBuilder();
		PropertyNode property = variable instanceof FieldNode ? propertyOf((FieldNode) variable) : null;
		if (property != null) {
			// a use of a property in its class binds to its field
			variable = property;
		}
		if (variable instanceof FieldNode || variable instanceof PropertyNode) {
			int modifiers = variable.getModifiers();
			// a property is public and its field private, but source writes neither
			if (variable instanceof FieldNode) {
				appendVisibility(builder, modifiers, true);
			}
			if (Modifier.isStatic(modifiers)) {
				builder.append("static ");
			}
			if (Modifier.isFinal(modifiers)) {
				builder.append("final ");
			}
		}
		ClassNode varType = null;
		if (variable instanceof ASTNode) {
			varType = GroovyASTUtils.getTypeOfNode((ASTNode) variable, ast);
		} else {
			varType = variable.getType();
		}
		builder.append(typeToString(varType));
		builder.append(" ");
		builder.append(name);
		return builder.toString();
	}

	/**
	 * Appends the visibility a label shows: {@code public} only when its declaration writes it, as {@code writesPublic}
	 * says, and {@code protected} or {@code private}. A package-private declaration shows none.
	 */
	private static void appendVisibility(StringBuilder builder, int modifiers, boolean writesPublic) {
		if (Modifier.isPublic(modifiers)) {
			if (writesPublic) {
				builder.append("public ");
			}
		} else if (Modifier.isProtected(modifiers)) {
			builder.append("protected ");
		} else if (Modifier.isPrivate(modifiers)) {
			builder.append("private ");
		}
	}

	/**
	 * Whether a public method or constructor writes {@code public}. Groovy makes one that writes no visibility public,
	 * and marks it synthetic public, unless it writes only its return type ({@code int n()}). So one not marked writes
	 * {@code public} unless its declaration starts with its return type, not an annotation or a modifier. A class
	 * file's method, and one a transform or the type checker made (no position), is public as compiled.
	 */
	private static boolean writesPublic(MethodNode method) {
		if (method.isSyntheticPublic()) {
			return false;
		}
		ClassNode owner = method.getDeclaringClass();
		ModuleNode module = owner == null ? null : owner.getModule();
		if (method instanceof ConstructorNode || method.getLineNumber() < 1 || module == null) {
			return true;
		}
		String text = StringReaderSourceWithURI.text(module.getContext());
		if (text == null) {
			return true;
		}
		int start = new Lines(text).offset(method.getLineNumber() - 1, method.getColumnNumber() - 1);
		if (text.startsWith("@", start)) {
			return true;
		}
		int end = start;
		while (end < text.length() && Character.isJavaIdentifierPart(text.charAt(end))) {
			end++;
		}
		return MODIFIERS.contains(text.substring(start, end));
	}

	/** The property a field holds, or null for a field you declared (or one read from a class file). */
	private static PropertyNode propertyOf(FieldNode field) {
		ClassNode owner = field.getOwner();
		PropertyNode property = owner == null ? null : GroovyASTUtils.members(() -> owner.getProperty(field.getName()), null);
		return property != null && property.getField() == field ? property : null;
	}

	/**
	 * A type without its package, as source writes it, with its type arguments, such as
	 * {@code Map.Entry<String, List<? extends Number>>}.
	 */
	static String typeToString(ClassNode type) {
		if (type.isArray()) {
			return typeToString(type.getComponentType()) + "[]";
		}
		if (type.isGenericsPlaceHolder()) {
			return type.getUnresolvedName();
		}
		StringBuilder builder = new StringBuilder(sourceName(type.getNameWithoutPackage()));
		appendGenerics(builder, type.getGenericsTypes(), false);
		return builder.toString();
	}

	/**
	 * A binary class name as source writes it: the {@code $} before a nested class's name becomes a dot, so
	 * {@code Map$Entry} is {@code Map.Entry}. A class file's node does not know its outer class, so this goes by the
	 * name. A {@code $} that no letter follows stays: an anonymous or local class has no name to write
	 * ({@code Sampler$1}), nor has a closure's class ({@code Sampler$_split_closure1}).
	 */
	static String sourceName(String binary) {
		StringBuilder name = new StringBuilder(binary);
		for (int i = 1; i < name.length() - 1; i++) {
			if (name.charAt(i) == '$' && name.charAt(i - 1) != '.' && Character.isLetter(name.charAt(i + 1))) {
				name.setCharAt(i, '.');
			}
		}
		return name.toString();
	}

	/**
	 * Appends type arguments in angle brackets, or nothing when there are none. Where type parameters are declared (a
	 * class, a generic method), their bounds are shown too: {@code <T extends Number>}.
	 */
	private static void appendGenerics(StringBuilder builder, GenericsType[] generics, boolean declared) {
		if (generics == null || generics.length == 0) {
			return;
		}
		builder.append("<");
		for (int i = 0; i < generics.length; i++) {
			if (i > 0) {
				builder.append(", ");
			}
			GenericsType generic = generics[i];
			if (generic.isPlaceholder() || generic.isWildcard()) {
				builder.append(generic.isWildcard() ? "?" : generic.getName());
				if (generic.isWildcard() || declared) {
					appendBounds(builder, generic);
				}
			} else {
				builder.append(typeToString(generic.getType()));
			}
		}
		builder.append(">");
	}

	private static void appendBounds(StringBuilder builder, GenericsType generic) {
		ClassNode[] upper = generic.getUpperBounds();
		// a class file gives an unbounded type parameter the bound Object
		if (upper != null && upper.length > 0 && !(upper.length == 1 && upper[0].getName().equals(JAVA_OBJECT))) {
			builder.append(" extends ");
			for (int i = 0; i < upper.length; i++) {
				builder.append(i > 0 ? " & " : "").append(typeToString(upper[i]));
			}
		} else if (generic.getLowerBound() != null) {
			builder.append(" super ").append(typeToString(generic.getLowerBound()));
		}
	}
}