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

import com.google.common.base.Ticker;
import com.google.errorprone.BugPattern;
import com.google.errorprone.VisitorState;
import com.google.errorprone.bugpatterns.BugChecker;
import com.google.errorprone.matchers.Description;
import com.sun.source.tree.ClassTree;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Stands in for a NullAway run whose time grows with the depth of a {@link BoundGraphGenerator}
 * program. By {@link #TICKER}, which advances only here, a run takes 0.1 s, and 4.5 s more on a
 * program that declares an interface {@code A3}, as one does from depth 3. That is over twice
 * {@link GrowthOracle#SLOW_RUN}, so the oracle does not repeat the run.
 */
@BugPattern(summary = "Is slow on A3", severity = BugPattern.SeverityLevel.WARNING)
public class SlowFromDepthThreeChecker extends BugChecker implements BugChecker.ClassTreeMatcher {

  private static final AtomicLong NANOS = new AtomicLong();

  /** The time by which the runs of this checker are slow; it does not depend on the machine. */
  static final Ticker TICKER =
      new Ticker() {
        @Override
        public long read() {
          return NANOS.get();
        }
      };

  @Override
  public Description matchClass(ClassTree tree, VisitorState state) {
    if (tree.getSimpleName().contentEquals("Test")) {
      NANOS.addAndGet(Duration.ofMillis(100).toNanos());
    } else if (tree.getSimpleName().contentEquals("A3")) {
      NANOS.addAndGet(Duration.ofMillis(4500).toNanos());
    }
    return Description.NO_MATCH;
  }
}
