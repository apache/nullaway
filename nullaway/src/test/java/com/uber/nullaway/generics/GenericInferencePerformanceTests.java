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

package com.uber.nullaway.generics;

import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static com.google.errorprone.BugPattern.SeverityLevel.SUGGESTION;
import static com.google.errorprone.matchers.Description.NO_MATCH;

import com.google.common.collect.ImmutableSet;
import com.google.errorprone.BugPattern;
import com.google.errorprone.CompilationTestHelper;
import com.google.errorprone.VisitorState;
import com.google.errorprone.bugpatterns.BugChecker;
import com.google.errorprone.matchers.Description;
import com.google.errorprone.util.ASTHelpers;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.ReturnTree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.tools.javac.code.Symbol;
import com.sun.tools.javac.code.Type;
import com.uber.nullaway.Config;
import com.uber.nullaway.LibraryModels.PolyNullLocation;
import com.uber.nullaway.NullAway;
import com.uber.nullaway.Nullness;
import com.uber.nullaway.handlers.Handler;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import javax.lang.model.element.Element;
import org.jspecify.annotations.Nullable;
import org.junit.Test;

/** Tests reuse of inference results and bounded work for nested dataflow queries. */
public class GenericInferencePerformanceTests {

  @Test
  public void nestedDataflowQueriesAvoidRepeatedEnclosingInference() {
    String expression = "\"leaf\"";
    for (int level = 0; level < 6; level++) {
      expression = "join(" + expression + ", " + expression + ")";
    }
    // Allow joint inference of each call's own subtree while rejecting repeated inference of the
    // entire balanced expression for each call.
    checkNestedCallInferenceWork(expression, 24);
  }

  @Test
  public void nestedDataflowQueriesAfterContradictionsAvoidRepeatedConstraintGeneration() {
    // Each call needs one lookup. Generating constraints again for every later call took 2,016
    // lookups for a chain of 63 calls.
    checkNestedCallInferenceWork("join(null, ".repeat(63) + "\"leaf\"" + ")".repeat(63), 2);
  }

  @Test
  public void repeatedQueriesReuseStandalonePolyNullInference() {
    CompilationTestHelper.newInstance(PolyNullInferenceWorkChecker.class, getClass())
        .setArgs(
            JSpecifyJavacConfig.withJSpecifyModeArgs(
                List.of("-XepOpt:NullAway:OnlyNullMarked=true")))
        .addSourceLines(
            "Test.java",
            """
            import java.util.Optional;
            import java.util.function.Function;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;

            @NullMarked
            class Test {
              static @Nullable String fallback() { return null; }
              static <T extends @Nullable Object> T consume(T seed, Function<T, T> use) {
                return use.apply(seed);
              }

              @Nullable String useFallback(Optional<String> optional) {
                return optional.orElseGet(Test::fallback);
              }

              @Nullable String useFallbackInsideLambda(Optional<String> optional, boolean choice) {
                return consume("seed", supplied -> {
                  var result = optional.orElseGet(Test::fallback);
                  return choice ? result : result;
                });
              }
            }
            """)
        .doTest();
  }

  @Test
  public void repeatedQueriesWalkAChainOfTypeVariableBoundsOnce() {
    CompilationTestHelper.newInstance(BoundWorkChecker.class, getClass())
        .setArgs(
            JSpecifyJavacConfig.withJSpecifyModeArgs(
                List.of("-XepOpt:NullAway:OnlyNullMarked=true")))
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<
                A extends @Nullable Object, B extends A, C extends B, D extends C, E extends D> {
              void nullableBounds(A a, B b, C c, D d, E e) {}
            }
            """)
        .doTest();
  }

  @Test
  public void repeatedQueriesExamineTheOriginOfEachTypeInAChainOnce() {
    CompilationTestHelper.newInstance(WrittenTypeWorkChecker.class, getClass())
        .setArgs(
            JSpecifyJavacConfig.withJSpecifyModeArgs(
                List.of("-XepOpt:NullAway:OnlyNullMarked=true")))
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            @NullMarked
            class Test {
              Test self() { return this; }
              void chains(Test t) {
                var a = t.self().self().self();
                var b = a.self().self();
                var c = b.self();
              }
            }
            """)
        .doTest();
  }

  @Test
  public void repeatedComparisonsWalkTheSupertypesOfAClassOnce() {
    CompilationTestHelper.newInstance(SupertypeWorkChecker.class, getClass())
        .setArgs(
            JSpecifyJavacConfig.withJSpecifyModeArgs(
                List.of("-XepOpt:NullAway:OnlyNullMarked=true")))
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            @NullMarked
            class Test {
              interface Root<E> {}
              static class Base<E> implements Root<E> {}
              static class Sub<E> extends Base<E> {}
              void parameters(Sub<String> a, Sub<Object> b, Base<String> c) {}
            }
            """)
        .doTest();
  }

  @Test(timeout = 30_000)
  public void aLoopOverNestedCallsWithTwoTypeVariablesVisitsEachCallOnce() {
    CompilationTestHelper.newInstance(NullAway.class, getClass())
        .setArgs(
            JSpecifyJavacConfig.withJSpecifyModeArgs(
                List.of(
                    "-XepOpt:NullAway:OnlyNullMarked=true",
                    "-XepOpt:NullAway:JSpecifyExperimental=true")))
        .addSourceLines(
            "Test.java",
            """
            import java.util.Map;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              static <K, V> Map<K, V> copy(Map<? extends K, ? extends V> map) {
                throw new UnsupportedOperationException();
              }
              void nestedCopies(T t) {
                if (t != null) {
                  for (var x : %s.values()) {
                    x.hashCode();
                  }
                }
              }
            }
            """
                .formatted("copy(".repeat(30) + "Map.of(t, t)" + ")".repeat(30)))
        .doTest();
  }

  /**
   * Checks the bound on executable-type lookups for an expression with 63 calls to {@code join}.
   */
  private void checkNestedCallInferenceWork(String expression, int maxLookupsPerCall) {
    CompilationTestHelper.newInstance(InferenceWorkChecker.class, getClass())
        .setArgs(
            JSpecifyJavacConfig.withJSpecifyModeArgs(
                List.of(
                    "-XepOpt:NullAway:OnlyNullMarked=true",
                    "-XepOpt:InferenceWorkChecker:MaxLookupsPerCall=" + maxLookupsPerCall)))
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            @NullMarked
            class Test {
              static <T> T join(T first, T second) { return first; }
              String nestedCalls() {
                return %s;
              }
            }
            """
                .formatted(expression))
        .doTest();
  }

  /** Counts executable-type modeling while exercising the return-nullness API used by dataflow. */
  @BugPattern(summary = "Checks bounded generic inference work", severity = SUGGESTION)
  public static final class InferenceWorkChecker extends BugChecker
      implements BugChecker.MethodTreeMatcher {

    /** Queries calls in evaluation order without caching provisional dataflow inference results. */
    @Override
    public Description matchMethod(MethodTree tree, VisitorState state) {
      if (!tree.getName().contentEquals("nestedCalls")) {
        return NO_MATCH;
      }
      NullAway analysis = new NullAway(state.errorProneOptions().getFlags());
      AtomicInteger executableTypes = new AtomicInteger();
      Handler handler =
          new Handler() {
            @Override
            public Type.MethodType onOverrideMethodType(
                Symbol.MethodSymbol method,
                Type.MethodType methodType,
                VisitorState state,
                @Nullable MethodInvocationTree invocation) {
              if (method.getSimpleName().contentEquals("join")
                  && methodType.getReturnType() instanceof Type.TypeVar) {
                executableTypes.incrementAndGet();
              }
              return methodType;
            }
          };
      GenericsChecks checks = new GenericsChecks(analysis, analysis.getConfig(), handler);
      DataflowQueryScanner scanner = new DataflowQueryScanner(checks, state);
      scanner.scan(state.getPath(), null);
      assertThat(scanner.calls).isEqualTo(63);
      int maxLookupsPerCall =
          state
              .errorProneOptions()
              .getFlags()
              .getInteger("InferenceWorkChecker:MaxLookupsPerCall")
              .orElseThrow();
      assertThat(executableTypes.get()).isAtMost(maxLookupsPerCall * scanner.calls);
      assertThat(executableTypes.get()).isAtLeast(scanner.calls);
      return NO_MATCH;
    }
  }

  /**
   * Counts the links that queries about the bounds of type variables visit through {@link
   * Handler#onOverrideClassTypeVariableUpperBound}.
   */
  @BugPattern(summary = "Checks reuse of the nullness of bounds", severity = SUGGESTION)
  public static final class BoundWorkChecker extends BugChecker
      implements BugChecker.MethodTreeMatcher {

    @Override
    public Description matchMethod(MethodTree tree, VisitorState state) {
      if (!tree.getName().contentEquals("nullableBounds")) {
        return NO_MATCH;
      }
      Config config = new NullAway(state.errorProneOptions().getFlags()).getConfig();
      Config otherConfig = new NullAway(state.errorProneOptions().getFlags()).getConfig();
      List<Element> typeVariables =
          tree.getParameters().stream()
              .map(parameter -> (Element) ASTHelpers.getType(parameter).asElement())
              .toList();
      AtomicInteger visitedLinks = new AtomicInteger();
      Handler handler = countingHandler(visitedLinks);
      checkVisitsPerLink("the first query", typeVariables, config, handler, visitedLinks, state);
      checkVisitsPerLink(
          "another configuration", typeVariables, otherConfig, handler, visitedLinks, state);
      checkVisitsPerLink(
          "another handler",
          typeVariables,
          otherConfig,
          countingHandler(visitedLinks),
          visitedLinks,
          state);
      return NO_MATCH;
    }

    /** Returns a handler that increments {@code visitedLinks} for each bound it is asked about. */
    private static Handler countingHandler(AtomicInteger visitedLinks) {
      return new Handler() {
        @Override
        public boolean onOverrideClassTypeVariableUpperBound(String className, int index) {
          visitedLinks.incrementAndGet();
          return false;
        }
      };
    }

    /**
     * Queries the bounds of {@code typeVariables} three times and checks that the queries visit
     * each link once. The first type variable declares the nullable bound.
     */
    private static void checkVisitsPerLink(
        String queriedWith,
        List<Element> typeVariables,
        Config config,
        Handler handler,
        AtomicInteger visitedLinks,
        VisitorState state) {
      visitedLinks.set(0);
      for (int query = 1; query <= 3; query++) {
        for (Element typeVariable : typeVariables) {
          assertWithMessage("bound of %s admits null, query %s", typeVariable, query)
              .that(GenericsUtils.upperBoundIsNullable(typeVariable, config, handler, state))
              .isTrue();
          assertWithMessage("nullable bound reached from %s, query %s", typeVariable, query)
              .that(
                  GenericsUtils.typeVariableWithNullableBound(typeVariable, config, handler, state))
              .isEqualTo(typeVariables.get(0));
          assertWithMessage("type variables reached from %s, query %s", typeVariable, query)
              .that(
                  typeVariables.stream()
                      .filter(target ->
                          GenericsUtils.declaredBoundsReach(
                              typeVariable, target, config, handler, state))
                      .toList())
              .isEqualTo(typeVariables.subList(0, typeVariables.indexOf(typeVariable) + 1));
        }
      }
      // each of the three queries takes one visit per type variable; only the nullness of a bound
      // visits A, since the search for the declaration reads the @Nullable of A before it asks the
      // handler, and the walk of the bounds ends at A, whose bound is a class
      assertWithMessage("links visited with %s", queriedWith)
          .that(visitedLinks.get())
          .isEqualTo(typeVariables.size() + 2 * (typeVariables.size() - 1));
    }
  }

  /**
   * Counts the expressions that {@link WrittenTypes} examines for queries about every expression of
   * a method.
   */
  @BugPattern(summary = "Checks reuse of the origin of types", severity = SUGGESTION)
  public static final class WrittenTypeWorkChecker extends BugChecker
      implements BugChecker.MethodTreeMatcher {

    @Override
    public Description matchMethod(MethodTree tree, VisitorState state) {
      if (!tree.getName().contentEquals("chains")) {
        return NO_MATCH;
      }
      NullAway analysis = new NullAway(state.errorProneOptions().getFlags());
      List<ExpressionTree> examined = new ArrayList<>();
      WrittenTypes writtenTypes =
          new WrittenTypes(analysis.getConfig(), analysis.getHandler()) {
            @Override
            boolean computeIsWritten(ExpressionTree expression, VisitorState state) {
              examined.add(expression);
              return super.computeIsWritten(expression, state);
            }
          };
      List<ExpressionTree> initializers =
          tree.getBody().getStatements().stream()
              .map(statement -> ((VariableTree) statement).getInitializer())
              .toList();
      for (int query = 1; query <= 3; query++) {
        for (ExpressionTree initializer : initializers) {
          assertWithMessage("type of %s is written, query %s", initializer, query)
              .that(writtenTypes.isWritten(initializer, state))
              .isTrue();
        }
      }
      // six calls of self(), and the identifiers t, a, and b
      assertWithMessage("examined expressions").that(examined).hasSize(9);
      assertWithMessage("examined expressions").that(examined).containsNoDuplicates();
      return NO_MATCH;
    }
  }

  /**
   * Counts walks over supertypes when {@link WrittenTypes} is asked three times whether each
   * parameter of a method has its type arguments in {@code Root} from null-marked code.
   */
  @BugPattern(summary = "Checks reuse of the supertypes of a class", severity = SUGGESTION)
  public static final class SupertypeWorkChecker extends BugChecker
      implements BugChecker.MethodTreeMatcher {

    @Override
    public Description matchMethod(MethodTree tree, VisitorState state) {
      if (!tree.getName().contentEquals("parameters")) {
        return NO_MATCH;
      }
      NullAway analysis = new NullAway(state.errorProneOptions().getFlags());
      List<String> walked = new ArrayList<>();
      WrittenTypes writtenTypes =
          new WrittenTypes(analysis.getConfig(), analysis.getHandler()) {
            @Override
            Set<Symbol> computeWrittenSupertypes(Type type, VisitorState state) {
              walked.add(type.tsym.getSimpleName().toString());
              return super.computeWrittenSupertypes(type, state);
            }
          };
      List<Type> types =
          tree.getParameters().stream().map(parameter -> ASTHelpers.getType(parameter)).toList();
      Symbol root = state.getTypes().directSupertypes(types.get(2)).get(1).tsym;
      for (int query = 1; query <= 3; query++) {
        for (Type type : types) {
          assertWithMessage("%s as %s is written, query %s", type, root, query)
              .that(writtenTypes.areSupertypeClausesWritten(type, root, state))
              .isTrue();
          assertWithMessage("%s as its own class is written, query %s", type, query)
              .that(writtenTypes.areSupertypeClausesWritten(type, type.tsym, state))
              .isTrue();
        }
      }
      assertWithMessage("classes whose supertypes were walked")
          .that(walked)
          .containsExactly("Sub", "Base");
      return NO_MATCH;
    }
  }

  /**
   * Counts standalone PolyNull inference runs through {@link
   * Handler#onMethodReferenceReturnNullnessHint}.
   */
  @BugPattern(summary = "Checks reuse of standalone PolyNull inference", severity = SUGGESTION)
  public static final class PolyNullInferenceWorkChecker extends BugChecker
      implements BugChecker.MethodTreeMatcher {

    @Override
    public Description matchMethod(MethodTree tree, VisitorState state) {
      if (!tree.getName().contentEquals("useFallback")
          && !tree.getName().contentEquals("useFallbackInsideLambda")) {
        return NO_MATCH;
      }
      NullAway analysis = new NullAway(state.errorProneOptions().getFlags());
      CompilationUnitTree unit = state.getPath().getCompilationUnit();
      analysis.matchCompilationUnit(unit, state.withPath(new TreePath(unit)));
      AtomicInteger inferenceRuns = new AtomicInteger();
      Handler handler =
          new Handler() {
            @Override
            public ImmutableSet<PolyNullLocation> onGetPolyNullLocations(
                Symbol.MethodSymbol method, VisitorState state) {
              return analysis.getHandler().onGetPolyNullLocations(method, state);
            }

            @Override
            public NullnessHint onMethodReferenceReturnNullnessHint(
                Symbol.MethodSymbol referencedMethod,
                Symbol.MethodSymbol functionalInterfaceMethod,
                Type.MethodType functionalInterfaceMethodType,
                boolean isUnbound,
                VisitorState state) {
              inferenceRuns.incrementAndGet();
              return NullnessHint.UNKNOWN;
            }
          };
      GenericsChecks checks = new GenericsChecks(analysis, analysis.getConfig(), handler);
      ReturnTree returnTree = (ReturnTree) tree.getBody().getStatements().get(0);
      MethodInvocationTree call = (MethodInvocationTree) returnTree.getExpression();
      TreePath callPath = TreePath.getPath(state.getPath(), call);
      VisitorState callState = state.withPath(callPath);
      for (int query = 1; query <= 2; query++) {
        assertWithMessage("return nullness of %s, query %s", call, query)
            .that(
                checks.getGenericReturnNullnessAtInvocation(
                    ASTHelpers.getSymbol(call), call, callPath, callState, false))
            .isEqualTo(Nullness.NULLABLE);
      }
      assertWithMessage("standalone PolyNull inference runs in %s", tree.getName())
          .that(inferenceRuns.get())
          .isEqualTo(1);
      return NO_MATCH;
    }
  }

  /** Queries a call after its arguments, as dataflow does. */
  private static final class DataflowQueryScanner
      extends TreePathScanner<@Nullable Void, @Nullable Void> {
    private final GenericsChecks checks;
    private final VisitorState state;
    private int calls;

    DataflowQueryScanner(GenericsChecks checks, VisitorState state) {
      this.checks = checks;
      this.state = state;
    }

    /** Checks the inferred nullness of each call in evaluation order. */
    @Override
    public @Nullable Void visitMethodInvocation(MethodInvocationTree call, @Nullable Void unused) {
      super.visitMethodInvocation(call, null);
      calls++;
      assertThat(
              checks.getGenericReturnNullnessAtInvocation(
                  ASTHelpers.getSymbol(call),
                  call,
                  getCurrentPath(),
                  state.withPath(getCurrentPath()),
                  true))
          .isEqualTo(Nullness.NONNULL);
      return null;
    }
  }
}
