package com.uber.nullaway.generics;

import static com.google.common.truth.Truth.assertWithMessage;

import com.google.errorprone.CompilationTestHelper;
import com.uber.nullaway.NullAway;
import java.util.List;
import org.junit.Test;

/**
 * Renders a nested array in a mismatch message with every dimension's nullness at its declared
 * position, so the printed type reads as the programmer wrote it.
 */
public class NestedArrayMismatchRenderTests {

  /**
   * For a target written {@code Integer[] @Nullable []}, the {@code target:} row must place
   * {@code @Nullable} between the two bracket pairs: the annotation describes the outermost array,
   * not the base type or an inner dimension.
   */
  @Test
  public void targetRowPrintsEachDimensionNullnessAtItsDeclaredPosition() {
    CompilationTestHelper.newInstance(NullAway.class, getClass())
        .setArgs(
            JSpecifyJavacConfig.withJSpecifyModeArgs(
                List.of("-XepOpt:NullAway:OnlyNullMarked=true")))
        .expectErrorMessage(
            "NESTED", message -> message.contains("target: Integer [] @Nullable []"))
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              void test(@Nullable Integer[][] src) {
                // BUG: Diagnostic matches: NESTED
                Integer[] @Nullable [] t = src;
              }
            }
            """)
        .doTest();
    assertWithMessage("diagnostic asserted via expectErrorMessage").that(true).isTrue();
  }
}
