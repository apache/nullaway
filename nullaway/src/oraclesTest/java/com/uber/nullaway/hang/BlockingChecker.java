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
import com.sun.source.tree.MethodTree;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Blocks on every method until {@link #release} opens, or for a minute at most, standing in for a
 * NullAway run that hangs. It lives outside {@code com.uber.nullaway.oracles}, whose frames {@code
 * CrashSignature} skips, so the signature of its hang names {@link #matchMethod}.
 *
 * <p>The latches belong to the thread that sets them and to the threads it starts afterwards, such
 * as the one an {@code OracleRunner} runs NullAway on. A run that a test abandons after a timeout
 * therefore keeps the latches of that test, and cannot open those of a later one.
 */
@BugPattern(summary = "Blocks on every method", severity = BugPattern.SeverityLevel.WARNING)
public class BlockingChecker extends BugChecker implements BugChecker.MethodTreeMatcher {

  /** The latch a run waits on; a test sets a new one before the run and opens it after. */
  public static final InheritableThreadLocal<CountDownLatch> release =
      new InheritableThreadLocal<>();

  /** Opens when a run blocks; a test sets a new one before the run. */
  public static final InheritableThreadLocal<CountDownLatch> blocked =
      new InheritableThreadLocal<>();

  @Override
  public Description matchMethod(MethodTree tree, VisitorState state) {
    blocked.get().countDown();
    try {
      release.get().await(1, TimeUnit.MINUTES);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    return Description.NO_MATCH;
  }
}
