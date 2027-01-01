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

package com.uber.nullaway;

import static com.google.common.truth.Truth.assertWithMessage;

import com.google.common.collect.ImmutableList;
import com.google.errorprone.CompilationTestHelper;
import com.google.errorprone.ErrorProneJavaCompiler;
import com.google.errorprone.FileManagers;
import com.google.errorprone.scanner.ScannerSupplier;
import com.uber.nullaway.tools.DualModeCompilationTestHelper;
import com.uber.nullaway.tools.SkipBytecodeTestMode;
import com.uber.nullaway.tools.TestMode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import org.junit.AssumptionViolatedException;
import org.junit.Before;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import org.junit.rules.TestRule;
import org.junit.runner.Description;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.junit.runners.model.Statement;

/**
 * Base class for the test suites that check NullAway on source snippets.
 *
 * <p>Every test method runs once per {@link TestMode}. The source run analyzes every file of the
 * snippet. The bytecode run analyzes some of them and reads the others from class files; {@link
 * DualModeCompilationTestHelper} decides which. JUnit reports the bytecode run as skipped when the
 * snippet has no such split, when the test carries {@link SkipBytecodeTestMode}, and when the test
 * runs no helper from {@link #makeTestHelperWithArgs(List)}.
 *
 * <p>A subclass with a parameter of its own declares a {@code @Parameters} method whose rows start
 * with the mode, as {@code GenericVoidReturnTests} does.
 */
@RunWith(Parameterized.class)
public abstract class NullAwayTestsBase {

  /** The modes every test method of every subclass runs in. */
  @Parameterized.Parameters(name = "{0}")
  public static List<TestMode> testModes() {
    return List.of(TestMode.values());
  }

  @Parameterized.Parameter public TestMode testMode;

  @Rule public final TemporaryFolder temporaryFolder = new TemporaryFolder();

  /** Reports a bytecode run as skipped where the test opts out or never uses the test mode. */
  @Rule public final TestRule skipBytecodeTestMode = this::applySkipBytecodeTestMode;

  /** The helpers {@link #makeTestHelperWithArgs(List)} created for the running test method. */
  private final List<DualModeCompilationTestHelper> helpers = new ArrayList<>();

  protected DualModeCompilationTestHelper defaultCompilationHelper;

  @SuppressWarnings("CheckReturnValue")
  @Before
  public void setup() {
    defaultCompilationHelper = makeTestHelperWithArgs(defaultArgs());
  }

  /** Returns the javac arguments {@link #setup} builds {@link #defaultCompilationHelper} from. */
  protected List<String> defaultArgs() {
    return List.of(
        "-d",
        temporaryFolder.getRoot().getAbsolutePath(),
        "-XepOpt:NullAway:KnownInitializers="
            + "com.uber.nullaway.testdata.CheckFieldInitNegativeCases.Super.doInit,"
            + "com.uber.nullaway.testdata.CheckFieldInitNegativeCases"
            + ".SuperInterface.doInit2",
        "-XepOpt:NullAway:AnnotatedPackages=com.uber,com.ubercab,io.reactivex",
        // A regexp value for UnannotatedSubPackages, so the tests cover regexp support
        "-XepOpt:NullAway:UnannotatedSubPackages=com.uber.nullaway.[a-zA-Z0-9.]+.unannotated",
        "-XepOpt:NullAway:ExcludedClasses="
            + "com.uber.nullaway.testdata.Shape_Stuff,"
            + "com.uber.nullaway.testdata.excluded",
        "-XepOpt:NullAway:ExcludedClassAnnotations=com.uber.nullaway.testdata.TestAnnot",
        "-XepOpt:NullAway:CastToNonNullMethod=com.uber.nullaway.testdata.Util.castToNonNull",
        "-XepOpt:NullAway:ExternalInitAnnotations=com.uber.ExternalInit",
        "-XepOpt:NullAway:ExcludedFieldAnnotations=com.uber.ExternalFieldInit",
        "-XDaddTypeAnnotationsToSymbol=true");
  }

  /**
   * Creates a new {@link DualModeCompilationTestHelper} with a list of javac arguments. As of Error
   * Prone 2.5.1, the arguments of a compilation can only be set once per object. So, this method
   * must be used to create a test helper when a different set of javac arguments is required than
   * those used for {@link #defaultCompilationHelper}.
   *
   * <p>The helper runs {@link JSpecifyUnrecognizedAnnotationLocation} alongside NullAway, so a test
   * whose source annotates a location JSpecify does not recognize fails. A source that does so on
   * purpose carries {@code @SuppressWarnings("JSpecifyUnrecognizedAnnotationLocation")} on the
   * annotated declaration or on one enclosing it.
   *
   * <p>The helper is built from a {@link ScannerSupplier} rather than from NullAway alone, so Error
   * Prone does not require a diagnostic naming NullAway on a line marked {@code // BUG: Diagnostic
   * contains:}. Any diagnostic on that line containing the marker text satisfies the marker.
   *
   * @param args the javac arguments
   * @return the test helper
   */
  protected DualModeCompilationTestHelper makeTestHelperWithArgs(List<String> args) {
    DualModeCompilationTestHelper helper =
        DualModeCompilationTestHelper.newInstance(checkers(), getClass(), testMode)
            .setArgs(checkerArgs(args));
    helpers.add(helper);
    return helper;
  }

  /**
   * Creates a {@link CompilationTestHelper} that runs NullAway and {@link
   * JSpecifyUnrecognizedAnnotationLocation} together over the sources a test compiles. The location
   * check runs at {@code WARN}, since it reports nothing at its default severity.
   *
   * <p>A test class that builds its own NullAway helper calls this rather than {@link
   * CompilationTestHelper#newInstance}, so that its sources are checked too. {@link
   * UnrecognizedAnnotationLocationInTestSourcesTest} covers only {@link #defaultCompilationHelper},
   * not a helper built some other way.
   *
   * @param testClass the test class, used to resolve source paths
   * @param args the javac arguments
   */
  public static CompilationTestHelper makeTestHelperWithArgs(
      Class<?> testClass, List<String> args) {
    return CompilationTestHelper.newInstance(checkers(), testClass).setArgs(checkerArgs(args));
  }

  /**
   * Returns the checks every helper built here runs: NullAway and the annotation-location check.
   */
  private static ScannerSupplier checkers() {
    return ScannerSupplier.fromBugCheckerClasses(
        NullAway.class, JSpecifyUnrecognizedAnnotationLocation.class);
  }

  /**
   * Returns the javac arguments of a test with the annotation-location check raised to {@code
   * WARN}.
   *
   * @param args the javac arguments the test declared
   * @return the arguments the helper compiles with
   */
  private static ImmutableList<String> checkerArgs(List<String> args) {
    return ImmutableList.<String>builder()
        .addAll(args)
        .add("-Xep:JSpecifyUnrecognizedAnnotationLocation:WARN")
        .build();
  }

  /**
   * Wraps a test method so that JUnit reports its {@link TestMode#BYTECODE} run as skipped in two
   * cases: the method or its class carries {@link SkipBytecodeTestMode}, or the method passed
   * without running a helper from {@link #makeTestHelperWithArgs(List)}. In the second case the
   * test ignores the mode, and its bytecode run repeats the source run.
   *
   * @param base the statement that runs the test method
   * @param description the test method
   * @return the wrapped statement
   */
  private Statement applySkipBytecodeTestMode(Statement base, Description description) {
    return new Statement() {
      @Override
      public void evaluate() throws Throwable {
        SkipBytecodeTestMode skip = skipAnnotation(description);
        if (testMode == TestMode.BYTECODE && skip != null) {
          throw new AssumptionViolatedException(skip.value());
        }
        base.evaluate();
        if (testMode == TestMode.BYTECODE
            && helpers.stream().noneMatch(DualModeCompilationTestHelper::hasRun)) {
          throw new AssumptionViolatedException(
              "bytecode mode applies only to a helper from makeTestHelperWithArgs(List), and this"
                  + " test ran none");
        }
      }
    };
  }

  /**
   * Returns the {@link SkipBytecodeTestMode} annotation of a test method, falling back to the one
   * of its class.
   *
   * @param description the test method
   * @return the annotation, or null when neither the method nor its class carries one
   */
  private static SkipBytecodeTestMode skipAnnotation(Description description) {
    SkipBytecodeTestMode onMethod = description.getAnnotation(SkipBytecodeTestMode.class);
    if (onMethod != null) {
      return onMethod;
    }
    Class<?> testClass = description.getTestClass();
    return testClass == null ? null : testClass.getAnnotation(SkipBytecodeTestMode.class);
  }

  /**
   * Compiles {@code sources} with NullAway and reports every diagnostic that names a position in
   * them, as {@code <file>:<line>: <message>}. A caller asserts the returned list, whole or
   * narrowed to the diagnostics its own name covers, so one that appears, disappears, moves to
   * another line, or changes its wording fails the test. Severity is not part of the filter, since
   * a check reported below warning level is still a diagnostic about the source.
   *
   * <p>A diagnostic is reported only when it names both a file and a line, which is what a reader
   * of the source can locate. That leaves out javac's {@code [options]} warnings, which name no
   * file, and its summary notes such as "uses unchecked or unsafe operations", which name a file at
   * {@link Diagnostic#NOPOS}. Dropping those loses no error, because compilation has to succeed
   * anyway: NullAway reports at warning severity here, so a compile error means the test source
   * itself is broken.
   *
   * @param sources the compilation units to compile
   * @param args the javac arguments
   * @return the rendered diagnostics, in the order javac emitted them
   */
  protected List<String> compileAndReportDiagnostics(
      List<JavaFileObject> sources, List<String> args) {
    DiagnosticCollector<JavaFileObject> diagnosticCollector = new DiagnosticCollector<>();
    args = new ArrayList<>(args);
    args.add("-proc:none");
    ErrorProneJavaCompiler compiler =
        new ErrorProneJavaCompiler(ScannerSupplier.fromBugCheckerClasses(NullAway.class));

    boolean compilationSucceeded =
        compiler
            .getTask(null, FileManagers.testFileManager(), diagnosticCollector, args, null, sources)
            .call();

    assertWithMessage("compilation failed: %s", diagnosticCollector.getDiagnostics())
        .that(compilationSucceeded)
        .isTrue();
    return diagnosticCollector.getDiagnostics().stream()
        .filter(diagnostic ->
            diagnostic.getSource() != null && diagnostic.getLineNumber() != Diagnostic.NOPOS)
        .map(NullAwayTestsBase::render)
        .toList();
  }

  /**
   * Renders {@code diagnostic} as {@code <file>:<line>: <message>}, on one line. The directory the
   * test file manager invented is dropped, as is the "see" line Error Prone appends to every
   * NullAway diagnostic, so the result holds what a reader of the source would recognize. Both
   * separators end a directory here: {@link javax.tools.FileObject#getName()} promises only a
   * user-friendly name, and a file manager is free to hand back a platform path.
   *
   * @param diagnostic the diagnostic to render
   * @return the rendered diagnostic
   */
  private static String render(Diagnostic<? extends JavaFileObject> diagnostic) {
    String path = diagnostic.getSource().getName();
    String fileName = path.substring(Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\')) + 1);
    String message =
        Arrays.stream(diagnostic.getMessage(Locale.ROOT).split("\\R"))
            .map(String::trim)
            .filter(line -> !line.startsWith("(see "))
            .collect(Collectors.joining(" "));
    return fileName + ":" + diagnostic.getLineNumber() + ": " + message;
  }
}
