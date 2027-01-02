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

package com.uber.nullaway.tools;

import static com.google.common.base.Preconditions.checkState;
import static java.util.Arrays.asList;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.Iterables;
import com.google.common.collect.Lists;
import com.google.errorprone.CompilationTestHelper;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import com.google.errorprone.annotations.CheckReturnValue;
import com.google.errorprone.bugpatterns.BugChecker;
import com.google.errorprone.scanner.ScannerSupplier;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * Wraps Error Prone's {@link CompilationTestHelper} so that a multi-file test also has to pass with
 * its sources handed to javac in reverse order.
 *
 * <p>The order in which a build system hands source files to javac is not part of the program, so
 * the diagnostics must not depend on it. NullAway has depended on it before: in issues <a
 * href="https://github.com/uber/NullAway/issues/1725">#1725</a> and <a
 * href="https://github.com/uber/NullAway/issues/1733">#1733</a>, a generic inference failure found
 * during dataflow was reported against whichever compilation unit happened to create the dataflow
 * analysis rather than against the file holding the call.
 *
 * <p>This class records the calls a test makes and, on {@link #doTest()}, replays them into a new
 * upstream helper with the sources in the given order. When the check is enabled and the test has
 * more than one source, it replays them again into another new helper with the sources reversed,
 * and that run repeats the check of the {@code // BUG: Diagnostic} markers of every file and the
 * check passed to {@link #doTest(Runnable)}. It does not compare the diagnostics of the two runs,
 * so it misses an order-dependent difference that the markers do not show, such as a second
 * diagnostic on a line whose marker already matched. With three or more sources, it also misses a
 * defect that only some other order shows: a test compiles twice, where checking every order of
 * <i>n</i> sources would take <i>n!</i> compilations.
 *
 * <p>Only the calls NullAway's tests make are recorded; a test that needs another method of the
 * upstream helper adds it here.
 *
 * <p>The check is off unless the {@code nullaway.reverse.sources} system property is {@code true}.
 * Gradle does that for the {@code test} task, and {@code pitestDiff} copies it from there; {@code
 * -PreverseSources=false} turns the check off for both.
 */
@CheckReturnValue
public final class ReversingCompilationTestHelper {

  private final Supplier<CompilationTestHelper> factory;

  /** {@code addSourceLines} calls, in the order the test made them. */
  private final List<UnaryOperator<CompilationTestHelper>> sources = new ArrayList<>();

  /** Calls other than {@code addSourceLines}, in the order the test made them. */
  private final List<UnaryOperator<CompilationTestHelper>> settings = new ArrayList<>();

  private boolean argsSet;

  private boolean run;

  private ReversingCompilationTestHelper(Supplier<CompilationTestHelper> factory) {
    this.factory = factory;
  }

  /** See {@link CompilationTestHelper#newInstance(Class, Class)}. */
  public static ReversingCompilationTestHelper newInstance(
      Class<? extends BugChecker> checker, Class<?> clazz) {
    return new ReversingCompilationTestHelper(
        () -> CompilationTestHelper.newInstance(checker, clazz));
  }

  /** See {@link CompilationTestHelper#newInstance(ScannerSupplier, Class)}. */
  public static ReversingCompilationTestHelper newInstance(
      ScannerSupplier scannerSupplier, Class<?> clazz) {
    return new ReversingCompilationTestHelper(
        () -> CompilationTestHelper.newInstance(scannerSupplier, clazz));
  }

  /** See {@link CompilationTestHelper#addSourceLines}. */
  @CanIgnoreReturnValue
  public ReversingCompilationTestHelper addSourceLines(String path, String... lines) {
    sources.add(helper -> helper.addSourceLines(path, lines));
    return this;
  }

  /** See {@link CompilationTestHelper#setArgs(List)}. */
  @CanIgnoreReturnValue
  public ReversingCompilationTestHelper setArgs(List<String> args) {
    checkState(!argsSet, "setArgs should only be called once");
    argsSet = true;
    ImmutableList<String> copy = ImmutableList.copyOf(args);
    settings.add(helper -> helper.setArgs(copy));
    return this;
  }

  /** See {@link CompilationTestHelper#setArgs(String...)}. */
  @CanIgnoreReturnValue
  public ReversingCompilationTestHelper setArgs(String... args) {
    return setArgs(asList(args));
  }

  /**
   * See {@link CompilationTestHelper#expectErrorMessage}. Both compilations use {@code matcher}, so
   * its result must not depend on earlier calls.
   */
  @CanIgnoreReturnValue
  public ReversingCompilationTestHelper expectErrorMessage(
      String key, Predicate<? super String> matcher) {
    settings.add(helper -> helper.expectErrorMessage(key, matcher));
    return this;
  }

  /**
   * Compiles the sources in the given order and, when the check is enabled and there is more than
   * one source, in reverse order, asserting the test's expectations after each compilation.
   *
   * @throws AssertionError if either compilation fails the expectations, or if the reversed run
   *     throws a {@code RuntimeException}; for the reversed run, the message says that the sources
   *     were reversed, and the cause is the original failure
   * @throws IllegalStateException if this helper has already run
   */
  public void doTest() {
    doTest(() -> {});
  }

  /**
   * Does what {@link #doTest()} does, and runs {@code check} after each compilation. A test that
   * reads a file the compilation writes does so in {@code check}, because the reversed compilation
   * overwrites the output of the first one.
   *
   * @param check asserts on the output of the compilation that has just finished; its failure is
   *     reported as a failure of that compilation
   */
  public void doTest(Runnable check) {
    checkState(!run, "doTest should only be called once");
    run = true;
    compile(sources);
    check.run();
    if (isEnabled() && sources.size() > 1) {
      try {
        compile(Lists.reverse(sources));
        check.run();
      } catch (AssertionError | RuntimeException e) {
        throw new AssertionError(
            "The test passes with its sources in the given order and fails with them reversed; the"
                + " cause is the failure of the reversed run. Check whether NullAway or the test"
                + " depends on the order of the sources, or on state left by the first compilation."
                + " -PreverseSources=false turns the reversed run off.",
            e);
      }
    }
  }

  /**
   * Replays {@link #settings} and then {@code order}, the {@code addSourceLines} calls in the order
   * to compile them, into a new upstream helper, and runs it.
   */
  private void compile(List<UnaryOperator<CompilationTestHelper>> order) {
    CompilationTestHelper helper = factory.get();
    for (UnaryOperator<CompilationTestHelper> call : Iterables.concat(settings, order)) {
      helper = call.apply(helper);
    }
    helper.doTest();
  }

  /** Returns whether the reversed compilation runs in this JVM. */
  private static boolean isEnabled() {
    return Boolean.getBoolean("nullaway.reverse.sources");
  }
}
