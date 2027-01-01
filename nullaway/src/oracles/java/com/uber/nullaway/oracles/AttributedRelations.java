/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.uber.nullaway.oracles;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.collect.ImmutableList;
import com.sun.source.tree.AnnotationTree;
import com.sun.source.tree.AssignmentTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.CompoundAssignmentTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.tree.LambdaExpressionTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewArrayTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ParameterizedTypeTree;
import com.sun.source.tree.ParenthesizedTree;
import com.sun.source.tree.ReturnTree;
import com.sun.source.tree.Scope;
import com.sun.source.tree.Tree;
import com.sun.source.tree.TypeCastTree;
import com.sun.source.tree.UnaryTree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import com.sun.tools.javac.api.BasicJavacTask;
import com.sun.tools.javac.code.Attribute;
import com.sun.tools.javac.code.Flags;
import com.sun.tools.javac.code.Symbol;
import com.sun.tools.javac.code.Type;
import com.sun.tools.javac.code.Types;
import com.sun.tools.javac.tree.JCTree;
import com.uber.nullaway.oracles.Relation.Change;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.annotation.ElementType;
import java.lang.annotation.Target;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.NestingKind;
import javax.lang.model.element.PackageElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.TypeParameterElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import org.jspecify.annotations.Nullable;

/**
 * Relations that need the types javac attributes to each expression. Each attributes the seed with
 * plain javac on this JVM's classpath; a seed javac rejects yields no variant.
 */
final class AttributedRelations {

  private AttributedRelations() {}

  private static final int SINGLES = 5;
  private static final JavaCompiler JAVAC = ToolProvider.getSystemJavaCompiler();
  private static final StandardJavaFileManager FILE_MANAGER =
      JAVAC.getStandardFileManager(null, Locale.ROOT, UTF_8);

  /** Returns every relation in this class. */
  static ImmutableList<Relation> all() {
    return ImmutableList.of(CAST, LAMBDA_TO_ANONYMOUS_CLASS, GENERIC_IDENTITY);
  }

  /** Receives the attributed units of a seed and adds changes for them. */
  private interface Scanner {
    void scan(int unit, ParsedUnit parsed, Trees trees, Types types, List<Change> changes);
  }

  /**
   * A relation whose changes come from scanning the attributed units.
   *
   * @param name the relation's name
   * @param scanner adds the changes for one unit
   */
  private record Attributed(String name, Scanner scanner) implements Relation {
    @Override
    public ImmutableList<ImmutableList<Source>> variants(Seed seed) {
      Attribution attribution = attribute(seed);
      if (attribution == null) {
        return ImmutableList.of();
      }
      List<Change> changes = new ArrayList<>();
      for (CompilationUnitTree unit : attribution.units()) {
        int index = indexOf(seed, unit);
        ParsedUnit parsed =
            new ParsedUnit(
                unit, seed.sources().get(index).text(), attribution.trees().getSourcePositions());
        scanner.scan(index, parsed, attribution.trees(), attribution.types(), changes);
      }
      return Relation.variants(seed, changes, SINGLES);
    }
  }

  /**
   * The units of a seed as plain javac attributes them.
   *
   * @param units the units, in the order javac parsed them; {@link #indexOf} maps each to its index
   *     in the seed
   * @param trees the trees of the task, for elements and source positions
   * @param types the types of the task
   */
  record Attribution(ImmutableList<CompilationUnitTree> units, Trees trees, Types types) {}

  /**
   * Attributes {@code seed} with plain javac on this JVM's classpath, or returns null if javac
   * reports an error.
   */
  static @Nullable Attribution attribute(Seed seed) {
    DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
    List<JavaFileObject> files =
        seed.sources().stream().map(Source::toFileObject).collect(Collectors.toList());
    JavacTask task =
        (JavacTask)
            JAVAC.getTask(
                null,
                FILE_MANAGER,
                diagnostics,
                List.of("-proc:none", "-classpath", System.getProperty("java.class.path")),
                null,
                files);
    ImmutableList.Builder<CompilationUnitTree> units = ImmutableList.builder();
    try {
      task.parse().forEach(units::add);
      task.analyze();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    if (diagnostics.getDiagnostics().stream().anyMatch(d -> d.getKind() == Diagnostic.Kind.ERROR)) {
      return null;
    }
    return new Attribution(
        units.build(), Trees.instance(task), Types.instance(((BasicJavacTask) task).getContext()));
  }

  /** Returns the index in {@code seed} of the source that {@code unit} was parsed from. */
  static int indexOf(Seed seed, CompilationUnitTree unit) {
    String uriPath = unit.getSourceFile().toUri().getPath();
    int best = -1;
    for (int i = 0; i < seed.sources().size(); i++) {
      String path = seed.sources().get(i).path();
      if (uriPath.endsWith(path)
          && (best < 0 || path.length() > seed.sources().get(best).path().length())) {
        best = i;
      }
    }
    if (best < 0) {
      throw new IllegalStateException("No source for " + uriPath);
    }
    return best;
  }

  /**
   * Casts argument, return, and initializer expressions to their own static type: {@code e} becomes
   * {@code (T) (e)}. An expression is left alone when:
   *
   * <ul>
   *   <li>its type takes part in an inference, or NullAway infers the nullness of its type: a
   *       lambda, a method reference, {@code null}, a cast, a conditional, a switch, an array
   *       creation, a variable declared without a type, an argument of a generic constructor or of
   *       a diamond, and a call of a generic method or of a method whose return type or a parameter
   *       type is an array or has type arguments;
   *   <li>its type is neither a primitive type nor a top-level or member class outside every
   *       generic class, or the name of its type means another type at the expression; or
   *   <li>it spans several lines, since the cast could move a warning to its first line.
   * </ul>
   */
  static final Relation CAST =
      new Attributed(
          "cast",
          (unit, parsed, trees, types, changes) ->
              new TreePathScanner<Void, Void>() {
                // The variables declared without a type, such as with var.
                private final Set<Element> untyped = new HashSet<>();

                private void cast(@Nullable ExpressionTree e) {
                  if (e == null
                      || parsed.start(e) < 0
                      || parsed.end(e) < 0
                      || parsed.textOf(e).contains("\n")) {
                    return;
                  }
                  // Parentheses leave a poly expression a poly expression, so the checks apply to
                  // what they enclose.
                  TreePath path = new TreePath(getCurrentPath(), e);
                  ExpressionTree inner = e;
                  while (inner instanceof ParenthesizedTree parens) {
                    inner = parens.getExpression();
                    path = new TreePath(path, inner);
                  }
                  switch (inner.getKind()) {
                    // A cast would replace the context that gives a lambda, a method reference, a
                    // conditional, or a generic call its target type.
                    case LAMBDA_EXPRESSION,
                        MEMBER_REFERENCE,
                        NULL_LITERAL,
                        TYPE_CAST,
                        CONDITIONAL_EXPRESSION,
                        SWITCH_EXPRESSION,
                        NEW_ARRAY -> {
                      return;
                    }
                    case METHOD_INVOCATION -> {
                      // The signatures with an array or a type argument include every one a
                      // PolyNull library model can be on, and NullAway infers those from the target
                      // type.
                      if (!(trees.getElement(path) instanceof ExecutableElement method)
                          || !method.getTypeParameters().isEmpty()
                          || method.getParameters().stream()
                              .anyMatch(p -> hasNestedType(p.asType()))) {
                        return;
                      }
                    }
                    case IDENTIFIER -> {
                      if (untyped.contains(trees.getElement(path))) {
                        return;
                      }
                    }
                    default -> {}
                  }
                  String type = castableName(trees.getTypeMirror(path), path, trees, types);
                  if (type != null) {
                    changes.add(
                        Change.of(
                            unit,
                            new TextEdit(parsed.start(e), parsed.start(e), "(" + type + ") ("),
                            new TextEdit(parsed.end(e), parsed.end(e), ")")));
                  }
                }

                @Override
                public Void visitMethodInvocation(MethodInvocationTree t, Void unused) {
                  t.getArguments().forEach(this::cast);
                  return super.visitMethodInvocation(t, null);
                }

                @Override
                public Void visitNewClass(NewClassTree t, Void unused) {
                  if (!isDiamond(t)
                      && trees.getElement(getCurrentPath()) instanceof ExecutableElement constructor
                      && constructor.getTypeParameters().isEmpty()) {
                    t.getArguments().forEach(this::cast);
                  }
                  return super.visitNewClass(t, null);
                }

                @Override
                public Void visitReturn(ReturnTree t, Void unused) {
                  cast(t.getExpression());
                  return super.visitReturn(t, null);
                }

                @Override
                public Void visitVariable(VariableTree t, Void unused) {
                  if (!hasWrittenType(parsed, t)) {
                    untyped.add(trees.getElement(getCurrentPath()));
                  }
                  if ((((JCTree.JCVariableDecl) t).mods.flags & Flags.ENUM) == 0) {
                    cast(t.getInitializer());
                  }
                  return super.visitVariable(t, null);
                }
              }.scan(parsed.unit(), null));

  /**
   * The unit that declares {@link #IDENTITY_CALL}, added to every variant of {@link
   * #GENERIC_IDENTITY}.
   */
  static final Source IDENTITY_UNIT =
      new Source(
          "oracles__/Id__.java",
          """
          package oracles__;
          @org.jspecify.annotations.NullMarked
          public final class Id__ {
            private Id__() {}
            public static <X extends @org.jspecify.annotations.Nullable Object> X id__(X x) {
              return x;
            }
          }
          """);

  /** The text that opens a call of the identity method {@link #IDENTITY_UNIT} declares. */
  static final String IDENTITY_CALL = "oracles__.Id__.id__(";

  /**
   * Passes an expression through a generic identity method: {@code e} becomes {@code
   * oracles__.Id__.id__(e)}, where {@code id__} is {@code <X extends @Nullable Object> X id__(X x)}
   * in a {@code @NullMarked} unit the variant adds. NullAway infers {@code X}, nullness included,
   * from the argument, so the call has the nullness of {@code e} at that point, the facts dataflow
   * knows about {@code e} included.
   *
   * <p>The relation wraps the receiver of a method call or a field read that yields a primitive or
   * nothing, a call argument, a returned expression, a variable initializer, and the right side of
   * an assignment. NullAway refines the result of a call or a field read that yields a reference
   * through facts it keys on the receiver, such as {@code map.get(k)} after {@code
   * map.containsKey(k)}, and {@code id__(map).get(k)} matches none of them. For the same reason it
   * leaves the receiver of a method annotated {@code @RequiresNonNull} or {@code @EnsuresNonNull},
   * whose fields NullAway checks or refines through that receiver. It leaves out an expression of a
   * primitive type, whose boxing would add a nullness of its own; a lambda, a method reference, a
   * conditional or switch expression, a call that infers its own type arguments, and a diamond,
   * which take their type from the target that the call replaces; {@code null}, a constant, {@code
   * this}, and a type or package name; an annotation value and the qualifier of {@code super},
   * where Java allows no method call; and an expression that spans several lines, since the call
   * could move a warning to its first line.
   *
   * <p>A dereference or a null check of {@code id__(p)}, unlike one of {@code p}, refines no access
   * path, so an access path {@code p}, such as a local, a field, or {@code a.b.c}, is wrapped only
   * where it appears last in its method, and an argument of a call that is itself an access path,
   * such as {@code k} in {@code map.get(k)}, is never wrapped, and neither is a constant such as
   * {@code Long.valueOf(42)}, which NullAway reads as a key in {@code map.put(Long.valueOf(42),
   * v)}. An operand of {@code == null} is never wrapped, and neither is an assigned variable.
   *
   * <p>Where NullAway infers {@code X} from the target, it reports a nullable {@code e} at the
   * argument of {@code id__}, or as an inference failure, in place of the warning the target gave
   * on {@code e}, so the pair compares only the lines that carry a warning.
   *
   * <p>The relation applies only where NullAway runs in JSpecify mode. Elsewhere it does not infer
   * the type argument of a generic call, and {@code id__(e)} is non-null whatever {@code e} is.
   */
  static final Relation GENERIC_IDENTITY =
      new GenericIdentity(
          new Attributed(
              "generic-identity",
              (unit, parsed, trees, types, changes) ->
                  new IdentityWrapper(unit, parsed, trees, lastUses(parsed, trees), changes)
                      .scan(parsed.unit(), null)));

  /**
   * {@link #GENERIC_IDENTITY}: the variants of {@code rewrite}, each with {@link #IDENTITY_UNIT}
   * added.
   */
  private record GenericIdentity(Attributed rewrite) implements Relation {
    @Override
    public String name() {
      return rewrite.name();
    }

    @Override
    public ImmutableList<ImmutableList<Source>> variants(Seed seed) {
      return rewrite.variants(seed).stream()
          .map(v -> ImmutableList.<Source>builder().addAll(v).add(IDENTITY_UNIT).build())
          .collect(ImmutableList.toImmutableList());
    }

    @Override
    public boolean appliesUnder(List<String> options) {
      return options.contains("-XepOpt:NullAway:JSpecifyMode=true");
    }

    @Override
    public boolean comparesLinesOnly() {
      return true;
    }

    @Override
    public String sideMeaning(String side) {
      return side.equals("left")
          ? "lost through the generic call: unsound inference"
          : "added by the generic call: imprecise inference";
    }
  }

  /**
   * Returns, for each scope of {@code parsed} and each access path in it, the start position of the
   * last appearance of that path. A scope is the nearest enclosing method or, outside a method,
   * class; lambdas share the scope of the method they are in.
   */
  private static Map<Tree, Map<List<Object>, Integer>> lastUses(ParsedUnit parsed, Trees trees) {
    IdentityHashMap<Tree, Map<List<Object>, Integer>> result = new IdentityHashMap<>();
    new TreePathScanner<Void, Void>() {
      private void record(Tree t) {
        ImmutableList<Object> key = accessPath(getCurrentPath(), trees);
        if (key != null) {
          result
              .computeIfAbsent(scopeOf(getCurrentPath()), s -> new HashMap<>())
              .merge(key, parsed.start(t), Math::max);
        }
      }

      @Override
      public Void visitIdentifier(IdentifierTree t, Void unused) {
        record(t);
        return super.visitIdentifier(t, null);
      }

      @Override
      public Void visitMemberSelect(MemberSelectTree t, Void unused) {
        record(t);
        return super.visitMemberSelect(t, null);
      }

      @Override
      public Void visitMethodInvocation(MethodInvocationTree t, Void unused) {
        record(t);
        return super.visitMethodInvocation(t, null);
      }
    }.scan(parsed.unit(), null);
    return result;
  }

  /** Returns the nearest method or class enclosing {@code path}. */
  private static Tree scopeOf(TreePath path) {
    for (TreePath p = path; p != null; p = p.getParentPath()) {
      if (p.getLeaf() instanceof MethodTree || p.getLeaf() instanceof ClassTree) {
        return p.getLeaf();
      }
    }
    return path.getCompilationUnit();
  }

  /**
   * Returns the constant the expression at {@code path} evaluates to, as a key of an access path,
   * or null if it is not one. A {@code valueOf} of a boxed type applied to a constant is a
   * constant, the boxed value, and parentheses and casts read the constant they enclose.
   */
  private static @Nullable Object constant(TreePath path, Trees trees) {
    Tree leaf = path.getLeaf();
    if (leaf instanceof ParenthesizedTree parens) {
      return constant(new TreePath(path, parens.getExpression()), trees);
    }
    if (leaf instanceof TypeCastTree cast) {
      return constant(new TreePath(path, cast.getExpression()), trees);
    }
    Type type = ((JCTree.JCExpression) leaf).type;
    if (type != null && type.constValue() != null) {
      return type.constValue();
    }
    if (leaf instanceof MethodInvocationTree call
        && call.getArguments().size() == 1
        && trees.getElement(path) instanceof ExecutableElement method
        && method.getSimpleName().contentEquals("valueOf")
        && method.getModifiers().contains(Modifier.STATIC)
        && method.getEnclosingElement() instanceof TypeElement owner
        && BOXED.contains(owner.getQualifiedName().toString())) {
      Object value = constant(new TreePath(path, call.getArguments().get(0)), trees);
      return value == null ? null : List.of(owner, value);
    }
    return null;
  }

  private static final Set<String> BOXED =
      Set.of(
          "java.lang.Boolean",
          "java.lang.Byte",
          "java.lang.Character",
          "java.lang.Short",
          "java.lang.Integer",
          "java.lang.Long",
          "java.lang.Float",
          "java.lang.Double");

  /**
   * Returns the access path the expression at {@code path} reads, as the symbols along it, or null
   * if it reads none. An access path is a local variable or parameter, {@code this}, a field read
   * from an access path or from a static context, or a call of a method on an access path whose
   * arguments are all constants, such as {@code a.b().c} or {@code map.get("k")}, or a {@code get}
   * whose one argument is an access path, such as {@code map.get(k)}; NullAway tracks the nullness
   * of each of them through dataflow. Parentheses and casts read the path they enclose, and {@code
   * Long.valueOf(42)} counts as a constant, as NullAway reads it.
   */
  private static @Nullable ImmutableList<Object> accessPath(TreePath path, Trees trees) {
    Tree leaf = path.getLeaf();
    if (leaf instanceof ParenthesizedTree parens) {
      return accessPath(new TreePath(path, parens.getExpression()), trees);
    }
    if (leaf instanceof TypeCastTree cast) {
      return accessPath(new TreePath(path, cast.getExpression()), trees);
    }
    if (leaf instanceof IdentifierTree id && id.getName().contentEquals("this")) {
      return ImmutableList.of("this");
    }
    if (leaf instanceof MethodInvocationTree call) {
      ImmutableList<Object> receiver;
      if (call.getMethodSelect() instanceof MemberSelectTree select) {
        receiver =
            accessPath(new TreePath(new TreePath(path, select), select.getExpression()), trees);
      } else {
        Element method = trees.getElement(path);
        receiver =
            method != null && method.getModifiers().contains(Modifier.STATIC)
                ? ImmutableList.of()
                : ImmutableList.of("this");
      }
      if (receiver == null) {
        return null;
      }
      ImmutableList.Builder<Object> key = ImmutableList.builder().addAll(receiver);
      key.add(trees.getElement(path));
      // Besides constants, the argument of a one-argument get, such as Map.get, may be an access
      // path.
      boolean mapGet =
          call.getArguments().size() == 1
              && call.getMethodSelect() instanceof MemberSelectTree select
              && select.getIdentifier().contentEquals("get");
      for (ExpressionTree arg : call.getArguments()) {
        TreePath argPath = new TreePath(path, arg);
        Object value = constant(argPath, trees);
        if (value == null && mapGet) {
          value = accessPath(argPath, trees);
        }
        if (value == null) {
          return null;
        }
        key.add(value);
      }
      return key.build();
    }
    if (!(leaf instanceof IdentifierTree) && !(leaf instanceof MemberSelectTree)) {
      return null;
    }
    Element element = trees.getElement(path);
    if (element == null) {
      return null;
    }
    switch (element.getKind()) {
      case LOCAL_VARIABLE, PARAMETER, EXCEPTION_PARAMETER, RESOURCE_VARIABLE, BINDING_VARIABLE -> {
        return ImmutableList.of(element);
      }
      case FIELD, ENUM_CONSTANT -> {
        if (element.getModifiers().contains(Modifier.STATIC)) {
          return ImmutableList.of(element);
        }
        ImmutableList<Object> receiver =
            leaf instanceof MemberSelectTree select
                ? accessPath(new TreePath(path, select.getExpression()), trees)
                : ImmutableList.of("this");
        if (receiver == null) {
          return null;
        }
        ImmutableList.Builder<Object> key = ImmutableList.builder().addAll(receiver);
        key.add(element);
        return key.build();
      }
      default -> {
        return null;
      }
    }
  }

  private static final Set<Tree.Kind> INCREMENTS =
      Set.of(
          Tree.Kind.PREFIX_INCREMENT,
          Tree.Kind.PREFIX_DECREMENT,
          Tree.Kind.POSTFIX_INCREMENT,
          Tree.Kind.POSTFIX_DECREMENT);

  /** Adds the changes of {@link #GENERIC_IDENTITY} for one unit. */
  private static final class IdentityWrapper extends TreePathScanner<Void, Void> {
    private final int unit;
    private final ParsedUnit parsed;
    private final Trees trees;
    private final Map<Tree, Map<List<Object>, Integer>> lastUses;
    private final List<Change> changes;

    IdentityWrapper(
        int unit,
        ParsedUnit parsed,
        Trees trees,
        Map<Tree, Map<List<Object>, Integer>> lastUses,
        List<Change> changes) {
      this.unit = unit;
      this.parsed = parsed;
      this.trees = trees;
      this.lastUses = lastUses;
      this.changes = changes;
    }

    private void wrap(@Nullable ExpressionTree e) {
      wrap(getCurrentPath(), e);
    }

    /**
     * Wraps {@code e}, a child of the tree at {@code parent}, unless {@link #GENERIC_IDENTITY}
     * leaves it out.
     */
    private void wrap(TreePath parent, @Nullable ExpressionTree e) {
      if (e == null
          || parsed.start(e) < 0
          || parsed.end(e) < 0
          || parsed.textOf(e).contains("\n")) {
        return;
      }
      TreePath path = new TreePath(parent, e);
      ExpressionTree inner = e;
      while (inner instanceof ParenthesizedTree parens) {
        inner = parens.getExpression();
        path = new TreePath(path, inner);
      }
      switch (inner.getKind()) {
        case LAMBDA_EXPRESSION,
            MEMBER_REFERENCE,
            NULL_LITERAL,
            CONDITIONAL_EXPRESSION,
            SWITCH_EXPRESSION -> {
          return;
        }
        default -> {}
      }
      if (inner instanceof NewArrayTree array && array.getType() == null) {
        return;
      }
      if (inner instanceof NewClassTree newClass && isDiamond(newClass)) {
        return;
      }
      if (inner instanceof MethodInvocationTree call
          && call.getTypeArguments().isEmpty()
          && trees.getElement(path) instanceof ExecutableElement method
          && !method.getTypeParameters().isEmpty()) {
        return;
      }
      Element element = trees.getElement(path);
      if (element instanceof TypeElement || element instanceof PackageElement) {
        return;
      }
      if (inner instanceof IdentifierTree id
          && (id.getName().contentEquals("this") || id.getName().contentEquals("super"))) {
        return;
      }
      if (inner instanceof MemberSelectTree select
          && (select.getIdentifier().contentEquals("this")
              || select.getIdentifier().contentEquals("super")
              || select.getIdentifier().contentEquals("class"))) {
        return;
      }
      Type type = ((JCTree.JCExpression) inner).type;
      if (type == null
          || constant(path, trees) != null
          || type.isErroneous()
          || type.getKind().isPrimitive()
          || type.getKind() == TypeKind.VOID
          || type.getKind() == TypeKind.NULL) {
        return;
      }
      ImmutableList<Object> key = accessPath(path, trees);
      if (key != null) {
        ExpressionTree read = inner;
        while (read instanceof TypeCastTree || read instanceof ParenthesizedTree) {
          read =
              read instanceof TypeCastTree cast
                  ? cast.getExpression()
                  : ((ParenthesizedTree) read).getExpression();
        }
        Integer last = lastUses.getOrDefault(scopeOf(path), Map.of()).get(key);
        if (last == null || last != parsed.start(read)) {
          return;
        }
      }
      changes.add(
          Change.of(
              unit,
              new TextEdit(parsed.start(e), parsed.start(e), IDENTITY_CALL),
              new TextEdit(parsed.end(e), parsed.end(e), ")")));
    }

    /**
     * Returns whether the current tree, a call or a field read, yields a primitive or nothing, so
     * no nullness fact about its result depends on its receiver.
     */
    private boolean yieldsNoReference() {
      Type type = ((JCTree.JCExpression) getCurrentPath().getLeaf()).type;
      return type != null && (type.isPrimitive() || type.getKind() == TypeKind.VOID);
    }

    /**
     * Returns whether the current call, through {@code @RequiresNonNull} or
     * {@code @EnsuresNonNull}, reads or sets the nullness of fields of its receiver, which NullAway
     * keys on the receiver's access path.
     */
    private boolean readsReceiverFields() {
      Element method = trees.getElement(getCurrentPath());
      return method != null
          && method.getAnnotationMirrors().stream()
              .map(a -> a.getAnnotationType().asElement().getSimpleName().toString())
              .anyMatch(n -> n.equals("RequiresNonNull") || n.equals("EnsuresNonNull"));
    }

    @Override
    public Void visitMethodInvocation(MethodInvocationTree t, Void unused) {
      if (t.getMethodSelect() instanceof MemberSelectTree select
          && yieldsNoReference()
          && !readsReceiverFields()) {
        wrap(new TreePath(getCurrentPath(), select), select.getExpression());
      }
      if (accessPath(getCurrentPath(), trees) == null) {
        t.getArguments().forEach(this::wrap);
      }
      return super.visitMethodInvocation(t, null);
    }

    /** Does not descend: an annotation value is an assignment that admits no method call. */
    @Override
    public Void visitAnnotation(AnnotationTree t, Void unused) {
      return null;
    }

    @Override
    public Void visitNewClass(NewClassTree t, Void unused) {
      t.getArguments().forEach(this::wrap);
      return super.visitNewClass(t, null);
    }

    @Override
    public Void visitMemberSelect(MemberSelectTree t, Void unused) {
      Tree parent = getCurrentPath().getParentPath().getLeaf();
      boolean methodSelect =
          parent instanceof MethodInvocationTree call && call.getMethodSelect().equals(t);
      boolean assigned =
          (parent instanceof AssignmentTree a && a.getVariable().equals(t))
              || (parent instanceof CompoundAssignmentTree c && c.getVariable().equals(t))
              || (parent instanceof UnaryTree u
                  && u.getExpression().equals(t)
                  && INCREMENTS.contains(u.getKind()));
      Element element = trees.getElement(getCurrentPath());
      if (!methodSelect
          && !assigned
          && element != null
          && element.getKind() == ElementKind.FIELD
          && !element.getModifiers().contains(Modifier.STATIC)
          && yieldsNoReference()) {
        wrap(t.getExpression());
      }
      return super.visitMemberSelect(t, null);
    }

    @Override
    public Void visitReturn(ReturnTree t, Void unused) {
      wrap(t.getExpression());
      return super.visitReturn(t, null);
    }

    @Override
    public Void visitVariable(VariableTree t, Void unused) {
      if ((((JCTree.JCVariableDecl) t).mods.flags & Flags.ENUM) == 0) {
        wrap(t.getInitializer());
      }
      return super.visitVariable(t, null);
    }

    @Override
    public Void visitAssignment(AssignmentTree t, Void unused) {
      wrap(t.getExpression());
      return super.visitAssignment(t, null);
    }
  }

  /**
   * Returns whether {@code variable} is declared with a type, as opposed to {@code var} or none.
   */
  static boolean hasWrittenType(ParsedUnit parsed, VariableTree variable) {
    Tree type = variable.getType();
    // javac 25 gives the type of a var parameter a start position and no end position.
    return type != null
        && parsed.start(type) >= 0
        && parsed.end(type) >= 0
        && !parsed.textOf(type).equals("var");
  }

  private static boolean isDiamond(NewClassTree newClass) {
    return newClass.getIdentifier() instanceof ParameterizedTypeTree type
        && type.getTypeArguments().isEmpty();
  }

  /** Returns whether {@code type} is an array type or a type with type arguments. */
  private static boolean hasNestedType(TypeMirror type) {
    return type.getKind() == TypeKind.ARRAY || ((Type) type).allparams().nonEmpty();
  }

  /**
   * Returns the source name of {@code type} if {@link #CAST} may cast to it at {@code path}, else
   * null.
   */
  private static @Nullable String castableName(
      @Nullable TypeMirror type, TreePath path, Trees trees, Types types) {
    if (type == null) {
      return null;
    }
    if (type.getKind().isPrimitive()) {
      return type.getKind().name().toLowerCase(Locale.ROOT);
    }
    if (type.getKind() != TypeKind.DECLARED) {
      return null;
    }
    TypeElement element = (TypeElement) ((DeclaredType) type).asElement();
    NestingKind nesting = element.getNestingKind();
    if (((Type) element.asType()).allparams().nonEmpty()
        || (nesting != NestingKind.TOP_LEVEL && nesting != NestingKind.MEMBER)
        || isHidden(element, path, trees, types)) {
      return null;
    }
    return element.getQualifiedName().toString();
  }

  /**
   * Returns whether the qualified name of {@code type}, if it is in the unnamed package and so
   * starts with the simple name of a top-level class, starts with the name of another type at
   * {@code path}.
   */
  private static boolean isHidden(TypeElement type, TreePath path, Trees trees, Types types) {
    Symbol.ClassSymbol outermost = ((Symbol) type).outermostClass();
    if (!outermost.getQualifiedName().contentEquals(outermost.getSimpleName())) {
      return false;
    }
    for (ImportTree imported : path.getCompilationUnit().getImports()) {
      if (imported.getQualifiedIdentifier() instanceof MemberSelectTree name
          && name.getIdentifier().equals(outermost.getSimpleName())) {
        return true;
      }
    }
    for (Scope scope = trees.getScope(path);
        scope != null && scope.getEnclosingClass() != null;
        scope = scope.getEnclosingScope()) {
      List<Element> declared = new ArrayList<>();
      scope.getLocalElements().forEach(declared::add);
      declared.addAll(scope.getEnclosingClass().getTypeParameters());
      for (Type supertype : types.closure((Type) scope.getEnclosingClass().asType())) {
        supertype.tsym.members().getSymbols().forEach(declared::add);
      }
      for (Element e : declared) {
        boolean isType = e instanceof TypeElement || e instanceof TypeParameterElement;
        if (isType && e.getSimpleName().equals(outermost.getSimpleName()) && !e.equals(outermost)) {
          return true;
        }
      }
    }
    return false;
  }

  private static final Pattern THIS_OR_SUPER = Pattern.compile("\\b(this|super)\\b");

  /**
   * Rewrites a lambda as an anonymous class implementing the lambda's functional interface. For
   * {@code interface Mapper { B map(A x); }}, the lambda {@code x -> f(x)} becomes {@code new
   * Mapper() { @Override public B map(A x) { return f(x); } }}, on the same lines. The anonymous
   * class declares the interface method as the interface does, with its declaration annotations. A
   * lambda is left alone when:
   *
   * <ul>
   *   <li>it is a direct argument of a generic method or of a diamond constructor;
   *   <li>the interface comes from a class file rather than from the seed, or the interface or a
   *       class around it is generic;
   *   <li>the interface method is generic, its signature mentions a type variable, or a type in the
   *       signature has no source form;
   *   <li>the method or a parameter copied from it has an annotation that takes arguments or that
   *       is a type-use annotation as well;
   *   <li>the interface is in another package or under another {@code @NullMarked} or
   *       {@code @NullUnmarked} scope than the lambda, and the rewrite would copy a reference type
   *       from it, whose nullness default would change;
   *   <li>its body uses {@code this}, {@code super}, or a simple name that is also the name of a
   *       member of the interface or of one of its supertypes, any member of {@code Object}
   *       included, since inside the class those mean something else;
   *   <li>a parameter without a type has an annotation; or
   *   <li>a parameter with a type is not on the first line of the lambda, where the rewrite puts
   *       it.
   * </ul>
   */
  static final Relation LAMBDA_TO_ANONYMOUS_CLASS =
      new Attributed(
          "lambda-to-anonymous-class",
          (unit, parsed, trees, types, changes) ->
              new TreePathScanner<Void, Void>() {
                @Override
                public Void visitLambdaExpression(LambdaExpressionTree lambda, Void unused) {
                  if (isInferenceArgument(getCurrentPath(), trees)) {
                    return super.visitLambdaExpression(lambda, null);
                  }
                  String replacement =
                      anonymousClass(parsed, lambda, getCurrentPath(), trees, types);
                  if (replacement != null) {
                    changes.add(
                        Change.of(
                            unit,
                            new TextEdit(parsed.start(lambda), parsed.end(lambda), replacement)));
                  }
                  return super.visitLambdaExpression(lambda, null);
                }
              }.scan(parsed.unit(), null));

  /** Returns the element of the method, field, or class nearest to {@code path}, or null. */
  private static @Nullable Element enclosingElement(TreePath path, Trees trees) {
    for (TreePath p = path; p != null; p = p.getParentPath()) {
      Tree.Kind kind = p.getLeaf().getKind();
      if (kind == Tree.Kind.METHOD
          || kind == Tree.Kind.VARIABLE
          || p.getLeaf() instanceof com.sun.source.tree.ClassTree) {
        Element element = trees.getElement(p);
        if (element != null) {
          return element;
        }
      }
    }
    return null;
  }

  /**
   * Returns the simple name of the nearest {@code NullMarked} or {@code NullUnmarked} annotation on
   * {@code element} or a class or method enclosing it, or the empty string if there is none. The
   * package is left out: whether its annotation applies depends on NullAway's options, such as
   * {@code UnannotatedSubPackages}, so callers compare packages separately.
   */
  private static String nullMarking(Element element) {
    for (Element e = element;
        e != null && e.getKind() != ElementKind.PACKAGE && e.getKind() != ElementKind.MODULE;
        e = e.getEnclosingElement()) {
      for (var annotation : e.getAnnotationMirrors()) {
        String name = annotation.getAnnotationType().asElement().getSimpleName().toString();
        if (name.equals("NullMarked") || name.equals("NullUnmarked")) {
          return name;
        }
      }
    }
    return "";
  }

  private static String packageOf(Element element) {
    Element e = element;
    while (e.getKind() != ElementKind.PACKAGE) {
      e = e.getEnclosingElement();
    }
    return e.toString();
  }

  /**
   * Returns whether the lambda at {@code path} is an argument of a call to a generic method or of a
   * diamond constructor. There javac infers the type arguments without nullness and NullAway infers
   * its own, so an anonymous class that spells out javac's inference is a different program.
   */
  private static boolean isInferenceArgument(TreePath path, Trees trees) {
    Tree parent = path.getParentPath().getLeaf();
    if (parent instanceof MethodInvocationTree) {
      return trees.getElement(path.getParentPath()) instanceof ExecutableElement method
          && !method.getTypeParameters().isEmpty();
    }
    return parent instanceof NewClassTree newClass && isDiamond(newClass);
  }

  /**
   * Returns the source of the anonymous class that replaces {@code lambda}, with every line of the
   * lambda's body on its line, or null if {@link #LAMBDA_TO_ANONYMOUS_CLASS} leaves the lambda
   * alone.
   */
  private static @Nullable String anonymousClass(
      ParsedUnit parsed, LambdaExpressionTree lambda, TreePath path, Trees trees, Types types) {
    Type target = ((JCTree.JCLambda) lambda).type;
    // The type arguments javac infers or records for the target lack the nullness NullAway gives
    // them, so a generic interface has no source form here.
    if (target == null
        || target.isErroneous()
        || target.tsym.type.allparams().nonEmpty()
        || parsed.start(lambda) < 0) {
      return null;
    }
    // Only an interface compiled from the seed's sources: for one from a class file, such as
    // java.util.function.Function, NullAway lets a lambda take the nullness of an unannotated
    // method, while an overriding method declared in annotated code gets non-null defaults.
    JavaFileObject origin = target.tsym.outermostClass().classfile;
    if (origin == null || origin.getKind() != JavaFileObject.Kind.SOURCE) {
      return null;
    }
    Symbol descriptor;
    try {
      descriptor = types.findDescriptorSymbol(target.tsym);
    } catch (RuntimeException e) {
      return null;
    }
    // The anonymous class declares the interface method's own signature, annotations included.
    Symbol.MethodSymbol declared = (Symbol.MethodSymbol) descriptor;
    Type method = declared.type;
    // A signature that mentions a type variable would need the nullness NullAway infers for it,
    // which javac's substitution drops, so such a lambda stays as it is.
    if (mentionsTypeVariable(method.getReturnType())
        || method.getParameterTypes().stream().anyMatch(AttributedRelations::mentionsTypeVariable)
        || method.getThrownTypes().stream().anyMatch(AttributedRelations::mentionsTypeVariable)
        || !declared.getTypeParameters().isEmpty()) {
      return null;
    }
    // A type the anonymous class copies from the interface method, its return type or the type of
    // an inferred parameter, takes the nullness defaults of the lambda's location, while in the
    // lambda it has the defaults of the interface. Where the two differ, only a type that has no
    // nullness, such as void or a primitive, is copied. An explicitly typed parameter is declared
    // at the lambda's location in both forms.
    Element enclosing = enclosingElement(path, trees);
    if (enclosing == null) {
      return null;
    }
    boolean defaultsDiffer =
        !nullMarking(enclosing).equals(nullMarking(declared))
            || !packageOf(enclosing).equals(packageOf(declared));
    if (defaultsDiffer && !method.getReturnType().isPrimitiveOrVoid()) {
      return null;
    }
    // Inside the anonymous class, a simple name the body uses could bind to a member the interface
    // declares or inherits, such as a default method, where in the lambda it binds to the
    // enclosing scope.
    String body = parsed.textOf(lambda.getBody());
    Set<String> members = new TreeSet<>();
    for (Type supertype : types.closure(target)) {
      for (Symbol member : supertype.tsym.members().getSymbols()) {
        if (!member.isConstructor()) {
          members.add(member.getSimpleName().toString());
        }
      }
    }
    if (THIS_OR_SUPER.matcher(body).find()
        || Pattern.compile(
                "(?<![.\\w$])(?:"
                    + members.stream().map(Pattern::quote).collect(Collectors.joining("|"))
                    + ")(?![\\w$])")
            .matcher(body)
            .find()) {
      return null;
    }
    String targetName = sourceName(target);
    String returnType = sourceName(method.getReturnType());
    String methodAnnotations = declarationAnnotations(declared);
    if (targetName == null || returnType == null || methodAnnotations == null) {
      return null;
    }
    List<String> params = new ArrayList<>();
    List<? extends VariableTree> lambdaParams = lambda.getParameters();
    for (int i = 0; i < lambdaParams.size(); i++) {
      VariableTree p = lambdaParams.get(i);
      if (hasWrittenType(parsed, p)) {
        if (parsed.text().substring(parsed.start(lambda), parsed.end(p)).contains("\n")) {
          return null;
        }
        params.add(parsed.textOf(p));
      } else if (!p.getModifiers().getAnnotations().isEmpty()) {
        // An annotation on an inferred parameter, such as @Nullable var s, would be lost.
        return null;
      } else {
        Symbol.VarSymbol paramSymbol = declared.getParameters().get(i);
        if (defaultsDiffer && !paramSymbol.type.isPrimitive()) {
          return null;
        }
        String paramType = sourceName(paramSymbol.type);
        String paramAnnotations = declarationAnnotations(paramSymbol);
        if (paramType == null || paramAnnotations == null) {
          return null;
        }
        params.add(paramAnnotations + paramType + " " + p.getName());
      }
    }
    List<String> thrown = new ArrayList<>();
    for (Type t : method.getThrownTypes()) {
      String s = sourceName(t);
      if (s == null) {
        return null;
      }
      thrown.add(s);
    }
    // The line breaks between the parameters and the body move in front of the body, so every
    // line of the body stays on its line.
    String breaks =
        "\n"
            .repeat(
                (int)
                    parsed
                        .text()
                        .substring(parsed.start(lambda), parsed.start(lambda.getBody()))
                        .chars()
                        .filter(c -> c == '\n')
                        .count());
    String block =
        lambda.getBodyKind() == LambdaExpressionTree.BodyKind.STATEMENT
            ? breaks + body
            : returnType.equals("void")
                ? "{ " + breaks + body + "; }"
                : "{ return " + breaks + body + "; }";
    return "new "
        + targetName
        + "() { @Override "
        + methodAnnotations
        + "public "
        + returnType
        + " "
        + descriptor.getSimpleName()
        + "("
        + String.join(", ", params)
        + ")"
        + (thrown.isEmpty() ? "" : " throws " + String.join(", ", thrown))
        + " "
        + block
        + " }";
  }

  /**
   * Returns the declaration annotations of {@code symbol} in source form, each followed by a space,
   * or null if one of them takes arguments or is a type-use annotation as well, which the source
   * form of the type already contains. The annotations that the anonymous class has anyway, {@code
   * Override}, or that the scopes of the lambda and the interface are compared by, {@code
   * NullMarked} and {@code NullUnmarked}, are left out.
   */
  private static @Nullable String declarationAnnotations(Symbol symbol) {
    StringBuilder result = new StringBuilder();
    for (Attribute.Compound annotation : symbol.getDeclarationAttributes()) {
      Element type = annotation.getAnnotationType().asElement();
      if (Set.of("Override", "NullMarked", "NullUnmarked")
          .contains(type.getSimpleName().toString())) {
        continue;
      }
      Target target = type.getAnnotation(Target.class);
      if (!annotation.getElementValues().isEmpty()
          || (target != null && List.of(target.value()).contains(ElementType.TYPE_USE))) {
        return null;
      }
      result.append('@').append(type).append(' ');
    }
    return result.toString();
  }

  /** Returns whether {@code type}, or a type that encloses it, is or contains a type variable. */
  private static boolean mentionsTypeVariable(Type type) {
    if (type.getKind() == TypeKind.TYPEVAR) {
      return true;
    }
    if (type instanceof Type.ArrayType array) {
      return mentionsTypeVariable(array.elemtype);
    }
    if (type instanceof Type.WildcardType wildcard) {
      return wildcard.type != null && mentionsTypeVariable(wildcard.type);
    }
    return type.allparams().stream().anyMatch(AttributedRelations::mentionsTypeVariable);
  }

  /**
   * Returns how {@code type} is written in source, with its type annotations, or null if it has no
   * source form outside its scope.
   */
  private static @Nullable String sourceName(Type type) {
    // javac prints a type-use annotation in source form, such as
    // java.util.List<java.lang.@org.jspecify.annotations.Nullable String>, so it stays.
    String s = type.toString();
    if (s.contains("capture#")
        || s.contains("&")
        || s.contains("<any>")
        || s.contains("<anonymous")) {
      return null;
    }
    if (type.getKind() == TypeKind.DECLARED) {
      Element e = type.asElement();
      if (e.getKind() == ElementKind.CLASS
          && ((TypeElement) e).getNestingKind() == NestingKind.LOCAL) {
        return null;
      }
    }
    return s;
  }
}
