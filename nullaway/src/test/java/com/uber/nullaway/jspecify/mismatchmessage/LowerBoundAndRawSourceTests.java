package com.uber.nullaway.jspecify.mismatchmessage;

import java.util.Map;
import org.junit.Test;

/**
 * The outermost {@code ? super} bound gives the subtype requirement once per comparison. The
 * summary gives the relation at the differing node, which can be invariant or under another lower
 * bound. A raw type on either side has no type arguments to compare.
 */
public class LowerBoundAndRawSourceTests extends MismatchMessageTestBase {

  @Test
  public void lowerBoundExplainsTheInputEvenWhenTheClassHasNoMethods() {
    assertMessages(
        Map.of(
            "WILDCARD",
            """
            incompatible nullability in nested wildcard upper bound for T of Slot: source has Object where target requires a supertype of @Nullable Object
                source: Token<? super Slot<? extends Object>>
                                                     ^^^^^^
                target: Token<? super Slot<?>>
                                           ^ implicit upper bound: @Nullable Object (from T of Slot)
                reason: the target's ? super bound Slot<?> must be a subtype of Slot<? extends Object>.
            """,
            "CONCRETE",
            """
            incompatible nullability in nested wildcard upper bound for T of Slot: source has Object where target requires a supertype of @Nullable Object
                source: Token<Slot<? extends Object>>
                                             ^^^^^^
                target: Token<? super Slot<?>>
                                           ^ implicit upper bound: @Nullable Object (from T of Slot)
                reason: the target's ? super bound Slot<?> must be a subtype of Slot<? extends Object>.
            """),
        """
        static final class Token<T extends @Nullable Object> {}
        static final class Slot<T extends @Nullable Object> {}
        static void take(Token<? super Slot<?>> t) {}
        static void strict(Token<? super Slot<? extends Object>> t) {}
        void wildcard(Token<? super Slot<? extends Object>> t) {
          // BUG: Diagnostic matches: WILDCARD
          take(t);
        }
        void concrete(Token<Slot<? extends Object>> t) {
          // BUG: Diagnostic matches: CONCRETE
          take(t);
        }
        void reverse(Token<? super Slot<?>> t) {
          strict(t);
        }
        """);
  }

  @Test
  public void pathLocatesAnArgumentDeclaredOnlyInTheTargetsSupertype() {
    assertMessages(
        Map.of(
            "CLASS",
            """
            incompatible nullability in nested type argument for A of Base: a non-wildcard type argument must have the same nullability in source and target; source has String where target requires @Nullable String
                source: Token<? super Base<String>>
                                           ^^^^^^
                target: Token<? super Fixed>
                path: type argument for T of Token -> lower bound of wildcard -> type argument for A of Base
                reason: the target's ? super bound Fixed must be a subtype of Base<String>.
                note: Fixed extends Base<@Nullable String>.
            """,
            "INTERFACE",
            """
            incompatible nullability in nested type argument for A of Shape: a non-wildcard type argument must have the same nullability in source and target; source has String where target requires @Nullable String
                source: Token<? super Shape<String>>
                                            ^^^^^^
                target: Token<? super Square>
                path: type argument for T of Token -> lower bound of wildcard -> type argument for A of Shape
                reason: the target's ? super bound Square must be a subtype of Shape<String>.
                note: Square implements Shape<@Nullable String>.
            """),
        """
        static class Token<T extends @Nullable Object> {}
        static class Base<A extends @Nullable Object> {}
        static class Fixed extends Base<@Nullable String> {}
        interface Shape<A extends @Nullable Object> {}
        static class Square implements Shape<@Nullable String> {}
        void fixed(Token<? super Base<String>> source) {
          // BUG: Diagnostic matches: CLASS
          Token<? super Fixed> target = source;
        }
        void square(Token<? super Shape<String>> source) {
          // BUG: Diagnostic matches: INTERFACE
          Token<? super Square> target = source;
        }
        """);
  }

  @Test
  public void aLowerBoundDifferenceIsMarkedInBothTypes() {
    assertMessages(
        Map.of(
            "TOP_LEVEL",
            """
            incompatible nullability in wildcard lower bound for E of List: source has String where target requires a supertype of @Nullable String
                source: List<? super String>
                                     ^^^^^^
                target: List<? super @Nullable String>
                                     ^^^^^^^^^^^^^^^^
                reason: ? super @Nullable String requires a type argument that allows null. The source could have String as its type argument.
            """,
            "ALSO_INSIDE",
            """
            incompatible nullability in wildcard lower bound for E of List: source has List<String> where target requires a supertype of @Nullable List<@Nullable String>
                source: List<? super List<String>>
                                     ^^^^^^^^^^^^
                target: List<? super @Nullable List<@Nullable String>>
                                     ^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^
                reason: the target's ? super bound @Nullable List<@Nullable String> must be a subtype of List<String>.
            """),
        """
        static void takeNonNullLower(List<? super String> l) {}
        static void takeNullableLower(List<? super @Nullable String> l) {}
        static void takeNullableBoxLower(List<? super @Nullable List<@Nullable String>> l) {}
        void nullableSourceLowerBound(List<? super @Nullable String> l) {
          takeNonNullLower(l);
        }
        void nonNullSourceLowerBound(List<? super String> l) {
          // BUG: Diagnostic matches: TOP_LEVEL
          takeNullableLower(l);
        }
        void nonNullInsideLowerBound(List<? super List<String>> l) {
          // BUG: Diagnostic matches: ALSO_INSIDE
          takeNullableBoxLower(l);
        }
        """);
  }

  @Test
  public void aLowerBoundDifferenceIsMarkedAcrossASupertypeView() {
    assertMessage(
        """
        incompatible nullability in wildcard lower bound for T of Base: source has String where target requires a supertype of @Nullable String
            source: Sub<? super String>
                                ^^^^^^
            target: Base<? super @Nullable String>
                                 ^^^^^^^^^^^^^^^^
            reason: ? super @Nullable String requires a type argument that allows null. The source could have String as its type argument.
        """,
        """
        static class Base<T extends @Nullable Object> {}
        static class Sub<T extends @Nullable Object> extends Base<T> {}
        static void take(Base<? super @Nullable String> b) {}
        void test(Sub<? super String> s) {
          // BUG: Diagnostic matches: MESSAGE
          take(s);
        }
        """);
  }

  @Test
  public void eachNumberedLowerBoundDifferenceSaysTheTargetRequiresASupertype() {
    assertMessage(
        """
        incompatible nullability in wildcard lower bound for K of Map and 1 other differing position: source has String where target requires a supertype of @Nullable String
            source: Map<? super String, ? super String>
                                ^^^^^^          ^^^^^^
                                1               2
            target: Map<? super @Nullable String, ? super @Nullable String>
                                ^^^^^^^^^^^^^^^^          ^^^^^^^^^^^^^^^^
                                1                         2
         \s
            1. path: type argument for K of Map -> lower bound of wildcard
               source: String
               target: a supertype of @Nullable String
               reason: ? super @Nullable String requires a type argument that allows null. The source could have String as its type argument.
         \s
            2. path: type argument for V of Map -> lower bound of wildcard
               source: String
               target: a supertype of @Nullable String
               reason: ? super @Nullable String requires a type argument that allows null. The source could have String as its type argument.
        """,
        """
        static void takeLower(Map<? super @Nullable String, ? super @Nullable String> m) {}
        void numberedLower(Map<? super String, ? super String> m) {
          // BUG: Diagnostic matches: MESSAGE
          takeLower(m);
        }
        """);
  }

  @Test
  public void twoDifferencesInsideOneLowerBoundShareAnExplanation() {
    assertMessage(
        """
        incompatible nullability in nested type argument for A of Box and 1 other differing position: source has @Nullable String where target requires String
            source: List<? super Box<@Nullable String, @Nullable Integer>>
                                     ^^^^^^^^^^^^^^^^  ^^^^^^^^^^^^^^^^^
                                     1                 2
            target: List<? super Box<String, Integer>>
                                     ^^^^^^  ^^^^^^^
                                     1       2
         \s
            1. path: type argument for E of List -> lower bound of wildcard -> type argument for A of Box
               source: @Nullable String
               target: String
               reason: the target's ? super bound Box<String, Integer> must be a subtype of Box<@Nullable String, @Nullable Integer>.
         \s
            2. path: type argument for E of List -> lower bound of wildcard -> type argument for B of Box
               source: @Nullable Integer
               target: Integer
        """,
        """
        interface Box<A extends @Nullable Object, B extends @Nullable Object> {}
        void take(List<? super Box<String, Integer>> target) {}
        void test(List<? super Box<@Nullable String, @Nullable Integer>> source) {
          // BUG: Diagnostic matches: MESSAGE
          take(source);
        }
        """);
  }

  @Test
  public void aRawTypeOnEitherSideIsAcceptedWithNoMismatchToReport() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            nullMarkedClass(
                """
                @SuppressWarnings("rawtypes")
                void rawSource(List raw) {
                  List<String> typed = raw;
                  typed.hashCode();
                }
                @SuppressWarnings("rawtypes")
                void nullableComponent(@Nullable List<String>[] source) {
                  List[] raw = source;
                  // BUG: Diagnostic contains: incompatible nullability in array component type
                  List<String>[] typed = source;
                }
                @SuppressWarnings("rawtypes")
                void nestedNullableComponent(@Nullable List<String>[][] source) {
                  List[][] raw = source;
                  // BUG: Diagnostic contains: incompatible nullability in nested array component type
                  List<String>[][] typed = source;
                }
                @SuppressWarnings("rawtypes")
                void rawArrayTarget(List<@Nullable String>[] typed) {
                  List[] raw = typed;
                  raw.hashCode();
                }
                """))
        .doTest();
  }

  @Test
  public void underALowerBoundTheTargetIsTheSubtypeSide() {
    assertMessages(
        Map.of(
            "REORDERING_SUBCLASS",
            """
            incompatible nullability in nested type argument for B of Pair: a non-wildcard type argument must have the same nullability in source and target; source has String where target requires @Nullable String
                source: List<capture of ? super Pair<Integer, String>>
                                                              ^^^^^^
                target: List<? super Rev<@Nullable String, Integer>>
                                         ^^^^^^^^^^^^^^^^
                reason: the target's ? super bound Rev<@Nullable String, Integer> must be a subtype of Pair<Integer, String>.
            """,
            "WILDCARD_ONLY_IN_SOURCE",
            """
            incompatible nullability in nested type argument for T of Box: source has Object where target requires a supertype of @Nullable String
                source: List<capture of ? super Box<? extends Object>>
                                                              ^^^^^^
                target: List<? super Box<@Nullable String>>
                                         ^^^^^^^^^^^^^^^^
                reason: the target's ? super bound Box<@Nullable String> must be a subtype of Box<? extends Object>.
            """,
            "TWO_LOWER_BOUNDS",
            """
            incompatible nullability in nested wildcard lower bound for E of List: source has @Nullable String where target requires String
                source: List<? super List<? super @Nullable String>>
                                                  ^^^^^^^^^^^^^^^^
                target: List<? super List<? super String>>
                                                  ^^^^^^
                reason: the target's ? super bound List<? super String> must be a subtype of List<? super @Nullable String>.
            """,
            "TWO_LOWER_BOUNDS_THEN_A_TYPE_ARGUMENT",
            """
            incompatible nullability in nested type argument for T of Box: source has @Nullable String where target requires String
                source: List<? super List<? super Box<@Nullable String>>>
                                                      ^^^^^^^^^^^^^^^^
                target: List<? super List<? super Box<String>>>
                                                      ^^^^^^
                reason: the target's ? super bound List<? super Box<String>> must be a subtype of List<? super Box<@Nullable String>>.
            """),
        """
        static class Pair<A extends @Nullable Object, B extends @Nullable Object> {}
        static class Rev<X extends @Nullable Object, Y extends @Nullable Object> extends Pair<Y, X> {}
        static class Box<T extends @Nullable Object> {}
        static List<? super Pair<Integer, String>> pairs() { throw new RuntimeException(); }
        static List<? super Box<? extends Object>> boxes() { throw new RuntimeException(); }
        void reorderingSubclass() {
          // BUG: Diagnostic matches: REORDERING_SUBCLASS
          List<? super Rev<@Nullable String, Integer>> l = pairs();
          l.hashCode();
        }
        void wildcardOnlyInSource() {
          // BUG: Diagnostic matches: WILDCARD_ONLY_IN_SOURCE
          List<? super Box<@Nullable String>> l = boxes();
          l.hashCode();
        }
        static void takeTwo(List<? super List<? super String>> l) {}
        void twoLowerBounds(List<? super List<? super @Nullable String>> l) {
          // BUG: Diagnostic matches: TWO_LOWER_BOUNDS
          takeTwo(l);
        }
        static void takeTwoBoxes(List<? super List<? super Box<String>>> l) {}
        void twoLowerBoundsThenATypeArgument(List<? super List<? super Box<@Nullable String>>> l) {
          // BUG: Diagnostic matches: TWO_LOWER_BOUNDS_THEN_A_TYPE_ARGUMENT
          takeTwoBoxes(l);
        }
        """);
  }
}
