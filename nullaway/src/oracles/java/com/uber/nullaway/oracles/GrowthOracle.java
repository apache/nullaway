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

import com.google.common.collect.ImmutableList;
import com.uber.nullaway.oracles.BoundGraphGenerator.Family;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;
import org.jspecify.annotations.Nullable;

/**
 * Checks that the time of one NullAway run grows slowly with the depth of a {@link
 * BoundGraphGenerator} program: a family of programs is compiled at each of {@link #DEPTHS} in
 * turn, and its check stops at the first depth whose run is slow.
 *
 * <p>A run is slow when it takes at least {@link #SLOW_RUN}, or at least {@link #JUMP_FLOOR} and
 * {@link #jumpRatio} times as long as the run at the depth before it. A run that is slow but under
 * twice {@link #SLOW_RUN} is repeated once and judged by the faster of the two, since a pause of
 * the JVM can slow one run of a fast program. In the report of issue #2093, the program of depth 5
 * took 19.4 s where that of depth 4 took 1.9 s.
 *
 * <p>Each level of a graph has two interfaces, so a walk of the bounds that forgets what it has
 * visited takes about twice as long with each level. The limits are set to find that growth. They
 * do not find a cost that stays under {@link #JUMP_FLOOR} at the last depth, such as one that
 * doubles with each level and takes under about 2 microseconds times 2 to the power of the depth.
 * Under {@link #SLOW_RUN}, they do not find a cost that grows by clearly less than a factor of 2
 * per level. Nor do they find one that doubles beside a large part of the run that does not grow,
 * since that part keeps the ratio of the last two runs under {@link #WIDE_STEP_JUMP_RATIO} until
 * the last run takes 9 times as long as it: with 0.2 s that does not grow, a run at depth 18 is
 * slow only from 1.8 s.
 *
 * <p>The check stops at the first slow depth, so a family whose time grows exponentially costs one
 * slow run and not the run at the deepest depth.
 */
final class GrowthOracle {

  private GrowthOracle() {}

  /**
   * The depths a family is compiled at, in order. The step is one up to depth 8, so that the first
   * slow run of a family that grows fast stays short. The depths past 8 find families that grow
   * more slowly, such as the program of issue #2093 under {@code jspecify-nullmarked}, and depth 18
   * those whose time only doubles with each level.
   */
  static final ImmutableList<Integer> DEPTHS =
      ImmutableList.of(2, 3, 4, 5, 6, 7, 8, 10, 12, 14, 16, 18);

  /** The time at which a run is slow whatever the depth before it took. */
  static final Duration SLOW_RUN = Duration.ofSeconds(2);

  /** The least time at which a run is slow because of its ratio to the run before it. */
  static final Duration JUMP_FLOOR = Duration.ofMillis(500);

  /**
   * The ratio of two run times at which the later run is slow, if it takes at least {@link
   * #JUMP_FLOOR} and its program is one level deeper.
   */
  static final int JUMP_RATIO = 4;

  /**
   * Like {@link #JUMP_RATIO}, for a program that is two levels deeper or more. Two levels multiply
   * a cost that doubles with each of them by 4, and the constant part of a run keeps the ratio of
   * the whole times below that.
   */
  static final int WIDE_STEP_JUMP_RATIO = 3;

  /** Compiles the program of one depth with NullAway, and records a crash of it. */
  @FunctionalInterface
  interface Runner {
    Run run(int depth, Source source);
  }

  /**
   * One NullAway run.
   *
   * @param outcome how the run ended
   * @param elapsed its wall-clock time
   */
  record Run(Compiler.Outcome outcome, Duration elapsed) {}

  /**
   * The time of the run at one depth.
   *
   * @param depth the depth of the program
   * @param elapsed the wall-clock time of the run, the faster of two where the run was repeated
   */
  record Measurement(int depth, Duration elapsed) {}

  /** How the check of one family under one configuration ended. */
  sealed interface Result {}

  /** No run was slow at any of {@link #DEPTHS}. */
  record Fast() implements Result {}

  /**
   * A run ended without a time to judge, so how the time grows is not known.
   *
   * @param depth the depth of its program
   * @param outcome how it ended, with any status but {@link Compiler.Status#OK}
   */
  record Stopped(int depth, Compiler.Outcome outcome) implements Result {}

  /**
   * A family with a slow run.
   *
   * @param family the family
   * @param config the configuration its programs ran under, a key of {@link OracleRunner#CONFIGS}
   * @param measurements every depth that ran, the slow one last
   * @param source the program at the slow depth
   */
  record Finding(
      Family family, String config, ImmutableList<Measurement> measurements, Source source)
      implements Result {

    /** Returns the slow measurement. */
    Measurement slow() {
      return measurements.get(measurements.size() - 1);
    }
  }

  /**
   * Compiles the programs of {@code family} at each of {@link #DEPTHS} in turn, until one run is
   * slow or ends with another status than {@link Compiler.Status#OK}. A run ends with that status
   * whether or not NullAway reports warnings.
   *
   * @param config the configuration {@code runner} compiles with, for the finding
   * @param programs returns the program of a depth; {@link Family#source} unless a test replaces it
   */
  static Result check(Family family, String config, IntFunction<Source> programs, Runner runner) {
    List<Measurement> measurements = new ArrayList<>();
    for (int depth : DEPTHS) {
      Source source = programs.apply(depth);
      Run run = runner.run(depth, source);
      if (run.outcome().status() != Compiler.Status.OK) {
        return new Stopped(depth, run.outcome());
      }
      Measurement previous =
          measurements.isEmpty() ? null : measurements.get(measurements.size() - 1);
      Measurement measurement = new Measurement(depth, run.elapsed());
      if (isSlow(previous, measurement) && run.elapsed().compareTo(SLOW_RUN.multipliedBy(2)) < 0) {
        Run again = runner.run(depth, source);
        if (again.outcome().status() != Compiler.Status.OK) {
          return new Stopped(depth, again.outcome());
        }
        if (again.elapsed().compareTo(run.elapsed()) < 0) {
          measurement = new Measurement(depth, again.elapsed());
        }
      }
      measurements.add(measurement);
      if (isSlow(previous, measurement)) {
        return new Finding(family, config, ImmutableList.copyOf(measurements), source);
      }
    }
    return new Fast();
  }

  /**
   * Returns whether {@code run} is slow.
   *
   * @param previous the run at the depth before it, or null at the first depth
   */
  static boolean isSlow(@Nullable Measurement previous, Measurement run) {
    if (run.elapsed().compareTo(SLOW_RUN) >= 0) {
      return true;
    }
    return previous != null
        && run.elapsed().compareTo(JUMP_FLOOR) >= 0
        && run.elapsed()
                .compareTo(
                    previous.elapsed().multipliedBy(jumpRatio(run.depth() - previous.depth())))
            >= 0;
  }

  /** Returns the ratio at which a run is slow whose program is {@code step} levels deeper. */
  static int jumpRatio(int step) {
    return step == 1 ? JUMP_RATIO : WIDE_STEP_JUMP_RATIO;
  }
}
