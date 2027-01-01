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

import com.google.common.collect.ImmutableList;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * A chain of {@code addSourceLines} calls whose arguments are all string literals becomes one seed,
 * and a chain with any other argument becomes none.
 */
public class SeedExtractorTest {

  @Rule public final TemporaryFolder temporaryFolder = new TemporaryFolder();

  private static final String Q = "\"";

  /** Returns the seeds of a test file whose {@code test} method holds {@code statement}. */
  private ImmutableList<Seed> seedsOf(String statement) throws Exception {
    Path root = temporaryFolder.newFolder().toPath();
    Files.writeString(
        root.resolve("SomeTest.java"),
        "class SomeTest {\n  void test() {\n    " + statement + "\n  }\n}\n");
    return SeedExtractor.extract(root);
  }

  @Test
  public void aLiteralChainBecomesOneSeedWithOneSourcePerCall() throws Exception {
    ImmutableList<Seed> seeds =
        seedsOf(
            "helper.addSourceLines("
                + Q
                + "A.java"
                + Q
                + ", "
                + Q
                + "class A {"
                + Q
                + ", "
                + Q
                + "}"
                + Q
                + ").addSourceLines("
                + Q
                + "B.java"
                + Q
                + ", "
                + Q
                + "class B {}"
                + Q
                + ").doTest();");
    assertThat(seeds)
        .containsExactly(
            new Seed(
                "SomeTest.java#test",
                ImmutableList.of(
                    new Source("A.java", "class A {\n}"), new Source("B.java", "class B {}"))));
  }

  @Test
  public void aChainWithANonLiteralArgumentBecomesNoSeed() throws Exception {
    ImmutableList<Seed> seeds =
        seedsOf(
            "helper.addSourceLines("
                + Q
                + "A.java"
                + Q
                + ", "
                + Q
                + "class A {}"
                + Q
                + ").addSourceLines("
                + Q
                + "B.java"
                + Q
                + ", SOURCE).doTest();");
    assertThat(seeds).isEmpty();
  }

  @Test
  public void aSecondChainInOneMethodIsNumberedAndNeitherNameHoldsALine() throws Exception {
    ImmutableList<Seed> seeds =
        seedsOf(
            "helper.addSourceLines("
                + Q
                + "A.java"
                + Q
                + ", "
                + Q
                + "class A {}"
                + Q
                + ").doTest();\n"
                + "    helper.addSourceLines("
                + Q
                + "B.java"
                + Q
                + ", "
                + Q
                + "class B {}"
                + Q
                + ").doTest();");
    assertThat(seeds.stream().map(Seed::name).toList())
        .containsExactly("SomeTest.java#test", "SomeTest.java#test[2]")
        .inOrder();
  }
}
