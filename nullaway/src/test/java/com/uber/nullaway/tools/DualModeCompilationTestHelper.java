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

import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.base.Preconditions;
import com.google.common.io.MoreFiles;
import com.google.common.io.RecursiveDeleteOption;
import com.google.errorprone.CompilationTestHelper;
import com.google.errorprone.bugpatterns.BugChecker;
import com.google.errorprone.scanner.ScannerSupplier;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import org.junit.AssumptionViolatedException;

/**
 * Runs a NullAway test snippet either as plain source code or with part of it moved to the
 * classpath, depending on the {@link TestMode} it is created with.
 *
 * <p>The helper records the sources and the javac arguments a test declares and replays them
 * through Error Prone's {@link CompilationTestHelper} when {@link #doTest()} runs. In {@link
 * TestMode#SOURCE} the replay is exactly what the test would have done on its own. In {@link
 * TestMode#BYTECODE} some of the source files are compiled to class files first and handed to
 * NullAway on the classpath, which exercises the class-file reading path against a snippet written
 * for the source path.
 *
 * <p>Every file carrying an {@code // BUG: Diagnostic contains:} marker stays source, since only a
 * file NullAway analyzes can produce the diagnostics the test expects, and the files that carry no
 * marker move to the classpath. Bytecode mode therefore needs at least one file with no marker and
 * at least one file left to analyze, which a single-file snippet — the commonest shape in the suite
 * — never has, and neither has a snippet whose every file is marked. The helper compiles as many of
 * the eligible files as javac accepts, dropping the ones it reports errors on and retrying with the
 * rest, and keeps the largest set that compiles. With nothing marked it weighs all but the last
 * file against all but the first, since either end of the snippet may be the file under test.
 * {@link #doTest()} skips the test through a JUnit assumption whenever no split compiles, so use
 * {@link SkipBytecodeTestMode} only for a test that must not run in bytecode mode at all.
 */
public final class DualModeCompilationTestHelper {

  private static final List<String> BUG_MARKERS =
      List.of("// BUG: Diagnostic contains:", "// BUG: Diagnostic matches:");

  private static final List<String> CLASSPATH_OPTIONS =
      List.of("-classpath", "-cp", "--class-path");

  private static final String CLASS_PATH_PREFIX = "--class-path=";

  private static final List<String> PROCESSING_OPTIONS =
      List.of(
          "-processor", "-processorpath", "--processor-path", "--processor-module-path", "-Xprint");

  private static final List<String> PROCESSING_OPTION_PREFIXES =
      List.of("--processor-path=", "--processor-module-path=", "-proc:");

  private final ScannerSupplier checkers;
  private final Class<?> resourceClass;
  private final TestMode testMode;
  private final List<TestSource> sources = new ArrayList<>();
  private final Map<String, Predicate<? super String>> expectedMessages = new LinkedHashMap<>();
  private List<String> args = List.of();
  private boolean argsSet;
  private boolean hasRun;

  private DualModeCompilationTestHelper(
      ScannerSupplier checkers, Class<?> resourceClass, TestMode testMode) {
    this.checkers = checkers;
    this.resourceClass = resourceClass;
    this.testMode =
        Preconditions.checkNotNull(
            testMode,
            "no test mode; JUnit sets NullAwayTestsBase.testMode only in a class that keeps the"
                + " Parameterized runner");
  }

  /**
   * Returns a helper for the given check.
   *
   * @param checker the {@link BugChecker} to test
   * @param resourceClass the class passed to {@link CompilationTestHelper#newInstance}
   * @param testMode whether the snippet runs as source or partly as class files
   * @return the test helper
   */
  public static DualModeCompilationTestHelper newInstance(
      Class<? extends BugChecker> checker, Class<?> resourceClass, TestMode testMode) {
    return newInstance(ScannerSupplier.fromBugCheckerClasses(checker), resourceClass, testMode);
  }

  /**
   * Returns a helper for the given checks, which run together over the analyzed sources.
   *
   * @param checkers the checks to run
   * @param resourceClass the class passed to {@link CompilationTestHelper#newInstance}
   * @param testMode whether the snippet runs as source or partly as class files
   * @return the test helper
   */
  public static DualModeCompilationTestHelper newInstance(
      ScannerSupplier checkers, Class<?> resourceClass, TestMode testMode) {
    return new DualModeCompilationTestHelper(checkers, resourceClass, testMode);
  }

  /**
   * Adds a source file to the test compilation, from the string content of the file.
   *
   * @param path a path for the source file
   * @param lines the content of the source file
   * @return this helper
   */
  public DualModeCompilationTestHelper addSourceLines(String path, String... lines) {
    sources.add(new TestSource(path, String.join("\n", lines)));
    return this;
  }

  /**
   * Sets the javac arguments for the compilation, which may be given only once.
   *
   * @param args the javac arguments
   * @return this helper
   */
  public DualModeCompilationTestHelper setArgs(List<String> args) {
    Preconditions.checkState(!argsSet, "Args already set: %s", this.args);
    argsSet = true;
    this.args = List.copyOf(args);
    return this;
  }

  /**
   * Binds a key of a {@code // BUG: Diagnostic matches:} marker to a check of the message text.
   *
   * @param key the key the marker names
   * @param matcher the check the diagnostic's message must pass
   * @return this helper
   */
  public DualModeCompilationTestHelper expectErrorMessage(
      String key, Predicate<? super String> matcher) {
    expectedMessages.put(key, matcher);
    return this;
  }

  /**
   * Compiles the snippet and checks that the diagnostics match the expectations. This may be called
   * only once.
   */
  public void doTest() {
    Preconditions.checkState(!hasRun, "doTest() may be called only once");
    hasRun = true;
    if (testMode == TestMode.SOURCE) {
      errorProneHelper(sources, args).doTest();
      return;
    }
    List<List<TestSource>> candidates = candidateDependencies();
    Path workingDir = createWorkingDirectory();
    try {
      List<String> errors = List.of();
      List<TestSource> best = List.of();
      Path bestClasses = workingDir;
      for (int i = 0; i < candidates.size(); i++) {
        List<TestSource> candidate = candidates.get(i);
        Attempt attempt = shrinkUntilItCompiles(candidate, workingDir, i);
        if (errors.isEmpty()) {
          errors = attempt.errors();
        }
        if (attempt.dependencies().isEmpty()) {
          continue;
        }
        if (attempt.dependencies().size() == candidate.size()) {
          // A candidate that compiled unshrunk is a whole starting set, and no result is larger
          // than a starting set, so no later candidate can beat it.
          analyzeAgainst(attempt.dependencies(), attempt.classes());
          return;
        }
        // What one result has over another is subset inclusion: everything the smaller reads from a
        // class file the larger reads from one too. Size linearizes that order, and declaration
        // order breaks a tie between results the order cannot compare.
        if (attempt.dependencies().size() > best.size()) {
          best = attempt.dependencies();
          bestClasses = attempt.classes();
        }
      }
      if (!best.isEmpty()) {
        analyzeAgainst(best, bestClasses);
        return;
      }
      throw new AssumptionViolatedException(
          "bytecode mode found no set of files that compiles on its own; errors of the first"
              + " attempt: "
              + errors);
    } finally {
      deleteRecursively(workingDir);
    }
  }

  /**
   * Checks the diagnostics of the sources that did not become class files. The split is computed at
   * run time and its directory is deleted afterwards, so a failure names the files on each side.
   *
   * @param dependencies the sources compiled to class files
   * @param classes the directory holding the class files
   */
  private void analyzeAgainst(List<TestSource> dependencies, Path classes) {
    List<TestSource> analyzed = analyzed(dependencies);
    try {
      errorProneHelper(analyzed, argsWithClasspath(classes)).doTest();
    } catch (AssertionError e) {
      throw new AssertionError(
          String.format(
              "Bytecode mode failed with %s compiled to class files and %s analyzed as source: %s",
              dependencies.stream().map(TestSource::path).toList(),
              analyzed.stream().map(TestSource::path).toList(),
              e.getMessage()),
          e);
    }
  }

  /** Returns whether {@link #doTest()} was called, whatever its outcome. */
  public boolean hasRun() {
    return hasRun;
  }

  /**
   * Compiles a candidate dependency set, dropping the sources javac reported errors on and retrying
   * until what is left compiles or nothing is left.
   *
   * <p>Removing a source can only remove symbols, so a source that fails in one set fails in every
   * subset containing it. The loop therefore settles on the largest subset of the candidate that
   * compiles, rather than on an arbitrary one — except where javac reports an error it names no
   * source for, which leaves nothing to drop and gives up on a candidate a smaller subset of which
   * might have compiled.
   *
   * @param candidate the sources to start from
   * @param workingDir the directory holding this run's sources and class files
   * @param index which candidate this is, used to keep the attempts in separate directories
   * @return what compiled, with an empty dependency list when nothing did
   */
  private Attempt shrinkUntilItCompiles(List<TestSource> candidate, Path workingDir, int index) {
    List<TestSource> dependencies = candidate;
    List<String> errors = List.of();
    Path classes = workingDir;
    for (int step = 0; !dependencies.isEmpty(); step++) {
      classes = workingDir.resolve("classes" + index + "-" + step);
      CompileResult result =
          compileToClassFiles(
              dependencies, workingDir.resolve("src" + index + "-" + step), classes);
      if (result.errors().isEmpty()) {
        return new Attempt(dependencies, classes, errors);
      }
      if (errors.isEmpty()) {
        errors = result.errors();
      }
      // Everything failed, so by the same monotonicity no subset compiles; or javac named no
      // source, which leaves nothing to drop and is where this gives up early.
      if (result.failed().isEmpty() || result.failed().size() == dependencies.size()) {
        break;
      }
      dependencies =
          dependencies.stream().filter(source -> !result.failed().contains(source)).toList();
    }
    return new Attempt(List.of(), classes, errors);
  }

  /**
   * What one candidate dependency set settled on.
   *
   * @param dependencies the sources that compiled, or an empty list when none did
   * @param classes the directory holding their class files
   * @param errors the errors of the first compilation that failed
   */
  private record Attempt(List<TestSource> dependencies, Path classes, List<String> errors) {}

  /**
   * Returns the dependency sets bytecode mode may start from, in order of preference. All of them
   * have the same number of files.
   *
   * @return the candidate dependency sets, at least one
   * @throws AssumptionViolatedException if the snippet has no such set, with the reason
   */
  private List<List<TestSource>> candidateDependencies() {
    if (sources.size() < 2) {
      throw new AssumptionViolatedException(
          "bytecode mode needs at least two source files, and this snippet has " + sources.size());
    }
    if (sources.stream().anyMatch(source -> source.path().endsWith("module-info.java"))) {
      throw new AssumptionViolatedException(
          "bytecode mode does not split a snippet with a module-info.java, since class files read"
              + " from the classpath belong to no named module");
    }
    List<TestSource> unmarked = sources.stream().filter(source -> !hasBugMarker(source)).toList();
    if (unmarked.isEmpty()) {
      throw new AssumptionViolatedException(
          "bytecode mode needs a source file without an expected diagnostic, and all "
              + sources.size()
              + " files carry one");
    }
    if (unmarked.size() < sources.size()) {
      // Some file is marked, so every unmarked file may become a class file.
      return List.of(unmarked);
    }
    // With nothing marked, either end of the snippet may be the file under test. Shrinking cannot
    // reach the second candidate from the first, since it moves a different file into the analyzed
    // half.
    return List.of(sources.subList(0, sources.size() - 1), sources.subList(1, sources.size()));
  }

  /**
   * Returns the sources NullAway analyzes, which are the ones that did not become class files.
   *
   * @param dependencies the sources compiled to class files
   * @return the sources to analyze, in declaration order
   */
  private List<TestSource> analyzed(List<TestSource> dependencies) {
    return sources.stream().filter(source -> !dependencies.contains(source)).toList();
  }

  private static boolean hasBugMarker(TestSource source) {
    return BUG_MARKERS.stream().anyMatch(source.content()::contains);
  }

  /**
   * Builds an Error Prone test helper for the given sources and arguments.
   *
   * @param sources the sources NullAway analyzes
   * @param args the javac arguments
   * @return the test helper
   */
  @SuppressWarnings("CheckReturnValue")
  private CompilationTestHelper errorProneHelper(List<TestSource> sources, List<String> args) {
    CompilationTestHelper helper = CompilationTestHelper.newInstance(checkers, resourceClass);
    if (!args.isEmpty()) {
      helper = helper.setArgs(args);
    }
    for (Map.Entry<String, Predicate<? super String>> expected : expectedMessages.entrySet()) {
      helper = helper.expectErrorMessage(expected.getKey(), expected.getValue());
    }
    for (TestSource source : sources) {
      helper = helper.addSourceLines(source.path(), source.content());
    }
    return helper;
  }

  /**
   * Compiles the given sources to class files with plain javac.
   *
   * @param dependencies the sources to compile
   * @param sourceDir the directory the sources are written to
   * @param classes the directory the class files are written to
   * @return the compilation errors and the sources they were reported on
   */
  private CompileResult compileToClassFiles(
      List<TestSource> dependencies, Path sourceDir, Path classes) {
    List<Path> files = new ArrayList<>();
    try {
      Files.createDirectories(classes);
      for (TestSource source : dependencies) {
        // A directory per source keeps two sources with one path apart, and the file name alone
        // keeps an absolute path inside the working directory.
        Path file =
            sourceDir
                .resolve(Integer.toString(files.size()))
                .resolve(Path.of(source.path()).getFileName());
        Files.createDirectories(file.getParent());
        Files.writeString(file, source.content(), UTF_8);
        files.add(file);
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    JavaCompiler javac =
        Preconditions.checkNotNull(
            ToolProvider.getSystemJavaCompiler(),
            "no system Java compiler; tests must run on a JDK");
    DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
    boolean compiled;
    Map<URI, TestSource> sourceOfUri = new LinkedHashMap<>();
    try (StandardJavaFileManager fileManager =
        javac.getStandardFileManager(diagnostics, null, UTF_8)) {
      List<JavaFileObject> fileObjects = new ArrayList<>();
      fileManager.getJavaFileObjectsFromPaths(files).forEach(fileObjects::add);
      for (int i = 0; i < fileObjects.size(); i++) {
        sourceOfUri.put(fileObjects.get(i).toUri(), dependencies.get(i));
      }
      compiled =
          javac
              .getTask(null, fileManager, diagnostics, javacOptions(classes), null, fileObjects)
              .call();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    List<Diagnostic<? extends JavaFileObject>> errorDiagnostics =
        diagnostics.getDiagnostics().stream()
            .filter(d -> d.getKind() == Diagnostic.Kind.ERROR)
            .toList();
    List<String> errors = errorDiagnostics.stream().map(d -> d.getMessage(Locale.ROOT)).toList();
    if (!compiled && errors.isEmpty()) {
      // Reporting this as an error would send it down the retry-then-skip path, where a broken
      // compiler reads as a snippet that cannot be split.
      throw new AssertionError(
          "javac failed without reporting an error; options=" + javacOptions(classes));
    }
    List<TestSource> failed = new ArrayList<>();
    for (Diagnostic<? extends JavaFileObject> diagnostic : errorDiagnostics) {
      JavaFileObject file = diagnostic.getSource();
      if (file == null) {
        continue;
      }
      TestSource source = sourceOfUri.get(file.toUri());
      if (source != null && !failed.contains(source)) {
        failed.add(source);
      }
    }
    return new CompileResult(errors, failed);
  }

  /**
   * What one javac run over a candidate dependency set reported.
   *
   * @param errors the messages of the errors
   * @param failed the sources the errors name, each once
   */
  private record CompileResult(List<String> errors, List<TestSource> failed) {}

  /**
   * Returns the javac arguments for the sources that become class files. Error Prone arguments are
   * dropped, since no check runs on those sources, and the classpath is stated once so that these
   * sources see what the test declared rather than what javac happened to read last. {@code
   * -Werror} is dropped as well, so that a warning in one of these sources does not change the
   * split. Annotation processing is off unless the test declares an option that selects it, the
   * rule {@link CompilationTestHelper} applies to the analyzed sources as of Error Prone 2.54.0.
   *
   * @param classes the directory the class files are written to
   * @return the javac arguments
   */
  List<String> javacOptions(Path classes) {
    List<String> options =
        new ArrayList<>(
            List.of(
                "-encoding",
                "UTF-8",
                "-parameters",
                "-d",
                classes.toString(),
                "-classpath",
                declaredClasspath()));
    List<String> declared = javacArgs();
    options.addAll(declared);
    if (declared.stream().noneMatch(DualModeCompilationTestHelper::selectsAnnotationProcessing)) {
      options.add("-proc:none");
    }
    return options;
  }

  /**
   * Returns whether Error Prone's {@link CompilationTestHelper} leaves annotation processing as
   * declared when the javac arguments contain this one, rather than adding {@code -proc:none}.
   * Releases before 2.54.0 do so for {@code -processor} and {@code -processorpath} only.
   */
  private static boolean selectsAnnotationProcessing(String arg) {
    return PROCESSING_OPTIONS.contains(arg)
        || PROCESSING_OPTION_PREFIXES.stream().anyMatch(arg::startsWith);
  }

  /** Returns the arguments the test declared, without the Error Prone and output-directory ones. */
  private List<String> javacArgs() {
    List<String> result = new ArrayList<>();
    List<String> withoutClasspath = argsWithoutClasspath();
    for (int i = 0; i < withoutClasspath.size(); i++) {
      String arg = withoutClasspath.get(i);
      if (arg.startsWith("-Xep") || arg.equals("-Werror")) {
        continue;
      }
      if (arg.equals("-d")) {
        i++;
        continue;
      }
      result.add(arg);
    }
    return result;
  }

  /**
   * Returns the arguments the test declared, with the compiled sources prepended to the classpath.
   *
   * @param classes the directory holding the class files
   * @return the javac arguments
   */
  List<String> argsWithClasspath(Path classes) {
    List<String> result = argsWithoutClasspath();
    result.add("-classpath");
    result.add(classes + File.pathSeparator + declaredClasspath());
    return result;
  }

  /**
   * Returns the classpath the test declared, or the runtime classpath when it declared none.
   *
   * <p>javac takes the last classpath option it is given, so this does too. A test that names a
   * classpath means it for both compilations of bytecode mode: the sources that become class files
   * are compiled against it, and the analyzed sources see it behind the class files.
   *
   * @return the classpath
   */
  private String declaredClasspath() {
    String classpath = runtimeClasspath();
    for (int i = 0; i < args.size(); i++) {
      String arg = args.get(i);
      if (arg.startsWith(CLASS_PATH_PREFIX)) {
        classpath = arg.substring(CLASS_PATH_PREFIX.length());
      } else if (CLASSPATH_OPTIONS.contains(arg) && i + 1 < args.size()) {
        classpath = args.get(++i);
      }
    }
    return classpath;
  }

  /**
   * Returns the arguments the test declared, with every spelling of the classpath option removed.
   */
  private List<String> argsWithoutClasspath() {
    List<String> result = new ArrayList<>();
    for (int i = 0; i < args.size(); i++) {
      String arg = args.get(i);
      if (arg.startsWith(CLASS_PATH_PREFIX)) {
        continue;
      }
      if (CLASSPATH_OPTIONS.contains(arg)) {
        i++;
        continue;
      }
      result.add(arg);
    }
    return result;
  }

  private static String runtimeClasspath() {
    return System.getProperty("java.class.path");
  }

  private static Path createWorkingDirectory() {
    try {
      return Files.createTempDirectory("nullaway-bytecode-mode");
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * Deletes a directory and everything under it, best-effort. This runs in a {@code finally} block,
   * where an exception would replace the failure the test is already reporting, and the directory
   * lives under the system temp directory, so a failed delete leaks rather than corrupts.
   *
   * @param dir the directory to delete
   */
  private static void deleteRecursively(Path dir) {
    try {
      MoreFiles.deleteRecursively(dir, RecursiveDeleteOption.ALLOW_INSECURE);
    } catch (IOException e) {
      // best-effort
    }
  }

  /**
   * A source file of a snippet.
   *
   * @param path the path the test declared for the file
   * @param content the content of the file
   */
  private record TestSource(String path, String content) {}
}
