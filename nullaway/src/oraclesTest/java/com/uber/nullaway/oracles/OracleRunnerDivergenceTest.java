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
import com.google.errorprone.BugPattern;
import com.google.errorprone.VisitorState;
import com.google.errorprone.bugpatterns.BugChecker;
import com.google.errorprone.matchers.Description;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.function.UnaryOperator;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * The runs over a seed and its rewrite diverge if one reports a warning the other does not, by
 * unit, line, and message. The parts of a message that quote the source, name a line, or name an
 * overridden method do not count. Each group of divergences is one line for the known findings,
 * which makes the group known once a person has replaced the verdict.
 */
public class OracleRunnerDivergenceTest {

  @Rule public final TemporaryFolder temporaryFolder = new TemporaryFolder();

  /** A class with one warning, on the return statement. */
  private static final String DEREFERENCE =
      """
      package com.uber;
      import javax.annotation.Nullable;
      class A {
        int f(@Nullable String s) {
          return s.length();
        }
      }
      """;

  /**
   * Returns a relation that replaces {@code old} with {@code replacement} in the unit of a seed.
   */
  private static Relation replacing(String old, String replacement) {
    return relation(text -> text.replace(old, replacement));
  }

  private static Relation relation(UnaryOperator<String> rewrite) {
    return new Relation() {
      @Override
      public String name() {
        return "edit";
      }

      @Override
      public ImmutableList<ImmutableList<Source>> variants(Seed seed) {
        Source source = seed.sources().get(0);
        String text = rewrite.apply(source.text());
        assertThat(text).isNotEqualTo(source.text());
        return ImmutableList.of(ImmutableList.of(source.withText(text)));
      }
    };
  }

  /**
   * Returns the lines of {@code new-findings.tsv} after the checker of {@code compiler} ran over
   * {@code text} and its rewrite by {@code relation}. The report is in {@link #temporaryFolder}.
   */
  private List<String> findings(
      KnownFindings known, Compiler compiler, String text, Relation relation) throws Exception {
    return findings("legacy", known, compiler, text, relation);
  }

  private List<String> findings(
      String config, KnownFindings known, Compiler compiler, String text, Relation relation)
      throws Exception {
    OracleRunner runner = new OracleRunner(known, compiler);
    Seed seed = new Seed("A.java#a", ImmutableList.of(new Source("com/uber/A.java", text)));
    runner.check(seed, List.of(config), List.of(relation), false, 1, 0);
    Path out = temporaryFolder.getRoot().toPath();
    OracleRunner.Selection selection =
        new OracleRunner.Selection(
            "",
            ImmutableList.of(new OracleRunner.Input(seed, null)),
            ImmutableList.of(),
            ImmutableList.of());
    String summary = runner.writeReport(out, 1, selection, Duration.ZERO);
    assertThat(summary).contains("| edit | 1 |");
    return Files.readAllLines(out.resolve("new-findings.tsv"));
  }

  private List<String> findings(String text, Relation relation) throws Exception {
    return findings(KnownFindings.parse(List.of()), new Compiler(), text, relation);
  }

  private String read(String file) throws Exception {
    return Files.readString(temporaryFolder.getRoot().toPath().resolve(file));
  }

  private static final String MESSAGE = "[NullAway] dereferenced expression '_' is @Nullable";

  @Test
  public void aWarningTheRewriteLosesIsAFindingOnTheLeft() throws Exception {
    assertThat(findings(DEREFERENCE, replacing("s.length()", "0")))
        .containsExactly("divergence\tedit\tA.java#a\tleft\t" + MESSAGE + "\tTODO");
    assertThat(read("summary.md"))
        .contains("- edit, `A.java#a`, only on the seed: `" + MESSAGE + "` (edit-1)\n");
  }

  @Test
  public void aNewDivergenceDoesNotFailTheRun() throws Exception {
    assertThat(findings(DEREFERENCE, replacing("s.length()", "0"))).hasSize(1);
    assertThat(read("summary.md")).doesNotContain("The run fails");
  }

  @Test
  public void aWarningTheRewriteAddsIsAFindingOnTheRight() throws Exception {
    String silent = DEREFERENCE.replace("s.length()", "0");
    assertThat(findings(silent, replacing("return 0", "return s.length()")))
        .containsExactly("divergence\tedit\tA.java#a\tright\t" + MESSAGE + "\tTODO");
    assertThat(read("summary.md"))
        .contains("- edit, `A.java#a`, only on the rewrite: `" + MESSAGE + "` (edit-1)\n");
  }

  @Test
  public void aWarningOnAnotherLineIsAFindingOnEachSide() throws Exception {
    assertThat(findings(DEREFERENCE, replacing("return s", "return\n s")))
        .containsExactly(
            "divergence\tedit\tA.java#a\tleft\t" + MESSAGE + "\tTODO",
            "divergence\tedit\tA.java#a\tright\t" + MESSAGE + "\tTODO");
  }

  @Test
  public void theReportKeepsBothSidesOfADivergenceAndSaysWhatEachReported() throws Exception {
    List<String> unused = findings(DEREFERENCE, replacing("s.length()", "0"));
    assertThat(read("edit-1/left/com/uber/A.java")).isEqualTo(DEREFERENCE);
    assertThat(read("edit-1/right/com/uber/A.java")).contains("return 0;");
    assertThat(read("edit-1/README.md"))
        .contains(
            "Only in `left`:\n\n- `com/uber/A.java:5 | "
                + MESSAGE
                + "`\n\nOnly in `right`:\n\n- nothing\n");
    assertThat(read("report.md"))
        .contains(
            "| edit | `A.java#a` | on the seed | `"
                + MESSAGE
                + "` | legacy | [edit-1](edit-1/README.md) |\n");
  }

  @Test
  public void aFindingWithAVerdictIsKnown() throws Exception {
    Relation relation = replacing("s.length()", "0");
    String line = findings(DEREFERENCE, relation).get(0);
    KnownFindings known = KnownFindings.parse(List.of(line.replace("TODO", "#1")));
    assertThat(findings(known, new Compiler(), DEREFERENCE, relation)).isEmpty();
    assertThat(read("report.md")).contains("| legacy | [edit-1](edit-1/README.md) | #1 |\n");
  }

  @Test
  public void aQuotedExpressionMayChange() throws Exception {
    assertThat(findings(DEREFERENCE, replacing("s.length()", "(s).length()"))).isEmpty();
  }

  /** A class whose warnings quote expressions with an apostrophe, a tab, and a line break. */
  private static final String APOSTROPHES =
      """
      package com.uber;
      import javax.annotation.Nullable;
      class A {
        @Nullable Object f(String s, Object o) { return null; }
        void g(Object x, int i) {
          f("it's",\tx).hashCode();
          f("where's it' is", f("it's", x)).hashCode();
          f("it's",
              x).hashCode();
        }
      }
      """;

  @Test
  public void aQuotedExpressionMayChangeAfterAnApostrophe() throws Exception {
    assertThat(findings(APOSTROPHES, replacing("x)", "(x))"))).isEmpty();
  }

  @Test
  public void theWordsAfterAQuotedExpressionWithAnApostropheCount() throws Exception {
    assertThat(
            findings(
                APOSTROPHES, replacing("f(\"where's it' is\", f(\"it's\", x)).hashCode();", "")))
        .containsExactly(
            "divergence\tedit\tA.java#a\tleft\t" + MESSAGE + "\tTODO",
            "divergence\tedit\tA.java#a\tleft\t"
                + "[NullAway] passing @Nullable parameter '_' where @NonNull is required\tTODO");
  }

  @Test
  public void aQuotedFieldNameMayChange() throws Exception {
    String uninitialized = "package com.uber; class A { Object f; }";
    assertThat(findings(uninitialized, replacing("Object f", "Object g"))).isEmpty();
  }

  /** Reports each call with the message NullAway has for a needless {@code castToNonNull}. */
  @BugPattern(summary = "Reports every call", severity = BugPattern.SeverityLevel.WARNING)
  public static class CastToNonNullChecker extends BugChecker
      implements BugChecker.MethodInvocationTreeMatcher {
    @Override
    public Description matchMethodInvocation(MethodInvocationTree tree, VisitorState state) {
      return buildDescription(tree)
          .setMessage(
              "passing known @NonNull parameter '"
                  + state.getSourceForNode(tree)
                  + "' to CastToNonNullMethod (m) at position 0")
          .build();
    }
  }

  @Test
  public void theWordsAfterAnExpressionPassedToCastToNonNullMethodCount() throws Exception {
    assertThat(
            findings(
                KnownFindings.parse(List.of()),
                new Compiler(CastToNonNullChecker.class),
                "package com.uber; class A { int i = \"it's\".length(); }",
                replacing("\"it's\".length()", "0")))
        .containsExactly(
            "divergence\tedit\tA.java#a\tleft\t[CastToNonNullChecker] passing known @NonNull parameter '_' to"
                + " CastToNonNullMethod (m) at position 0\tTODO");
  }

  /** Reports each method with a message that holds tabs, as quoted source may. */
  @BugPattern(summary = "Reports every method", severity = BugPattern.SeverityLevel.WARNING)
  public static class TabChecker extends BugChecker implements BugChecker.MethodTreeMatcher {
    @Override
    public Description matchMethod(MethodTree tree, VisitorState state) {
      return buildDescription(tree).setMessage("a\tmethod\tof the class").build();
    }
  }

  @Test
  public void aMessageWithTabsGivesALineThatParsesAndMatchesTheGroup() throws Exception {
    Relation relation = replacing("int f(@Nullable String s) {\n    return s.length();\n  }", "");
    Compiler compiler = new Compiler(TabChecker.class);
    String line = findings(KnownFindings.parse(List.of()), compiler, DEREFERENCE, relation).get(0);
    KnownFindings known = KnownFindings.parse(List.of(line.replace("TODO", "#1")));
    assertThat(findings(known, compiler, DEREFERENCE, relation)).isEmpty();
  }

  @Test
  public void theLineOfAFieldAMessageNamesMayChange() throws Exception {
    String uninitialized =
        """
        package com.uber;
        class A {
          A() {}

          Object f;
        }
        """;
    assertThat(findings(uninitialized, replacing("\n\n", "\n"))).isEmpty();
  }

  @Test
  public void aMethodOverriddenByAClassInPlaceOfALambdaMayBeNamedDifferently() throws Exception {
    String lambda =
        """
        package com.uber;
        import javax.annotation.Nullable;
        class A {
          interface I { void m(@Nullable Object o); }
          I i = (Object o) -> {};
        }
        """;
    assertThat(
            findings(
                lambda, replacing("(Object o) -> {}", "new I() { public void m(Object o) {} }")))
        .isEmpty();
  }

  /** Reports each method with a message that has a possessive before the method's name. */
  @BugPattern(summary = "Reports every method", severity = BugPattern.SeverityLevel.WARNING)
  public static class PossessiveChecker extends BugChecker implements BugChecker.MethodTreeMatcher {
    @Override
    public Description matchMethod(MethodTree tree, VisitorState state) {
      return buildDescription(tree).setMessage("the class's method " + tree.getName()).build();
    }
  }

  @Test
  public void theWordsAfterAPossessiveCount() throws Exception {
    assertThat(
            findings(
                KnownFindings.parse(List.of()),
                new Compiler(PossessiveChecker.class),
                "package com.uber; interface A { void f(); }",
                replacing("f()", "g()")))
        .containsExactly(
            "divergence\tedit\tA.java#a\tleft\t[PossessiveChecker] the class's method f\tTODO",
            "divergence\tedit\tA.java#a\tright\t[PossessiveChecker] the class's method g\tTODO");
  }

  @Test
  public void theTypeVariableAMessageNamesAfterAMethodCounts() throws Exception {
    String source =
        """
        package com.uber;
        import org.jspecify.annotations.Nullable;
        class A {
          <T, U> void f() {}
          void g() { this.<@Nullable String, String>f(); }
        }
        """;
    assertThat(
            findings(
                "jspecify",
                KnownFindings.parse(List.of()),
                new Compiler(),
                source,
                replacing("<@Nullable String, String>", "<String, @Nullable String>")))
        .containsExactly(
            "divergence\tedit\tA.java#a\tleft\t[NullAway] Type argument cannot be @Nullable, as"
                + " method <T,U>f()'s type variable T is not @Nullable\tTODO",
            "divergence\tedit\tA.java#a\tright\t[NullAway] Type argument cannot be @Nullable, as"
                + " method <T,U>f()'s type variable U is not @Nullable\tTODO");
  }
}
