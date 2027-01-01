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

import com.google.common.collect.ArrayListMultimap;
import com.google.common.collect.HashMultimap;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.Iterables;
import com.google.common.collect.ListMultimap;
import com.google.common.collect.SetMultimap;
import com.sun.source.tree.AssignmentTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.CompoundAssignmentTree;
import com.sun.source.tree.ExpressionStatementTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.LambdaExpressionTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.PrimitiveTypeTree;
import com.sun.source.tree.ReturnTree;
import com.sun.source.tree.StatementTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.TreeScanner;
import com.sun.tools.javac.code.Flags;
import com.sun.tools.javac.tree.JCTree;
import com.sun.tools.javac.tree.TreeInfo;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import javax.lang.model.type.TypeKind;
import org.jspecify.annotations.Nullable;

/**
 * Reads seeds out of the NullAway test sources.
 *
 * <p>Each expression statement, and each lambda body that is an expression, becomes one seed if its
 * call chain adds compilation units. The seed holds one {@link Source} per {@code addSourceLines}
 * call. The first argument of the call names the path, and the rest are joined with newlines into
 * the text, as {@code CompilationTestHelper} joins them; a call with the path alone adds an empty
 * unit. A chain without a call of {@code doTest} is a seed too, of the units it adds.
 *
 * <p>A chain that starts with a call of a method the same file declares, such as {@code
 * helper().addSourceLines(..)}, also holds the units that method adds, ahead of its own. The method
 * is found by its name and number of parameters. A chain that a method returns is left to the
 * callers of the method.
 *
 * <p>A chain is skipped, and listed in {@link Extraction#skipped}, if the units it adds cannot all
 * be read from the file. Each argument of {@code addSourceLines} must be a string literal, a text
 * block, or a name that every declaration in the file initializes with the same one and that no
 * statement assigns. Each call that adds units must be a link of the chain, or stand in an argument
 * of a method of the file, or in the chain such a method returns. A chain that has {@code
 * addSourceFile} as a link is always skipped. A chain is also skipped if its result is stored in a
 * variable, or if an earlier statement of its method may have added units to the same {@code
 * CompilationTestHelper}: one that stores such a chain, that adds units without a call of {@code
 * doTest}, or that calls a {@code void} method of the file that adds units.
 *
 * <p>Units added in any other way are neither read nor listed, and the seed of a test that adds
 * some of its units so lacks them. Such units are those added by a method of another file, which
 * includes an inherited {@code addSourceLines} or {@code addSourceFile} called without a qualifier,
 * by a method reference, or by a chain in a statement of another kind, such as a condition or the
 * {@code return} of a block lambda. A chain in a constructor or a set-up method is a seed of its
 * own, and the seeds of the tests lack its units.
 *
 * <p>A seed is named after its test file and test method, such as {@code
 * NullAwayCoreTests.java#testFoo}, and the second and later chains in one method get {@code [2]},
 * {@code [3]}, and so on. The name holds no line number, so editing other tests in the file leaves
 * it, and every finding keyed by it, unchanged.
 */
final class SeedExtractor {

  private static final String ADD_SOURCE_LINES = "addSourceLines";

  /** The method that adds a unit from a resource, whose text the extractor does not read. */
  private static final String ADD_SOURCE_FILE = "addSourceFile";

  private SeedExtractor() {}

  /**
   * The seeds of a test source tree.
   *
   * @param seeds the seeds, in path order
   * @param skipped the test file and test method of each chain that is skipped
   */
  record Extraction(ImmutableList<Seed> seeds, ImmutableList<String> skipped) {}

  /** Extracts the seeds of every {@code .java} file under {@code testRoot}. */
  static Extraction extract(Path testRoot) throws IOException {
    ImmutableList.Builder<Seed> seeds = ImmutableList.builder();
    ImmutableList.Builder<String> skipped = ImmutableList.builder();
    List<Path> files;
    try (Stream<Path> walk = Files.walk(testRoot)) {
      files = walk.filter(p -> p.toString().endsWith(".java")).sorted().toList();
    }
    for (Path file : files) {
      String text = Files.readString(file);
      if (!text.contains(ADD_SOURCE_LINES)) {
        continue;
      }
      String fileName = file.getFileName().toString();
      CompilationUnitTree unit = ParsedUnit.parse(new Source(fileName, text)).unit();
      Declarations declarations = new Declarations();
      declarations.scan(unit, null);
      declarations.findAdding();
      new ChainScanner(fileName, declarations, seeds, skipped).scan(unit, null);
    }
    return new Extraction(seeds.build(), skipped.build());
  }

  /** Collects what a chain may refer to in its own file. */
  private static final class Declarations extends TreeScanner<Void, Void> {
    final ListMultimap<String, MethodTree> methods = ArrayListMultimap.create();

    /** The methods of the file that call a method adding units, directly or through others. */
    final Set<MethodTree> adding = new HashSet<>();

    /** The values that the variables of a given name get, empty for one that is no literal. */
    final SetMultimap<String, Optional<String>> strings = HashMultimap.create();

    final Set<String> classes = new HashSet<>();

    @Override
    public Void visitClass(ClassTree tree, Void unused) {
      classes.add(tree.getSimpleName().toString());
      return super.visitClass(tree, null);
    }

    @Override
    public Void visitMethod(MethodTree tree, Void unused) {
      methods.put(tree.getName().toString(), tree);
      return super.visitMethod(tree, null);
    }

    @Override
    public Void visitVariable(VariableTree tree, Void unused) {
      strings.put(tree.getName().toString(), literal(tree.getInitializer()));
      return super.visitVariable(tree, null);
    }

    @Override
    public Void visitAssignment(AssignmentTree tree, Void unused) {
      assigned(tree.getVariable());
      return super.visitAssignment(tree, null);
    }

    @Override
    public Void visitCompoundAssignment(CompoundAssignmentTree tree, Void unused) {
      assigned(tree.getVariable());
      return super.visitCompoundAssignment(tree, null);
    }

    private void assigned(ExpressionTree variable) {
      if (variable instanceof IdentifierTree name) {
        strings.put(name.getName().toString(), Optional.empty());
      } else if (variable instanceof MemberSelectTree select) {
        strings.put(select.getIdentifier().toString(), Optional.empty());
      }
    }

    /** Fills {@link #adding}, once every method of the file is known. */
    void findAdding() {
      boolean grown = true;
      while (grown) {
        grown = false;
        for (MethodTree method : methods.values()) {
          grown |= callsAddingIn(method, true) > 0 && adding.add(method);
        }
      }
    }

    /**
     * Returns the methods of this file that {@code call} may call, by name and number of arguments
     * whatever its qualifier, and that may add units.
     */
    ImmutableList<MethodTree> addingMethods(MethodInvocationTree call) {
      int arguments = call.getArguments().size();
      return methods.get(nameOf(call)).stream()
          .filter(adding::contains)
          .filter(method -> {
            List<? extends VariableTree> parameters = method.getParameters();
            return parameters.size() == arguments
                || (!parameters.isEmpty()
                    && arguments >= parameters.size() - 1
                    && (((JCTree.JCVariableDecl) Iterables.getLast(parameters)).mods.flags
                            & Flags.VARARGS)
                        != 0);
          })
          .collect(ImmutableList.toImmutableList());
    }

    /** Returns the simple name of the method {@code call} calls. */
    private static String nameOf(MethodInvocationTree call) {
      return TreeInfo.name((JCTree) call.getMethodSelect()).toString();
    }

    /**
     * Returns how many calls in {@code tree} may add units.
     *
     * @param nested whether to count the calls in lambdas and classes inside {@code tree} too
     */
    int callsAddingIn(Tree tree, boolean nested) {
      int[] calls = {0};
      new TreeScanner<Void, Void>() {
        @Override
        public Void visitMethodInvocation(MethodInvocationTree call, Void unused) {
          String name = nameOf(call);
          if (name.equals(ADD_SOURCE_LINES)
              || name.equals(ADD_SOURCE_FILE)
              || !addingMethods(call).isEmpty()) {
            calls[0]++;
          }
          return super.visitMethodInvocation(call, null);
        }

        @Override
        public Void visitLambdaExpression(LambdaExpressionTree lambda, Void unused) {
          return nested ? super.visitLambdaExpression(lambda, null) : null;
        }

        @Override
        public Void visitClass(ClassTree type, Void unused) {
          return nested ? super.visitClass(type, null) : null;
        }
      }.scan(tree, null);
      return calls[0];
    }
  }

  /** Returns the value of {@code expression} if it is a string literal or a text block. */
  private static Optional<String> literal(@Nullable ExpressionTree expression) {
    return expression instanceof LiteralTree literal && literal.getValue() instanceof String s
        ? Optional.of(s)
        : Optional.empty();
  }

  /** Collects one seed per chain whose units can be read. */
  private static final class ChainScanner extends TreeScanner<Void, Void> {
    private final String fileName;
    private final Declarations declarations;
    private final ImmutableList.Builder<Seed> seeds;
    private final ImmutableList.Builder<String> skipped;
    private final Map<String, Integer> chainsPerMethod = new HashMap<>();
    private String methodName = "<init>";

    /**
     * Whether an earlier statement of the current method may have left units in a {@code
     * CompilationTestHelper} that a later chain adds to.
     */
    private boolean unitsAddedApart;

    ChainScanner(
        String fileName,
        Declarations declarations,
        ImmutableList.Builder<Seed> seeds,
        ImmutableList.Builder<String> skipped) {
      this.fileName = fileName;
      this.declarations = declarations;
      this.seeds = seeds;
      this.skipped = skipped;
    }

    @Override
    public Void visitMethod(MethodTree tree, Void unused) {
      String enclosing = methodName;
      boolean enclosingApart = unitsAddedApart;
      methodName = tree.getName().toString();
      unitsAddedApart = false;
      try {
        return super.visitMethod(tree, null);
      } finally {
        methodName = enclosing;
        unitsAddedApart = enclosingApart;
      }
    }

    @Override
    public Void visitExpressionStatement(ExpressionStatementTree tree, Void unused) {
      if (!(tree.getExpression() instanceof AssignmentTree)) {
        chain(tree.getExpression());
      }
      return super.visitExpressionStatement(tree, null);
    }

    @Override
    public Void visitLambdaExpression(LambdaExpressionTree tree, Void unused) {
      if (tree.getBody() instanceof ExpressionTree body) {
        chain(body);
      }
      return super.visitLambdaExpression(tree, null);
    }

    @Override
    public Void visitVariable(VariableTree tree, Void unused) {
      stored(tree.getInitializer());
      return super.visitVariable(tree, null);
    }

    @Override
    public Void visitAssignment(AssignmentTree tree, Void unused) {
      stored(tree.getExpression());
      return super.visitAssignment(tree, null);
    }

    /** Adds the seed of the chain {@code expression}, or lists it, if it adds units. */
    private void chain(ExpressionTree expression) {
      String name = fileName + "#" + methodName;
      ImmutableList<Source> sources = sourcesOf(expression, new HashSet<>());
      if (sources == null || (unitsAddedApart && !sources.isEmpty())) {
        skipped.add(name);
      } else if (!sources.isEmpty()) {
        int ordinal = chainsPerMethod.merge(name, 1, Integer::sum);
        seeds.add(new Seed(ordinal == 1 ? name : name + "[" + ordinal + "]", sources));
      }
      if (expression instanceof MethodInvocationTree call) {
        boolean compiled =
            call.getMethodSelect() instanceof MemberSelectTree select
                && select.getIdentifier().contentEquals("doTest");
        unitsAddedApart |= !compiled && (sources == null || !sources.isEmpty());
        unitsAddedApart |= declarations.addingMethods(call).stream().anyMatch(ChainScanner::isVoid);
      }
    }

    /** Lists the chain {@code value}, which a variable gets, if it adds units. */
    private void stored(@Nullable ExpressionTree value) {
      if (value == null) {
        return;
      }
      ImmutableList<Source> sources = sourcesOf(value, new HashSet<>());
      if (sources == null || !sources.isEmpty()) {
        unitsAddedApart = true;
        skipped.add(fileName + "#" + methodName);
      }
    }

    private static boolean isVoid(MethodTree method) {
      return method.getReturnType() instanceof PrimitiveTypeTree type
          && type.getPrimitiveTypeKind() == TypeKind.VOID;
    }

    /**
     * Returns the units the chain ending in {@code expression} adds, in the order it adds them, or
     * null if they cannot all be read.
     *
     * @param entered the methods whose returned chain is being read, which a recursive helper would
     *     otherwise enter again
     */
    private @Nullable ImmutableList<Source> sourcesOf(
        ExpressionTree expression, Set<MethodTree> entered) {
      // A lambda runs its own chains, which are seeds of their own.
      if (declarations.callsAddingIn(expression, false) == 0) {
        return ImmutableList.of();
      }
      if (!(expression instanceof MethodInvocationTree call)) {
        return null;
      }
      if (isOfThisFile(call)) {
        return addedBy(call, entered);
      }
      if (!(call.getMethodSelect() instanceof MemberSelectTree select)) {
        return null;
      }
      ImmutableList<Source> before = sourcesOf(select.getExpression(), entered);
      if (before == null) {
        return null;
      }
      if (!select.getIdentifier().contentEquals(ADD_SOURCE_LINES)) {
        boolean onlyBefore =
            declarations.callsAddingIn(select.getExpression(), false)
                == declarations.callsAddingIn(call, false);
        return onlyBefore ? before : null;
      }
      Source added = sourceOf(call.getArguments());
      return added == null
          ? null
          : ImmutableList.<Source>builder().addAll(before).add(added).build();
    }

    /**
     * Returns the units added by {@code call} of a method of this file: those of its arguments, one
     * of which may be the chain so far, and then those of the chain the method returns. Returns
     * null if they cannot all be read.
     */
    private @Nullable ImmutableList<Source> addedBy(
        MethodInvocationTree call, Set<MethodTree> entered) {
      ImmutableList.Builder<Source> result = ImmutableList.builder();
      for (ExpressionTree argument : call.getArguments()) {
        ImmutableList<Source> added = sourcesOf(argument, entered);
        if (added == null) {
          return null;
        }
        result.addAll(added);
      }
      ImmutableList<Source> given = result.build();
      ImmutableList<MethodTree> adding = declarations.addingMethods(call);
      if (adding.stream().allMatch(ChainScanner::isVoid)) {
        // The chains of a void method are statements of its own.
        return adding.isEmpty() || given.isEmpty() ? given : null;
      }
      MethodTree method = adding.get(0);
      List<? extends StatementTree> body = method.getBody().getStatements();
      if (adding.size() > 1
          || !(Iterables.getLast(body) instanceof ReturnTree last)
          || declarations.callsAddingIn(last, false) != declarations.callsAddingIn(method, true)
          || !entered.add(method)) {
        return null;
      }
      ImmutableList<Source> returned = sourcesOf(last.getExpression(), entered);
      entered.remove(method);
      return returned == null ? null : result.addAll(returned).build();
    }

    /**
     * Returns whether {@code call} calls a method unqualified, or through {@code this} or a class
     * of this file.
     */
    private boolean isOfThisFile(MethodInvocationTree call) {
      return call.getMethodSelect() instanceof IdentifierTree
          || (call.getMethodSelect() instanceof MemberSelectTree select
              && select.getExpression() instanceof IdentifierTree qualifier
              && (qualifier.getName().contentEquals("this")
                  || declarations.classes.contains(qualifier.getName().toString())));
    }

    /** Returns the unit {@code addSourceLines(arguments)} adds, or null if it cannot be read. */
    private @Nullable Source sourceOf(List<? extends ExpressionTree> arguments) {
      List<String> strings = new ArrayList<>();
      for (ExpressionTree argument : arguments) {
        Optional<String> value = literal(argument);
        if (argument instanceof IdentifierTree name) {
          Set<Optional<String>> values = declarations.strings.get(name.getName().toString());
          value = values.size() == 1 ? Iterables.getOnlyElement(values) : Optional.empty();
        }
        if (value.isEmpty()) {
          return null;
        }
        strings.add(value.get());
      }
      return strings.isEmpty()
          ? null
          : new Source(strings.get(0), String.join("\n", strings.subList(1, strings.size())));
    }
  }
}
