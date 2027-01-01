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
import com.uber.nullaway.hang.BlockingChecker;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * A crash signature the known findings do not list fails the run, appears under the new crashes of
 * the summary, and is written to {@code new-findings.tsv} as a line that parses once its verdict is
 * filled in; a listed signature does none of these. A NullAway run that outlives the timeout stops
 * and fails the run, and is recorded as a crash where javac alone is fast enough.
 */
public class OracleRunnerReportTest {

  @Rule public final TemporaryFolder temporaryFolder = new TemporaryFolder();

  /**
   * The signature of every crash of {@link CompilerTest.ThrowingChecker}, which is not NullAway.
   */
  private static final String SIGNATURE =
      "java.lang.IllegalStateException at " + CrashSignature.NO_NULLAWAY_FRAME;

  private static final Seed SEED =
      new Seed(
          "A.java#a",
          ImmutableList.of(
              new Source("com/uber/A.java", "package com.uber; class A { void f() {} }")));

  /**
   * Returns a runner that has checked {@link #SEED} with a checker that throws on every method, so
   * that its one finding is a crash.
   */
  private static OracleRunner afterACrash(KnownFindings known) {
    return afterACrash(known, ImmutableList.of());
  }

  private static OracleRunner afterACrash(KnownFindings known, ImmutableList<Relation> relations) {
    OracleRunner runner = new OracleRunner(known, new Compiler(CompilerTest.ThrowingChecker.class));
    runner.check(SEED, List.of("legacy"), relations, false, 1, 0);
    return runner;
  }

  @Before
  public void closeTheRelease() {
    BlockingChecker.release = new CountDownLatch(1);
    BlockingChecker.blocked = new CountDownLatch(1);
  }

  @After
  public void releaseBlockedRuns() {
    BlockingChecker.release.countDown();
  }

  /** Throws from {@link Relation#variants}, standing in for a defect of a relation. */
  private static final Relation THROWING =
      new Relation() {
        @Override
        public String name() {
          return "throwing";
        }

        @Override
        public ImmutableList<ImmutableList<Source>> variants(Seed seed) {
          throw new IllegalStateException("thrown by the relation");
        }
      };

  @Test
  public void anUnlistedCrashSignatureIsNewInTheSummaryAndFailsTheRun() throws Exception {
    OracleRunner runner = afterACrash(KnownFindings.parse(List.of()));
    String summary = runner.writeReport(temporaryFolder.getRoot().toPath(), 1, 1, Duration.ZERO);
    assertThat(runner.foundNewCrash()).isTrue();
    assertThat(summary).contains("### New crashes\n\n- `" + SIGNATURE + "`, 1 inputs");
  }

  @Test
  public void anUnlistedCrashSignatureIsWrittenAsALineForTheKnownFindings() throws Exception {
    Path out = temporaryFolder.getRoot().toPath();
    afterACrash(KnownFindings.parse(List.of())).writeReport(out, 1, 1, Duration.ZERO);
    String line = Files.readString(out.resolve("new-findings.tsv"));
    assertThat(line).isEqualTo("crash\t" + SIGNATURE + "\tTODO\n");
    assertThat(KnownFindings.parse(List.of(line.strip().replace("TODO", "#1"))).crash(SIGNATURE))
        .isPresent();
  }

  @Test
  public void aListedCrashSignatureIsKnownAndDoesNotFailTheRun() throws Exception {
    Path out = temporaryFolder.getRoot().toPath();
    OracleRunner runner = afterACrash(KnownFindings.parse(List.of("crash\t" + SIGNATURE + "\t#1")));
    String summary = runner.writeReport(out, 1, 1, Duration.ZERO);
    assertThat(runner.foundNewCrash()).isFalse();
    assertThat(summary).contains("### New crashes\n\nNone.");
    assertThat(Files.readString(out.resolve("new-findings.tsv"))).isEmpty();
  }

  @Test
  public void aRelationThatThrowsIsCountedAndTheSeedIsStillCompiled() throws Exception {
    OracleRunner runner = afterACrash(KnownFindings.parse(List.of()), ImmutableList.of(THROWING));
    String summary = runner.writeReport(temporaryFolder.getRoot().toPath(), 1, 1, Duration.ZERO);
    assertThat(summary).contains("A relation or a mutator threw 1 times");
    assertThat(runner.foundNewCrash()).isTrue();
  }

  /** The signature of a {@link BlockingChecker} run that took longer than the timeout. */
  private static final String TIMEOUT_SIGNATURE =
      "java.util.concurrent.TimeoutException at com.uber.nullaway.hang.BlockingChecker.matchMethod";

  /**
   * Returns a wait under which the first {@code count} compilations time out, once {@link
   * BlockingChecker} blocks the first of them, and the others finish.
   */
  private static OracleRunner.Wait timeOutFirst(int count) {
    AtomicInteger remaining = new AtomicInteger(count);
    return compilation -> {
      if (remaining.getAndDecrement() > 0) {
        BlockingChecker.blocked.await();
        throw new TimeoutException();
      }
      compilation.get();
    };
  }

  /**
   * Returns a runner that has checked {@link #SEED} with a checker that blocks until the test ends,
   * after asserting that {@link OracleRunner#check} threw.
   */
  private static OracleRunner afterATimeout(KnownFindings known, OracleRunner.Wait wait) {
    OracleRunner runner =
        new OracleRunner(
            known,
            new Compiler(BlockingChecker.class),
            Duration.ofSeconds(5),
            List.of("annotation"),
            wait);
    List<String> configs = List.of("legacy");
    ImmutableList<Relation> relations = ImmutableList.of();
    assertThrows(
        OracleRunner.RunTimedOutException.class,
        () -> runner.check(SEED, configs, relations, false, 1, 0));
    return runner;
  }

  @Test
  public void aRunLongerThanTheTimeoutIsANewCrashSignedByTheMethodItHungIn() throws Exception {
    Path out = temporaryFolder.getRoot().toPath();
    OracleRunner runner = afterATimeout(KnownFindings.parse(List.of()), timeOutFirst(1));
    String summary = runner.writeReport(out, 0, 1, Duration.ZERO);
    assertThat(runner.foundNewCrash()).isTrue();
    assertThat(summary).contains("### New crashes\n\n- `" + TIMEOUT_SIGNATURE + "`, 1 inputs");
    assertThat(summary)
        .contains("0 of 1 seeds (stopped after a NullAway run took longer than 5 s on A.java#a)");
    assertThat(Files.readString(out.resolve("report.md"))).contains("| seed | 0 | 0 | 0 | 1 |");
  }

  @Test
  public void aRunLongerThanTheTimeoutFailsTheRunEvenWhenItsSignatureIsKnown() {
    OracleRunner runner =
        afterATimeout(
            KnownFindings.parse(List.of("crash\t" + TIMEOUT_SIGNATURE + "\t#1")), timeOutFirst(1));
    assertThat(runner.foundNewCrash()).isFalse();
    assertThat(runner.failed()).isTrue();
  }

  @Test
  public void aTimeoutThatJavacAloneReachesTooFailsTheRunWithoutACrash() throws Exception {
    OracleRunner runner = afterATimeout(KnownFindings.parse(List.of()), timeOutFirst(2));
    String summary = runner.writeReport(temporaryFolder.getRoot().toPath(), 0, 1, Duration.ZERO);
    assertThat(runner.foundNewCrash()).isFalse();
    assertThat(runner.failed()).isTrue();
    assertThat(summary)
        .contains("0 of 1 seeds (stopped after javac alone took longer than 5 s on A.java#a)");
  }

  @Test
  public void aStackOverflowIsANewCrashAndFailsTheRun() {
    OracleRunner runner =
        new OracleRunner(
            KnownFindings.parse(List.of()), new Compiler(CompilerTest.RecursingChecker.class));
    runner.check(SEED, List.of("legacy"), ImmutableList.of(), false, 1, 0);
    assertThat(runner.failed()).isTrue();
  }

  @Test
  public void aRunWithoutANewCrashOrATimeoutDoesNotFail() {
    OracleRunner runner = afterACrash(KnownFindings.parse(List.of("crash\t" + SIGNATURE + "\t#1")));
    assertThat(runner.failed()).isFalse();
  }
}
