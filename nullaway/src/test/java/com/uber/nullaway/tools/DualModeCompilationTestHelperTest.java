/*
 * Copyright (c) 2026 Uber Technologies, Inc.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 */

package com.uber.nullaway.tools;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.google.errorprone.scanner.ScannerSupplier;
import com.uber.nullaway.NullAway;
import java.io.File;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import org.junit.AssumptionViolatedException;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Checks that {@link TestMode#BYTECODE} does what the suites relying on it assume.
 *
 * <p>Every other test reaches bytecode mode through {@link com.uber.nullaway.NullAwayTestsBase},
 * where a snippet the mode cannot split is skipped through a JUnit assumption. A defect that stops
 * every snippet from being split therefore leaves those suites green. The snippets passed to {@link
 * #runExpectingNoSkip} have to split, and a skip fails the test.
 *
 * <p>A test of which files become class files gives one of them a NullAway error with no marker.
 * Analyzing that file reports a diagnostic that no marker expects, which fails the run.
 */
@RunWith(JUnit4.class)
public class DualModeCompilationTestHelperTest {

  private DualModeCompilationTestHelper newHelper(TestMode testMode) {
    return DualModeCompilationTestHelper.newInstance(
        ScannerSupplier.fromBugCheckerClasses(NullAway.class), getClass(), testMode);
  }

  /**
   * Returns a helper over a two-file snippet whose dependency holds a NullAway error with no
   * marker, and whose analyzed file holds one with a marker.
   *
   * <p>The snippet passes in bytecode mode only if all three of these hold: {@code Dep.java} was
   * compiled by plain javac and so was never analyzed, since its unmarked error would otherwise
   * fail the run; the class file reached NullAway on the classpath, since {@code Dep} would
   * otherwise be an unresolved symbol; and {@code @Nullable} survived into the class file, since
   * the marked diagnostic would otherwise not be reported. It fails in source mode, on the unmarked
   * error.
   *
   * @param testMode the mode to run the snippet in
   * @return the test helper
   */
  private DualModeCompilationTestHelper snippetSplitByItsMarkers(TestMode testMode) {
    return newHelper(testMode)
        .setArgs(List.of("-XepOpt:NullAway:AnnotatedPackages=com.uber"))
        .addSourceLines(
            "Dep.java",
            """
            package com.uber;
            import javax.annotation.Nullable;
            public class Dep {
              @Nullable public Object get() { return null; }
              public void unmarkedError(@Nullable Object o) { o.toString(); }
            }
            """)
        .addSourceLines(
            "Test.java",
            """
            package com.uber;
            class Test {
              void f(Dep d) {
                // BUG: Diagnostic contains: dereferenced expression
                d.get().toString();
              }
            }
            """);
  }

  /**
   * Runs a snippet, turning the assumption that skips an unsplittable snippet into a failure.
   *
   * @param helper the test helper
   */
  private static void runExpectingNoSkip(DualModeCompilationTestHelper helper) {
    try {
      helper.doTest();
    } catch (AssumptionViolatedException e) {
      throw new AssertionError("bytecode mode skipped a snippet that must split", e);
    }
  }

  @Test
  public void bytecodeModeAnalyzesOnlyTheMarkedFile() {
    runExpectingNoSkip(snippetSplitByItsMarkers(TestMode.BYTECODE));
  }

  @Test
  public void sourceModeAnalyzesEveryFile() {
    DualModeCompilationTestHelper helper = snippetSplitByItsMarkers(TestMode.SOURCE);
    AssertionError e = assertThrows(AssertionError.class, helper::doTest);
    assertTrue(e.getMessage(), e.getMessage().contains("dereferenced expression 'o' is @Nullable"));
  }

  @Test
  public void aMissingTestModeIsRejected() {
    NullPointerException e =
        assertThrows(NullPointerException.class, () -> snippetSplitByItsMarkers(null));
    assertTrue(e.getMessage(), e.getMessage().contains("no test mode"));
  }

  /**
   * Returns a helper carrying the annotated-packages flag and the first source file of a snippet,
   * to which the caller adds the rest.
   *
   * @param testMode the mode to run the snippet in
   * @param path the path of the source file
   * @param lines the content of the source file
   * @return the test helper
   */
  private DualModeCompilationTestHelper snippetStartingWith(
      TestMode testMode, String path, String... lines) {
    return newHelper(testMode)
        .setArgs(List.of("-XepOpt:NullAway:AnnotatedPackages=com.uber"))
        .addSourceLines(path, lines);
  }

  @Test
  public void bytecodeModeSplitsUnmarkedSnippetLeavingLastFileAsSource() {
    runExpectingNoSkip(
        snippetStartingWith(
                TestMode.BYTECODE,
                "Dep.java",
                """
                package com.uber;
                import javax.annotation.Nullable;
                public class Dep {
                  public void unmarkedError(@Nullable Object o) { o.toString(); }
                }
                """)
            .addSourceLines(
                "Test.java",
                """
                package com.uber;
                class Test {
                  void f(Dep d) { d.unmarkedError(new Object()); }
                }
                """));
  }

  @Test
  public void bytecodeModeFallsBackToAnalyzingTheFirstFile() {
    runExpectingNoSkip(
        snippetStartingWith(
                TestMode.BYTECODE,
                "Test.java",
                """
                package com.uber;
                class Test {
                  void f(Dep d) { d.get(); }
                }
                """)
            .addSourceLines(
                "Dep.java",
                """
                package com.uber;
                import javax.annotation.Nullable;
                public class Dep {
                  public Object get() { return new Object(); }
                  public void unmarkedError(@Nullable Object o) { o.toString(); }
                }
                """));
  }

  @Test
  public void bytecodeModeShortensTheDependencySetUntilItCompiles() {
    // NeedsMarked precedes Standalone, so no prefix of the unmarked files compiles and only
    // dropping the file javac reported on reaches a split.
    runExpectingNoSkip(
        snippetStartingWith(
                TestMode.BYTECODE,
                "Marked.java",
                """
                package com.uber;
                import javax.annotation.Nullable;
                public class Marked {
                  @Nullable public Object get() { return null; }
                  void f() {
                    // BUG: Diagnostic contains: dereferenced expression
                    get().toString();
                  }
                }
                """)
            .addSourceLines(
                "NeedsMarked.java",
                """
                package com.uber;
                public class NeedsMarked {
                  void f(Marked m) { m.get(); }
                }
                """)
            .addSourceLines(
                "Standalone.java",
                """
                package com.uber;
                import javax.annotation.Nullable;
                public class Standalone {
                  public void unmarkedError(@Nullable Object o) { o.toString(); }
                }
                """));
  }

  @Test
  public void bytecodeModeKeepsTheLargestDependencySetThatCompiles() {
    // Nothing is marked, so the candidates are {A, B} and {B, C}. A refers to C, so the first
    // shrinks to {B} while the second compiles whole, and only the second puts C on the classpath.
    runExpectingNoSkip(
        snippetStartingWith(
                TestMode.BYTECODE,
                "A.java",
                """
                package com.uber;
                class A {
                  void f(C c) { c.ok(); }
                }
                """)
            .addSourceLines(
                "B.java",
                """
                package com.uber;
                public class B {
                  public void ok() {}
                }
                """)
            .addSourceLines(
                "C.java",
                """
                package com.uber;
                import javax.annotation.Nullable;
                public class C {
                  public void ok() {}
                  public void unmarkedError(@Nullable Object o) { o.toString(); }
                }
                """));
  }

  /**
   * Returns the value of the single classpath option in a javac command line.
   *
   * @param options the javac arguments
   * @return the classpath
   */
  private static String onlyClasspath(List<String> options) {
    List<String> values = new ArrayList<>();
    for (int i = 0; i < options.size(); i++) {
      String option = options.get(i);
      if (option.startsWith("--class-path=")) {
        values.add(option.substring("--class-path=".length()));
      } else if (List.of("-classpath", "-cp", "--class-path").contains(option)) {
        values.add(options.get(++i));
      }
    }
    assertEquals("classpath options passed to javac: " + values, 1, values.size());
    return values.get(0);
  }

  /**
   * Checks the classpath of both compilations of bytecode mode.
   *
   * @param expected the classpath the declared arguments select
   * @param declared the arguments the test declares beside the annotated-packages flag
   */
  private void assertDeclaredClasspath(String expected, String... declared) {
    Path classes = Paths.get("classes");
    List<String> args = new ArrayList<>(List.of("-XepOpt:NullAway:AnnotatedPackages=com.uber"));
    args.addAll(List.of(declared));
    DualModeCompilationTestHelper helper = newHelper(TestMode.BYTECODE).setArgs(args);
    assertEquals(
        "classpath of the sources that become class files",
        expected,
        onlyClasspath(helper.javacOptions(classes)));
    assertEquals(
        "classpath of the analyzed sources",
        classes + File.pathSeparator + expected,
        onlyClasspath(helper.argsWithClasspath(classes)));
  }

  @Test
  public void aClasspathDeclaredAsDashClasspathReachesBothCompilations() {
    assertDeclaredClasspath("custom", "-classpath", "custom");
  }

  @Test
  public void aClasspathDeclaredAsDashCpReachesBothCompilations() {
    assertDeclaredClasspath("custom", "-cp", "custom");
  }

  @Test
  public void aClasspathDeclaredAsDashDashClassPathReachesBothCompilations() {
    assertDeclaredClasspath("custom", "--class-path", "custom");
  }

  @Test
  public void aClasspathDeclaredWithAnEqualsSignReachesBothCompilations() {
    assertDeclaredClasspath("custom", "--class-path=custom");
  }

  @Test
  public void withoutADeclaredClasspathBothCompilationsUseTheRuntimeClasspath() {
    Path classes = Paths.get("classes");
    DualModeCompilationTestHelper helper =
        newHelper(TestMode.BYTECODE)
            .setArgs(List.of("-XepOpt:NullAway:AnnotatedPackages=com.uber"));
    String runtimeClasspath = System.getProperty("java.class.path");
    assertEquals(runtimeClasspath, onlyClasspath(helper.javacOptions(classes)));
    assertEquals(
        classes + File.pathSeparator + runtimeClasspath,
        onlyClasspath(helper.argsWithClasspath(classes)));
  }

  /**
   * Returns the annotation-processing options among the javac arguments for the sources that become
   * class files, given the arguments a test declares beside the annotated-packages flag.
   *
   * @param declared the arguments the test declares
   * @return the arguments starting with {@code -proc} or {@code --proc}, in order
   */
  private List<String> dependencyProcessingOptionsDeclaring(String... declared) {
    List<String> args = new ArrayList<>(List.of("-XepOpt:NullAway:AnnotatedPackages=com.uber"));
    args.addAll(List.of(declared));
    List<String> options =
        newHelper(TestMode.BYTECODE).setArgs(args).javacOptions(Paths.get("classes"));
    return options.stream()
        .filter(option -> option.startsWith("-proc") || option.startsWith("--proc"))
        .toList();
  }

  @Test
  public void annotationProcessingIsOffByDefault() {
    assertEquals(List.of("-proc:none"), dependencyProcessingOptionsDeclaring());
  }

  @Test
  public void aProcessorPathKeepsAnnotationProcessingOn() {
    assertEquals(
        List.of("-processorpath"),
        dependencyProcessingOptionsDeclaring("-processorpath", "processors"));
  }

  @Test
  public void aProcessorPathDeclaredWithTwoDashesKeepsAnnotationProcessingOn() {
    assertEquals(
        List.of("--processor-path"),
        dependencyProcessingOptionsDeclaring("--processor-path", "processors"));
  }

  @Test
  public void aProcessorPathDeclaredWithAnEqualsSignKeepsAnnotationProcessingOn() {
    assertEquals(
        List.of("--processor-path=processors"),
        dependencyProcessingOptionsDeclaring("--processor-path=processors"));
  }

  @Test
  public void aProcessorModulePathKeepsAnnotationProcessingOn() {
    assertEquals(
        List.of("--processor-module-path"),
        dependencyProcessingOptionsDeclaring("--processor-module-path", "processors"));
  }

  @Test
  public void aProcessorModulePathDeclaredWithAnEqualsSignKeepsAnnotationProcessingOn() {
    assertEquals(
        List.of("--processor-module-path=processors"),
        dependencyProcessingOptionsDeclaring("--processor-module-path=processors"));
  }

  @Test
  public void aDeclaredXprintKeepsAnnotationProcessingOn() {
    assertEquals(List.of(), dependencyProcessingOptionsDeclaring("-Xprint"));
  }

  @Test
  public void aDeclaredProcessingModeIsKept() {
    assertEquals(List.of("-proc:full"), dependencyProcessingOptionsDeclaring("-proc:full"));
  }

  @Test
  public void aDeclaredProcessorIsKept() {
    assertEquals(
        List.of("-processor"),
        dependencyProcessingOptionsDeclaring("-processor", "com.example.Processor"));
  }

  /** A file whose only NullAway error is marked. */
  private static final String MARKED =
      """
      package com.uber;
      import javax.annotation.Nullable;
      public class Marked {
        @Nullable public Object get() { return null; }
        void f() {
          // BUG: Diagnostic contains: dereferenced expression
          get().toString();
        }
      }
      """;

  /**
   * Checks that bytecode mode skips a snippet for the given reason.
   *
   * @param reason a part of the reason
   * @param helper the test helper, in bytecode mode
   */
  private static void assertSkipped(String reason, DualModeCompilationTestHelper helper) {
    AssumptionViolatedException e = assertThrows(AssumptionViolatedException.class, helper::doTest);
    assertTrue(e.getMessage(), e.getMessage().contains(reason));
  }

  @Test
  public void bytecodeModeRejectsASnippetWithNoSource() {
    DualModeCompilationTestHelper helper = newHelper(TestMode.BYTECODE);
    IllegalStateException e = assertThrows(IllegalStateException.class, helper::doTest);
    assertTrue(e.getMessage(), e.getMessage().contains("No source files to compile"));
  }

  @Test
  public void bytecodeModeSkipsASingleFile() {
    assertSkipped(
        "needs at least two source files, and this snippet has 1",
        snippetStartingWith(TestMode.BYTECODE, "Test.java", "package com.uber; class Test {}"));
  }

  @Test
  public void bytecodeModeSkipsASnippetWhoseEveryFileIsMarked() {
    assertSkipped(
        "needs a source file without an expected diagnostic, and all 2 files carry one",
        snippetStartingWith(TestMode.BYTECODE, "Marked.java", MARKED)
            .addSourceLines(
                "Marked2.java",
                """
                package com.uber;
                class Marked2 {
                  void f(Marked m) {
                    // BUG: Diagnostic contains: dereferenced expression
                    m.get().toString();
                  }
                }
                """));
  }

  @Test
  public void bytecodeModeSkipsASnippetWhoseUnmarkedFileNeedsTheMarkedOne() {
    assertSkipped(
        "found no set of files that compiles on its own",
        snippetStartingWith(TestMode.BYTECODE, "Marked.java", MARKED)
            .addSourceLines(
                "NeedsMarked.java",
                "package com.uber; public class NeedsMarked { void f(Marked m) {} }"));
  }

  @Test
  public void bytecodeModeSkipsASnippetWithAModule() {
    assertSkipped(
        "does not split a snippet with a module-info.java",
        snippetStartingWith(TestMode.BYTECODE, "module-info.java", "module com.uber {}")
            .addSourceLines("com/uber/Dep.java", "package com.uber; public class Dep {}")
            .addSourceLines("com/uber/Test.java", "package com.uber; class Test { Dep d; }"));
  }

  @Test
  public void bytecodeModeSkipsASnippetWithAModuleInADirectory() {
    assertSkipped(
        "does not split a snippet with a module-info.java",
        snippetStartingWith(TestMode.BYTECODE, "src/module-info.java", "module com.uber {}")
            .addSourceLines("src/com/uber/Test.java", "package com.uber; class Test {}"));
  }

  @Test
  public void bytecodeModeSplitsASnippetWhoseFileNameOnlyEndsInModuleInfo() {
    runExpectingNoSkip(
        snippetStartingWith(
                TestMode.BYTECODE, "not-module-info.java", "package com.uber; class Dep {}")
            .addSourceLines("Test.java", "package com.uber; class Test { Dep d = new Dep(); }"));
  }

  @Test
  public void aBytecodeModeFailureNamesTheFilesOnEachSide() {
    DualModeCompilationTestHelper helper =
        snippetStartingWith(
                TestMode.BYTECODE,
                "Dep.java",
                "package com.uber; public class Dep { public static void take(Object o) {} }")
            .addSourceLines(
                "Test.java", "package com.uber; class Test { void f() { Dep.take(null); } }");
    AssertionError e = assertThrows(AssertionError.class, helper::doTest);
    String split = "[Dep.java] compiled to class files and [Test.java] analyzed as source";
    assertTrue(e.getMessage(), e.getMessage().contains(split));
    assertTrue(e.getMessage(), e.getMessage().contains("passing @Nullable parameter 'null'"));
  }

  @Test
  public void aFailureOfAShrunkSplitNamesTheFilesOnEachSide() {
    DualModeCompilationTestHelper helper =
        snippetStartingWith(TestMode.BYTECODE, "Marked.java", MARKED)
            .addSourceLines(
                "NeedsMarked.java",
                "package com.uber; class NeedsMarked { void f(Marked m) { Dep.take(null); } }")
            .addSourceLines(
                "Dep.java",
                "package com.uber; public class Dep { public static void take(Object o) {} }");
    AssertionError e = assertThrows(AssertionError.class, helper::doTest);
    String split =
        "[Dep.java] compiled to class files and [Marked.java, NeedsMarked.java] analyzed as source";
    assertTrue(e.getMessage(), e.getMessage().contains(split));
  }

  @Test
  public void argsCannotBeSetAgainAfterAnEmptyList() {
    DualModeCompilationTestHelper helper = newHelper(TestMode.SOURCE).setArgs(List.of());
    List<String> args = List.of("-XepOpt:NullAway:AnnotatedPackages=com.uber");
    assertThrows(IllegalStateException.class, () -> helper.setArgs(args));
  }

  @Test
  public void aSecondDoTestIsRejected() {
    DualModeCompilationTestHelper helper = snippetSplitByItsMarkers(TestMode.BYTECODE);
    runExpectingNoSkip(helper);
    assertThrows(IllegalStateException.class, helper::doTest);
  }

  @Test
  public void bytecodeModeKeepsSourcesWithTheSamePathApart() {
    runExpectingNoSkip(
        newHelper(TestMode.BYTECODE)
            .setArgs(List.of("-XepOpt:NullAway:OnlyNullMarked=true"))
            .addSourceLines(
                "package-info.java", "@org.jspecify.annotations.NullMarked package com.a;")
            .addSourceLines(
                "Dep.java", "package com.a; public class Dep { public void take(Object o) {} }")
            .addSourceLines(
                "package-info.java", "@org.jspecify.annotations.NullMarked package com.b;")
            .addSourceLines(
                "Dep.java", "package com.b; public class Dep { public void take(Object o) {} }")
            .addSourceLines(
                "Test.java",
                """
                package com.uber;
                @org.jspecify.annotations.NullMarked
                class Test {
                  void f(com.a.Dep a, com.b.Dep b) {
                    // BUG: Diagnostic contains: passing @Nullable parameter
                    a.take(null);
                    // BUG: Diagnostic contains: passing @Nullable parameter
                    b.take(null);
                  }
                }
                """));
  }

  @Test
  public void bytecodeModeAcceptsAnAbsoluteSourcePath() {
    runExpectingNoSkip(
        snippetStartingWith(
                TestMode.BYTECODE, "/com/uber/Dep.java", "package com.uber; public class Dep {}")
            .addSourceLines(
                "/com/uber/Test.java", "package com.uber; class Test { Dep d = new Dep(); }"));
  }

  @Test
  public void aWarningInADependencyDoesNotStopItFromCompiling() {
    runExpectingNoSkip(
        newHelper(TestMode.BYTECODE)
            .setArgs(
                List.of(
                    "-XepOpt:NullAway:AnnotatedPackages=com.uber", "-Xlint:rawtypes", "-Werror"))
            .addSourceLines(
                "Dep.java", "package com.uber; public class Dep { public java.util.List raw; }")
            .addSourceLines(
                "Test.java", "package com.uber; class Test { Object f(Dep d) { return d; } }"));
  }

  @Test
  public void bytecodeModeKeepsTheParameterNamesOfADependency() {
    runExpectingNoSkip(
        snippetStartingWith(
                TestMode.BYTECODE,
                "Consumer.java",
                """
                package com.uber;
                import javax.annotation.Nullable;
                public interface Consumer { void accept(@Nullable Object o); }
                """)
            .addSourceLines(
                "Dep.java",
                "package com.uber; public class Dep { public void take(Object named) {} }")
            .addSourceLines(
                "Test.java",
                """
                package com.uber;
                class Test {
                  Consumer f(Dep d) {
                    // BUG: Diagnostic contains: parameter named of referenced method is @NonNull
                    return d::take;
                  }
                }
                """));
  }

  @Test
  public void theLastOfTwoClasspathOptionsReachesBothCompilations() {
    assertDeclaredClasspath("second", "-classpath", "first", "-cp", "second");
  }

  @Test
  public void aClasspathOptionAfterTheEqualsSpellingWins() {
    assertDeclaredClasspath("second", "--class-path=first", "-classpath", "second");
  }

  @Test
  public void bytecodeModeKeepsTheFirstShrunkSetWhenItIsLarger() {
    // {A, B, C} shrinks to {A, B}, and {B, C, D} shrinks to {B}. Only the first set holds A, whose
    // error is unmarked.
    runExpectingNoSkip(
        snippetStartingWith(
                TestMode.BYTECODE,
                "A.java",
                """
                package com.uber;
                import javax.annotation.Nullable;
                public class A {
                  public void unmarkedError(@Nullable Object o) { o.toString(); }
                }
                """)
            .addSourceLines("B.java", "package com.uber; public class B {}")
            .addSourceLines("C.java", "package com.uber; public class C { void f(D d) {} }")
            .addSourceLines("D.java", "package com.uber; public class D { void f(A a) {} }"));
  }

  @Test
  public void bytecodeModeKeepsTheSecondShrunkSetWhenItIsLarger() {
    // {A, B, C} shrinks to {C}, and {B, C, D} shrinks to {C, D}. Only the second set holds D, whose
    // error is unmarked.
    runExpectingNoSkip(
        snippetStartingWith(
                TestMode.BYTECODE, "A.java", "package com.uber; public class A { void f(D d) {} }")
            .addSourceLines("B.java", "package com.uber; public class B { void f(A a) {} }")
            .addSourceLines("C.java", "package com.uber; public class C {}")
            .addSourceLines(
                "D.java",
                """
                package com.uber;
                import javax.annotation.Nullable;
                public class D {
                  public void unmarkedError(@Nullable Object o) { o.toString(); }
                }
                """));
  }

  @Test
  public void bytecodeModeShrinksAChainToTheFileThatStandsAlone() {
    // Each compilation fails on one file: N1 needs Marked, N2 needs N1, and N3 needs N2.
    runExpectingNoSkip(
        snippetStartingWith(TestMode.BYTECODE, "Marked.java", MARKED)
            .addSourceLines("N1.java", "package com.uber; public class N1 { void f(Marked m) {} }")
            .addSourceLines("N2.java", "package com.uber; public class N2 { void f(N1 n) {} }")
            .addSourceLines("N3.java", "package com.uber; public class N3 { void f(N2 n) {} }")
            .addSourceLines(
                "Standalone.java",
                """
                package com.uber;
                import javax.annotation.Nullable;
                public class Standalone {
                  public void unmarkedError(@Nullable Object o) { o.toString(); }
                }
                """));
  }

  /**
   * Returns a helper over a snippet whose first file expects a diagnostic through a {@code // BUG:
   * Diagnostic matches:} marker.
   *
   * @param testMode the mode to run the snippet in
   * @param message a text the diagnostic has to contain
   * @return the test helper
   */
  private DualModeCompilationTestHelper snippetExpectingMessage(TestMode testMode, String message) {
    return snippetStartingWith(
            testMode,
            "Marked.java",
            """
            package com.uber;
            import javax.annotation.Nullable;
            public class Marked {
              void f(@Nullable Object o) {
                // BUG: Diagnostic matches: DEREFERENCE
                o.toString();
              }
            }
            """)
        .addSourceLines("Dep.java", "package com.uber; public class Dep {}")
        .expectErrorMessage("DEREFERENCE", text -> text.contains(message));
  }

  @Test
  public void aMessageThatPassesItsCheckIsAcceptedInSourceMode() {
    snippetExpectingMessage(TestMode.SOURCE, "dereferenced expression 'o'").doTest();
  }

  @Test
  public void aMessageThatPassesItsCheckIsAcceptedInBytecodeMode() {
    runExpectingNoSkip(snippetExpectingMessage(TestMode.BYTECODE, "dereferenced expression 'o'"));
  }

  @Test
  public void aMessageThatFailsItsCheckIsReportedInSourceMode() {
    DualModeCompilationTestHelper helper =
        snippetExpectingMessage(TestMode.SOURCE, "another message");
    AssertionError e = assertThrows(AssertionError.class, helper::doTest);
    assertTrue(e.getMessage(), e.getMessage().contains("Did not see an error on line 6 matching"));
  }

  @Test
  public void aMessageThatFailsItsCheckIsReportedInBytecodeMode() {
    DualModeCompilationTestHelper helper =
        snippetExpectingMessage(TestMode.BYTECODE, "another message");
    AssertionError e = assertThrows(AssertionError.class, helper::doTest);
    assertTrue(e.getMessage(), e.getMessage().contains("Did not see an error on line 6 matching"));
  }
}
