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

import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.base.Throwables;
import com.google.common.collect.ImmutableList;
import com.google.errorprone.BugCheckerInfo;
import com.google.errorprone.ErrorProneJavaCompiler;
import com.google.errorprone.bugpatterns.BugChecker;
import com.google.errorprone.scanner.ScannerSupplier;
import com.uber.nullaway.NullAway;
import java.io.File;
import java.io.IOException;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import org.jspecify.annotations.Nullable;

/**
 * Compiles sources in this JVM, with or without one Error Prone checker, NullAway unless a test
 * substitutes another.
 *
 * <p>Every compilation uses the classpath this JVM runs with, so a source may reference anything
 * the NullAway tests can: the annotation jars, {@code test-java-lib}, and the like. Instances are
 * not thread-safe, since they share one file manager.
 */
final class Compiler {

  /** Why a NullAway run ended the way it did. */
  enum Status {
    /** The sources compiled and NullAway finished; its warnings are in {@link Outcome}. */
    OK,
    /** Plain javac does not compile the sources, so the run says nothing about NullAway. */
    INVALID,
    /** The compilation failed with NullAway on sources plain javac compiles. */
    CRASH,
  }

  /**
   * One NullAway warning.
   *
   * @param path the {@link Source#path()} of the unit the warning is in
   * @param line the 1-based line javac reported
   * @param message the first line of the message, which starts with the checker's name in brackets,
   *     such as {@code [NullAway]}
   */
  record Warning(String path, long line, String message) {}

  /**
   * The result of one NullAway run.
   *
   * @param status how the run ended
   * @param warnings NullAway's warnings, in the order javac reported them; empty unless {@code
   *     status} is {@link Status#OK}
   * @param detail for {@link Status#INVALID}, the first error of plain javac; for {@link
   *     Status#CRASH}, the stack trace, or the code and message of the error javac made of the
   *     failure; empty for {@link Status#OK}. Its lines end in {@code \n} on every platform.
   */
  record Outcome(Status status, ImmutableList<Warning> warnings, String detail) {
    Outcome {
      // javac and printStackTrace end a line with the separator of the platform.
      detail = detail.replace("\r\n", "\n");
    }
  }

  /**
   * The start of a stack trace in what javac prints: the exception's line, which starts with a
   * qualified class name, and its first frame. The name ends the line or is followed by a colon and
   * a space, which tells it from the file name of a diagnostic, such as {@code A.java:1: error}.
   */
  private static final Pattern PRINTED_TRACE =
      Pattern.compile("^[\\w$]+(?:\\.[\\w$]+)+(?:: .*)?\\R(?:.*\\R)*?\\s+at ", Pattern.MULTILINE);

  private static final String CLASSPATH = System.getProperty("java.class.path");

  private final JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
  private final StandardJavaFileManager fileManager =
      javac.getStandardFileManager(null, Locale.ROOT, UTF_8);
  private final Class<? extends BugChecker> checker;
  private final String checkerName;

  /** Creates a compiler that runs NullAway. */
  Compiler() {
    this(NullAway.class);
  }

  /** Creates a compiler that runs {@code checker} in place of NullAway. */
  Compiler(Class<? extends BugChecker> checker) {
    this.checker = checker;
    this.checkerName = BugCheckerInfo.create(checker).canonicalName();
  }

  /**
   * Runs NullAway over {@code sources} with {@code nullAwayOptions} added to the javac arguments.
   *
   * <p>NullAway runs at warning severity, so its reports never make javac fail. When the
   * compilation does fail, plain javac compiles the same sources: if it succeeds, NullAway caused
   * the failure, and the run is a {@link Status#CRASH}; otherwise it is {@link Status#INVALID}. How
   * a failure of NullAway shows does not matter, since javac and Error Prone rethrow some
   * exceptions, print others, such as a {@link StackOverflowError}, and turn others into an error
   * about the source.
   *
   * @param extraClasspath a directory of class files to compile against, or null for none
   */
  Outcome runNullAway(
      List<Source> sources, List<String> nullAwayOptions, @Nullable Path extraClasspath) {
    Path out = createTempDirectory();
    try {
      List<String> args = new ArrayList<>(javacArgs(out, extraClasspath));
      args.add("-Xep:" + checkerName + ":WARN");
      args.addAll(nullAwayOptions);
      DiagnosticCollector<JavaFileObject> collector = new DiagnosticCollector<>();
      StringWriter output = new StringWriter();
      // Only call() runs the checker: an exception from getTask, such as a rejected option, is
      // a defect of this harness and propagates.
      JavaCompiler.CompilationTask task =
          new ErrorProneJavaCompiler(ScannerSupplier.fromBugCheckerClasses(checker))
              .getTask(output, fileManager, collector, args, null, fileObjects(sources));
      Throwable thrown = null;
      boolean compiled = false;
      try {
        compiled = task.call();
      } catch (RuntimeException | Error e) {
        thrown = e;
      }
      if (compiled) {
        return new Outcome(Status.OK, warnings(sources, collector.getDiagnostics()), "");
      }
      String error = errorWithoutNullAway(sources, extraClasspath);
      return error != null
          ? new Outcome(Status.INVALID, ImmutableList.of(), error)
          : new Outcome(
              Status.CRASH,
              ImmutableList.of(),
              crashDetail(collector.getDiagnostics(), thrown, output.toString()));
    } finally {
      deleteRecursively(out);
    }
  }

  /**
   * Compiles {@code sources} with plain javac, under the javac arguments NullAway runs with.
   *
   * @param extraClasspath a directory of class files to compile against, or null for none
   * @return null if javac compiles them, else the message of its first error, or what it printed if
   *     it failed without one
   */
  @Nullable String errorWithoutNullAway(List<Source> sources, @Nullable Path extraClasspath) {
    Path out = createTempDirectory();
    try {
      DiagnosticCollector<JavaFileObject> collector = new DiagnosticCollector<>();
      StringWriter output = new StringWriter();
      boolean compiled =
          javac
              .getTask(
                  output,
                  fileManager,
                  collector,
                  javacArgs(out, extraClasspath),
                  null,
                  fileObjects(sources))
              .call();
      return compiled
          ? null
          : errors(collector.getDiagnostics())
              .map(d -> d.getMessage(Locale.ROOT))
              .findFirst()
              .orElse("javac failed without an error:\n" + output);
    } finally {
      deleteRecursively(out);
    }
  }

  /**
   * Compiles {@code sources} with plain javac into {@code outDir}, keeping parameter names so that
   * NullAway messages about the compiled methods name the same parameters as the source would.
   *
   * @return whether javac accepted the sources
   */
  boolean compileWithoutNullAway(List<Source> sources, Path outDir) {
    return javac
        .getTask(
            null,
            fileManager,
            diagnostic -> {},
            commonArgs(outDir, null),
            null,
            fileObjects(sources))
        .call();
  }

  /** Returns the arguments of a NullAway run that are javac's own. */
  private static ImmutableList<String> javacArgs(Path out, @Nullable Path extraClasspath) {
    return ImmutableList.<String>builder()
        .addAll(commonArgs(out, extraClasspath))
        .add(
            "-XDcompilePolicy=simple",
            "--should-stop=ifError=FLOW",
            "-XDaddTypeAnnotationsToSymbol=true")
        .build();
  }

  private static ImmutableList<String> commonArgs(Path out, @Nullable Path extraClasspath) {
    String classpath =
        extraClasspath == null ? CLASSPATH : extraClasspath + File.pathSeparator + CLASSPATH;
    return ImmutableList.of(
        "-d",
        out.toString(),
        "-classpath",
        classpath,
        "-proc:none",
        "-parameters",
        // javac reports 100 warnings by default and drops the rest without a sign.
        "-Xmaxwarns",
        "1000000",
        "-encoding",
        "UTF-8");
  }

  private static ImmutableList<JavaFileObject> fileObjects(List<Source> sources) {
    return sources.stream().map(Source::toFileObject).collect(ImmutableList.toImmutableList());
  }

  /** Returns the checker's warnings among {@code diagnostics}. */
  private ImmutableList<Warning> warnings(
      List<Source> sources, List<Diagnostic<? extends JavaFileObject>> diagnostics) {
    ImmutableList.Builder<Warning> warnings = ImmutableList.builder();
    for (Diagnostic<? extends JavaFileObject> d : diagnostics) {
      String message = d.getMessage(Locale.ROOT);
      if (message.startsWith("[" + checkerName + "]") && d.getSource() != null) {
        warnings.add(
            new Warning(
                pathOf(sources, d.getSource()),
                d.getLineNumber(),
                message.lines().findFirst().get()));
      }
    }
    return warnings.build();
  }

  /**
   * Returns what is known about the failure of a compilation, in a form {@link CrashSignature}
   * reads: the message of Error Prone's crash diagnostic, which holds the stack trace; the trace of
   * {@code thrown}; the trace javac printed to {@code output}; or the code and message of the first
   * error.
   */
  private static String crashDetail(
      List<Diagnostic<? extends JavaFileObject>> diagnostics,
      @Nullable Throwable thrown,
      String output) {
    Optional<String> crash =
        errors(diagnostics)
            .filter(d -> d.getCode() != null && d.getCode().contains("error.prone.crash"))
            .map(d -> d.getMessage(Locale.ROOT))
            .findFirst();
    if (crash.isPresent()) {
      return crash.get();
    }
    if (thrown != null) {
      return Throwables.getStackTraceAsString(thrown);
    }
    Matcher trace = PRINTED_TRACE.matcher(output);
    if (trace.find()) {
      return output.substring(trace.start());
    }
    return errors(diagnostics)
        .map(d -> d.getCode() + ": " + d.getMessage(Locale.ROOT))
        .findFirst()
        .orElse(output);
  }

  private static Stream<Diagnostic<? extends JavaFileObject>> errors(
      List<Diagnostic<? extends JavaFileObject>> diagnostics) {
    return diagnostics.stream().filter(d -> d.getKind() == Diagnostic.Kind.ERROR);
  }

  /** Returns the path of the unit in {@code sources} that {@code file} was created from. */
  private static String pathOf(List<Source> sources, JavaFileObject file) {
    String uriPath = file.toUri().getPath();
    return sources.stream()
        .map(Source::path)
        .filter(uriPath::endsWith)
        .max(Comparator.comparingInt(String::length))
        .orElse(uriPath);
  }

  /** Creates an empty directory under the system temporary directory. */
  static Path createTempDirectory() {
    try {
      return Files.createTempDirectory("nullaway-oracles");
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Deletes {@code dir} and everything under it. */
  static void deleteRecursively(Path dir) {
    try (Stream<Path> walk = Files.walk(dir)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.delete(p);
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
