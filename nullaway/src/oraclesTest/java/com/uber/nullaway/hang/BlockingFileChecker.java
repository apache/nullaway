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

package com.uber.nullaway.hang;

import com.google.errorprone.BugPattern;
import com.google.errorprone.VisitorState;
import com.google.errorprone.bugpatterns.BugChecker;
import com.google.errorprone.matchers.Description;
import com.sun.source.tree.CompilationUnitTree;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Blocks once per source file until {@link #release} opens, or for a minute at most, standing in
 * for a NullAway run that hangs. It lives outside {@code com.uber.nullaway.oracles}, whose frames
 * {@code CrashSignature} skips, so the signature of its hang names {@link #matchCompilationUnit}.
 *
 * <p>A test that abandons a run of this checker must await {@link #blocked} before it ends, because
 * a run that reaches the checker later opens the latch that the next test has installed.
 */
@BugPattern(summary = "Blocks on every source file", severity = BugPattern.SeverityLevel.WARNING)
public class BlockingFileChecker extends BugChecker
    implements BugChecker.CompilationUnitTreeMatcher {

  /** The latch the next run waits on; a test replaces it before the run and opens it after. */
  public static volatile CountDownLatch release = new CountDownLatch(1);

  /** Opens when a run blocks; a test replaces it before the run. */
  public static volatile CountDownLatch blocked = new CountDownLatch(1);

  @Override
  public Description matchCompilationUnit(CompilationUnitTree tree, VisitorState state) {
    blocked.countDown();
    try {
      release.await(1, TimeUnit.MINUTES);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    return Description.NO_MATCH;
  }
}
