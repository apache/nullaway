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
 * A statement whose chain adds units becomes one seed that holds every unit the test compiles,
 * those a helper method of the test file adds included, and a chain with a unit that cannot be read
 * becomes none.
 */
public class SeedExtractorTest {

  @Rule public final TemporaryFolder temporaryFolder = new TemporaryFolder();

  /** Extracts the seeds of a test class {@code SomeTest} with the members {@code members}. */
  private SeedExtractor.Extraction extract(String members) throws Exception {
    Path root = temporaryFolder.newFolder().toPath();
    Files.writeString(root.resolve("SomeTest.java"), "class SomeTest {\n" + members + "}\n");
    return SeedExtractor.extract(root);
  }

  private static Seed seed(String name, Source... sources) {
    return new Seed(name, ImmutableList.copyOf(sources));
  }

  @Test
  public void aLiteralChainBecomesOneSeedWithOneSourcePerCall() throws Exception {
    SeedExtractor.Extraction extraction =
        extract(
            """
            void test() {
              helper
                  .addSourceLines("A.java", "class A {", "}")
                  .addSourceLines("B.java", "class B {}")
                  .doTest();
            }
            """);
    assertThat(extraction.seeds())
        .containsExactly(
            seed(
                "SomeTest.java#test",
                new Source("A.java", "class A {\n}"),
                new Source("B.java", "class B {}")));
    assertThat(extraction.skipped()).isEmpty();
  }

  @Test
  public void aCallWithThePathAloneAddsAnEmptySource() throws Exception {
    assertThat(extract("void test() { helper.addSourceLines(\"A.java\").doTest(); }").seeds())
        .containsExactly(seed("SomeTest.java#test", new Source("A.java", "")));
  }

  @Test
  public void aNameStandsForTheLiteralItsVariableIsInitializedWith() throws Exception {
    assertThat(
            extract(
                    """
                    static final String SOURCE = "class A {}";
                    void test() { helper.addSourceLines("A.java", SOURCE).doTest(); }
                    """)
                .seeds())
        .containsExactly(seed("SomeTest.java#test", new Source("A.java", "class A {}")));
  }

  @Test
  public void aChainWithAnArgumentOfUnknownValueIsSkipped() throws Exception {
    SeedExtractor.Extraction extraction =
        extract(
            """
            void undeclared() {
              helper.addSourceLines("A.java", "class A {}").addSourceLines("B.java", SOURCE);
            }
            void computed() { helper.addSourceLines("A.java", source()).doTest(); }
            void one() { String s = "class A {}"; helper.addSourceLines("A.java", s).doTest(); }
            void other() { String s = "class B {}"; helper.addSourceLines("B.java", s).doTest(); }
            """);
    assertThat(extraction.seeds()).isEmpty();
    assertThat(extraction.skipped())
        .containsExactly(
            "SomeTest.java#undeclared",
            "SomeTest.java#computed",
            "SomeTest.java#one",
            "SomeTest.java#other")
        .inOrder();
  }

  @Test
  public void aHelperMethodAddsTheUnitsOfTheChainItReturns() throws Exception {
    assertThat(
            extract(
                    """
                    CompilationTestHelper helper() {
                      return inherited(List.of()).addSourceLines("Util.java", "class Util {}");
                    }
                    void test() {
                      helper().addSourceLines("A.java", "class A {}").doTest();
                    }
                    """)
                .seeds())
        .containsExactly(
            seed(
                "SomeTest.java#test",
                new Source("Util.java", "class Util {}"),
                new Source("A.java", "class A {}")));
  }

  @Test
  public void aHelperMethodAddsItsUnitsAfterThoseOfTheChainItIsGiven() throws Exception {
    assertThat(
            extract(
                    """
                    CompilationTestHelper addUtil(CompilationTestHelper h) {
                      String text = "class Util {}";
                      return h.addSourceLines("Util.java", text);
                    }
                    void test() {
                      addUtil(helper.addSourceLines("A.java", "class A {}"))
                          .addSourceLines("B.java", "class B {}")
                          .doTest();
                    }
                    """)
                .seeds())
        .containsExactly(
            seed(
                "SomeTest.java#test",
                new Source("A.java", "class A {}"),
                new Source("Util.java", "class Util {}"),
                new Source("B.java", "class B {}")));
  }

  @Test
  public void aChainOfAHelperMethodThatAddsUnitsOutsideItsReturnedChainIsSkipped()
      throws Exception {
    SeedExtractor.Extraction extraction =
        extract(
            """
            CompilationTestHelper helper() {
              CompilationTestHelper h = create().addSourceLines("Util.java", "class Util {}");
              return h;
            }
            CompilationTestHelper recursive() {
              return recursive().addSourceLines("Util.java", "class Util {}");
            }
            void local() { helper().addSourceLines("A.java", "class A {}").doTest(); }
            void endless() { recursive().addSourceLines("A.java", "class A {}").doTest(); }
            """);
    assertThat(extraction.seeds()).isEmpty();
    assertThat(extraction.skipped())
        .containsExactly("SomeTest.java#helper", "SomeTest.java#local", "SomeTest.java#endless")
        .inOrder();
  }

  @Test
  public void aVoidHelperMethodIsASeedOfItsOwnAndItsCallIsNone() throws Exception {
    SeedExtractor.Extraction extraction =
        extract(
            """
            void check(String unused) { helper.addSourceLines("A.java", "class A {}").doTest(); }
            void test() { check("x"); }
            """);
    assertThat(extraction.seeds())
        .containsExactly(seed("SomeTest.java#check", new Source("A.java", "class A {}")));
    assertThat(extraction.skipped()).isEmpty();
  }

  @Test
  public void aChainAfterACallOfAVoidMethodThatAddsUnitsIsSkipped() throws Exception {
    SeedExtractor.Extraction extraction =
        extract(
            """
            void addUtil() { helper.addSourceLines("Util.java", "class Util {}"); }
            void after() {
              addUtil();
              helper.addSourceLines("A.java", "class A {}").doTest();
            }
            void alone() { helper.addSourceLines("B.java", "class B {}").doTest(); }
            """);
    assertThat(extraction.seeds())
        .containsExactly(
            seed("SomeTest.java#addUtil", new Source("Util.java", "class Util {}")),
            seed("SomeTest.java#alone", new Source("B.java", "class B {}")));
    assertThat(extraction.skipped()).containsExactly("SomeTest.java#after");
  }

  @Test
  public void aSecondChainInOneMethodIsNumberedAndNeitherNameHoldsALine() throws Exception {
    assertThat(
            extract(
                    """
                    void test() {
                      helper.addSourceLines("A.java", "class A {}").doTest();
                      helper.addSourceLines("B.java", "class B {}").doTest();
                    }
                    """)
                .seeds()
                .stream()
                .map(Seed::name))
        .containsExactly("SomeTest.java#test", "SomeTest.java#test[2]")
        .inOrder();
  }

  @Test
  public void aNameThatMayHoldAnotherTextIsNotRead() throws Exception {
    SeedExtractor.Extraction extraction =
        extract(
            """
            void literal() { String a = "class A {}"; String b = "class B {}"; }
            String c = "class C {}", d = "class D {}", e = "class E {}";
            void local() { String a = make(); helper.addSourceLines("A.java", a).doTest(); }
            void parameter(String b) { helper.addSourceLines("A.java", b).doTest(); }
            void appended() { c += "class F {}"; helper.addSourceLines("A.java", c).doTest(); }
            void assigned() { d = make(); helper.addSourceLines("A.java", d).doTest(); }
            void field() { this.e = make(); helper.addSourceLines("A.java", e).doTest(); }
            """);
    assertThat(extraction.seeds()).isEmpty();
    assertThat(extraction.skipped())
        .containsExactly(
            "SomeTest.java#local",
            "SomeTest.java#parameter",
            "SomeTest.java#appended",
            "SomeTest.java#assigned",
            "SomeTest.java#field");
  }

  @Test
  public void aHelperMethodIsFoundThroughThisItsClassAndVarargs() throws Exception {
    assertThat(
            extract(
                    """
                    CompilationTestHelper util(String... flags) {
                      return create(flags).addSourceLines("U.java", "class U {}");
                    }
                    void throughThis() { this.util().addSourceLines("A.java").doTest(); }
                    void throughClass() { SomeTest.util("a", "b").addSourceLines("A.java").doTest(); }
                    """)
                .seeds())
        .containsExactly(
            seed(
                "SomeTest.java#throughThis",
                new Source("U.java", "class U {}"),
                new Source("A.java", "")),
            seed(
                "SomeTest.java#throughClass",
                new Source("U.java", "class U {}"),
                new Source("A.java", "")));
  }

  @Test
  public void aChainOfAnOverloadedHelperOrGivenToAVoidOneIsSkipped() throws Exception {
    SeedExtractor.Extraction extraction =
        extract(
            """
            CompilationTestHelper util(int i) { return h.addSourceLines("U.java", "class U {}"); }
            CompilationTestHelper util(String s) { return h.addSourceLines("U.java", "class V {}"); }
            void run(CompilationTestHelper h) { h.addSourceLines("U.java").doTest(); }
            void overloaded() { util(1).addSourceLines("A.java").doTest(); }
            void given() { run(make().addSourceLines("A.java")); }
            """);
    assertThat(extraction.seeds())
        .containsExactly(seed("SomeTest.java#run", new Source("U.java", "")));
    assertThat(extraction.skipped())
        .containsExactly("SomeTest.java#overloaded", "SomeTest.java#given");
  }

  @Test
  public void aChainWithACallThatMayAddAnUnreadUnitIsSkipped() throws Exception {
    SeedExtractor.Extraction extraction =
        extract(
            """
            static class Other { H util() { return h.addSourceLines("U.java"); } }
            H conditional(boolean b) { return b ? h.addSourceLines("U.java") : h; }
            H inLambda() { return with(() -> h.addSourceLines("U.java")); }
            void qualified() { new Other().util().addSourceLines("A.java").doTest(); }
            void choice() { conditional(true).addSourceLines("A.java").doTest(); }
            void lambda() { inLambda().addSourceLines("A.java").doTest(); }
            void resource() { h.addSourceLines("A.java").addSourceFile("X.java").doTest(); }
            void parentheses() { (h.addSourceLines("A.java")).addSourceLines("B.java").doTest(); }
            void argument() { Runner.run(h.addSourceLines("A.java")); }
            void both() { h.addSourceLines("A.java").with(h.addSourceLines("B.java")).doTest(); }
            """);
    assertThat(extraction.seeds())
        .containsExactly(seed("SomeTest.java#inLambda", new Source("U.java", "")));
    assertThat(extraction.skipped())
        .containsExactly(
            "SomeTest.java#qualified",
            "SomeTest.java#choice",
            "SomeTest.java#lambda",
            "SomeTest.java#resource",
            "SomeTest.java#parentheses",
            "SomeTest.java#argument",
            "SomeTest.java#both")
        .inOrder();
  }

  @Test
  public void aMethodThatAddsUnitsThroughAnotherHidesThemAndOneThatAddsNoneDoesNot()
      throws Exception {
    SeedExtractor.Extraction extraction =
        extract(
            """
            void outer() { inner(); }
            void inner() { h.addSourceLines("U.java"); }
            void log() { print(); }
            void print() {}
            void afterOuter() { outer(); h.addSourceLines("A.java").doTest(); }
            void afterLog() { log(); h.addSourceLines("A.java").doTest(); }
            """);
    assertThat(extraction.seeds())
        .containsExactly(
            seed("SomeTest.java#inner", new Source("U.java", "")),
            seed("SomeTest.java#afterLog", new Source("A.java", "")));
    assertThat(extraction.skipped()).containsExactly("SomeTest.java#afterOuter");
  }

  @Test
  public void aStoredChainIsSkippedWithTheChainThatAddsToIt() throws Exception {
    SeedExtractor.Extraction extraction =
        extract(
            """
            void declared() {
              CompilationTestHelper h = helper.addSourceLines("A.java");
              h.addSourceLines("B.java").doTest();
            }
            void assigned() { h = helper.addSourceLines("A.java"); h.doTest(); }
            """);
    assertThat(extraction.seeds()).isEmpty();
    assertThat(extraction.skipped())
        .containsExactly(
            "SomeTest.java#declared", "SomeTest.java#declared", "SomeTest.java#assigned");
  }

  @Test
  public void aChainAfterOneThatIsNotCompiledIsSkipped() throws Exception {
    SeedExtractor.Extraction extraction =
        extract(
            """
            void test() {
              h.addSourceLines("A.java");
              h.addSourceLines("B.java").doTest();
            }
            """);
    assertThat(extraction.seeds())
        .containsExactly(seed("SomeTest.java#test", new Source("A.java", "")));
    assertThat(extraction.skipped()).containsExactly("SomeTest.java#test");
  }

  @Test
  public void aChainThatIsTheBodyOfALambdaIsASeed() throws Exception {
    assertThat(
            extract("void test() { assertThrows(() -> h.addSourceLines(\"A.java\").doTest()); }")
                .seeds())
        .containsExactly(seed("SomeTest.java#test", new Source("A.java", "")));
  }

  @Test
  public void aChainInAnAnonymousClassIsASeedOfTheMethodItIsIn() throws Exception {
    SeedExtractor.Extraction extraction =
        extract(
            """
            void test() {
              assertThrows(new Runnable() {
                public void run() { h.addSourceLines("A.java").doTest(); }
              });
            }
            """);
    assertThat(extraction.seeds())
        .containsExactly(seed("SomeTest.java#run", new Source("A.java", "")));
    assertThat(extraction.skipped()).isEmpty();
  }
}
