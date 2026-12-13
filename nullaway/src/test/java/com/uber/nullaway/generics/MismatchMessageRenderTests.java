package com.uber.nullaway.generics;

import static com.google.common.truth.Truth.assertWithMessage;

import com.google.errorprone.CompilationTestHelper;
import com.uber.nullaway.NullAway;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/** Counts marked type renders with and without a source supertype line. */
public class MismatchMessageRenderTests {

  @Test
  public void aMessageThatFailsToBuildFallsBackToOneLineWithTheFailure() {
    NullabilityMismatchMessage.buildListener =
        () -> {
          throw new IllegalStateException("probe");
        };
    try {
      CompilationTestHelper.newInstance(NullAway.class, getClass())
          .setArgs(
              JSpecifyJavacConfig.withJSpecifyModeArgs(
                  List.of("-XepOpt:NullAway:OnlyNullMarked=true")))
          .addSourceLines(
              "Test.java",
              """
              import java.util.List;
              import org.jspecify.annotations.NullMarked;
              import org.jspecify.annotations.Nullable;
              @NullMarked
              class Test {
                void test(List<@Nullable String> source) {
                  // BUG: Diagnostic contains: incompatible types: java.util.List<java.lang.@org.jspecify.annotations.Nullable String> cannot be converted to java.util.List<java.lang.String>. NullAway failed to explain which nullability differs (java.lang.IllegalStateException: probe). Report this NullAway bug with the code that triggers it at https://github.com/uber/NullAway/issues to get the detailed message
                  List<String> target = source;
                }
              }
              """)
          .doTest();
    } finally {
      NullabilityMismatchMessage.buildListener = null;
    }
  }

  @Test
  public void rendersTheWrittenSourceOnceWithAView() {
    List<String> rendered =
        renderLabels(
            """
            static class Sub extends Base<List<@Nullable String>> {}
            void test(Sub s) {
              // BUG: Diagnostic contains: source supertype: Base<List<@Nullable String>>
              take(s);
            }
            """);
    assertWithMessage("marked type rows rendered for a source with a supertype view")
        .that(rendered)
        .containsExactly("source", "source supertype", "target");
  }

  @Test
  public void rendersTheWrittenSourceOnceWithoutAView() {
    List<String> rendered =
        renderLabels(
            """
            void test(Base<List<@Nullable String>> s) {
              // BUG: Diagnostic contains: source: Base<List<@Nullable String>>
              take(s);
            }
            """);
    assertWithMessage("marked type rows rendered for a source without a supertype view")
        .that(rendered)
        .containsExactly("source", "target");
  }

  /** Compiles one mismatch and returns the labels of its rendered type rows. */
  private List<String> renderLabels(String members) {
    List<String> labels = new ArrayList<>();
    NullabilityMismatchMessage.markedTypeListener = labels::add;
    try {
      CompilationTestHelper.newInstance(NullAway.class, getClass())
          .setArgs(
              JSpecifyJavacConfig.withJSpecifyModeArgs(
                  List.of("-XepOpt:NullAway:OnlyNullMarked=true")))
          .addSourceLines(
              "Test.java",
              """
              import java.util.List;
              import org.jspecify.annotations.NullMarked;
              import org.jspecify.annotations.Nullable;

              @NullMarked
              class Test {
                static class Base<T extends @Nullable Object> {}
                static void take(Base<List<String>> b) {}
              """
                  + members
                  + "}")
          .doTest();
      return labels;
    } finally {
      NullabilityMismatchMessage.markedTypeListener = null;
    }
  }
}
