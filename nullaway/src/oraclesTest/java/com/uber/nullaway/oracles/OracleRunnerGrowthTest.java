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
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.errorprone.BugPattern;
import com.google.errorprone.bugpatterns.BugChecker;
import com.uber.nullaway.hang.BlockingChecker;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * A growth finding the known findings do not list fails the run, appears in the summary under its
 * configuration, and is written to {@code new-findings.tsv}; a listed one does none of these. A run
 * that selects growth families alone passes only if it checked one, and its report names the
 * families it did not check.
 */
public class OracleRunnerGrowthTest {

  @Rule public final TemporaryFolder temporaryFolder = new TemporaryFolder();

  private static final BoundGraphGenerator.Family FAMILY =
      new BoundGraphGenerator.Family(
          BoundGraphGenerator.Shape.BACK_EDGE,
          BoundGraphGenerator.Nullness.NONE,
          BoundGraphGenerator.Use.ASSIGNMENT);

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
   */
  private boolean run(
      Class<? extends BugChecker> checker, String sources, String filter, String configs)
      throws Exception {
    return run(checker, sources, filter, configs, OracleRunner.RUN_TIMEOUT, Clock.systemUTC());
  }

  private boolean run(
      Class<? extends BugChecker> checker,
      String sources,
      String filter,
      String configs,
      Duration runTimeout,
      Clock clock)
      throws Exception {
    String[] argv = {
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
      "1"
    };
    return OracleRunner.run(
        argv, module(), new Compiler(checker), runTimeout, clock, SlowFromDepthThreeChecker.TICKER);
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
        .containsMatch(
            "### New growth findings\n\n- `back-edge none assignment` under `jspecify-experimental`:"
                + " depth 3 took 4\\.60 s");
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
    assertThat(read("new-findings.tsv")).isEqualTo("growth\tback-edge\tnone\tassignment\tTODO\n");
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
        .containsMatch("## Known growth findings\n\n- `back-edge none assignment` .*, #1\n");
    assertThat(read("new-findings.tsv")).isEmpty();
  }

  /** Reports nothing. */
  @BugPattern(summary = "Reports nothing", severity = BugPattern.SeverityLevel.WARNING)
  public static class SilentChecker extends BugChecker {}

  @Test
  public void aRunOfTheFamiliesTheFilterMatchesPassesWithoutASeed() throws Exception {
    assertThat(run(SilentChecker.class, "bound-graphs", "back-edge none", "jspecify-nullmarked"))
        .isTrue();
    assertThat(read("summary.md"))
        .contains(", 0 of 0 seeds checked, 9 of 9 growth families checked");
    assertThat(read("report.md"))
        .contains("## Seeds and growth families that were not checked\n\nNone.\n");
  }

  @Test
  public void checkedFamiliesDoNotMakeUpForSeedsThatDoNotCompile() throws Exception {
    writeSeed("import no.such.Type; class A {}");
    assertThat(run(SilentChecker.class, "tests,bound-graphs", "se", "jspecify-nullmarked"))
        .isFalse();
    assertThat(read("summary.md")).contains("**The run fails:** it checked no seed.");
  }

  @Test
  public void argumentsThatSelectNeitherASeedNorAFamilyAreRejected() {
    assertThat(
            assertThrows(
                    IllegalArgumentException.class,
                    () -> run(SilentChecker.class, "bound-graphs", "", "legacy,jspecify"))
                .getMessage())
        .endsWith("bound-graphs runs only under jspecify-nullmarked, jspecify-experimental");
    assertThat(
            assertThrows(
                    IllegalArgumentException.class,
                    () -> run(SilentChecker.class, "bound-graphs", "noSuch", "jspecify-nullmarked"))
                .getMessage())
        .startsWith("No seed of --seeds bound-graphs matches --filter 'noSuch'");
  }

  @Test
  public void aCrashOnAFamilyIsACrashAndNotAGrowthFinding() throws Exception {
    assertThat(
            run(
                CompilerTest.ThrowingChecker.class,
                "bound-graphs",
                FAMILY.name(),
                "jspecify-nullmarked"))
        .isFalse();
    assertThat(read("summary.md")).contains("1 of 1 growth families checked");
    assertThat(read("summary.md")).contains("`back-edge none assignment at depth 2` (crash-1)");
    assertThat(read("summary.md")).contains("### New growth findings\n\nNone.");
  }

  @Test
  public void aFamilyRunThatTimesOutStopsTheFamiliesAfterItAndFailsTheRun() throws Exception {
    BlockingChecker.release = new CountDownLatch(1);
    try {
      assertThat(
              run(
                  BlockingChecker.class,
                  "bound-graphs",
                  "back-edge none",
                  "jspecify-nullmarked",
                  Duration.ZERO,
                  Clock.systemUTC()))
          .isFalse();
    } finally {
      BlockingChecker.release.countDown();
    }
    assertThat(read("summary.md"))
        .contains(" took longer than 0 s on back-edge none assignment at depth 2");
    assertThat(read("report.md"))
        .contains(
            "- `back-edge none assignment` and every growth family after it, 9 in all: the run"
                + " stopped before it finished\n");
  }

  @Test
  public void aRunOfFamiliesAloneThatIsOutOfTimeBeforeTheFirstFails() throws Exception {
    Instant[] now = {Instant.EPOCH};
    Clock hourly =
        new Clock() {
          @Override
          public Instant instant() {
            now[0] = now[0].plus(Duration.ofHours(1));
            return now[0];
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
        .contains("0 of 1 growth families checked, stopped at the time budget, ");
    assertThat(read("summary.md")).contains("**The run fails:** it checked no growth family.");
  }

  @Test
  public void aFamilyTheHarnessThrowsOnFailsTheRunAfterTheOtherFamiliesAreChecked()
      throws Exception {
    boolean[] thrown = {false};
    OracleRunner runner =
        new OracleRunner(
            KnownFindings.parse(List.of()),
            new Compiler(SilentChecker.class),
            OracleRunner.RUN_TIMEOUT,
            List.of("annotation"),
            compilation -> {
              if (!thrown[0]) {
                thrown[0] = true;
                throw new IllegalStateException("thrown by the harness");
              }
              compilation.get();
            },
            SlowFromDepthThreeChecker.TICKER);
    ImmutableList<BoundGraphGenerator.Family> families =
        BoundGraphGenerator.families().subList(0, 2);
    runner.checkGrowth(families, List.of("jspecify-nullmarked"), Instant.MAX, Clock.systemUTC());
    String summary =
        runner.writeReport(
            module().resolve("build/oracles"),
            0,
            new OracleRunner.Selection("", ImmutableList.of(), ImmutableList.of(), families),
            Duration.ZERO);
    assertThat(summary).contains("1 of 2 growth families checked");
    assertThat(summary).contains("the harness threw on `back-edge none assignment`");
  }
}
