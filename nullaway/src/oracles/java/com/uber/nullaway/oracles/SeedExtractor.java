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
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionStatementTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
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
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import javax.lang.model.type.TypeKind;
import org.jspecify.annotations.Nullable;

/**
 * Reads seeds out of the NullAway test sources.
 *
 * <p>Each expression statement whose call chain adds compilation units becomes one seed, holding
 * one {@link Source} per {@code addSourceLines} call. The first argument of the call names the
 * path, and the rest are joined with newlines into the text, as {@code CompilationTestHelper} joins
 * them; a call with the path alone adds an empty unit.
 *
 * <p>A chain that starts with a call of a method the same file declares, such as {@code
 * helper().addSourceLines(..)}, also holds the units that method adds, ahead of its own. A method
 * that the file does not declare is taken to add none.
 *
 * <p>A chain is skipped, and listed in {@link Extraction#skipped}, if the units it adds cannot all
 * be read from the file. Each argument of {@code addSourceLines} must be a string literal, a text
 * block, or the name of a variable of the file initialized with one. A chain is also skipped if an
 * earlier statement of its method calls a {@code void} method of the file that adds units, since
 * both may add to one {@code CompilationTestHelper}.
 *
 * <p>A seed is named after its test file and test method, such as {@code
 * NullAwayCoreTests.java#testFoo}, and the second and later chains in one method get {@code [2]},
 * {@code [3]}, and so on. The name holds no line number, so editing other tests in the file leaves
 * it, and every finding keyed by it, unchanged.
 */
final class SeedExtractor {

  private static final String ADD_SOURCE_LINES = "addSourceLines";

  private SeedExtractor() {}

  /**
   * The seeds of a test source tree.
   *
   * @param seeds the seeds, in path order
   * @param skipped the test file and test method of each chain whose units could not all be read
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
      new ChainScanner(fileName, declarations, seeds, skipped).scan(unit, null);
    }
    return new Extraction(seeds.build(), skipped.build());
  }

  /** Collects what a chain may refer to in its own file. */
  private static final class Declarations extends TreeScanner<Void, Void> {
    final ListMultimap<String, MethodTree> methods = ArrayListMultimap.create();

    /** The values of the initializers of the variables with a given name. */
    final SetMultimap<String, String> strings = HashMultimap.create();

    @Override
    public Void visitMethod(MethodTree tree, Void unused) {
      methods.put(tree.getName().toString(), tree);
      return super.visitMethod(tree, null);
    }

    @Override
    public Void visitVariable(VariableTree tree, Void unused) {
      if (tree.getInitializer() instanceof LiteralTree literal
          && literal.getValue() instanceof String s) {
        strings.put(tree.getName().toString(), s);
      }
      return super.visitVariable(tree, null);
    }
  }

  /** Collects one seed per chain whose units can be read. */
  private static final class ChainScanner extends TreeScanner<Void, Void> {
    private final String fileName;
    private final Declarations declarations;
    private final ImmutableList.Builder<Seed> seeds;
    private final ImmutableList.Builder<String> skipped;
    private final Map<String, Integer> chainsPerMethod = new HashMap<>();
    private String methodName = "<init>";

    /** Whether an earlier statement of the current method called a void method that adds units. */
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
      String name = fileName + "#" + methodName;
      ImmutableList<Source> sources = sourcesOf(tree.getExpression(), new HashSet<>());
      if (sources == null || (unitsAddedApart && !sources.isEmpty())) {
        skipped.add(name);
      } else if (!sources.isEmpty()) {
        int ordinal = chainsPerMethod.merge(name, 1, Integer::sum);
        seeds.add(new Seed(ordinal == 1 ? name : name + "[" + ordinal + "]", sources));
      }
      if (tree.getExpression() instanceof MethodInvocationTree call
          && call.getMethodSelect() instanceof IdentifierTree method) {
        unitsAddedApart |=
            declarations.methods.get(method.getName().toString()).stream()
                .anyMatch(m -> isVoid(m) && callsAddingIn(m) > 0);
      }
      return super.visitExpressionStatement(tree, null);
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
      if (!(expression instanceof MethodInvocationTree call)) {
        return ImmutableList.of();
      }
      if (call.getMethodSelect() instanceof IdentifierTree method) {
        return addedBy(method.getName().toString(), call.getArguments(), entered);
      }
      if (!(call.getMethodSelect() instanceof MemberSelectTree select)) {
        return ImmutableList.of();
      }
      ImmutableList<Source> before = sourcesOf(select.getExpression(), entered);
      if (before == null || !select.getIdentifier().contentEquals(ADD_SOURCE_LINES)) {
        return before;
      }
      Source added = sourceOf(call.getArguments());
      return added == null
          ? null
          : ImmutableList.<Source>builder().addAll(before).add(added).build();
    }

    /**
     * Returns the units added by a call of the method {@code name} of this file: those of its
     * arguments, one of which may be the chain so far, and then those of the chain it returns.
     */
    private @Nullable ImmutableList<Source> addedBy(
        String name, List<? extends ExpressionTree> arguments, Set<MethodTree> entered) {
      ImmutableList.Builder<Source> result = ImmutableList.builder();
      for (ExpressionTree argument : arguments) {
        ImmutableList<Source> added = sourcesOf(argument, entered);
        if (added == null) {
          return null;
        }
        result.addAll(added);
      }
      for (MethodTree method : declarations.methods.get(name)) {
        // The chains of a void method are statements of its own.
        if (method.getParameters().size() != arguments.size()
            || isVoid(method)
            || callsAddingIn(method) == 0) {
          continue;
        }
        List<? extends StatementTree> body = method.getBody().getStatements();
        if (!(Iterables.getLast(body) instanceof ReturnTree last)
            || callsAddingIn(last) != callsAddingIn(method)
            || !entered.add(method)) {
          return null;
        }
        ImmutableList<Source> returned = sourcesOf(last.getExpression(), entered);
        entered.remove(method);
        if (returned == null) {
          return null;
        }
        result.addAll(returned);
      }
      return result.build();
    }

    /**
     * Returns how many calls in {@code tree} may add units: of {@code addSourceLines}, and of a
     * method of this file.
     */
    private int callsAddingIn(Tree tree) {
      int[] calls = {0};
      new TreeScanner<Void, Void>() {
        @Override
        public Void visitMethodInvocation(MethodInvocationTree call, Void unused) {
          if (call.getMethodSelect() instanceof MemberSelectTree select
              ? select.getIdentifier().contentEquals(ADD_SOURCE_LINES)
              : call.getMethodSelect() instanceof IdentifierTree method
                  && declarations.methods.containsKey(method.getName().toString())) {
            calls[0]++;
          }
          return super.visitMethodInvocation(call, null);
        }
      }.scan(tree, null);
      return calls[0];
    }

    /** Returns the unit {@code addSourceLines(arguments)} adds, or null if it cannot be read. */
    private @Nullable Source sourceOf(List<? extends ExpressionTree> arguments) {
      List<String> strings = new ArrayList<>();
      for (ExpressionTree argument : arguments) {
        if (argument instanceof LiteralTree literal && literal.getValue() instanceof String s) {
          strings.add(s);
        } else if (argument instanceof IdentifierTree name
            && declarations.strings.get(name.getName().toString()).size() == 1) {
          strings.add(
              Iterables.getOnlyElement(declarations.strings.get(name.getName().toString())));
        } else {
          return null;
        }
      }
      return strings.isEmpty()
          ? null
          : new Source(strings.get(0), String.join("\n", strings.subList(1, strings.size())));
    }
  }
}
