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

package com.uber.nullaway;

import static org.junit.Assert.assertEquals;

import com.google.errorprone.CompilationTestHelper;
import com.uber.nullaway.tools.SkipBytecodeTestMode;
import com.uber.nullaway.tools.TestMode;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.Ignore;
import org.junit.Test;
import org.junit.runner.Description;
import org.junit.runner.JUnitCore;
import org.junit.runner.RunWith;
import org.junit.runner.notification.Failure;
import org.junit.runner.notification.RunListener;
import org.junit.runners.JUnit4;
import org.junit.runners.Parameterized;

/**
 * Checks that a subclass of {@link NullAwayTestsBase} runs each test once as source and once
 * against class files, and that a test without a bytecode run is reported as skipped.
 *
 * <p>The suites that extend the base class cannot check this themselves: a broken bytecode mode
 * turns their bytecode runs into skips or into repeated source runs, and both leave the build
 * green. The nested suites here are therefore run by the tests, which compare the outcome of every
 * entry, and carry {@link Ignore} so that the build does not run them on their own.
 */
@RunWith(JUnit4.class)
public class NullAwayTestsBaseTest {

  /** A suite whose tests have a different outcome in each {@link TestMode}. */
  @Ignore("run by eachTestRunsAsSourceAndAgainstClassFiles")
  public static class SuiteUnderTest extends NullAwayTestsBase {

    /** Fails where NullAway analyzes {@code Dep.java}, and passes where it reads Dep.class. */
    @Test
    public void unmarkedErrorInADependency() {
      defaultCompilationHelper
          .addSourceLines(
              "Dep.java",
              """
              package com.uber;
              import javax.annotation.Nullable;
              public class Dep {
                public void unmarkedError(@Nullable Object o) { o.toString(); }
              }
              """)
          .addSourceLines(
              "Test.java",
              """
              package com.uber;
              class Test {
                Object f(Dep d) { return d; }
              }
              """)
          .doTest();
    }

    @Test
    public void snippetCompiledWithoutTheTestMode() {
      CompilationTestHelper.newInstance(NullAway.class, getClass())
          .setArgs(List.of("-XepOpt:NullAway:AnnotatedPackages=com.uber"))
          .addSourceLines("Test.java", "package com.uber; class Test {}")
          .doTest();
    }
  }

  /** A suite that opts out of bytecode mode. */
  @SkipBytecodeTestMode("the superclass opts out")
  public abstract static class SourceOnlySuite extends NullAwayTestsBase {}

  /** A suite that inherits the opt-out of its superclass. */
  @Ignore("run by theOptOutOfASuperclassAppliesToItsSubclasses")
  public static class SourceOnlySubclass extends SourceOnlySuite {
    @Test
    public void twoFiles() {
      defaultCompilationHelper
          .addSourceLines("Dep.java", "package com.uber; public class Dep {}")
          .addSourceLines("Test.java", "package com.uber; class Test { Dep d = new Dep(); }")
          .doTest();
    }
  }

  @Test
  public void eachTestRunsAsSourceAndAgainstClassFiles() throws Throwable {
    assertEquals(
        new TreeMap<>(
            Map.of(
                "unmarkedErrorInADependency[SOURCE]",
                "failed",
                "unmarkedErrorInADependency[BYTECODE]",
                "passed",
                "snippetCompiledWithoutTheTestMode[SOURCE]",
                "passed",
                "snippetCompiledWithoutTheTestMode[BYTECODE]",
                "skipped: bytecode mode applies only to a helper from"
                    + " makeTestHelperWithArgs(List), and this test ran none")),
        outcomes(SuiteUnderTest.class));
  }

  @Test
  public void theOptOutOfASuperclassAppliesToItsSubclasses() throws Throwable {
    assertEquals(
        new TreeMap<>(
            Map.of(
                "twoFiles[SOURCE]",
                "passed",
                "twoFiles[BYTECODE]",
                "skipped: the superclass opts out")),
        outcomes(SourceOnlySubclass.class));
  }

  /**
   * Runs a suite, ignoring its {@link Ignore} annotation.
   *
   * @param suite the suite to run
   * @return the outcome of each test entry, keyed by the entry's name
   */
  private static Map<String, String> outcomes(Class<? extends NullAwayTestsBase> suite)
      throws Throwable {
    Map<String, String> outcomes = new TreeMap<>();
    JUnitCore junit = new JUnitCore();
    junit.addListener(
        new RunListener() {
          @Override
          public void testStarted(Description test) {
            outcomes.put(test.getMethodName(), "passed");
          }

          @Override
          public void testFailure(Failure failure) {
            outcomes.put(failure.getDescription().getMethodName(), "failed");
          }

          @Override
          public void testAssumptionFailure(Failure failure) {
            outcomes.put(
                failure.getDescription().getMethodName(), "skipped: " + failure.getMessage());
          }
        });
    junit.run(new Parameterized(suite));
    return outcomes;
  }
}
