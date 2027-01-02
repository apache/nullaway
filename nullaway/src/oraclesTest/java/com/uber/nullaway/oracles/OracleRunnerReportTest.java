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

import com.google.common.collect.ImmutableList;
import com.uber.nullaway.hang.BlockingChecker;
import java.io.IOException;
import java.nio.file.Files;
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

  /** Writes the report of {@code runner} for a run that selected {@link #SEED}. */
  private String writeReport(OracleRunner runner, int done) throws IOException {
    OracleRunner.Selection selection =
        new OracleRunner.Selection(
            "Arguments.", ImmutableList.of(new OracleRunner.Input(SEED, null)), ImmutableList.of());
    return runner.writeReport(temporaryFolder.getRoot().toPath(), done, selection, Duration.ZERO);
  }

  private String read(String file) throws IOException {
    return Files.readString(temporaryFolder.getRoot().toPath().resolve(file));
  }

  @Before
  public void closeTheRelease() {
    BlockingChecker.release.set(new CountDownLatch(1));
    BlockingChecker.blocked.set(new CountDownLatch(1));
  }

  @After
  public void releaseBlockedRuns() {
    BlockingChecker.release.get().countDown();
    BlockingChecker.release.remove();
    BlockingChecker.blocked.remove();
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
    String summary = writeReport(runner, 1);
    assertThat(runner.foundNewCrash()).isTrue();
    assertThat(summary).contains("### New crashes\n\n- `" + SIGNATURE + "`, 1 run, smallest");
  }

  @Test
  public void anUnlistedCrashSignatureIsWrittenAsALineForTheKnownFindings() throws Exception {
    String unused = writeReport(afterACrash(KnownFindings.parse(List.of())), 1);
    String line = read("new-findings.tsv");
    assertThat(line).isEqualTo("crash\t" + SIGNATURE + "\tTODO\n");
    assertThat(KnownFindings.parse(List.of(line.strip().replace("TODO", "#1"))).crash(SIGNATURE))
        .isPresent();
  }

  @Test
  public void aListedCrashSignatureIsKnownAndDoesNotFailTheRun() throws Exception {
    OracleRunner runner = afterACrash(KnownFindings.parse(List.of("crash\t" + SIGNATURE + "\t#1")));
    String summary = writeReport(runner, 1);
    assertThat(runner.foundNewCrash()).isFalse();
    assertThat(summary).contains("### New crashes\n\nNone.");
    assertThat(read("new-findings.tsv")).isEmpty();
  }

  @Test
  public void aRelationThatThrowsIsCountedAndTheSeedIsStillCompiled() throws Exception {
    OracleRunner runner = afterACrash(KnownFindings.parse(List.of()), ImmutableList.of(THROWING));
    String summary = writeReport(runner, 1);
    assertThat(summary).contains("A relation or a mutator threw 1 time; standard error");
    assertThat(runner.foundNewCrash()).isTrue();
  }

  @Test
  public void aRelationThatThrowsFailsTheRun() throws Exception {
    OracleRunner runner =
        afterACrash(
            KnownFindings.parse(List.of("crash\t" + SIGNATURE + "\t#1")),
            ImmutableList.of(THROWING));
    assertThat(writeReport(runner, 1))
        .contains("**The run fails:** a relation or a mutator threw.\n");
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
        BlockingChecker.blocked.get().await();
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
    OracleRunner runner = afterATimeout(KnownFindings.parse(List.of()), timeOutFirst(1));
    String summary = writeReport(runner, 0);
    assertThat(runner.foundNewCrash()).isTrue();
    assertThat(summary)
        .contains("### New crashes\n\n- `" + TIMEOUT_SIGNATURE + "`, 1 run, smallest");
    assertThat(summary)
        .contains(
            "0 of 1 seeds checked, stopped after a NullAway run took longer than 5 s on A.java#a, ");
    assertThat(read("report.md")).contains("| seed | 0 | 0 | 0 | 1 |");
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
  public void aTimeoutAfterACheckedSeedFailsTheRun() throws Exception {
    BlockingChecker.release.get().countDown();
    AtomicInteger finishing = new AtomicInteger(1);
    OracleRunner runner =
        new OracleRunner(
            KnownFindings.parse(List.of()),
            new Compiler(BlockingChecker.class),
            Duration.ofSeconds(5),
            List.of("annotation"),
            compilation -> {
              if (finishing.getAndDecrement() <= 0) {
                throw new TimeoutException();
              }
              compilation.get();
            });
    List<String> configs = List.of("legacy");
    ImmutableList<Relation> relations = ImmutableList.of();
    runner.check(SEED, configs, relations, false, 1, 0);
    assertThrows(
        OracleRunner.RunTimedOutException.class,
        () -> runner.check(SEED, configs, relations, false, 1, 0));
    assertThat(writeReport(runner, 1))
        .contains("**The run fails:** javac alone took longer than 5 s on A.java#a.");
  }

  @Test
  public void aTimeoutThatJavacAloneReachesTooFailsTheRunWithoutACrash() throws Exception {
    OracleRunner runner = afterATimeout(KnownFindings.parse(List.of()), timeOutFirst(2));
    String summary = writeReport(runner, 0);
    assertThat(runner.foundNewCrash()).isFalse();
    assertThat(runner.failed()).isTrue();
    assertThat(summary)
        .contains(
            "0 of 1 seeds checked, stopped after javac alone took longer than 5 s on A.java#a, ");
  }

  /** Asserts that no thread a runner has started for NullAway is left after a minute. */
  private static void assertRunThreadsEnd() throws InterruptedException {
    for (Thread thread : Thread.getAllStackTraces().keySet()) {
      if (thread.getName().equals("nullaway-oracles-run")) {
        thread.join(Duration.ofMinutes(1).toMillis());
        assertWithMessage("%s is alive", thread).that(thread.isAlive()).isFalse();
      }
    }
  }

  @Test
  public void theRunThreadEndsAfterTheLastRun() throws Exception {
    OracleRunner unused = afterACrash(KnownFindings.parse(List.of()));
    assertRunThreadsEnd();
  }

  @Test
  public void theRunThreadEndsAfterARunThatTimedOutReturns() throws Exception {
    OracleRunner unused = afterATimeout(KnownFindings.parse(List.of()), timeOutFirst(1));
    BlockingChecker.release.get().countDown();
    assertRunThreadsEnd();
  }

  @Test
  public void theRunThreadEndsAfterTheHarnessThrowsOnIt() throws Exception {
    OracleRunner runner = new OracleRunner(KnownFindings.parse(List.of()), new Compiler());
    Seed absolute = new Seed("D", ImmutableList.of(new Source("/D.java", "class D {}")));
    List<String> configs = List.of("legacy");
    ImmutableList<Relation> relations = ImmutableList.of();
    assertThrows(
        IllegalArgumentException.class,
        () -> runner.check(absolute, configs, relations, false, 1, 0));
    assertRunThreadsEnd();
  }

  @Test
  public void aStackOverflowIsANewCrashAndFailsTheRun() {
    OracleRunner runner =
        new OracleRunner(
            KnownFindings.parse(List.of()), new Compiler(CompilerTest.RecursingChecker.class));
    runner.check(SEED, List.of("legacy"), ImmutableList.of(), false, 1, 0);
    assertThat(runner.foundNewCrash()).isTrue();
    assertThat(runner.failed()).isTrue();
  }

  @Test
  public void aRunWithoutANewCrashOrATimeoutDoesNotFail() {
    OracleRunner runner = afterACrash(KnownFindings.parse(List.of("crash\t" + SIGNATURE + "\t#1")));
    assertThat(runner.failed()).isFalse();
  }

  /** Returns a seed of one class with a method {@code name}, whose length is that of the input. */
  private static Seed seedWithMethod(String name) {
    return new Seed(
        name + "<b>",
        ImmutableList.of(
            new Source("com/uber/A.java", "package com.uber; class A { void " + name + "() {} }")));
  }

  @Test
  public void theSmallestInputOfACrashIsKeptWithItsSources() throws Exception {
    OracleRunner runner =
        new OracleRunner(
            KnownFindings.parse(List.of()), new Compiler(CompilerTest.ThrowingChecker.class));
    runner.check(seedWithMethod("large"), List.of("legacy"), ImmutableList.of(), false, 1, 0);
    runner.check(
        seedWithMethod("s"), List.of("jspecify", "legacy"), ImmutableList.of(), false, 1, 0);
    runner.check(seedWithMethod("medium"), List.of("legacy"), ImmutableList.of(), false, 1, 0);
    assertThat(writeReport(runner, 3))
        .contains("4 runs, smallest input under `jspecify`: `s<b>` (crash-1)");
    assertThat(read("report.md"))
        .contains(
            "## New crashes\n\n- [`"
                + SIGNATURE
                + "`](crash-1/README.md), 4 runs, smallest input under `jspecify`\n");
    assertThat(read("crash-1/src/com/uber/A.java")).contains("void s()");
    assertThat(read("crash-1/README.md")).contains("NullAway runs with this signature: 4\n");
    assertThat(read("crash-1/README.md")).contains("at " + CompilerTest.class.getName());
  }

  @Test
  public void aListedCrashIsUnderTheKnownCrashesWithItsVerdictAndAnUnseenEntryUnderTheUnseen()
      throws Exception {
    OracleRunner runner =
        afterACrash(
            KnownFindings.parse(
                List.of("crash\t" + SIGNATURE + "\t#1", "crash\tother.Error at nowhere\t#2")));
    String unused = writeReport(runner, 1);
    String report = read("report.md");
    assertThat(report).contains("## New crashes\n\nNone.\n");
    assertThat(report)
        .contains(
            "## Known crashes\n\n- [`"
                + SIGNATURE
                + "`](crash-1/README.md), #1, 1 run, smallest input under `legacy`\n");
    assertThat(report)
        .contains(
            """
            ## Known findings not seen in this run

            - line 2: `crash other.Error at nowhere`, #2
            """);
  }

  @Test
  public void aReportReplacesTheFindingsOfTheReportBeforeIt() throws Exception {
    String first = writeReport(afterACrash(KnownFindings.parse(List.of())), 1);
    assertThat(first).contains("(crash-1)");
    OracleRunner clean = new OracleRunner(KnownFindings.parse(List.of()), new Compiler());
    clean.check(SEED, List.of("legacy"), ImmutableList.of(), false, 1, 0);
    String unused = writeReport(clean, 1);
    assertThat(temporaryFolder.getRoot().list())
        .asList()
        .containsExactly("new-findings.tsv", "report.md", "summary.md");
  }

  /**
   * Rewrites any seed to a null-marked class that dereferences {@code null}, so that only the
   * rewrite gets a warning, and is compared only under {@code jspecify-nullmarked}.
   */
  private static final Relation NULL_MARKED_ONLY =
      new Relation() {
        @Override
        public String name() {
          return "null-marked-only";
        }

        @Override
        public ImmutableList<ImmutableList<Source>> variants(Seed seed) {
          return ImmutableList.of(
              ImmutableList.of(
                  new Source(
                      "com/uber/A.java",
                      "package com.uber; @org.jspecify.annotations.NullMarked class A { void f() {"
                          + " Object o = null; o.hashCode(); } }")));
        }

        @Override
        public boolean appliesUnder(List<String> options) {
          return options.equals(OracleRunner.CONFIGS.get("jspecify-nullmarked"));
        }

        @Override
        public String sideMeaning(String side) {
          return "meaning of " + side;
        }
      };

  @Test
  public void aRelationIsComparedOnlyUnderTheConfigurationsItAppliesUnder() throws Exception {
    OracleRunner runner = new OracleRunner(KnownFindings.parse(List.of()), new Compiler());
    runner.check(
        new Seed(
            "A.java#a",
            ImmutableList.of(
                new Source(
                    "com/uber/A.java",
                    "package com.uber; @org.jspecify.annotations.NullMarked class A { void f() {}"
                        + " }"))),
        List.of("legacy", "jspecify-nullmarked"),
        ImmutableList.of(NULL_MARKED_ONLY),
        false,
        1,
        0);
    String unused = writeReport(runner, 1);
    assertThat(read("report.md"))
        .contains(
            "| null-marked-only | `A.java#a` | on the rewrite (meaning of right) |"
                + " `[NullAway] dereferenced expression '_' is @Nullable` | jspecify-nullmarked |");
    // once for the legacy configuration, where the relation is not compared
    assertThat(read("report.md")).contains("- null-marked-only: not applicable: 1\n");
    String readme = read("null-marked-only-1/README.md");
    assertThat(readme).contains("Only in `left` (meaning of left):");
    assertThat(readme).contains("Only in `right` (meaning of right):");
  }

  @Test
  public void aRelationThatAppliesUnderNoConfigurationOfTheRunIsNotAskedForVariants()
      throws Exception {
    Relation throwingUnderNone =
        new Relation() {
          @Override
          public String name() {
            return "throwing-under-none";
          }

          @Override
          public ImmutableList<ImmutableList<Source>> variants(Seed seed) {
            throw new IllegalStateException("thrown by the relation");
          }

          @Override
          public boolean appliesUnder(List<String> options) {
            return false;
          }
        };
    OracleRunner runner =
        afterACrash(KnownFindings.parse(List.of()), ImmutableList.of(throwingUnderNone, THROWING));
    String summary = writeReport(runner, 1);
    assertThat(summary).contains("A relation or a mutator threw 1 time;");
  }

  /**
   * Rewrites {@link #SEED_WITH_TWO_DEREFERENCES} so that the warning on line 5 changes its message
   * and the one on line 6 goes away, and compares only the lines that carry a warning.
   */
  private static final Relation LINES_ONLY =
      new Relation() {
        @Override
        public String name() {
          return "lines-only";
        }

        @Override
        public ImmutableList<ImmutableList<Source>> variants(Seed seed) {
          return ImmutableList.of(
              ImmutableList.of(
                  new Source(
                      "com/uber/A.java",
                      """
                      package com.uber;
                      class A {
                        static void sink(Object o) {}
                        void f(@javax.annotation.Nullable Object o, @javax.annotation.Nullable Object p) {
                          sink(o);
                          p = new Object(); p.hashCode();
                        }
                      }
                      """)));
        }

        @Override
        public boolean comparesLinesOnly() {
          return true;
        }
      };

  private static final Seed SEED_WITH_TWO_DEREFERENCES =
      new Seed(
          "A.java#two",
          ImmutableList.of(
              new Source(
                  "com/uber/A.java",
                  """
                  package com.uber;
                  class A {
                    static void sink(Object o) {}
                    void f(@javax.annotation.Nullable Object o, @javax.annotation.Nullable Object p) {
                      o.hashCode();
                      p.hashCode();
                    }
                  }
                  """)));

  @Test
  public void aRelationThatComparesLinesReportsOnlyALineThatLostEveryWarning() throws Exception {
    OracleRunner runner = new OracleRunner(KnownFindings.parse(List.of()), new Compiler());
    runner.check(
        SEED_WITH_TWO_DEREFERENCES, List.of("legacy"), ImmutableList.of(LINES_ONLY), false, 1, 0);
    String unused = writeReport(runner, 1);
    assertThat(read("lines-only-1/README.md"))
        .endsWith(
            """
            `left` is the seed, `right` the rewrite. Only lines are compared: a line with a warning \
            on both sides is not listed, even if the messages differ.

            Only in `left`:

            - `com/uber/A.java:6 | [NullAway] dereferenced expression '_' is @Nullable`

            Only in `right`:

            - nothing
            """);
  }

  /** Returns the report of a comparison of {@code source} under {@code generic-identity}. */
  private String reportOfGenericIdentity(String source) throws Exception {
    OracleRunner runner = new OracleRunner(KnownFindings.parse(List.of()), new Compiler());
    runner.check(
        new Seed("A.java#a", ImmutableList.of(new Source("com/uber/A.java", source))),
        List.of("jspecify-nullmarked"),
        ImmutableList.of(AttributedRelations.GENERIC_IDENTITY),
        false,
        1,
        0);
    return writeReport(runner, 1);
  }

  @Test
  public void nullAwayWarnsOnTheSameLinesAfterGenericIdentity() throws Exception {
    // OK 1, INVALID 0, CRASH 0, TIMEOUT 0, Agree 1, Diverge 0
    assertThat(
            reportOfGenericIdentity(
                """
                package com.uber;
                import org.jspecify.annotations.*;
                @NullMarked class A {
                  static void sink(Object o) {}
                  void f(@Nullable Object p, @Nullable Object q, @Nullable Object r, @Nullable Object s) {
                    sink(p); // a warning on both sides
                    @Nullable Object v = q; // none
                    if (r != null) { sink(r); } // none
                    if (s == null) { s.hashCode(); } // a warning on both sides
                  }
                }
                """))
        .contains("| generic-identity | 1 | 0 | 0 | 0 | 1 | 0 |");
  }

  /**
   * NullAway accepts each method because of a fact about an expression, or the form of one. A
   * relation that wraps the expression adds a warning to the method. A new handler that relies on
   * either needs a method here.
   */
  @Test
  public void genericIdentityCutsNoFactThatNullAwayReads() throws Exception {
    assertThat(
            reportOfGenericIdentity(
                """
                package com.uber;
                import static java.lang.Integer.valueOf;
                import com.uber.nullaway.annotations.*;
                import java.util.*;
                import java.util.function.*;
                import java.util.stream.*;
                import org.jspecify.annotations.*;
                @NullMarked class A {
                  @Nullable Object item;
                  @Nullable A next;
                  Object set;
                  interface At { @Nullable Object at(long k); }
                  static class Foo { @Nullable String bar; String baz = ""; }
                  static @Nullable Object cur() { return null; }
                  A() {
                    inject(this);
                    check();
                  }
                  private static void inject(A a) { a.set = ""; }
                  private void check() { Objects.requireNonNull(set); }
                  @RequiresNonNull("item") void run() {}
                  @EnsuresNonNullIf("item") boolean has() { return item != null; }
                  void arrayElement(@Nullable Object[] a) {
                    a[0].hashCode();
                    a[0].hashCode();
                  }
                  void staticCall() {
                    A.cur().hashCode();
                    A.cur().hashCode();
                  }
                  interface AtBoxed { @Nullable Object at(Integer k); }
                  void staticImportOfValueOf(AtBoxed r) {
                    if (r.at(valueOf(42)) != null) {
                      r.at(valueOf(42)).hashCode();
                    }
                  }
                  void constantsOfTwoTypes(At r) {
                    r.at(0L).hashCode();
                    r.at(0).hashCode();
                  }
                  void assignment(@Nullable String y) {
                    @Nullable String x;
                    if (Objects.equals(x = y, "a")) {
                      x.hashCode();
                    }
                  }
                  void loop(int i) {
                    Object p = new Object();
                    while (i-- > 0) {
                      p.hashCode();
                      p = cur();
                      p.hashCode();
                    }
                  }
                  void loopUpdate(@Nullable A n) {
                    for (A q = n; q != null; q = q.next) {
                      q.hashCode();
                    }
                    for (A q = n; ; q = q.next)
                      q.hashCode();
                  }
                  void nestedClass(@Nullable Object p) {
                    p.hashCode();
                    new Object() {
                      void f() {
                        p.toString();
                      }
                    };
                  }
                  void requiredField() {
                    if (Objects.nonNull(item)) {
                      run();
                    }
                  }
                  @EnsuresNonNull("item") void ensuredField() {
                    item.hashCode();
                  }
                  @EnsuresNonNullIf("item") boolean castCondition() {
                    return (Boolean) (item != null);
                  }
                  void castThis() {
                    if (((A) this).has()) {
                      item.hashCode();
                    }
                  }
                  void receiverOfAContractMethod(A[] a) {
                    if (a[0].has()) {
                      a[0].item.hashCode();
                    }
                  }
                  void mapKey(Map<Integer, Object> m, int i, Map<String, Object> n, String[] ks) {
                    if (m.containsKey(Integer.valueOf(i))) {
                      m.get(Integer.valueOf(i)).hashCode();
                    }
                    if (n.containsKey(ks[0])) {
                      n.get(ks[0]).hashCode();
                    }
                  }
                  void filteredStream(Stream<Foo> foos) {
                    foos.filter(foo -> foo.bar != null).forEach(foo -> foo.bar.length());
                  }
                  void sortedStream(Stream<Foo> foos) {
                    foos.filter(foo -> foo.bar != null).sorted().forEach(foo -> foo.bar.length());
                  }
                  void mapKeyInside(Map<Integer, Object> m, String s, Object[] a) {
                    if (m.containsKey(s.length())) {
                      m.get(s.length()).hashCode();
                    }
                    if (m.containsKey(a.length)) {
                      m.get(a.length).hashCode();
                    }
                  }
                  void getOfTwoMapTypes(HashMap<String, Object> m, String k) {
                    m.get(k).hashCode();
                    ((Map<String, Object>) m).get(k).hashCode();
                  }
                  void filterFact(Stream<A> all) {
                    all.filter(a -> a.has()).map(b -> b.item.hashCode());
                  }
                  void filterObject(Stream<A> all) {
                    all.filter(new Predicate<A>() { public boolean test(A a) { return Objects.nonNull(a.get()); } })
                        .map(b -> b.get().hashCode());
                  }
                  @Nullable Object get() { return item; }
                  void tryFinally(Object p) {
                    Object v = null;
                    try {
                      v = p;
                    } finally {
                      v.hashCode();
                    }
                  }
                  Object tryCatch(Object p, @Nullable Object q) {
                    try {
                      return p;
                    } catch (RuntimeException e) {
                      return q;
                    }
                  }
                  int unboxedInitializer(@Nullable Integer p) {
                    int i = p;
                    return i + p.hashCode();
                  }
                  void unboxedAssignment(long[] a, @Nullable Long p) {
                    a[0] = p;
                    p.hashCode();
                  }
                  void doLoop(int i) {
                    Object p = new Object();
                    do {
                      p.hashCode();
                      p = cur();
                      p.hashCode();
                    } while (i-- > 0);
                  }
                  Object functionObject(Stream<Foo> foos) {
                    return foos.filter(foo -> foo.bar != null).map(
                        new Function<Foo, Integer>() { public Integer apply(Foo f) { return f.bar.length(); } });
                  }
                  Object collector(Stream<Foo> foos) {
                    return foos.filter(foo -> foo.bar != null).collect(
                        Collectors.<Foo, String, Integer>toMap(f -> f.baz, f -> f.bar.length()));
                  }
                }
                """))
        .contains("| generic-identity | 1 | 0 | 0 | 0 | 1 | 0 |");
  }
}
