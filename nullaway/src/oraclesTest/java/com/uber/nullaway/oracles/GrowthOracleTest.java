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

import com.google.common.truth.Expect;
import com.uber.nullaway.oracles.BoundGraphGenerator.Family;
import com.uber.nullaway.oracles.BoundGraphGenerator.Nullness;
import com.uber.nullaway.oracles.BoundGraphGenerator.Shape;
import com.uber.nullaway.oracles.BoundGraphGenerator.Use;
import com.uber.nullaway.oracles.GrowthOracle.Measurement;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.Rule;
import org.junit.Test;

/**
 * A run is slow at two seconds, or, once it takes half a second, at four times the time of the run
 * one level before it or three times that of the run two levels before it. The check of a family
 * stops at the first slow depth, repeats a slow run under four seconds once and keeps the faster
 * time, and stops without a finding at a run that ends without warnings.
 */
public class GrowthOracleTest {

  @Rule public final Expect expect = Expect.create();

  private static final Family FAMILY = new Family(Shape.BACK_EDGE, Nullness.NONE, Use.ASSIGNMENT);

  /**
   * Stands in for NullAway: each run at a depth returns the next time scripted for that depth, in
   * milliseconds, where -1 is a run that ends without warnings; a depth whose script is used up
   * runs in 100 ms. Records the depth of every run.
   */
  private static final class ScriptedRunner implements GrowthOracle.Runner {
    private final Map<Integer, Deque<Long>> script = new HashMap<>();
    final List<Integer> runs = new ArrayList<>();

    ScriptedRunner at(int depth, long... millis) {
      Deque<Long> queue = new ArrayDeque<>();
      for (long m : millis) {
        queue.add(m);
      }
      script.put(depth, queue);
      return this;
    }

    @Override
    public @Nullable Duration run(int depth, Source source) {
      runs.add(depth);
      Deque<Long> queue = script.get(depth);
      long millis = queue == null || queue.isEmpty() ? 100 : queue.poll();
      return millis < 0 ? null : Duration.ofMillis(millis);
    }
  }

  private static Duration ms(long millis) {
    return Duration.ofMillis(millis);
  }

  /**
   * Checks whether a run of {@code millis} at {@code depth} is slow after one of {@code
   * previousMillis} at {@code previousDepth}.
   */
  private void expectSlow(
      int previousDepth, long previousMillis, int depth, long millis, boolean slow) {
    expect
        .withMessage(
            "%s ms at depth %s is slow after %s ms at depth %s",
            millis, depth, previousMillis, previousDepth)
        .that(
            GrowthOracle.isSlow(
                new Measurement(previousDepth, ms(previousMillis)),
                new Measurement(depth, ms(millis))))
        .isEqualTo(slow);
  }

  @Test
  public void aRunIsSlowFromTwoSecondsWhateverTheRunBeforeIt() {
    expect
        .withMessage("2000 ms at the first depth is slow")
        .that(GrowthOracle.isSlow(null, new Measurement(2, ms(2000))))
        .isTrue();
    expect
        .withMessage("1999 ms at the first depth is slow")
        .that(GrowthOracle.isSlow(null, new Measurement(2, ms(1999))))
        .isFalse();
    expectSlow(3, 1900, 4, 2000, true);
  }

  @Test
  public void aRunOneLevelDeeperIsSlowAtFourTimesTheTimeOnceItTakesHalfASecond() {
    expectSlow(3, 200, 4, 800, true);
    expectSlow(3, 200, 4, 799, false);
    expectSlow(3, 100, 4, 500, true);
    expectSlow(3, 100, 4, 499, false);
  }

  @Test
  public void aRunTwoLevelsDeeperIsSlowAtThreeTimesTheTimeOnceItTakesHalfASecond() {
    expectSlow(8, 200, 10, 600, true);
    expectSlow(8, 200, 10, 599, false);
    expectSlow(8, 100, 10, 500, true);
    expectSlow(8, 100, 10, 499, false);
  }

  @Test
  public void aCostThatDoublesWithEachLevelIsAFindingUnderTwoSeconds() {
    // 50 ms, plus 5 microseconds that double with each level: 0.38 s at depth 16, 1.36 s at 18.
    GrowthOracle.Runner doubling =
        (depth, source) -> Duration.ofMillis(50).plusNanos(5_000L << depth);
    GrowthOracle.Finding finding = GrowthOracle.check(FAMILY, "c", doubling);
    assertThat(finding).isNotNull();
    assertThat(finding.slow()).isEqualTo(new Measurement(18, Duration.ofNanos(1_360_720_000)));
  }

  @Test
  public void aJumpUnderTwoSecondsIsAFinding() {
    ScriptedRunner runner = new ScriptedRunner().at(3, 600, 600);
    GrowthOracle.Finding finding = GrowthOracle.check(FAMILY, "c", runner);
    assertThat(finding).isNotNull();
    assertThat(finding.slow()).isEqualTo(new Measurement(3, ms(600)));
  }

  @Test
  public void aJumpThatIsFastWhenRepeatedDoesNotStopTheCheck() {
    ScriptedRunner runner = new ScriptedRunner().at(3, 600, 120);
    assertThat(GrowthOracle.check(FAMILY, "c", runner)).isNull();
  }

  @Test
  public void theFasterOfTwoSlowRunsIsTheTimeOfTheDepth() {
    ScriptedRunner runner = new ScriptedRunner().at(3, 3000, 2500);
    GrowthOracle.Finding finding = GrowthOracle.check(FAMILY, "c", runner);
    assertThat(finding).isNotNull();
    assertThat(finding.slow()).isEqualTo(new Measurement(3, ms(2500)));
  }

  @Test
  public void theNextDepthIsComparedWithTheFasterTimeOfARepeatedRun() {
    ScriptedRunner runner = new ScriptedRunner().at(3, 2500, 120).at(4, 600, 600);
    GrowthOracle.Finding finding = GrowthOracle.check(FAMILY, "c", runner);
    assertThat(finding).isNotNull();
    assertThat(finding.measurements())
        .containsExactly(
            new Measurement(2, ms(100)), new Measurement(3, ms(120)), new Measurement(4, ms(600)))
        .inOrder();
  }

  @Test
  public void aFamilyThatStaysFastRunsAtEveryDepthWithoutAFinding() {
    ScriptedRunner runner = new ScriptedRunner();
    assertThat(GrowthOracle.check(FAMILY, "c", runner)).isNull();
    assertThat(runner.runs).containsExactlyElementsIn(GrowthOracle.DEPTHS).inOrder();
  }

  @Test
  public void theCheckStopsAtTheFirstSlowDepthWithEveryDepthBeforeIt() {
    ScriptedRunner runner = new ScriptedRunner().at(3, 110).at(4, 3000, 3100);
    GrowthOracle.Finding finding = GrowthOracle.check(FAMILY, "c", runner);
    assertThat(finding).isNotNull();
    assertThat(finding.measurements())
        .containsExactly(
            new Measurement(2, ms(100)), new Measurement(3, ms(110)), new Measurement(4, ms(3000)))
        .inOrder();
    assertThat(finding.source()).isEqualTo(FAMILY.source(4));
    assertThat(runner.runs).containsExactly(2, 3, 4, 4).inOrder();
  }

  @Test
  public void aRunIsComparedWithTheDepthJustBeforeIt() {
    ScriptedRunner runner = new ScriptedRunner().at(3, 300).at(4, 900);
    assertThat(GrowthOracle.check(FAMILY, "c", runner)).isNull();
  }

  @Test
  public void aSlowRunThatIsFastWhenRepeatedDoesNotStopTheCheck() {
    ScriptedRunner runner = new ScriptedRunner().at(3, 2500, 120);
    assertThat(GrowthOracle.check(FAMILY, "c", runner)).isNull();
    assertThat(runner.runs).containsExactly(2, 3, 3, 4, 5, 6, 7, 8, 10, 12, 14, 16, 18).inOrder();
  }

  @Test
  public void aRunOfFourSecondsIsAFindingWithoutARepeat() {
    ScriptedRunner runner = new ScriptedRunner().at(2, 4000, 100);
    GrowthOracle.Finding finding = GrowthOracle.check(FAMILY, "c", runner);
    assertThat(finding).isNotNull();
    assertThat(finding.slow()).isEqualTo(new Measurement(2, ms(4000)));
    assertThat(runner.runs).containsExactly(2);
  }

  @Test
  public void aRepeatThatEndsWithoutWarningsStopsTheCheckWithoutAFinding() {
    ScriptedRunner runner = new ScriptedRunner().at(3, 3000, -1);
    assertThat(GrowthOracle.check(FAMILY, "c", runner)).isNull();
    assertThat(runner.runs).containsExactly(2, 3, 3).inOrder();
  }

  @Test
  public void aRunThatEndsWithoutWarningsStopsTheCheckWithoutAFinding() {
    ScriptedRunner runner = new ScriptedRunner().at(3, -1);
    assertThat(GrowthOracle.check(FAMILY, "c", runner)).isNull();
    assertThat(runner.runs).containsExactly(2, 3).inOrder();
  }
}
