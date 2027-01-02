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
import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static org.junit.Assert.assertThrows;

import com.google.errorprone.scanner.ScannerSupplier;
import com.uber.nullaway.NullAway;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

public class ReversingCompilationTestHelperTest {

  private static final String REVERSE_SOURCES = "nullaway.reverse.sources";

  /** The value this JVM was started with; {@link #enableTheCheck} replaces it during a test. */
  private final @Nullable String configured = System.getProperty(REVERSE_SOURCES);

  @Before
  public void enableTheCheck() {
    System.setProperty(REVERSE_SOURCES, "true");
  }

  @After
  public void restoreTheProperty() {
    if (configured == null) {
      System.clearProperty(REVERSE_SOURCES);
    } else {
      System.setProperty(REVERSE_SOURCES, configured);
    }
  }

  @Test
  public void theBuildSetsThePropertyTheHelperReads() {
    Assume.assumeTrue("not run by Gradle", System.getProperty("org.gradle.test.worker") != null);
    assertWithMessage("%s, which nullaway/build.gradle sets for every test task", REVERSE_SOURCES)
        .that(configured)
        .isNotNull();
  }

  @Test
  public void aDiagnosticThatMovesWithTheOrderFailsTheReversedRun() {
    ReversingCompilationTestHelper helper = duplicateClassMarkedInSecondFile();
    AssertionError error = assertThrows(AssertionError.class, helper::doTest);
    assertThat(error).hasMessageThat().contains("fails with them reversed");
    assertThat(error).hasCauseThat().hasMessageThat().contains("/A.java");
  }

  @Test
  public void aDiagnosticThatMovesWithTheOrderPassesWhenTheCheckIsOff() {
    System.setProperty(REVERSE_SOURCES, "false");
    duplicateClassMarkedInSecondFile().doTest();
  }

  @Test
  public void aMissingDiagnosticInTheGivenOrderIsNotBlamedOnTheReversedRun() {
    ReversingCompilationTestHelper helper =
        newHelper()
            .addSourceLines(
                "A.java",
                """
                package test;
                // BUG: Diagnostic contains: cannot find symbol
                class A {}
                """)
            .addSourceLines(
                "B.java",
                """
                package test;
                class B {}
                """);
    AssertionError error = assertThrows(AssertionError.class, helper::doTest);
    assertThat(error).hasMessageThat().doesNotContain("fails with them reversed");
  }

  /** The marker needs both {@code setArgs} and {@code expectErrorMessage} to match. */
  @Test
  public void bothRunsUseTheSettingsOfTheTest() {
    ReversingCompilationTestHelper.newInstance(NullAway.class, getClass())
        .setArgs("-XepOpt:NullAway:AnnotatedPackages=test")
        .expectErrorMessage("RETURN", message -> message.contains("returning @Nullable"))
        .addSourceLines(
            "A.java",
            """
            package test;
            class A {}
            """)
        .addSourceLines(
            "B.java",
            """
            package test;
            class B {
              Object get() {
                // BUG: Diagnostic matches: RETURN
                return null;
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aCheckThatFailsInTheGivenOrderIsNotBlamedOnTheReversedRun() {
    ReversingCompilationTestHelper helper = twoSourcesWithoutDiagnostics();
    AssertionError error =
        assertThrows(
            AssertionError.class, () -> helper.doTest(() -> assertWithMessage("the check").fail()));
    assertThat(error).hasMessageThat().isEqualTo("the check");
  }

  @Test
  public void aCheckThatFailsOnlyAfterTheReversedRunIsReportedAsSuch() {
    AtomicInteger runs = new AtomicInteger();
    ReversingCompilationTestHelper helper = twoSourcesWithoutDiagnostics();
    AssertionError error =
        assertThrows(
            AssertionError.class,
            () -> helper.doTest(() -> assertThat(runs.incrementAndGet()).isEqualTo(1)));
    assertThat(error).hasMessageThat().contains("fails with them reversed");
  }

  @Test
  public void anExceptionInTheReversedRunIsReportedAsSuch() {
    AtomicInteger runs = new AtomicInteger();
    ReversingCompilationTestHelper helper = twoSourcesWithoutDiagnostics();
    AssertionError error =
        assertThrows(
            AssertionError.class,
            () -> helper.doTest(() -> checkState(runs.incrementAndGet() == 1, "second run")));
    assertThat(error).hasMessageThat().contains("fails with them reversed");
    assertThat(error).hasCauseThat().hasMessageThat().isEqualTo("second run");
  }

  @Test
  public void aSingleSourceIsCompiledOnce() {
    AtomicInteger runs = new AtomicInteger();
    newHelper()
        .addSourceLines(
            "A.java",
            """
            package test;
            class A {}
            """)
        .doTest(runs::incrementAndGet);
    assertThat(runs.get()).isEqualTo(1);
  }

  @Test
  public void aListChangedAfterSetArgsDoesNotChangeTheArguments() {
    List<String> args = new ArrayList<>(List.of("-XepOpt:NullAway:AnnotatedPackages=test"));
    ReversingCompilationTestHelper helper =
        ReversingCompilationTestHelper.newInstance(NullAway.class, getClass()).setArgs(args);
    args.clear();
    helper
        .addSourceLines(
            "A.java",
            """
            package test;
            class A {
              // BUG: Diagnostic contains: assigning @Nullable expression
              Object o = null;
            }
            """)
        .doTest();
  }

  @Test
  public void aSecondSetArgsIsRefused() {
    ReversingCompilationTestHelper helper = newHelper();
    assertThrows(IllegalStateException.class, () -> helper.setArgs("-Xlint"));
  }

  @Test
  public void aSecondDoTestIsRefused() {
    ReversingCompilationTestHelper helper =
        newHelper()
            .addSourceLines(
                "A.java",
                """
                package test;
                class A {}
                """);
    helper.doTest();
    assertThrows(IllegalStateException.class, helper::doTest);
  }

  /**
   * Returns a helper over two files that both declare {@code test.Dup}. javac reports {@code
   * duplicate class} against whichever declaration it reads second, so the marker in {@code B.java}
   * holds in the given order and not in the reversed one.
   */
  private ReversingCompilationTestHelper duplicateClassMarkedInSecondFile() {
    return newHelper()
        .addSourceLines(
            "A.java",
            """
            package test;
            class Dup {}
            """)
        .addSourceLines(
            "B.java",
            """
            package test;
            // BUG: Diagnostic contains: duplicate class
            class Dup {}
            """);
  }

  private ReversingCompilationTestHelper twoSourcesWithoutDiagnostics() {
    return newHelper()
        .addSourceLines(
            "A.java",
            """
            package test;
            class A {}
            """)
        .addSourceLines(
            "B.java",
            """
            package test;
            class B {}
            """);
  }

  /**
   * Returns a helper that runs NullAway over the package {@code test}. It is built from a {@link
   * ScannerSupplier}, so a marker matches a javac diagnostic that does not name a check.
   */
  private ReversingCompilationTestHelper newHelper() {
    return ReversingCompilationTestHelper.newInstance(
            ScannerSupplier.fromBugCheckerClasses(NullAway.class), getClass())
        .setArgs("-XepOpt:NullAway:AnnotatedPackages=test");
  }
}
