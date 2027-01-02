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
import static com.google.common.truth.Truth.assertWithMessage;

import com.google.common.collect.ImmutableList;
import com.google.errorprone.BugPattern;
import com.google.errorprone.VisitorState;
import com.google.errorprone.bugpatterns.BugChecker;
import com.google.errorprone.matchers.Description;
import com.sun.source.tree.MethodTree;
import com.sun.tools.javac.code.DeferredCompletionFailureHandler;
import com.sun.tools.javac.code.Symbol;
import com.sun.tools.javac.util.JCDiagnostic;
import com.sun.tools.javac.util.Log;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * A run ends as invalid when javac rejects the source, as a crash when the compilation fails only
 * with the checker, and otherwise carries the checker's warnings with the unit and line they are
 * on.
 */
public class CompilerTest {

  @Rule public final TemporaryFolder temporaryFolder = new TemporaryFolder();

  private static final List<String> LEGACY = List.of("-XepOpt:NullAway:AnnotatedPackages=com.uber");

  /** Throws from every method it visits, standing in for a NullAway crash. */
  @BugPattern(summary = "Throws on every method", severity = BugPattern.SeverityLevel.WARNING)
  public static class ThrowingChecker extends BugChecker implements BugChecker.MethodTreeMatcher {
    @Override
    public Description matchMethod(MethodTree tree, VisitorState state) {
      throw new IllegalStateException("thrown by ThrowingChecker");
    }
  }

  /** Recurses in every method it visits until the stack overflows. */
  @BugPattern(summary = "Recurses on every method", severity = BugPattern.SeverityLevel.WARNING)
  public static class RecursingChecker extends BugChecker implements BugChecker.MethodTreeMatcher {
    @Override
    public Description matchMethod(MethodTree tree, VisitorState state) {
      // The condition always holds, and keeps Error Prone from rejecting the recursion.
      return tree != null ? matchMethod(tree, state) : Description.NO_MATCH;
    }
  }

  /** Throws an error javac catches on its own in every method it visits. */
  @BugPattern(summary = "Throws an error", severity = BugPattern.SeverityLevel.WARNING)
  public static class InternalErrorChecker extends BugChecker
      implements BugChecker.MethodTreeMatcher {
    @Override
    public Description matchMethod(MethodTree tree, VisitorState state) {
      throw new InternalError("thrown by InternalErrorChecker");
    }
  }

  /**
   * Prints lines to javac's output that start with a word and a colon, and then throws an error.
   */
  @BugPattern(summary = "Prints and throws", severity = BugPattern.SeverityLevel.WARNING)
  public static class PrintingChecker extends BugChecker implements BugChecker.MethodTreeMatcher {
    @Override
    public Description matchMethod(MethodTree tree, VisitorState state) {
      Log.instance(state.context)
          .printRawLines("Note: A.java uses unchecked operations.\nA.java:1: warning: a warning");
      throw new InternalError("thrown by PrintingChecker");
    }
  }

  /** Throws an error that javac prints with the line ends of Windows, whatever the platform. */
  @BugPattern(summary = "Prints CRLF", severity = BugPattern.SeverityLevel.WARNING)
  public static class CrlfChecker extends BugChecker implements BugChecker.MethodTreeMatcher {
    @Override
    public Description matchMethod(MethodTree tree, VisitorState state) {
      throw new InternalError("first line\r\nsecond line");
    }
  }

  /** Throws from its constructor. */
  @BugPattern(summary = "Cannot be created", severity = BugPattern.SeverityLevel.WARNING)
  public static class UninstantiableChecker extends BugChecker
      implements BugChecker.MethodTreeMatcher {
    public UninstantiableChecker() {
      throw new IllegalStateException("thrown by UninstantiableChecker");
    }

    @Override
    public Description matchMethod(MethodTree tree, VisitorState state) {
      return Description.NO_MATCH;
    }
  }

  /** Fails to complete a class in every method it visits, which javac reports as an error. */
  @BugPattern(summary = "Misses a class", severity = BugPattern.SeverityLevel.WARNING)
  public static class MissingClassChecker extends BugChecker
      implements BugChecker.MethodTreeMatcher {
    @Override
    public Description matchMethod(MethodTree tree, VisitorState state) {
      throw new Symbol.CompletionFailure(
          state.getSymtab().objectType.tsym,
          () ->
              JCDiagnostic.Factory.instance(state.context)
                  .fragment("class.file.not.found", "missing"),
          DeferredCompletionFailureHandler.instance(state.context));
    }
  }

  private static Source dereference(String parameter) {
    return new Source(
        "com/uber/A.java",
        """
        package com.uber;
        import javax.annotation.Nullable;
        class A {
          int length(%s String s) {
            return s.length();
          }
        }
        """
            .formatted(parameter));
  }

  @Test
  public void aCheckerExceptionIsACrashWithItsStackTrace() {
    Compiler.Outcome outcome =
        new Compiler(ThrowingChecker.class).runNullAway(List.of(dereference("")), List.of(), null);
    assertWithMessage("detail: %s", outcome.detail())
        .that(outcome.status())
        .isEqualTo(Compiler.Status.CRASH);
    assertThat(outcome.detail()).contains("thrown by ThrowingChecker");
    assertThat(outcome.detail()).contains("CompilerTest$ThrowingChecker.matchMethod(");
  }

  private static void assertCrash(Class<? extends BugChecker> checker, String inDetail) {
    Compiler.Outcome outcome =
        new Compiler(checker).runNullAway(List.of(dereference("")), List.of(), null);
    assertWithMessage("detail: %s", outcome.detail())
        .that(outcome.status())
        .isEqualTo(Compiler.Status.CRASH);
    assertThat(outcome.detail()).contains(inDetail);
  }

  @Test
  public void aCheckerThatOverflowsTheStackIsACrash() {
    assertCrash(RecursingChecker.class, "CompilerTest$RecursingChecker.matchMethod(");
  }

  @Test
  public void aCheckerErrorThatJavacCatchesIsACrash() {
    assertCrash(InternalErrorChecker.class, "CompilerTest$InternalErrorChecker.matchMethod(");
  }

  @Test
  public void theDetailOfACrashStartsAtTheExceptionThatJavacPrints() {
    Compiler.Outcome outcome =
        new Compiler(PrintingChecker.class).runNullAway(List.of(dereference("")), List.of(), null);
    assertThat(outcome.detail()).startsWith("java.lang.InternalError: thrown by PrintingChecker\n");
  }

  @Test
  public void theLinesOfTheDetailEndInALineFeedOnEveryPlatform() {
    Compiler.Outcome outcome =
        new Compiler(CrlfChecker.class).runNullAway(List.of(dereference("")), List.of(), null);
    assertThat(outcome.detail()).startsWith("java.lang.InternalError: first line\nsecond line\n");
  }

  /** javac drops a line feed at the end of a message, and so leaves half of a Windows line end. */
  @Test
  public void aCarriageReturnAtTheEndOfTheDetailIsDropped() {
    Compiler.Outcome outcome =
        new Compiler.Outcome(Compiler.Status.CRASH, ImmutableList.of(), "first\r\nlast\r");
    assertThat(outcome.detail()).isEqualTo("first\nlast");
  }

  @Test
  public void aCheckerThatCannotBeCreatedIsACrash() {
    assertCrash(UninstantiableChecker.class, "CompilerTest$UninstantiableChecker.<init>(");
  }

  @Test
  public void aCheckerFailureThatJavacReportsAsAnErrorIsACrash() {
    assertCrash(MissingClassChecker.class, "cant.access");
  }

  /** Two units of which javac rejects the second, while {@link ThrowingChecker} throws on both. */
  private static final ImmutableList<Source> SECOND_UNIT_INVALID =
      ImmutableList.of(
          dereference(""),
          new Source("com/uber/B.java", "package com.uber; class B { int f() { } }"));

  @Test
  public void aCheckerExceptionOnSourcesJavacRejectsIsInvalidInEitherUnitOrder() {
    Compiler compiler = new Compiler(ThrowingChecker.class);
    Compiler.Outcome outcome = compiler.runNullAway(SECOND_UNIT_INVALID, List.of(), null);
    Compiler.Outcome reversed =
        compiler.runNullAway(SECOND_UNIT_INVALID.reverse(), List.of(), null);
    assertThat(List.of(outcome.status(), reversed.status()))
        .containsExactly(Compiler.Status.INVALID, Compiler.Status.INVALID);
    assertThat(outcome.detail()).isEqualTo("missing return statement");
  }

  @Test
  public void aSourceThatMakesJavacItselfFailIsInvalid() {
    Source source =
        new Source(
            "com/uber/E.java",
            """
            package com.uber;
            import org.jspecify.annotations.Nullable;
            class E {
              java.util.function.IntFunction<Object> f = @Nullable String @Nullable []::new;
            }
            """);
    Compiler.Outcome outcome = new Compiler().runNullAway(List.of(source), LEGACY, null);
    assertWithMessage("detail: %s", outcome.detail())
        .that(outcome.status())
        .isEqualTo(Compiler.Status.INVALID);
  }

  @Test
  public void aSourceJavacRejectsIsInvalid() {
    Source source = new Source("com/uber/B.java", "package com.uber; class B { int x = \"s\"; }");
    Compiler.Outcome outcome = new Compiler().runNullAway(List.of(source), LEGACY, null);
    assertWithMessage("detail: %s", outcome.detail())
        .that(outcome.status())
        .isEqualTo(Compiler.Status.INVALID);
  }

  @Test
  public void aNullableDereferenceIsAWarningOnItsLine() {
    Compiler.Outcome outcome =
        new Compiler().runNullAway(List.of(dereference("@Nullable")), LEGACY, null);
    assertWithMessage("detail: %s", outcome.detail())
        .that(outcome.status())
        .isEqualTo(Compiler.Status.OK);
    assertThat(outcome.warnings())
        .containsExactly(
            new Compiler.Warning(
                "com/uber/A.java", 5, "[NullAway] dereferenced expression 's' is @Nullable"));
  }

  @Test
  public void aNonNullDereferenceIsNoWarning() {
    Compiler.Outcome outcome = new Compiler().runNullAway(List.of(dereference("")), LEGACY, null);
    assertWithMessage("detail: %s", outcome.detail())
        .that(outcome.status())
        .isEqualTo(Compiler.Status.OK);
    assertThat(outcome.warnings()).isEmpty();
  }

  @Test
  public void aUnitCompilesAgainstClassFilesOfAnotherUnit() throws Exception {
    Compiler compiler = new Compiler();
    Path classes = temporaryFolder.newFolder().toPath();
    boolean compiled =
        compiler.compileWithoutNullAway(
            List.of(new Source("com/uber/Lib.java", "package com.uber; public class Lib {}")),
            classes);
    assertWithMessage("compileWithoutNullAway(Lib)").that(compiled).isTrue();

    Source client = new Source("com/uber/C.java", "package com.uber; class C { Lib lib; }");
    Compiler.Outcome outcome = compiler.runNullAway(List.of(client), LEGACY, classes);
    assertWithMessage("detail: %s", outcome.detail())
        .that(outcome.status())
        .isEqualTo(Compiler.Status.OK);
  }

  @Test
  public void everyWarningPastJavacsDefaultLimitOfAHundredIsKept() {
    // One method per warning: after one dereference, NullAway treats the parameter as non-null.
    String methods =
        IntStream.range(0, 150)
            .mapToObj(i -> "  int f" + i + "(@Nullable String s) { return s.length(); }\n")
            .collect(Collectors.joining());
    Source source =
        new Source(
            "com/uber/D.java",
            "package com.uber;\nimport javax.annotation.Nullable;\nclass D {\n" + methods + "}\n");
    Compiler.Outcome outcome = new Compiler().runNullAway(List.of(source), LEGACY, null);
    assertWithMessage("detail: %s", outcome.detail()).that(outcome.warnings()).hasSize(150);
  }
}
