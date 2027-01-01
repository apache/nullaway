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

package com.uber.nullaway.jspecify.mismatchmessage;

import java.util.Map;
import org.junit.Test;

/**
 * The first line names the innermost position and says {@code nested} when it omits steps. A {@code
 * path:} line gives every step from the root. Each type argument names the type parameter it is for
 * and the class that declares it. The position is the one the check rejects, so a nullable root or
 * array is compared below its own nullness, and a captured source through its upper bound.
 */
public class PathTests extends MismatchMessageTestBase {

  @Test
  public void aTargetBoundLabelDoesNotIdentifyAnArgumentInsideTheBound() {
    assertMessage(
        """
        incompatible nullability in nested type argument for E of List: source has @Nullable String where target requires String
            source: Bound<List<@Nullable String>>
                               ^^^^^^^^^^^^^^^^
            target: Bound<?>
                          ^ implicit upper bound: List<String> (from T of Bound)
            path: type argument for T of Bound -> upper bound of wildcard -> type argument for E of List
        """,
        """
        static class Bound<T extends List<String>> {}
        void test(Bound<List<@Nullable String>> source) {
          // BUG: Diagnostic matches: MESSAGE
          Bound<?> target = source;
        }
        """);
  }

  @Test
  public void equalityExplanationNamesTheRejectedArrayComponent() {
    assertMessages(
        Map.of(
            "ARRAY_COMPONENT",
            """
            incompatible nullability in nested array component type: an array component in an invariant type argument must have the same nullability in source and target; source has String where target requires @Nullable String
                source: List<String []>
                             ^^^^^^
                target: List<@Nullable String []>
                             ^^^^^^^^^^^^^^^^
            """,
            "NESTED_ARRAY_COMPONENT",
            """
            incompatible nullability in nested array component type: an array component in an invariant type argument must have the same nullability in source and target; source has String where target requires @Nullable String
                source: Map<Integer, List<String [] []>>
                                          ^^^^^^
                target: Map<Integer, List<@Nullable String [] []>>
                                          ^^^^^^^^^^^^^^^^
            """,
            "NUMBERED_ARRAY_COMPONENT_AND_TYPE_ARGUMENT",
            """
            incompatible nullability in nested array component type and 1 other differing position: an array component in an invariant type argument must have the same nullability in source and target; source has String where target requires @Nullable String
                source: Map<String [], String>
                            ^^^^^^     ^^^^^^
                            1          2
                target: Map<@Nullable String [], @Nullable String>
                            ^^^^^^^^^^^^^^^^     ^^^^^^^^^^^^^^^^
                            1                    2
             \s
                1. path: type argument for K of Map -> component type
                   source: String
                   target: @Nullable String (an array component in an invariant type argument must have the same nullability in source and target)
             \s
                2. path: type argument for V of Map
                   source: String
                   target: @Nullable String (a non-wildcard type argument must have the same nullability in source and target)
            """),
        """
        static void takeList(List<@Nullable String[]> value) {}
        static void takeNested(Map<Integer, List<@Nullable String[][]>> value) {}
        static void takeMap(Map<@Nullable String[], @Nullable String> value) {}

        void direct(List<String[]> value) {
          // BUG: Diagnostic matches: ARRAY_COMPONENT
          takeList(value);
        }

        void nested(Map<Integer, List<String[][]>> value) {
          // BUG: Diagnostic matches: NESTED_ARRAY_COMPONENT
          takeNested(value);
        }

        void numbered(Map<String[], String> value) {
          // BUG: Diagnostic matches: NUMBERED_ARRAY_COMPONENT_AND_TYPE_ARGUMENT
          takeMap(value);
        }
        """);
  }

  @Test
  public void pathNamesTheTypeParameterTheDeclarationDeclared() {
    assertMessage(
        """
        incompatible nullability in type argument for Failure of Result: source has @Nullable String where target requires String
            source: Result<String, @Nullable String>
                                   ^^^^^^^^^^^^^^^^
            target: Result<String, String>
                                   ^^^^^^
        """,
        """
        static class Result<Success extends @Nullable Object, Failure extends @Nullable Object> {}
        static void take(Result<String, String> r) {}
        void test(Result<String, @Nullable String> r) {
          // BUG: Diagnostic matches: MESSAGE
          take(r);
        }
        """);
  }

  @Test
  public void summaryNamesTheInnermostOfThreeParametersNamedE() {
    assertMessage(
        """
        incompatible nullability in nested type argument for E of List: source has @Nullable String where target requires String
            source: List<Collection<List<@Nullable String>>>
                                         ^^^^^^^^^^^^^^^^
            target: List<Collection<List<String>>>
                                         ^^^^^^
        """,
        """
        static void take(List<Collection<List<String>>> l) {}
        void test(List<Collection<List<@Nullable String>>> l) {
          // BUG: Diagnostic matches: MESSAGE
          take(l);
        }
        """);
  }

  @Test
  public void pathKeepsTheEnclosingTypeApartFromTheInnerType() {
    assertMessage(
        """
        incompatible nullability in type argument for U of Inner: source has @Nullable Integer where target requires Integer
            source: Outer<String>.Inner<@Nullable Integer>
                                        ^^^^^^^^^^^^^^^^^
            target: Outer<String>.Inner<Integer>
                                        ^^^^^^^
        """,
        """
        static class Outer<T extends @Nullable Object> {
          class Inner<U extends @Nullable Object> {}
        }
        static void take(Outer<String>.Inner<Integer> i) {}
        void test(Outer<String>.Inner<@Nullable Integer> i) {
          // BUG: Diagnostic matches: MESSAGE
          take(i);
        }
        """);
  }

  @Test
  public void twoMismatchesInsideOneTypeArgumentSharePathPrefix() {
    assertMessage(
        """
        incompatible nullability in nested type argument for K of Map and 1 other differing position: source has @Nullable String where target requires String
            source: Map<String, Map<@Nullable String, @Nullable Integer>>
                                    ^^^^^^^^^^^^^^^^  ^^^^^^^^^^^^^^^^^
                                    1                 2
            target: Map<String, Map<String, Integer>>
                                    ^^^^^^  ^^^^^^^
                                    1       2
         \s
            1. path: type argument for V of Map -> type argument for K of Map
               source: @Nullable String
               target: String
         \s
            2. path: type argument for V of Map -> type argument for V of Map
               source: @Nullable Integer
               target: Integer
        """,
        """
        static void take(Map<String, Map<String, Integer>> m) {}
        void test(Map<String, Map<@Nullable String, @Nullable Integer>> m) {
          // BUG: Diagnostic matches: MESSAGE
          take(m);
        }
        """);
  }

  @Test
  public void mismatchesAtDifferentDepthsEachGetTheirOwnPath() {
    assertMessage(
        """
        incompatible nullability in type argument for K of Map and 1 other differing position: source has @Nullable String where target requires String
            source: Map<@Nullable String, List<? extends Collection<@Nullable Integer>>>
                        ^^^^^^^^^^^^^^^^                            ^^^^^^^^^^^^^^^^^
                        1                                           2
            target: Map<String, List<? extends Collection<Integer>>>
                        ^^^^^^                            ^^^^^^^
                        1                                 2
         \s
            1. path: type argument for K of Map
               source: @Nullable String
               target: String
         \s
            2. path: type argument for V of Map -> type argument for E of List -> upper bound of wildcard -> type argument for E of Collection
               source: @Nullable Integer
               target: Integer
        """,
        """
        static void take(Map<String, List<? extends Collection<Integer>>> m) {}
        void test(
            Map<@Nullable String, List<? extends Collection<@Nullable Integer>>> m) {
          // BUG: Diagnostic matches: MESSAGE
          take(m);
        }
        """);
  }

  @Test
  public void pathReachesATypeArgumentOfAnArrayElement() {
    assertMessage(
        """
        incompatible nullability in nested type argument for E of List: a non-wildcard type argument must have the same nullability in source and target; source has String where target requires @Nullable String
            source: List<String> []
                         ^^^^^^
            target: @Nullable List<@Nullable String> []
                                   ^^^^^^^^^^^^^^^^
        """,
        """
        void test(List<String>[] arr) {
          // BUG: Diagnostic matches: MESSAGE
          @Nullable List<@Nullable String>[] x = arr;
        }
        """);
  }

  @Test
  public void caretsLocateTheComponentOfANestedArray() {
    assertMessage(
        """
        incompatible nullability in nested array component type: source has @Nullable Integer where target requires Integer
            source: @Nullable Integer [] []
                    ^^^^^^^^^^^^^^^^^
            target: Integer [] @Nullable []
                    ^^^^^^^
        """,
        """
        void test(@Nullable Integer[][] src) {
          // BUG: Diagnostic matches: MESSAGE
          Integer[] @Nullable [] t = src;
        }
        """);
  }

  @Test
  public void caretsLocateTheComponentOfAThreeDimensionalArray() {
    assertMessage(
        """
        incompatible nullability in nested array component type: source has @Nullable Integer where target requires Integer
            source: @Nullable Integer [] [] []
                    ^^^^^^^^^^^^^^^^^
            target: Integer [] [] @Nullable []
                    ^^^^^^^
        """,
        """
        void test(@Nullable Integer[][][] src3) {
          // BUG: Diagnostic matches: MESSAGE
          Integer[][] @Nullable [] t = src3;
        }
        """);
  }

  @Test
  public void aCaretOnAnArrayComponentMarksItsOutermostDimension() {
    assertMessages(
        Map.of(
            "SECOND_OF_TWO",
            """
            incompatible nullability in array component type: source has Integer @Nullable [] where target requires Integer []
                source: Integer [] @Nullable []
                                   ^^^^^^^^^^^^
                target: Integer [] []
                                   ^^
            """,
            "SECOND_OF_THREE",
            """
            incompatible nullability in array component type: source has Integer @Nullable [] [] where target requires Integer [] []
                source: Integer [] @Nullable [] []
                                   ^^^^^^^^^^^^
                target: Integer [] [] []
                                   ^^
            """,
            "THIRD_OF_THREE",
            """
            incompatible nullability in nested array component type: source has Integer @Nullable [] where target requires Integer []
                source: Integer @Nullable [] [] @Nullable []
                                                ^^^^^^^^^^^^
                target: Integer @Nullable [] [] []
                                                ^^
            """,
            "OUTERMOST_IN_A_TYPE_ARGUMENT",
            """
            incompatible nullability in type argument for E of List: source has Integer @Nullable [] [] where target requires Integer [] []
                source: List<Integer @Nullable [] []>
                             ^^^^^^^^^^^^^^^^^^^^^^^
                target: List<Integer [] []>
                             ^^^^^^^^^^^^^
            """),
        """
        void secondOfTwo(Integer[] @Nullable [] source) {
          // BUG: Diagnostic matches: SECOND_OF_TWO
          Integer[][] target = source;
        }
        void secondOfThree(Integer[] @Nullable [][] source) {
          // BUG: Diagnostic matches: SECOND_OF_THREE
          Integer[][][] target = source;
        }
        void thirdOfThree(Integer @Nullable [][] @Nullable [] source) {
          // BUG: Diagnostic matches: THIRD_OF_THREE
          Integer @Nullable [][][] target = source;
        }
        static void take(List<Integer[][]> target) {}
        void outermostInATypeArgument(List<Integer @Nullable [][]> source) {
          // BUG: Diagnostic matches: OUTERMOST_IN_A_TYPE_ARGUMENT
          take(source);
        }
        """);
  }

  @Test
  public void marksInOneArrayShareARowUnlessOneCoversTheWholeArray() {
    assertMessages(
        Map.of(
            "COMPONENT_AND_ELEMENT",
            """
            incompatible nullability in nested array component type and 1 other differing position: source has @Nullable String @Nullable [] where target requires @Nullable String []
                source: Same<@Nullable String [] @Nullable []>
                             ^^^^^^^^^^^^^^^^    ^^^^^^^^^^^^
                             2                   1
                target: Pair<@Nullable String [] [], String [] @Nullable []>
                                                 ^^  ^^^^^^
                                                 1   2
             \s
                1. path: type argument for A of Pair -> component type
                   source: @Nullable String @Nullable []
                   target: @Nullable String []
             \s
                2. path: type argument for B of Pair -> component type -> component type
                   source: @Nullable String
                   target: String
            """,
            "WHOLE_ARRAY_AND_COMPONENT",
            """
            incompatible nullability in type argument for A of Pair and 1 other differing position: source has String @Nullable [] @Nullable [] where target requires String [] @Nullable []
                source: Same<String @Nullable [] @Nullable []>
                             ^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^
                             1
                                                 ^^^^^^^^^^^^
                                                 2
                target: Pair<String [] @Nullable [], String @Nullable [] []>
                             ^^^^^^^^^^^^^^^^^^^^^^                      ^^
                             1                                           2
             \s
                1. path: type argument for A of Pair
                   source: String @Nullable [] @Nullable []
                   target: String [] @Nullable []
             \s
                2. path: type argument for B of Pair -> component type
                   source: String @Nullable []
                   target: String []
            """,
            "ADJACENT_COMPONENTS",
            """
            incompatible nullability in nested array component type and 1 other differing position: source has String @Nullable [] @Nullable [] where target requires String [] @Nullable []
                source: Same<String [] @Nullable [] @Nullable []>
                                       ^^^^^^^^^^^^ ^^^^^^^^^^^^
                                       1            2
                target: Pair<String [] [] @Nullable [], String [] @Nullable [] []>
                                       ^^                                      ^^
                                       1                                       2
             \s
                1. path: type argument for A of Pair -> component type
                   source: String @Nullable [] @Nullable []
                   target: String [] @Nullable []
             \s
                2. path: type argument for B of Pair -> component type -> component type
                   source: String @Nullable []
                   target: String []
            """),
        """
        interface Pair<A extends @Nullable Object, B extends @Nullable Object> {}
        interface Same<T extends @Nullable Object> extends Pair<T, T> {}
        static void takeComponentAndElement(Pair<@Nullable String[][], String[] @Nullable []> target) {}
        void componentAndElement(Same<@Nullable String[] @Nullable []> source) {
          // BUG: Diagnostic matches: COMPONENT_AND_ELEMENT
          takeComponentAndElement(source);
        }
        static void takeWholeArrayAndComponent(Pair<String[] @Nullable [], String @Nullable [][]> target) {}
        void wholeArrayAndComponent(Same<String @Nullable [] @Nullable []> source) {
          // BUG: Diagnostic matches: WHOLE_ARRAY_AND_COMPONENT
          takeWholeArrayAndComponent(source);
        }
        static void takeAdjacentComponents(Pair<String[][] @Nullable [], String[] @Nullable [][]> target) {}
        void adjacentComponents(Same<String[] @Nullable [] @Nullable []> source) {
          // BUG: Diagnostic matches: ADJACENT_COMPONENTS
          takeAdjacentComponents(source);
        }
        """);
  }

  @Test
  public void twoMismatchesOnOneArrayComponentShareItsCaret() {
    assertMessage(
        """
        incompatible nullability in nested array component type and 1 other differing position: source has String @Nullable [] where target requires String []
            source: Same<String [] @Nullable []>
                                   ^^^^^^^^^^^^
                                   1,2
            target: Pair<String [] [], String [] []>
                                   ^^            ^^
                                   1             2
         \s
            1. path: type argument for A of Pair -> component type
               source: String @Nullable []
               target: String []
         \s
            2. path: type argument for B of Pair -> component type
               source: String @Nullable []
               target: String []
        """,
        """
        interface Pair<A extends @Nullable Object, B extends @Nullable Object> {}
        interface Same<T extends @Nullable Object> extends Pair<T, T> {}
        static void take(Pair<String[][], String[][]> target) {}
        void test(Same<String[] @Nullable []> source) {
          // BUG: Diagnostic matches: MESSAGE
          take(source);
        }
        """);
  }

  @Test
  public void anArrayElementIsParenthesizedOnlyWhereItsTextEndsInABound() {
    assertMessages(
        Map.of(
            "WILDCARD_WITH_BOUND",
            """
            incompatible nullability in wildcard upper bound for E of List: source has (? extends String []) @Nullable [] where target requires Object []
                source:           Arrays<? extends String []>
                source supertype: List<(? extends String []) @Nullable []>
                                       ^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^
                target:           List<? extends Object []>
                                                 ^^^^^^^^^
            """,
            "WILDCARD_WITHOUT_BOUND",
            """
            incompatible nullability in wildcard upper bound for E of List: source has ? @Nullable [] where target requires Object []
                source:           Arrays<?>
                source supertype: List<? @Nullable []>
                                       ^^^^^^^^^^^^^^
                target:           List<? extends Object []>
                                                 ^^^^^^^^^
            """,
            "CAPTURE_WITH_ARRAY_UPPER_BOUND",
            """
            incompatible nullability in array component type: source has (capture of ? extends String []) @Nullable [] where target requires Object [] []
                source: (capture of ? extends String []) [] @Nullable []
                                                            ^^^^^^^^^^^^
                target: Object [] [] []
                                  ^^
            """,
            "CAPTURE_WITH_UPPER_BOUND",
            """
            incompatible nullability in array component type: source has (capture of ? extends String) @Nullable [] where target requires Object []
                source: (capture of ? extends String) [] @Nullable []
                                                         ^^^^^^^^^^^^
                target: Object [] []
                                  ^^
            """,
            "CAPTURE_WITH_LOWER_BOUND",
            """
            incompatible nullability in array component type: source has (capture of ? super String) @Nullable [] where target requires Object []
                source: (capture of ? super String) [] @Nullable []
                                                       ^^^^^^^^^^^^
                target: Object [] []
                                  ^^
            """,
            "CAPTURE_WITHOUT_BOUND",
            """
            incompatible nullability in array component type: source has capture of ? @Nullable [] where target requires Object []
                source: capture of ? [] @Nullable []
                                        ^^^^^^^^^^^^
                target: Object [] []
                                  ^^
            """,
            "INTERSECTION",
            """
            incompatible nullability in array component type: source has (I1 & I2) @Nullable [] where target requires I1 []
                source: (I1 & I2) [] @Nullable []
                                     ^^^^^^^^^^^^
                target: I1 [] []
                              ^^
            """,
            "INTERSECTION_IN_TARGET",
            """
            incompatible nullability in array component type: source has C1 @Nullable [] where target requires (I1 & I2) []
                source: C1 [] @Nullable []
                              ^^^^^^^^^^^^
                target: (I1 & I2) [] []
                                     ^^
            """,
            "VARIABLE_WITH_INTERSECTION_BOUND",
            """
            incompatible nullability in array component type: source has T @Nullable [] where target requires I1 []
                source: T [] @Nullable []
                             ^^^^^^^^^^^^
                target: I1 [] []
                              ^^
            """,
            "MARK_INSIDE_THE_BOUND",
            """
            incompatible nullability in nested type argument for E of List: source has @Nullable String where target requires String
                source: (capture of ? extends List<@Nullable String>) []
                                                   ^^^^^^^^^^^^^^^^
                target: List<String> []
                             ^^^^^^
            """),
        """
        interface Box<T extends @Nullable Object> {
          T[] @Nullable [] arrays();
          T[] array();
        }
        static class Arrays<T extends @Nullable Object> extends ArrayList<T @Nullable []> {}
        void wildcardWithBound(Arrays<? extends String[]> source) {
          // BUG: Diagnostic matches: WILDCARD_WITH_BOUND
          List<? extends Object[]> target = source;
        }
        void wildcardWithoutBound(Arrays<?> source) {
          // BUG: Diagnostic matches: WILDCARD_WITHOUT_BOUND
          List<? extends Object[]> target = source;
        }
        void captureWithArrayUpperBound(Box<? extends String[]> box) {
          // BUG: Diagnostic matches: CAPTURE_WITH_ARRAY_UPPER_BOUND
          Object[][][] target = box.arrays();
        }
        void captureWithUpperBound(Box<? extends String> box) {
          // BUG: Diagnostic matches: CAPTURE_WITH_UPPER_BOUND
          Object[][] target = box.arrays();
        }
        void captureWithLowerBound(Box<? super String> box) {
          // BUG: Diagnostic matches: CAPTURE_WITH_LOWER_BOUND
          Object[][] target = box.arrays();
        }
        void captureWithoutBound(Box<?> box) {
          // BUG: Diagnostic matches: CAPTURE_WITHOUT_BOUND
          Object[][] target = box.arrays();
        }
        interface I1 {}
        interface I2 {}
        interface C1 extends I1, I2 {}
        interface C2 extends I1, I2 {}
        static <T> T[] @Nullable [] arraysOf(T first, T second) {
          throw new UnsupportedOperationException();
        }
        void intersection(C1 first, C2 second) {
          // BUG: Diagnostic matches: INTERSECTION
          I1[][] target = arraysOf(first, second);
        }
        static <T> void take(T first, T second, T[][] target) {}
        void intersectionInTarget(C1 first, C2 second, C1[] @Nullable [] source) {
          // BUG: Diagnostic matches: INTERSECTION_IN_TARGET
          take(first, second, source);
        }
        <T extends I1 & I2> void variableWithIntersectionBound(T[] @Nullable [] source) {
          // BUG: Diagnostic matches: VARIABLE_WITH_INTERSECTION_BOUND
          I1[][] target = source;
        }
        void markInsideTheBound(Box<? extends List<@Nullable String>> box) {
          // BUG: Diagnostic matches: MARK_INSIDE_THE_BOUND
          List<String>[] target = box.array();
        }
        """);
  }

  @Test
  public void aNullableSourceIsComparedBelowItsOwnNullness() {
    assertMessage(
        """
        incompatible nullability in wildcard upper bound for E of Collection: source has @Nullable Object where target requires Object
            source: @Nullable List<?>
                                   ^ implicit upper bound: @Nullable Object (from E of List)
            target: Collection<? extends Object>
                                         ^^^^^^
        """,
        """
        static void take(Collection<? extends Object> c) {}
        void test(@Nullable List<?> l) {
          if (l != null) {
            // BUG: Diagnostic matches: MESSAGE
            take(l);
          }
        }
        """);
  }

  @Test
  public void aNullableTargetIsComparedBelowItsOwnNullness() {
    assertMessage(
        """
        incompatible nullability in type argument for E of List: source has @Nullable String where target requires String
            source: List<@Nullable String>
                         ^^^^^^^^^^^^^^^^
            target: @Nullable List<String>
                                   ^^^^^^
        """,
        """
        static void param(@Nullable List<String> l) {}
        void test(List<@Nullable String> x) {
          // BUG: Diagnostic matches: MESSAGE
          param(x);
        }
        """);
  }

  @Test
  public void pathNamesOnlyTheTypeArgumentTheCheckRejects() {
    assertMessage(
        """
        incompatible nullability in type argument for A of Pair: source has @Nullable String where target requires String
            source: Pair<@Nullable String, Integer []>
                         ^^^^^^^^^^^^^^^^
            target: Pair<String, ? extends @Nullable Integer []>
                         ^^^^^^
        """,
        """
        static class Pair<A extends @Nullable Object, B extends @Nullable Object> {}
        static void take(Pair<String, ? extends @Nullable Integer[]> p) {}
        void test(Pair<@Nullable String, Integer[]> p) {
          // BUG: Diagnostic matches: MESSAGE
          take(p);
        }
        """);
  }

  @Test
  public void aCapturedSourceIsComparedThroughItsUpperBound() {
    assertMessage(
        """
        incompatible nullability in type argument for E of List: source has @Nullable String where target requires String
            source: capture of ? extends List<@Nullable String>
                                              ^^^^^^^^^^^^^^^^
            target: List<String>
                         ^^^^^^
        """,
        """
        void test(List<? extends List<@Nullable String>> wl) {
          // BUG: Diagnostic matches: MESSAGE
          List<String> l = wl.get(0);
        }
        """);
  }

  @Test
  public void aCapturedArgumentIsComparedThroughItsUpperBound() {
    assertMessage(
        """
        incompatible nullability in type argument for E of List: source has @Nullable String where target requires String
            source: List<@Nullable String>
                         ^^^^^^^^^^^^^^^^
            target: List<String>
                         ^^^^^^
        """,
        """
        static void take(List<String> l) {}
        void test(List<? extends List<@Nullable String>> wl) {
          // BUG: Diagnostic matches: MESSAGE
          take(wl.get(0));
        }
        """);
  }

  @Test
  public void aLabeledTargetBoundNeedsNoPathInsideALowerBound() {
    assertMessage(
        """
        incompatible nullability in nested wildcard upper bound for E of List: source has Object where target requires a supertype of @Nullable Object
            source: List<? super List<? extends Object>>
                                                ^^^^^^
            target: List<? super List<?>>
                                      ^ implicit upper bound: @Nullable Object (from E of List)
            reason: the target's ? super bound List<?> must be a subtype of List<? extends Object>.
        """,
        """
        static void take(List<? super List<?>> l) {}
        void test(List<? super List<? extends Object>> l) {
          // BUG: Diagnostic matches: MESSAGE
          take(l);
        }
        """);
  }
}
