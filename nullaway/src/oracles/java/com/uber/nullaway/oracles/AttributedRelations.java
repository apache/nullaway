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
import com.sun.source.tree.ArrayAccessTree;
import com.sun.source.tree.AssignmentTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.DoWhileLoopTree;
import com.sun.source.tree.EnhancedForLoopTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.ForLoopTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.tree.LambdaExpressionTree;
import com.sun.source.tree.MemberReferenceTree;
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
import com.sun.source.tree.TryTree;
import com.sun.source.tree.TypeCastTree;
import com.sun.source.tree.VariableTree;
import com.sun.source.tree.WhileLoopTree;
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
import com.sun.tools.javac.tree.TreeInfo;
import com.uber.nullaway.oracles.Relation.Change;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.annotation.ElementType;
import java.lang.annotation.Target;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.Name;
import javax.lang.model.element.NestingKind;
import javax.lang.model.element.PackageElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.TypeParameterElement;
import javax.lang.model.element.VariableElement;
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
                  TreePath path = pathToRewrite(parsed, getCurrentPath(), e);
                  if (path == null) {
                    return;
                  }
                  switch (path.getLeaf().getKind()) {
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
   * The unit that declares the method {@code oracles__.Id__.id__}, added to every variant of {@link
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
   * from the argument, and also from the target type where the call is itself an argument, a
   * returned expression, or an assigned value. Elsewhere, such as at a receiver, the call has the
   * nullness of {@code e} at that point, the facts dataflow knows about {@code e} included.
   *
   * <p>The relation wraps the expression of a {@code return} statement, a variable initializer, the
   * right side of an assignment, an argument of a method or constructor call, and the receiver of a
   * method call of type {@code void} or of a method call or field access of a primitive type. It
   * does not test the receiver of a call or a field access that yields a reference: NullAway
   * refines such a result through facts it keys on the receiver, such as {@code map.get(k)} after
   * {@code map.containsKey(k)}, and {@code id__(map).get(k)} matches none of them.
   *
   * <p>A dereference or a null check of {@code id__(e)}, unlike one of {@code e}, teaches NullAway
   * nothing about {@code e}. So a receiver or an argument stays as it is where NullAway may read
   * that fact later:
   *
   * <ul>
   *   <li>A field is never wrapped there, since a contract annotation, a constructor, or an
   *       initializer may read its nullness where no code names it. A lost warning about a field
   *       that is dereferenced or passed therefore goes unseen.
   *   <li>A variable or the result of a call is wrapped only if the same method, constructor,
   *       initializer, or field declaration does not name the variable or the called method again:
   *       after the expression, or anywhere in a loop around it that does not declare the variable
   *       anew in each iteration.
   * </ul>
   *
   * <p>The relation also leaves out what NullAway recognizes by its form: {@code this}, also under
   * a cast; the receiver of a method annotated {@code @RequiresNonNull} or {@code @EnsuresNonNull};
   * a receiver or an argument that holds a function, such as a filtered stream; the first argument
   * of an instance method of {@code Map}, the arguments of a method named {@code filter} or {@code
   * takeWhile}, and those of {@code castToNonNull}, each with all it contains; and a {@code
   * valueOf} call as an argument.
   *
   * <p>In every position it leaves out:
   *
   * <ul>
   *   <li>an expression of a primitive type, whose boxing would add a nullness of its own, and an
   *       initializer or assigned value of a variable or array element of a primitive type, since
   *       unboxing {@code e} teaches NullAway that {@code e} is non-null;
   *   <li>a lambda, a method reference, a conditional or switch expression, an array initializer, a
   *       call that infers its own type arguments, and a diamond, which take their type from the
   *       target that {@code id__} replaces;
   *   <li>{@code null}, a constant, and a type or package name;
   *   <li>an annotation value and the qualifier of {@code super}, where Java allows no method call;
   *   <li>all that a {@code try} statement contains, since the call can throw where {@code e}
   *       cannot, and a {@code catch} or a {@code finally} then sees the values from before it; and
   *   <li>an expression that spans several lines, and a returned or assigned value that starts on a
   *       later line than its {@code return}, its {@code =}, or the variable it initializes, since
   *       the call could move a warning from one of these lines to another.
   * </ul>
   *
   * <p>Where NullAway infers {@code X} from the target, it reports a nullable {@code e} at the
   * argument of {@code id__}, or as an inference failure, in place of the warning the target gave
   * on {@code e}. So only the lines that carry a warning are compared, and a line that loses one of
   * two warnings counts as agreement. Where that target is non-null, NullAway takes the result of
   * the call as non-null, whether or not it warns at the call, so a later warning about the same
   * value, such as at {@code m.get(k).hashCode()} after {@code m.put(k, e)}, is lost.
   *
   * <p>The relation applies only where NullAway runs in JSpecify mode. Elsewhere it does not infer
   * the type argument of a generic call, and {@code id__(e)} is non-null whatever {@code e} is.
   */
  static final Relation GENERIC_IDENTITY =
      new GenericIdentity(
          new Attributed(
              "generic-identity",
              (unit, parsed, trees, types, changes) ->
                  new IdentityWrapper(
                          unit, parsed, trees, types, namings(parsed, trees, types), changes)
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
      return side.equals("left") ? "lost through the generic call" : "added by the generic call";
    }
  }

  /**
   * Returns the positions at which {@code parsed} names each variable, field, and method, by its
   * {@link #factKey}: the ends of the identifiers and member selections that refer to it.
   */
  private static Map<Object, NavigableSet<Integer>> namings(
      ParsedUnit parsed, Trees trees, Types types) {
    Map<Object, NavigableSet<Integer>> result = new HashMap<>();
    new TreePathScanner<Void, Void>() {
      private void record(Tree t) {
        Element element = trees.getElement(getCurrentPath());
        if (element instanceof VariableElement || element instanceof ExecutableElement) {
          result.computeIfAbsent(factKey(element, types), e -> new TreeSet<>()).add(parsed.end(t));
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
    }.scan(parsed.unit(), null);
    return result;
  }

  /**
   * Returns what NullAway keys a fact about {@code element} on: the element itself, or for an
   * instance method of a {@code Map} its name, since {@code HashMap.get} and {@code Map.get} read
   * one fact.
   */
  private static Object factKey(Element element, Types types) {
    return isMapMethod(element, types) ? element.getSimpleName() : element;
  }

  /** Returns whether {@code element} is an instance method of a {@code Map}. */
  private static boolean isMapMethod(Element element, Types types) {
    return element.getKind() == ElementKind.METHOD
        && !element.getModifiers().contains(Modifier.STATIC)
        && types.closure(((Symbol) element).owner.type).stream()
            .anyMatch(t -> t.tsym.getQualifiedName().contentEquals("java.util.Map"));
  }

  /** Adds the changes of {@link #GENERIC_IDENTITY} for one unit. */
  private static final class IdentityWrapper extends TreePathScanner<Void, Void> {
    private final int unit;
    private final ParsedUnit parsed;
    private final Trees trees;
    private final Types types;
    private final Map<Object, NavigableSet<Integer>> namings;
    private final List<Change> changes;

    IdentityWrapper(
        int unit,
        ParsedUnit parsed,
        Trees trees,
        Types types,
        Map<Object, NavigableSet<Integer>> namings,
        List<Change> changes) {
      this.unit = unit;
      this.parsed = parsed;
      this.trees = trees;
      this.types = types;
      this.namings = namings;
      this.changes = changes;
    }

    /**
     * Wraps {@code e}, a receiver or an argument and a child of the tree at {@code parent}, unless
     * NullAway may read a fact that the call or the field access gives it about {@code e}, or a
     * function that {@code e} holds.
     */
    private void wrapUse(TreePath parent, ExpressionTree e) {
      if (!holdsFunction(e) && !isReadAgain(new TreePath(parent, e))) {
        wrapValue(parent, e);
      }
    }

    /**
     * Returns whether {@code e} is a function or takes one, itself or in the chain of calls it
     * ends. NullAway's handlers for streams look for the function, and for the {@code filter}
     * before it, in the source of the chain.
     */
    private static boolean holdsFunction(ExpressionTree e) {
      ExpressionTree value = withoutCasts(e);
      if (value instanceof MethodInvocationTree call) {
        return call.getArguments().stream().anyMatch(IdentityWrapper::holdsFunction)
            || (call.getMethodSelect() instanceof MemberSelectTree select
                && holdsFunction(select.getExpression()));
      }
      return value instanceof LambdaExpressionTree
          || value instanceof MemberReferenceTree
          || (value instanceof NewClassTree newClass
              && newClass.getClassBody() != null
              && newClass.getClassBody().getMembers().stream()
                  .anyMatch(m -> m instanceof MethodTree method && method.getReturnType() != null));
    }

    /**
     * Returns whether NullAway may later read a fact about the expression at {@code path} that it
     * learns where the expression is used as a receiver or an argument. That holds for every field,
     * since a contract annotation, a constructor, or an initializer may read its nullness where no
     * code names it. It holds for a variable or a call if the innermost member around the
     * expression, with the classes nested in that member, names the variable or the method again:
     * after the expression, or before it in a loop that runs both.
     */
    private boolean isReadAgain(TreePath path) {
      Tree use = path.getLeaf();
      TreePath read = path;
      for (Tree next = operand(use); next != null; next = operand(next)) {
        read = new TreePath(read, next);
      }
      Element element = trees.getElement(read);
      NavigableSet<Integer> named = element == null ? null : namings.get(factKey(element, types));
      if (named == null) {
        return false;
      }
      if (element.getKind().isField()) {
        return true;
      }
      for (TreePath p = path; p.getParentPath() != null; p = p.getParentPath()) {
        Tree tree = p.getLeaf();
        Tree repeated = repeatedPart(tree);
        if (repeated != null
            && !(element instanceof Symbol.VarSymbol local && local.pos >= parsed.start(repeated))
            && !named.subSet(parsed.start(tree), parsed.start(use)).isEmpty()) {
          return true;
        }
        if (p.getParentPath().getLeaf() instanceof ClassTree) {
          Integer next = named.higher(parsed.end(use));
          return next != null && next <= parsed.end(tree);
        }
      }
      return false;
    }

    /**
     * Returns the part of {@code t} that names what {@code t} reads, if {@code t} only converts it,
     * assigns it, or takes an element of it, or null for any other tree.
     */
    private static @Nullable Tree operand(Tree t) {
      if (t instanceof ParenthesizedTree parens) {
        return parens.getExpression();
      }
      if (t instanceof TypeCastTree cast) {
        return cast.getExpression();
      }
      if (t instanceof AssignmentTree assignment) {
        return assignment.getVariable();
      }
      if (t instanceof ArrayAccessTree access) {
        return access.getExpression();
      }
      return null;
    }

    /**
     * Returns the part of {@code t} whose variables are new in each iteration if {@code t} is a
     * loop, or null for any other tree. It is the body, and for an enhanced {@code for} it starts
     * at the variable of the loop.
     */
    private static @Nullable Tree repeatedPart(Tree t) {
      if (t instanceof ForLoopTree loop) {
        return loop.getStatement();
      }
      if (t instanceof EnhancedForLoopTree loop) {
        return loop.getVariable();
      }
      if (t instanceof WhileLoopTree loop) {
        return loop.getStatement();
      }
      if (t instanceof DoWhileLoopTree loop) {
        return loop.getStatement();
      }
      return null;
    }

    /** Returns {@code e} without the parentheses and casts around it. */
    private static ExpressionTree withoutCasts(ExpressionTree e) {
      ExpressionTree result = e;
      while (true) {
        if (result instanceof ParenthesizedTree parens) {
          result = parens.getExpression();
        } else if (result instanceof TypeCastTree cast) {
          result = cast.getExpression();
        } else {
          return result;
        }
      }
    }

    /**
     * Wraps {@code e}, the value that the current tree returns or assigns, unless the tree assigns
     * it to a variable or array element of a primitive type, or {@code e} starts on a later line
     * than the position javac gives a diagnostic about the current tree.
     */
    private void wrapValue(@Nullable ExpressionTree e) {
      JCTree current = (JCTree) getCurrentPath().getLeaf();
      int reported = current.pos;
      if (e != null
          && (current.type == null || !current.type.isPrimitive())
          && parsed.start(e) >= reported
          && !parsed.text().substring(reported, parsed.start(e)).contains("\n")) {
        wrapValue(getCurrentPath(), e);
      }
    }

    /**
     * Wraps {@code e}, a child of the tree at {@code parent}, unless {@link #GENERIC_IDENTITY}
     * leaves out an expression of its form in every position.
     */
    private void wrapValue(TreePath parent, @Nullable ExpressionTree e) {
      TreePath path = pathToRewrite(parsed, parent, e);
      if (path == null) {
        return;
      }
      ExpressionTree inner = (ExpressionTree) path.getLeaf();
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
      // A cast hides neither this nor the facts of a condition from NullAway.
      ExpressionTree value = withoutCasts(inner);
      if ((value instanceof IdentifierTree id && isKeyword(id.getName()))
          || (value instanceof MemberSelectTree select && isKeyword(select.getIdentifier()))) {
        return;
      }
      if (!isReference(inner)
          || (!isReference(value) && value.getKind() != Tree.Kind.NULL_LITERAL)) {
        return;
      }
      changes.add(
          Change.of(
              unit,
              new TextEdit(parsed.start(e), parsed.start(e), IDENTITY_CALL),
              new TextEdit(parsed.end(e), parsed.end(e), ")")));
    }

    /**
     * Returns whether {@code e} has a reference type and is neither a constant nor {@code null}.
     */
    private static boolean isReference(ExpressionTree e) {
      Type type = ((JCTree.JCExpression) e).type;
      return type != null
          && type.constValue() == null
          && !type.isErroneous()
          && !type.isPrimitiveOrVoid()
          && type.getKind() != TypeKind.NULL;
    }

    private static boolean isKeyword(Name name) {
      return name.contentEquals("this") || name.contentEquals("class");
    }

    /**
     * Returns whether the current tree, a call or a field access, has a primitive type or is a
     * {@code void} call, so that its result has no nullness that depends on its receiver.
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
        wrapUse(new TreePath(getCurrentPath(), select), select.getExpression());
      }
      scan(t.getMethodSelect(), null);
      List<? extends ExpressionTree> arguments =
          t.getArguments().stream().skip(argumentsToLeave(t)).toList();
      arguments.stream().filter(e -> !isBoxing(e)).forEach(e -> wrapUse(getCurrentPath(), e));
      return scan(arguments, null);
    }

    /**
     * Returns how many of the first arguments of {@code t}, the current tree, stay as they are,
     * with all they contain. They are the first argument of an instance method of {@code Map},
     * often the key by which NullAway tells one entry of the map from another; the arguments of a
     * method named {@code filter} or {@code takeWhile}, whose facts hold for the parameters of the
     * functions after it in a stream; and the arguments of {@code castToNonNull}.
     */
    private long argumentsToLeave(MethodInvocationTree t) {
      Element method = trees.getElement(getCurrentPath());
      if (method == null) {
        return 0;
      }
      return switch (method.getSimpleName().toString()) {
        case "castToNonNull", "filter", "takeWhile" -> t.getArguments().size();
        default -> isMapMethod(method, types) ? 1 : 0;
      };
    }

    /** Returns whether {@code e} calls a method named {@code valueOf}. */
    private static boolean isBoxing(ExpressionTree e) {
      return withoutCasts(e) instanceof MethodInvocationTree call
          && TreeInfo.name((JCTree) call.getMethodSelect()).contentEquals("valueOf");
    }

    /** Does not descend: an annotation value is an assignment that admits no method call. */
    @Override
    public Void visitAnnotation(AnnotationTree t, Void unused) {
      return null;
    }

    /**
     * Does not descend: {@code v = id__(e)} can throw where {@code v = e} cannot, such as for a
     * variable {@code e}, so the call would add a path on which a {@code catch} or a {@code
     * finally} sees the earlier value of {@code v}.
     */
    @Override
    public Void visitTry(TryTree t, Void unused) {
      return null;
    }

    @Override
    public Void visitNewClass(NewClassTree t, Void unused) {
      t.getArguments().forEach(e -> wrapUse(getCurrentPath(), e));
      return super.visitNewClass(t, null);
    }

    @Override
    public Void visitMemberSelect(MemberSelectTree t, Void unused) {
      Tree parent = getCurrentPath().getParentPath().getLeaf();
      boolean methodSelect =
          parent instanceof MethodInvocationTree call && call.getMethodSelect().equals(t);
      Element element = trees.getElement(getCurrentPath());
      if (!methodSelect
          && element != null
          && element.getKind() == ElementKind.FIELD
          && !element.getModifiers().contains(Modifier.STATIC)
          && yieldsNoReference()) {
        wrapUse(getCurrentPath(), t.getExpression());
      }
      return super.visitMemberSelect(t, null);
    }

    @Override
    public Void visitReturn(ReturnTree t, Void unused) {
      wrapValue(t.getExpression());
      return super.visitReturn(t, null);
    }

    @Override
    public Void visitVariable(VariableTree t, Void unused) {
      if ((((JCTree.JCVariableDecl) t).mods.flags & Flags.ENUM) == 0) {
        wrapValue(t.getInitializer());
      }
      return super.visitVariable(t, null);
    }

    @Override
    public Void visitAssignment(AssignmentTree t, Void unused) {
      wrapValue(t.getExpression());
      return super.visitAssignment(t, null);
    }
  }

  /**
   * Returns the path of {@code e}, a child of the tree at {@code parent}, without the parentheses
   * around it, or null if {@code e} is null, has no position in the source, or spans several lines,
   * where a rewrite could move a warning to another line. Parentheses leave a poly expression a
   * poly expression, so a relation decides by what they enclose.
   */
  private static @Nullable TreePath pathToRewrite(
      ParsedUnit parsed, TreePath parent, @Nullable ExpressionTree e) {
    if (e == null || parsed.start(e) < 0 || parsed.end(e) < 0 || parsed.textOf(e).contains("\n")) {
      return null;
    }
    TreePath path = new TreePath(parent, e);
    while (path.getLeaf() instanceof ParenthesizedTree parens) {
      path = new TreePath(path, parens.getExpression());
    }
    return path;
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
