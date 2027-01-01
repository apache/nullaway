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

import com.google.errorprone.BugPattern;
import com.google.errorprone.VisitorState;
import com.google.errorprone.bugpatterns.BugChecker;
import com.google.errorprone.matchers.Description;
import com.sun.source.tree.ClassTree;

/**
 * Sleeps for 4.5 s on an interface named {@code A3}, which a {@link BoundGraphGenerator} program
 * declares from depth 3, standing in for a NullAway run whose time grows with the depth. The sleep
 * is over twice {@link GrowthOracle#SLOW_RUN}, so the oracle does not repeat the run.
 */
@BugPattern(summary = "Sleeps on A3", severity = BugPattern.SeverityLevel.WARNING)
public class SlowFromDepthThreeChecker extends BugChecker implements BugChecker.ClassTreeMatcher {

  @Override
  public Description matchClass(ClassTree tree, VisitorState state) {
    if (tree.getSimpleName().contentEquals("A3")) {
      try {
        Thread.sleep(4500);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    return Description.NO_MATCH;
  }
}
