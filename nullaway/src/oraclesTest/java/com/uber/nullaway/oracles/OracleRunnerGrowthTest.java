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
import static org.junit.Assert.assertThrows;

import com.google.common.base.Ticker;
import com.google.common.collect.ImmutableList;
import com.google.errorprone.BugPattern;
import com.google.errorprone.ErrorProneFlags;
import com.google.errorprone.VisitorState;
import com.google.errorprone.bugpatterns.BugChecker;
import com.google.errorprone.matchers.Description;
import com.sun.source.tree.ClassTree;
import com.uber.nullaway.hang.BlockingFileChecker;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.util.stream.Stream;
import javax.inject.Inject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * A growth finding the known findings do not list fails the run, appears in the summary under its
 * configuration, and is written to {@code new-findings.tsv}; a listed one does none of these. The
 * report names the families the run did not check.
 */
public class OracleRunnerGrowthTest {

  @Rule public final TemporaryFolder temporaryFolder = new TemporaryFolder();

  private static final BoundGraphGenerator.Family FAMILY =
      new BoundGraphGenerator.Family(
          BoundGraphGenerator.Shape.BACK_EDGE,
          BoundGraphGenerator.Nullness.NONE,
          BoundGraphGenerator.Use.ASSIGNMENT);

  @Before
  public void closeTheRelease() {
    BlockingFileChecker.release = new CountDownLatch(1);
    BlockingFileChecker.blocked = new CountDownLatch(1);
  }

  @After
  public void releaseBlockedRuns() {
    BlockingFileChecker.release.countDown();
  }

  /** Waits until the run of a {@link BlockingFileChecker} is in the checker. */
  private static void awaitBlockedRun() throws InterruptedException {
    assertWithMessage("the run reached BlockingFileChecker within a minute")
        .that(BlockingFileChecker.blocked.await(1, TimeUnit.MINUTES))
        .isTrue();
  }

  private Path module() {
    return temporaryFolder.getRoot().toPath();
  }

  private String read(String file) throws Exception {
    return Files.readString(module().resolve("build/oracles").resolve(file));
  }

  private void writeKnownFindings(String line) throws Exception {
    Files.createDirectories(module().resolve("src/oracles"));
    Files.writeString(module().resolve("src/oracles/known-findings.tsv"), line + "\n");
  }

  /** Writes a test class with one seed, whose unit is {@code text}, into the module. */
  private void writeSeed(String text) throws Exception {
    Path dir = Files.createDirectories(module().resolve("src/test/java"));
    Files.writeString(
        dir.resolve("SomeTest.java"),
        "class SomeTest { void seed() { helper.addSourceLines(\"A.java\", \"" + text + "\"); } }");
  }

  /**
   * Runs the oracles with {@code checker} in place of NullAway. Only {@link
   * SlowFromDepthThreeChecker} takes time, however long a compilation takes on this machine.
   *
   * @param sources the value of {@code --seeds}
   * @param filter the value of {@code --filter}
   * @param configs the value of {@code --configs}
   * @param more further arguments
   */
  private boolean run(
      Class<? extends BugChecker> checker,
      String sources,
      String filter,
      String configs,
      String... more)
      throws Exception {
    return run(
        checker, sources, filter, configs, OracleRunner.RUN_TIMEOUT, Clock.systemUTC(), more);
  }

  private boolean run(
      Class<? extends BugChecker> checker,
      String sources,
      String filter,
      String configs,
      Duration runTimeout,
      Clock clock,
      String... more)
      throws Exception {
    List<String> arguments =
        List.of(
            "--seeds",
            sources,
            "--filter",
            filter,
            "--configs",
            configs,
            "--relations",
            "none",
            "--mutants",
            "0",
            "--max-minutes",
            "1");
    String[] argv = Stream.concat(arguments.stream(), Stream.of(more)).toArray(String[]::new);
    return OracleRunner.run(
        argv, module(), new Compiler(checker), runTimeout, clock, SlowFromDepthThreeChecker.TICKER);
  }

  /** Returns a ticker that reads the one element of {@code nanos}. */
  private static Ticker ticker(long[] nanos) {
    return new Ticker() {
      @Override
      public long read() {
        return nanos[0];
      }
    };
  }

  private static Clock clock(Supplier<Instant> now) {
    return new Clock() {
      @Override
      public Instant instant() {
        return now.get();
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

  /** Returns a runner with no known findings that waits for each compilation with {@code wait}. */
  private static OracleRunner newRunner(
      Class<? extends BugChecker> checker, OracleRunner.Wait wait) {
    return newRunner(checker, wait, SlowFromDepthThreeChecker.TICKER);
  }

  private static OracleRunner newRunner(
      Class<? extends BugChecker> checker, OracleRunner.Wait wait, Ticker ticker) {
    return new OracleRunner(
        KnownFindings.parse(List.of()),
        new Compiler(checker),
        OracleRunner.RUN_TIMEOUT,
        List.of("annotation"),
        wait,
        ticker);
  }

  /**
   * Checks {@link #FAMILY} and the family after it under both growth configurations.
   *
   * @return the summary
   */
  private String checkTwoFamilies(OracleRunner runner, OracleRunner.Programs programs)
      throws Exception {
    OracleRunner.GrowthSelection growth =
        new OracleRunner.GrowthSelection(
            BoundGraphGenerator.families().subList(0, 2), OracleRunner.GROWTH_CONFIGS);
    runner.checkGrowth(growth, programs, Instant.MAX, Clock.systemUTC());
    return runner.writeReport(
        module().resolve("build/oracles"),
        0,
        new OracleRunner.Selection("", ImmutableList.of(), ImmutableList.of(), growth),
        Duration.ZERO);
  }

  @Test
  public void anUnlistedGrowthFindingIsReportedAndFailsTheRun() throws Exception {
    assertThat(
            run(
                SlowFromDepthThreeChecker.class,
                "bound-graphs",
                FAMILY.name(),
                "jspecify-experimental"))
        .isFalse();
    assertThat(read("summary.md"))
        .contains(
            "**The run fails:** it saw a growth finding that src/oracles/known-findings.tsv does"
                + " not list.");
    assertThat(read("summary.md"))
        .contains(
            """
            ### New growth findings

            A run is slow if it takes at least 2.00 s, or at least 0.50 s and at least 4 times as \
            long as the run one level before it, or 3 times as long as the run two levels before it.

            - `back-edge none assignment` under `jspecify-experimental`: depth 3 took 4.60 s, \
            after 0.10 s at depth 2 (growth-1)
            """);
    assertThat(read("growth-1/README.md"))
        .endsWith(
            """
            The run at depth 3 was slow; `src` holds its program.

            A run is slow if it takes at least 2.00 s, or at least 0.50 s and at least 4 times as \
            long as the run one level before it, or 3 times as long as the run two levels before it.

            | Depth | Time |
            | --- | --- |
            | 2 | 0.10 s |
            | 3 | 4.60 s |
            """);
    assertThat(read("growth-1/src/com/uber/gen/Test.java")).isEqualTo(FAMILY.source(3).text());
    String line = read("new-findings.tsv");
    assertThat(line).isEqualTo("growth\tback-edge\tnone\tassignment\tTODO\n");
    assertThat(
            KnownFindings.parse(List.of(line.strip().replace("TODO", "#1"))).growth(FAMILY.name()))
        .isPresent();
  }

  @Test
  public void aFamilySlowUnderTwoConfigurationsIsReportedUnderEachAndTakesOneLine()
      throws Exception {
    assertThat(
            run(
                SlowFromDepthThreeChecker.class,
                "bound-graphs",
                FAMILY.name(),
                "jspecify-nullmarked,jspecify-experimental"))
        .isFalse();
    assertThat(read("summary.md"))
        .contains("`back-edge none assignment` under `jspecify-nullmarked`");
    assertThat(read("summary.md"))
        .contains("`back-edge none assignment` under `jspecify-experimental`");
    assertThat(read("summary.md")).contains("| Growth findings | 2 | 0 |");
    assertThat(read("growth-1/README.md")).contains("Configuration: `jspecify-experimental`");
    assertThat(read("growth-2/README.md")).contains("Configuration: `jspecify-nullmarked`");
    assertThat(read("new-findings.tsv")).isEqualTo("growth\tback-edge\tnone\tassignment\tTODO\n");
  }

  @Test
  public void theTimeOfTheFirstRunIsNotJudged() throws Exception {
    long[] nanos = {0};
    OracleRunner runner =
        newRunner(
            SilentChecker.class,
            compilation -> {
              compilation.get();
              nanos[0] += Duration.ofMillis(nanos[0] == 0 ? 10_000 : 100).toNanos();
            },
            ticker(nanos));
    String summary = checkTwoFamilies(runner, BoundGraphGenerator.Family::source);
    assertThat(summary).contains("2 of 2 growth families checked");
    assertThat(summary).contains("### New growth findings\n\nNone.\n");
    assertThat(read("report.md"))
        .contains("- bound-graphs warm-up: OK: 1\n- bound-graphs: OK: 48\n");
  }

  @Test
  public void theTimeOfTheFirstRunAfterAHarnessFailureIsNotJudged() throws Exception {
    int[] runs = {0};
    long[] nanos = {0};
    OracleRunner runner =
        newRunner(
            SilentChecker.class,
            compilation -> {
              runs[0]++;
              if (runs[0] == 1) {
                throw new IllegalStateException("thrown by the harness");
              }
              compilation.get();
              nanos[0] += Duration.ofMillis(runs[0] == 2 ? 10_000 : 100).toNanos();
            },
            ticker(nanos));
    String summary = checkTwoFamilies(runner, BoundGraphGenerator.Family::source);
    assertThat(summary)
        .contains("### New growth findings\n\nNone; 1 of 2 growth families were checked.\n");
  }

  @Test
  public void theTimeOfTheFirstRunAfterARejectedFamilyIsNotJudged() throws Exception {
    int[] runs = {0};
    long[] nanos = {0};
    OracleRunner runner =
        newRunner(
            SilentChecker.class,
            compilation -> {
              compilation.get();
              runs[0]++;
              // Runs 1 and 2 are the warm-up and the check of the rejected program.
              nanos[0] += Duration.ofMillis(runs[0] == 3 ? 10_000 : 100).toNanos();
            },
            ticker(nanos));
    String summary =
        checkTwoFamilies(
            runner,
            (family, depth) ->
                family.equals(FAMILY)
                    ? new Source("com/uber/gen/Test.java", "class Test { NoSuch f; }")
                    : family.source(depth));
    assertThat(summary)
        .contains("### New growth findings\n\nNone; 1 of 2 growth families were checked.\n");
  }

  @Test
  public void aFamilyThatIsSlowAtTheFirstDepthIsNotSaidToGrow() throws Exception {
    long[] nanos = {0};
    OracleRunner runner =
        newRunner(
            SilentChecker.class,
            compilation -> {
              compilation.get();
              nanos[0] += Duration.ofMillis(2100).toNanos();
            },
            ticker(nanos));
    String summary = checkTwoFamilies(runner, BoundGraphGenerator.Family::source);
    assertThat(summary)
        .contains(
            "- `back-edge none assignment` under `jspecify-experimental`: depth 2, the first, took"
                + " 2.10 s (growth-2)\n");
    assertThat(read("growth-2/README.md"))
        .contains(
            "The run at depth 2, the first, was already slow, so how the time grows is not known;"
                + " `src` holds its program.\n");
  }

  @Test
  public void aListedGrowthFindingIsKnownAndDoesNotFailTheRun() throws Exception {
    writeKnownFindings("growth\tback-edge\t*\t*\t#1");
    assertThat(
            run(
                SlowFromDepthThreeChecker.class,
                "bound-graphs",
                FAMILY.name(),
                "jspecify-experimental"))
        .isTrue();
    assertThat(read("summary.md")).contains("### New growth findings\n\nNone.");
    assertThat(read("report.md"))
        .contains(
            "## Known growth findings\n\n- [`back-edge none assignment`](growth-1/README.md) under"
                + " `jspecify-experimental`: depth 3 took 4.60 s, after 0.10 s at depth 2, #1\n");
    assertThat(read("summary.md")).contains("| Growth findings | 0 | 1 |");
    assertThat(read("new-findings.tsv")).isEmpty();
  }

  /** Reports nothing. */
  @BugPattern(summary = "Reports nothing", severity = BugPattern.SeverityLevel.WARNING)
  public static class SilentChecker extends BugChecker {}

  /** Throws unless the options are those of {@code jspecify-experimental}. */
  @BugPattern(
      summary = "Throws without the experimental checks",
      severity = BugPattern.SeverityLevel.WARNING)
  public static class ExperimentalChecker extends ExperimentalOptionChecker {
    @Inject
    public ExperimentalChecker(ErrorProneFlags flags) {
      super(flags, true);
    }
  }

  /** Throws if the options are those of {@code jspecify-experimental}. */
  @BugPattern(
      summary = "Throws with the experimental checks",
      severity = BugPattern.SeverityLevel.WARNING)
  public static class NonExperimentalChecker extends ExperimentalOptionChecker {
    @Inject
    public NonExperimentalChecker(ErrorProneFlags flags) {
      super(flags, false);
    }
  }

  /** Throws on a class unless the experimental checks are on, or off, as its subclass expects. */
  private abstract static class ExperimentalOptionChecker extends BugChecker
      implements BugChecker.ClassTreeMatcher {
    private final boolean matches;

    ExperimentalOptionChecker(ErrorProneFlags flags, boolean expected) {
      matches =
          flags.getBoolean("NullAway:OnlyNullMarked").orElse(false)
              && flags.getBoolean("NullAway:JSpecifyMode").orElse(false)
              && flags.getBoolean("NullAway:JSpecifyExperimental").orElse(false) == expected;
    }

    @Override
    public Description matchClass(ClassTree tree, VisitorState state) {
      if (!matches) {
        throw new IllegalStateException("unexpected options");
      }
      return Description.NO_MATCH;
    }
  }

  @Test
  public void aRunOfTheFamiliesTheFilterMatchesPassesWithoutASeed() throws Exception {
    assertThat(run(SilentChecker.class, "bound-graphs", "back-edge none", "jspecify-nullmarked"))
        .isTrue();
    assertThat(read("summary.md"))
        .contains(
            ", 0 of 0 seeds checked, 9 of 9 growth families checked under jspecify-nullmarked, ");
    assertThat(read("report.md"))
        .contains("## Seeds and growth families that were not checked\n\nNone.\n");
  }

  @Test
  public void checkedFamiliesDoNotMakeUpForSeedsThatDoNotCompile() throws Exception {
    writeSeed("import no.such.Type; class A {}");
    assertThat(run(SilentChecker.class, "tests,bound-graphs", "es", "jspecify-nullmarked"))
        .isFalse();
    assertThat(read("summary.md"))
        .contains("9 of 9 growth families checked under jspecify-nullmarked");
    assertThat(read("summary.md")).contains("**The run fails:** it checked no seed.");
  }

  /**
   * Returns the message of the exception that rejects a run of the growth families with {@code
   * filter} under {@code configs}.
   */
  private String rejection(String filter, String configs) {
    return String.valueOf(
        assertThrows(
                IllegalArgumentException.class,
                () -> run(SilentChecker.class, "bound-graphs", filter, configs))
            .getMessage());
  }

  @Test
  public void aFilterThatMatchesNoFamilyIsRejected() {
    assertThat(rejection("noSuch", "jspecify-nullmarked"))
        .startsWith("No growth family of --seeds bound-graphs matches --filter 'noSuch'");
  }

  @Test
  public void configurationsThatCheckNoFamilyAreRejected() {
    assertThat(rejection("", "legacy,jspecify"))
        .endsWith("bound-graphs runs only under jspecify-nullmarked, jspecify-experimental");
  }

  @Test
  public void aRunOfSeedsThatMatchesNoFamilySaysSo() throws Exception {
    writeSeed("class A {}");
    assertThat(run(SilentChecker.class, "tests,bound-graphs", "SomeTest", "jspecify-nullmarked"))
        .isTrue();
    assertThat(read("summary.md"))
        .contains("### New growth findings\n\nNot checked: --filter matches no growth family.\n");
    assertThat(read("summary.md")).contains("| Growth findings | not checked | not checked |");
    assertThat(read("report.md"))
        .contains("- every growth family: --filter matches no growth family\n");
  }

  @Test
  public void aRunOfSeedsUnderConfigurationsThatCheckNoFamilySaysSo() throws Exception {
    writeSeed("class A {}");
    assertThat(run(SilentChecker.class, "tests,bound-graphs", "", "jspecify")).isTrue();
    assertThat(read("summary.md"))
        .contains(
            "### New growth findings\n\nNot checked: bound-graphs runs only under"
                + " jspecify-nullmarked, jspecify-experimental.\n");
  }

  @Test
  public void theReportOfARunWithoutBoundGraphsHasNoGrowthFindings() throws Exception {
    writeSeed("class A {}");
    assertThat(run(SilentChecker.class, "tests", "", "jspecify-nullmarked")).isTrue();
    assertThat(read("summary.md").toLowerCase(Locale.ROOT)).doesNotContain("growth findings");
    assertThat(read("report.md").toLowerCase(Locale.ROOT)).doesNotContain("growth findings");
  }

  @Test
  public void onlyTheConfigurationsThatCheckFamiliesAreNamedBesideTheirCount() throws Exception {
    assertThat(
            run(SilentChecker.class, "bound-graphs", FAMILY.name(), "legacy,jspecify-nullmarked"))
        .isTrue();
    assertThat(read("summary.md"))
        .containsMatch("1 of 1 growth families checked under jspecify-nullmarked, \\d+ min");
  }

  @Test
  public void limitAppliesToSeedsAlone() throws Exception {
    writeSeed("class A {}");
    Files.copy(
        module().resolve("src/test/java/SomeTest.java"),
        module().resolve("src/test/java/UnlessTest.java"));
    assertThat(
            run(
                SilentChecker.class,
                "tests,bound-graphs",
                "es",
                "jspecify-nullmarked",
                "--limit",
                "1"))
        .isTrue();
    assertThat(read("summary.md")).contains("1 of 1 seeds checked, 9 of 9 growth families checked");
  }

  @Test
  public void aSeedRunThatTimesOutLeavesEveryFamilyUnchecked() throws Exception {
    writeSeed("class A { void f() {} }");
    assertThat(
            run(
                BlockingFileChecker.class,
                "tests,bound-graphs",
                "es",
                "jspecify-nullmarked",
                Duration.ZERO,
                Clock.systemUTC()))
        .isFalse();
    awaitBlockedRun();
    assertThat(read("summary.md")).contains(" took longer than 0 s on SomeTest.java#seed");
    assertThat(read("summary.md")).contains("| Growth findings | not checked | not checked |");
    assertThat(read("report.md"))
        .contains(
            "- `back-edge none nested` and every growth family after it, 9 in all: the run stopped"
                + " before their checks finished\n");
  }

  /** Moves {@link #now} an hour ahead on every class it visits. */
  @BugPattern(summary = "Takes an hour", severity = BugPattern.SeverityLevel.WARNING)
  public static class HourLongChecker extends BugChecker implements BugChecker.ClassTreeMatcher {
    static volatile Instant now = Instant.EPOCH;

    @Override
    public Description matchClass(ClassTree tree, VisitorState state) {
      now = now.plus(Duration.ofHours(1));
      return Description.NO_MATCH;
    }
  }

  @Test
  public void seedsThatUseUpTheTimeBudgetLeaveEveryFamilyUnchecked() throws Exception {
    writeSeed("class A {}");
    assertThat(
            run(
                HourLongChecker.class,
                "tests,bound-graphs",
                "es",
                "jspecify-nullmarked",
                OracleRunner.RUN_TIMEOUT,
                clock(() -> HourLongChecker.now)))
        .isFalse();
    assertThat(read("summary.md"))
        .contains(
            "**The run fails:** it checked no growth family (`back-edge none nested`: the time"
                + " budget ran out before its check, and 8 more in report.md).");
    assertThat(read("summary.md"))
        .contains(
            "1 of 1 seeds checked, 0 of 9 growth families checked under jspecify-nullmarked,"
                + " stopped at the time budget, ");
    assertThat(read("report.md"))
        .contains(
            "- `back-edge none nested` and every growth family after it, 9 in all: the time budget"
                + " ran out before their checks\n");
  }

  @Test
  public void aRunOutOfTimeAfterTheFirstFamilyPassesAndListsTheOthers() throws Exception {
    assertThat(
            run(
                HourLongChecker.class,
                "bound-graphs",
                "back-edge none",
                "jspecify-nullmarked",
                OracleRunner.RUN_TIMEOUT,
                clock(() -> HourLongChecker.now)))
        .isTrue();
    assertThat(read("summary.md"))
        .contains(
            "1 of 9 growth families checked under jspecify-nullmarked, stopped at the time"
                + " budget, ");
    assertThat(read("report.md"))
        .contains(
            "- `back-edge none argument` and every growth family after it, 8 in all: the time"
                + " budget ran out before their checks\n");
  }

  @Test
  public void aFamilyRunsOnceAtEachDepthUnderTheOptionsOfItsConfiguration() throws Exception {
    assertThat(
            run(ExperimentalChecker.class, "bound-graphs", FAMILY.name(), "jspecify-experimental"))
        .isTrue();
    assertThat(read("report.md")).contains("- bound-graphs: OK: 12");
  }

  @Test
  public void aFamilyWhoseRunCrashesIsNotChecked() throws Exception {
    assertThat(
            run(
                CompilerTest.ThrowingChecker.class,
                "bound-graphs",
                FAMILY.name(),
                "jspecify-nullmarked"))
        .isFalse();
    String cause = "NullAway crashed at depth 2 under `jspecify-nullmarked`";
    assertThat(read("summary.md")).contains("`back-edge none assignment at depth 2` (crash-1)");
    assertThat(read("summary.md")).contains("0 of 1 growth families checked");
    assertThat(read("summary.md"))
        .contains("it checked no growth family (`back-edge none assignment`: " + cause + ").");
    assertThat(read("summary.md"))
        .contains("### New growth findings\n\nNone; 0 of 1 growth families were checked.\n");
    assertThat(read("report.md")).contains("- `back-edge none assignment`: " + cause + "\n");
  }

  @Test
  public void aFamilyThatCrashesUnderOneOfItsConfigurationsIsNotChecked() throws Exception {
    writeKnownFindings("crash\tjava.lang.IllegalStateException at no NullAway frame\t#1");
    assertThat(
            run(
                NonExperimentalChecker.class,
                "bound-graphs",
                FAMILY.name(),
                "jspecify-nullmarked,jspecify-experimental"))
        .isFalse();
    assertThat(read("summary.md")).contains("0 of 1 growth families checked");
    assertThat(read("report.md"))
        .contains(
            "- `back-edge none assignment`: NullAway crashed at depth 2 under"
                + " `jspecify-experimental`\n");
    assertThat(read("report.md")).contains("- bound-graphs: CRASH: 1\n- bound-graphs: OK: 12\n");
  }

  @Test
  public void aFamilyJavacRejectsIsNotCheckedAndDoesNotRunUnderAnotherConfiguration()
      throws Exception {
    OracleRunner runner = newRunner(SilentChecker.class, compilation -> compilation.get());
    String summary =
        checkTwoFamilies(
            runner,
            (family, depth) ->
                family.equals(FAMILY) && depth == 3
                    ? new Source("com/uber/gen/Test.java", "class Test { NoSuch f; }")
                    : family.source(depth));
    assertThat(summary)
        .contains(
            "**The run fails:** plain javac rejects a generated program of `back-edge none"
                + " assignment`.\n");
    assertThat(summary).contains("1 of 2 growth families checked");
    assertThat(summary)
        .contains("### New growth findings\n\nNone; 1 of 2 growth families were checked.\n");
    assertThat(read("report.md"))
        .containsMatch(
            "- `back-edge none assignment`: javac rejects its program of depth 3: `.*cannot find"
                + " symbol.*`\n");
    assertThat(read("report.md")).contains("- bound-graphs: INVALID: 1\n- bound-graphs: OK: 25\n");
  }

  @Test
  public void familiesJavacRejectsFailTheRunByName() throws Exception {
    OracleRunner runner = newRunner(SilentChecker.class, compilation -> compilation.get());
    String summary =
        checkTwoFamilies(
            runner,
            (family, depth) -> new Source("com/uber/gen/Test.java", "class Test { NoSuch f; }"));
    assertThat(summary)
        .contains(
            "**The run fails:** plain javac rejects a generated program of `back-edge none"
                + " assignment`, `back-edge none argument`.\n");
  }

  @Test
  public void aFamilyRunThatTimesOutStopsTheFamiliesAfterItAndFailsTheRun() throws Exception {
    int[] runs = {0};
    OracleRunner runner =
        newRunner(
            SilentChecker.class,
            compilation -> {
              compilation.get();
              runs[0]++;
              // The warm-up run, every depth under one configuration, and one under the other.
              if (runs[0] == 2 + GrowthOracle.DEPTHS.size()) {
                throw new TimeoutException();
              }
            });
    String summary = checkTwoFamilies(runner, BoundGraphGenerator.Family::source);
    assertThat(summary).contains("0 of 2 growth families checked");
    assertThat(summary)
        .contains(
            "**The run fails:** it saw a crash signature that src/oracles/known-findings.tsv does"
                + " not list; a NullAway run took longer than 300 s on back-edge none assignment");
    assertThat(read("report.md"))
        .contains(
            "- `back-edge none assignment` and every growth family after it, 2 in all: the run"
                + " stopped before their checks finished\n");
  }

  @Test
  public void aFamilyRunThatHangsIsACrashSignedByTheMethodItHungIn() throws Exception {
    boolean[] timedOut = {false};
    OracleRunner runner =
        newRunner(
            BlockingFileChecker.class,
            compilation -> {
              if (!timedOut[0]) {
                timedOut[0] = true;
                awaitBlockedRun();
                throw new TimeoutException();
              }
              compilation.get();
            });
    String summary = checkTwoFamilies(runner, BoundGraphGenerator.Family::source);
    assertThat(summary)
        .contains(
            "stopped after a NullAway run took longer than 300 s on back-edge none assignment at"
                + " depth 2, ");
    assertThat(summary)
        .contains(
            "- `java.util.concurrent.TimeoutException at"
                + " com.uber.nullaway.hang.BlockingFileChecker.matchCompilationUnit`, 1 run");
    assertThat(summary)
        .contains(
            "; a NullAway run took longer than 300 s on back-edge none assignment at depth 2; ");
    assertThat(read("report.md"))
        .contains(
            "- `back-edge none assignment` and every growth family after it, 2 in all: the run"
                + " stopped before their checks finished\n");
  }

  @Test
  public void aGrowthFindingOfAFamilyThatAlsoCrashesIsAReasonTheRunFails() throws Exception {
    long[] nanos = {0};
    OracleRunner runner =
        newRunner(
            NonExperimentalChecker.class,
            compilation -> {
              compilation.get();
              nanos[0] += Duration.ofMillis(2100).toNanos();
            },
            ticker(nanos));
    String summary = checkTwoFamilies(runner, BoundGraphGenerator.Family::source);
    assertThat(summary).contains("0 of 2 growth families checked");
    assertThat(summary).contains("it saw a growth finding that ");
    assertThat(summary).doesNotContain("it checked no growth family");
  }

  @Test
  public void aRunOfFamiliesAloneThatIsOutOfTimeBeforeTheFirstFails() throws Exception {
    Instant[] now = {Instant.EPOCH};
    Clock hourly = clock(() -> now[0] = now[0].plus(Duration.ofHours(1)));
    assertThat(
            run(
                SilentChecker.class,
                "bound-graphs",
                FAMILY.name(),
                "jspecify-nullmarked",
                OracleRunner.RUN_TIMEOUT,
                hourly))
        .isFalse();
    assertThat(read("summary.md"))
        .contains(
            "0 of 1 growth families checked under jspecify-nullmarked, stopped at the time"
                + " budget, ");
    assertThat(read("summary.md"))
        .contains(
            "**The run fails:** it checked no growth family (`back-edge none assignment`: the time"
                + " budget ran out before its check).");
  }

  @Test
  public void aFamilyTheHarnessThrowsOnFailsTheRunAfterTheOtherFamiliesAreChecked()
      throws Exception {
    boolean[] thrown = {false};
    OracleRunner runner =
        newRunner(
            SilentChecker.class,
            compilation -> {
              if (!thrown[0]) {
                thrown[0] = true;
                throw new IllegalStateException("thrown by the harness");
              }
              compilation.get();
            });
    String summary = checkTwoFamilies(runner, BoundGraphGenerator.Family::source);
    assertThat(summary).contains("1 of 2 growth families checked");
    assertThat(summary).doesNotContain("time budget");
    assertThat(summary).contains("the harness threw on `back-edge none assignment`");
    assertThat(read("report.md"))
        .contains(
            """
            ## Seeds and growth families that were not checked

            - `back-edge none assignment`: the harness threw `java.lang.IllegalStateException: thrown by the harness`

            ## New crashes
            """);
  }
}
