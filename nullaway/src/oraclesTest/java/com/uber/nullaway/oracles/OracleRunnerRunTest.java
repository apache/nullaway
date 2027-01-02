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

import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;

import com.uber.nullaway.hang.BlockingChecker;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * A run passes only if it checked a seed and saw no new crash, and its report names every seed it
 * selected and did not check. Arguments that are invalid or select nothing are rejected before any
 * seed is checked, by a message that names the option.
 */
public class OracleRunnerRunTest {

  @Rule public final TemporaryFolder temporaryFolder = new TemporaryFolder();

  /** A test on which {@link CompilerTest.ThrowingChecker} throws, since the class has a method. */
  private static final String WITH_METHOD =
      """
      void withMethod() {
        helper.addSourceLines("com/uber/A.java", "package com.uber; class A { void f() {} }");
      }
      """;

  /** A test on which {@link CompilerTest.ThrowingChecker} does not throw. */
  private static final String WITHOUT_METHOD =
      """
      void withoutMethod() {
        helper.addSourceLines("com/uber/B.java", "package com.uber; interface B {}");
      }
      """;

  /** A test that javac rejects. */
  private static final String WITHOUT_DEPENDENCY =
      """
      void withoutDependency() {
        helper.addSourceLines("com/uber/C.java", "import no.such.Type; class C {}");
      }
      """;

  /** A test on which the harness throws, since it takes relative paths only. */
  private static final String ABSOLUTE_PATH =
      """
      void absolutePath() { helper.addSourceLines("/D.java", "class D {}"); }
      """;

  private Path module() {
    return temporaryFolder.getRoot().toPath();
  }

  /** Writes a test class {@code SomeTest} with the members {@code tests} into the module. */
  private void writeTests(String... tests) throws Exception {
    Path dir = Files.createDirectories(module().resolve("src/test/java"));
    Files.writeString(
        dir.resolve("SomeTest.java"), "class SomeTest {\n" + String.join("", tests) + "}\n");
  }

  /** Runs the oracles with a checker that throws on every method, in place of NullAway. */
  private boolean run(String... argv) throws Exception {
    return OracleRunner.run(
        argv,
        module(),
        new Compiler(CompilerTest.ThrowingChecker.class),
        OracleRunner.RUN_TIMEOUT,
        Clock.systemUTC());
  }

  private String read(String file) throws Exception {
    return Files.readString(module().resolve("build/oracles").resolve(file));
  }

  @Test
  public void aNewCrashFailsTheRun() throws Exception {
    writeTests(WITH_METHOD);
    assertThat(run("--mutants", "0", "--relations", "none")).isFalse();
    assertThat(read("summary.md"))
        .contains(
            "**The run fails:** it saw a crash signature that src/oracles/known-findings.tsv");
  }

  @Test
  public void aRunWhoseOnlyCrashIsListedPasses() throws Exception {
    writeTests(WITH_METHOD);
    Files.createDirectories(module().resolve("src/oracles"));
    Files.writeString(
        module().resolve("src/oracles/known-findings.tsv"),
        "crash\tjava.lang.IllegalStateException at " + CrashSignature.NO_NULLAWAY_FRAME + "\t#1\n");
    assertThat(run("--mutants", "0", "--relations", "none")).isTrue();
    assertThat(read("summary.md")).doesNotContain("The run fails");
  }

  @Test
  public void theLogHasACrashWhenItIsFirstSeen() throws Exception {
    writeTests(WITH_METHOD);
    PrintStream out = System.out;
    ByteArrayOutputStream log = new ByteArrayOutputStream();
    System.setOut(new PrintStream(log, true, UTF_8));
    try {
      boolean unused = run("--mutants", "0", "--relations", "none", "--configs", "legacy,jspecify");
    } finally {
      System.setOut(out);
    }
    assertThat(log.toString(UTF_8).lines().filter(line -> line.startsWith("Crash under")))
        .containsExactly(
            "Crash under legacy: java.lang.IllegalStateException at "
                + CrashSignature.NO_NULLAWAY_FRAME
                + " on SomeTest.java#withMethod");
  }

  @Test
  public void aRunThatChecksNoSeedFails() throws Exception {
    writeTests(WITHOUT_DEPENDENCY);
    assertThat(run("--mutants", "0", "--relations", "none")).isFalse();
    assertThat(read("summary.md"))
        .containsMatch(", 0 of 1 seeds checked, 1 compile under no configuration, 0 min \\d+ s\\.");
    assertThat(read("summary.md")).contains("**The run fails:** it checked no seed.");
  }

  @Test
  public void theReportNamesASeedThatCompilesUnderNoConfigurationWithTheErrorOfJavac()
      throws Exception {
    writeTests(WITHOUT_METHOD, WITHOUT_DEPENDENCY);
    assertThat(run("--mutants", "0", "--relations", "none")).isTrue();
    assertThat(read("report.md"))
        .contains(", 1 of 2 seeds checked, 1 compile under no configuration, ");
    assertThat(read("report.md"))
        .contains(
            """
            ## Seeds that were not checked

            - `SomeTest.java#withoutDependency`: `package no.such does not exist`
            """);
  }

  @Test
  public void theReportNamesATestWhoseUnitsCannotBeRead() throws Exception {
    writeTests(WITHOUT_METHOD, "void computed() { helper.addSourceLines(\"A.java\", text()); }");
    assertThat(run("--mutants", "0", "--relations", "none")).isTrue();
    assertThat(read("report.md"))
        .contains(
            "- `SomeTest.java#computed`: the units it compiles are not known from its file\n");
  }

  @Test
  public void aSeedTheHarnessThrowsOnFailsTheRunAfterTheOtherSeedsAreChecked() throws Exception {
    writeTests(ABSOLUTE_PATH, WITHOUT_METHOD);
    assertThat(run("--mutants", "0", "--relations", "none")).isFalse();
    assertThat(read("report.md")).contains(", 1 of 2 seeds checked, ");
    assertThat(read("report.md"))
        .contains("**The run fails:** the harness threw on `SomeTest.java#absolutePath`.");
    assertThat(read("report.md"))
        .contains(
            "- `SomeTest.java#absolutePath`: the harness threw"
                + " `java.lang.IllegalArgumentException: Not a relative path: /D.java`\n");
  }

  @Test
  public void aMutatorThatThrowsIsAReasonOfItsOwn() throws Exception {
    writeTests(ABSOLUTE_PATH, WITHOUT_METHOD);
    assertThat(run("--mutants", "1", "--relations", "none")).isFalse();
    assertThat(read("report.md"))
        .contains(
            "**The run fails:** the harness threw on `SomeTest.java#absolutePath`;"
                + " a relation or a mutator threw.");
  }

  @Test
  public void aRunThatTimesOutWritesItsReportAndFails() throws Exception {
    writeTests(WITH_METHOD);
    BlockingChecker.release.set(new CountDownLatch(1));
    BlockingChecker.blocked.set(new CountDownLatch(1));
    try {
      boolean passed =
          OracleRunner.run(
              new String[] {"--mutants", "0", "--relations", "none"},
              module(),
              new Compiler(BlockingChecker.class),
              Duration.ZERO,
              Clock.systemUTC());
      assertThat(passed).isFalse();
    } finally {
      BlockingChecker.release.get().countDown();
      BlockingChecker.release.remove();
      BlockingChecker.blocked.remove();
    }
    assertThat(read("summary.md")).contains(" took longer than 0 s on SomeTest.java#withMethod;");
    assertThat(read("report.md"))
        .contains("- `SomeTest.java#withMethod`: the run stopped before it finished\n");
  }

  /** Returns a clock that is one hour later each time it is read. */
  private static Clock hourly() {
    return new Clock() {
      private Instant now = Instant.EPOCH;

      @Override
      public Instant instant() {
        now = now.plus(Duration.ofHours(1));
        return now;
      }

      @Override
      public ZoneId getZone() {
        return ZoneOffset.UTC;
      }

      @Override
      public Clock withZone(ZoneId zone) {
        return this;
      }
    };
  }

  @Test
  public void aRunOutOfTimeWritesItsReport() throws Exception {
    writeTests(WITHOUT_METHOD);
    assertThat(
            OracleRunner.run(
                new String[] {"--max-minutes", "59"},
                module(),
                new Compiler(),
                OracleRunner.RUN_TIMEOUT,
                hourly()))
        .isFalse();
    assertThat(read("summary.md"))
        .contains(", 0 of 1 seeds checked, stopped at the time budget, 120 min 0 s.");
    assertThat(read("report.md"))
        .contains("- `SomeTest.java#withoutMethod`: the run stopped before it finished\n");
  }

  @Test
  public void theReportNamesTheFirstSeedAfterTheTimeBudgetAndCountsTheSeedsLeft() throws Exception {
    writeTests(WITHOUT_METHOD, WITH_METHOD, WITHOUT_DEPENDENCY);
    String[] argv = {"--max-minutes", "60", "--mutants", "0", "--relations", "none"};
    assertThat(OracleRunner.run(argv, module(), new Compiler(), OracleRunner.RUN_TIMEOUT, hourly()))
        .isTrue();
    assertThat(read("report.md"))
        .contains(
            """
            ## Seeds that were not checked

            - `SomeTest.java#withMethod` and every seed after it, 2 in all: the run stopped before it finished
            """);
  }

  @Test
  public void aFilterLimitsTheTestsWhoseUnitsCannotBeRead() throws Exception {
    writeTests(WITHOUT_METHOD, "void computed() { helper.addSourceLines(\"A.java\", text()); }");
    assertThat(run("--mutants", "0", "--relations", "none", "--filter", "without")).isTrue();
    assertThat(read("report.md")).contains("## Seeds that were not checked\n\nNone.\n");
  }

  @Test
  public void theReportGivesTheArgumentsWithTheirDefaults() throws Exception {
    writeTests(WITHOUT_METHOD);
    assertThat(run("--filter", "without", "--configs", "legacy")).isTrue();
    String arguments =
        "\n\nConfigurations: legacy. Relations: parentheses, null-check-swap, null-check-negation,"
            + " split-declaration, file-order, package-null-marked, cast,"
            + " lambda-to-anonymous-class, generic-identity, simple-names, qualified-names, bytecode."
            + " Seeds: tests, filter `without`. Mutators: annotation, 3 mutants per seed and"
            + " configuration, random seed 1.\n\n";
    assertThat(read("summary.md")).contains(arguments);
    assertThat(read("report.md")).contains(arguments);
  }

  /** A test of two units, each with one warning of NullAway. */
  private static final String TWO_UNITS =
      """
      void twoUnits() {
        helper
            .addSourceLines("com/uber/A.java", "package com.uber; class A { Object a = null; }")
            .addSourceLines("com/uber/B.java", "package com.uber; class B { Object b = null; }");
      }
      """;

  /** Returns the relations that compared a pair of the seed in {@code test}, with their counts. */
  private List<String> pairs(String test, String relations) throws Exception {
    writeTests(test);
    boolean unused =
        OracleRunner.run(
            new String[] {"--relations", relations, "--mutants", "0", "--configs", "legacy"},
            module(),
            new Compiler(),
            OracleRunner.RUN_TIMEOUT,
            Clock.systemUTC());
    return read("report.md").lines().filter(l -> l.matches("- .*: (agree|DIVERGE): \\d+")).toList();
  }

  @Test
  public void onlyTheNamedRelationsCompareTheirPairs() throws Exception {
    assertThat(pairs(TWO_UNITS, "file-order")).containsExactly("- file-order: agree: 1");
  }

  @Test
  public void bytecodeComparesEachUnitWithItsOwnWarnings() throws Exception {
    assertThat(pairs(TWO_UNITS, "bytecode")).containsExactly("- bytecode: agree: 2");
  }

  @Test
  public void bytecodeLeavesASeedWithAnAnnotationThatNoClassFileHas() throws Exception {
    assertThat(
            pairs(
                """
                void sourceRetention() {
                  helper
                      .addSourceLines(
                          "com/uber/Nullable.java",
                          "package com.uber; import java.lang.annotation.*;",
                          "@Retention(RetentionPolicy.SOURCE) @interface Nullable {}")
                      .addSourceLines(
                          "com/uber/A.java",
                          "package com.uber; class A { static @Nullable Object get() { return null; } }")
                      .addSourceLines(
                          "com/uber/B.java",
                          "package com.uber; class B { String b = A.get().toString(); }");
                }
                """,
                "file-order,bytecode"))
        .containsExactly("- file-order: agree: 1");
  }

  @Test
  public void noneSelectsNoRelation() throws Exception {
    assertThat(pairs(TWO_UNITS, "none")).isEmpty();
  }

  /** Returns what a run with {@code argv} is rejected with, in a module without any tests. */
  private String rejection(String... argv) {
    return assertThrows(IllegalArgumentException.class, () -> run(argv)).getMessage();
  }

  @Test
  public void anInvalidNumberIsRejectedWithItsOption() {
    List<String> messages = new ArrayList<>();
    messages.add(rejection("--max-minutes", "2h"));
    messages.add(rejection("--max-minutes", "0"));
    messages.add(rejection("--mutants", "-1"));
    messages.add(rejection("--limit", "0"));
    messages.add(rejection("--generator-seeds", "1,x"));
    messages.add(rejection("--random-seed", ""));
    assertThat(messages.stream().map(m -> m.replaceAll(" from .* to [^,]*", "")))
        .containsExactly(
            "--max-minutes takes a whole number, got '2h'",
            "--max-minutes takes a whole number, got '0'",
            "--mutants takes a whole number, got '-1'",
            "--limit takes a whole number, got '0'",
            "--generator-seeds takes a whole number, got 'x'",
            "--random-seed takes a whole number, got ''")
        .inOrder();
  }

  @Test
  public void anUnknownOrRepeatedNameIsRejectedWithItsOption() {
    List<String> messages = new ArrayList<>();
    messages.add(rejection("--mutant", "3"));
    messages.add(rejection("--limit", "1", "--limit", "2"));
    messages.add(rejection("--configs", "legacy,legacy"));
    messages.add(rejection("--configs", "legacy,modern"));
    messages.add(rejection("--relations", "casts"));
    messages.add(rejection("--relations", "none,cast"));
    messages.add(rejection("--mutators", "annotation,syntax"));
    messages.add(rejection("--seeds", "tests,tests"));
    assertThat(messages.stream().map(m -> m.replaceAll("; known: .*", "")))
        .containsExactly(
            "Unknown option '--mutant'",
            "--limit is given twice",
            "--configs names 'legacy' twice",
            "--configs does not take 'modern'",
            "--relations does not take 'casts'",
            "--relations takes 'none' only alone, got 'none,cast'",
            "--mutators does not take 'syntax'",
            "--seeds names 'tests' twice")
        .inOrder();
  }

  @Test
  public void anOptionWithoutAValueIsRejected() {
    assertWithMessage("message")
        .that(rejection("--limit", "1", "--filter"))
        .isEqualTo("Every option takes a value: [--limit, 1, --filter]");
  }

  @Test
  public void aFilterThatMatchesNoSeedIsRejected() throws Exception {
    writeTests(WITHOUT_METHOD);
    assertThat(rejection("--filter", "noSuchSeed"))
        .startsWith("No seed of --seeds tests matches --filter 'noSuchSeed'");
  }
}
