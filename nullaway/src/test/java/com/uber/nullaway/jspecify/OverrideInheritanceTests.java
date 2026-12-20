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

package com.uber.nullaway.jspecify;

import com.uber.nullaway.NullAwayTestsBase;
import com.uber.nullaway.generics.JSpecifyJavacConfig;
import java.util.List;
import org.junit.Test;

/** Tests nullness overrides of a declaration inherited through multiple paths. */
public class OverrideInheritanceTests extends NullAwayTestsBase {

  @Test
  public void checksMarkedContractsInEitherInterfaceOrder() {
    makeTestHelperWithArgs(
            JSpecifyJavacConfig.withJSpecifyModeArgs(
                List.of("-XepOpt:NullAway:OnlyNullMarked=true")))
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.Nullable;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.NullUnmarked;
            @NullMarked
            class Test {
              interface Box<T extends @Nullable Object> {}
              interface Root<T extends @Nullable Object> {
                T get();
                void put(T value);
              }
              @NullUnmarked
              interface U extends Root<Box<String>> {}
              interface M extends Root<Box<@NonNull String>> {}
              interface MarkedDefault extends Root<Box<String>> {}
              abstract static class UnmarkedFirst implements U, M {
                // BUG: Diagnostic contains: mismatched type parameter nullability
                @Override public abstract Box<@Nullable String> get();
                // BUG: Diagnostic contains: mismatched type parameter nullability
                @Override public abstract void put(Box<@Nullable String> value);
              }
              abstract static class MarkedFirst implements M, U {
                // BUG: Diagnostic contains: mismatched type parameter nullability
                @Override public abstract Box<@Nullable String> get();
                // BUG: Diagnostic contains: mismatched type parameter nullability
                @Override public abstract void put(Box<@Nullable String> value);
              }
              abstract static class Compatible implements U, M {
                @Override public abstract Box<String> get();
                @Override public abstract void put(Box<String> value);
              }
              abstract static class FromMarkedDefault implements U, MarkedDefault {
                // BUG: Diagnostic contains: mismatched type parameter nullability
                @Override public abstract Box<@Nullable String> get();
              }
              interface NullableChild extends Box<@Nullable String> {}
              abstract static class CovariantReturn implements U, M {
                // BUG: Diagnostic contains: Method returns NullableChild, which is a subtype of Box<@Nullable String>, but the overridden method returns Box<@NonNull String>
                @Override public abstract NullableChild get();
              }
            }
            """)
        .doTest();
  }

  @Test
  public void covariantReturnsAcceptCompatiblePathInEitherOrder() {
    makeTestHelperWithArgs(
            JSpecifyJavacConfig.withJSpecifyModeArgs(
                List.of("-XepOpt:NullAway:OnlyNullMarked=true")))
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.NullUnmarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              interface Box<T extends @Nullable Object> {}
              @NullUnmarked interface LegacyBox extends Box<String> {}
              interface MarkedBox extends Box<String> {}
              interface LegacyFirst extends LegacyBox, MarkedBox {}
              interface MarkedFirst extends MarkedBox, LegacyBox {}
              interface NullableBox extends Box<@Nullable String> {}
              interface NullableFirst extends NullableBox, MarkedBox {}
              interface NonNullFirst extends MarkedBox, NullableBox {}
              interface Pair<A extends @Nullable Object, B extends @Nullable Object> {}
              interface StringPath<A extends @Nullable Object> extends Pair<A, String> {}
              interface NullableStringPath<A extends @Nullable Object>
                  extends Pair<A, @Nullable String> {}
              interface BothReject<A extends @Nullable Object>
                  extends StringPath<A>, NullableStringPath<A> {}

              interface Source {
                Box<@Nullable String> legacyFirst();
                Box<@Nullable String> markedFirst();
                Box<String> nullableFirst();
                Box<String> nonNullFirst();
                Box<@Nullable String>[] arrayLegacyFirst();
                Box<@Nullable String>[] arrayMarkedFirst();
                Box<? extends Box<@Nullable String>> wildcardLegacyFirst();
                Box<? extends Box<@Nullable String>> wildcardMarkedFirst();
                Box<? extends Pair<? extends Box<? extends Object>, @Nullable String>>
                    repeatedWildcardMismatch();
              }

              abstract static class Impl implements Source {
                @Override public abstract LegacyFirst legacyFirst();
                @Override public abstract MarkedFirst markedFirst();
                @Override public abstract NullableFirst nullableFirst();
                @Override public abstract NonNullFirst nonNullFirst();
                @Override public abstract LegacyFirst[] arrayLegacyFirst();
                @Override public abstract MarkedFirst[] arrayMarkedFirst();
                @Override public abstract Box<? extends LegacyFirst> wildcardLegacyFirst();
                @Override public abstract Box<? extends MarkedFirst> wildcardMarkedFirst();
                // BUG: Diagnostic contains: mismatched type parameter nullability
                @Override public abstract Box<? extends BothReject<Box<?>>> repeatedWildcardMismatch();
              }

              interface BoundSource { Box<@Nullable String> get(); }
              abstract static class LegacyFirstBound<T extends LegacyBox & MarkedBox>
                  implements BoundSource {
                @Override public abstract T get();
              }
              abstract static class MarkedFirstBound<T extends MarkedBox & LegacyBox>
                  implements BoundSource {
                @Override public abstract T get();
              }

              interface ObjectSource { Object get(); }
              abstract static class ArrayAsObject implements ObjectSource {
                @Override public abstract String[] get();
              }

              interface RawChild extends Box {}
              abstract static class FromRawChild implements BoundSource {
                @Override public abstract RawChild get();
              }

              Box<@Nullable String> ordinaryReturn(NonNullFirst value) {
                // BUG: Diagnostic contains: incompatible nullability in type argument
                return value;
              }

              @NullUnmarked interface UnmarkedBound<T extends Box<String>> {}
              UnmarkedBound<? extends Box<@Nullable String>> ordinaryImplicitBound(
                  UnmarkedBound<?> value) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound
                return value;
              }
            }
            """)
        .doTest();
  }

  @Test
  public void topLevelNullnessUsesTheSelectedInheritedSignature() {
    makeTestHelperWithArgs(
            JSpecifyJavacConfig.withJSpecifyModeArgs(
                List.of("-XepOpt:NullAway:OnlyNullMarked=true")))
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.Nullable;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.NullUnmarked;
            @NullMarked
            class Test {
              interface Root<T extends @Nullable Object> {
                T get();
                void put(T value);
              }
              @NullUnmarked interface U extends Root<String> {}
              interface Forward<T extends @Nullable Object> extends Root<T> {}
              interface NullableView extends Forward<@Nullable String> {}
              interface NonNullView extends Forward<@NonNull String> {}
              abstract static class Compatible implements U, NullableView {
                @Override public abstract @Nullable String get();
              }
              abstract static class NarrowerParameter implements NonNullView, NullableView {
                // BUG: Diagnostic contains: parameter value is @NonNull, but parameter in superclass method
                @Override public abstract void put(String value);
              }
              abstract static class Incompatible implements NullableView, NonNullView {
                // BUG: Diagnostic contains: method returns @Nullable, but superclass method
                @Override public abstract @Nullable String get();
              }
            }
            """)
        .doTest();
  }

  @Test
  public void oneFailingViewIsEnoughWhenBothViewsRejectAnOverride() {
    makeTestHelperWithArgs(
            JSpecifyJavacConfig.withJSpecifyModeArgs(
                List.of("-XepOpt:NullAway:OnlyNullMarked=true")))
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.Nullable;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.NullUnmarked;
            @NullMarked
            class Test {
              interface Box<T extends @Nullable Object> {}
              interface Root<R extends @Nullable Object, P extends @Nullable Object> {
                R apply(P value);
              }
              @NullUnmarked
              interface ReturnContract
                  extends Root<Box<@NonNull String>, Box<String>> {}
              @NullUnmarked
              interface ParameterContract
                  extends Root<Box<String>, Box<@NonNull String>> {}
              abstract static class Incompatible implements ReturnContract, ParameterContract {
                @Override
                // BUG: Diagnostic contains: mismatched type parameter nullability
                public abstract Box<@Nullable String> apply(
                    Box<@Nullable String> value);
              }
              abstract static class ParameterFirst implements ParameterContract, ReturnContract {
                @Override
                public abstract Box<@Nullable String> apply(
                    // BUG: Diagnostic contains: mismatched type parameter nullability
                    Box<@Nullable String> value);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void checksLaterViewsOnlyAfterCompatibleMethodBounds() {
    makeTestHelperWithArgs(
            JSpecifyJavacConfig.withJSpecifyModeArgs(
                List.of("-XepOpt:NullAway:OnlyNullMarked=true")))
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              interface Root<T extends @Nullable Object> {
                <U extends T> void bound(U value);
                <U extends T> void boundOrParameter(U value, T other);
                <U> void erased(U value, T other);
                java.util.List<T> rawReturn(T other);
              }
              interface Free<T extends @Nullable Object> extends Root<T> {}
              interface Projected<T extends @Nullable Object>
                  extends Root<@NonNull T> {}
              abstract static class Projection<T extends @Nullable Object>
                  implements Free<T>, Projected<T> {
                // BUG: Diagnostic contains: Method type variable U has a @Nullable upper bound
                @Override public abstract <U extends T> void bound(U value);
              }
              interface Strict extends Root<String> {}
              interface Permissive extends Root<@Nullable String> {}
              abstract static class Impl implements Strict, Permissive {
                // BUG: Diagnostic contains: Method type variable U has a non-null upper bound
                @Override public abstract <U extends String> void bound(U value);
                // BUG: Diagnostic contains: Method type variable U has a @Nullable upper bound
                @Override public abstract <U extends @Nullable String> void boundOrParameter(
                    U value, String other);
                @Override public abstract void erased(Object value,
                    // BUG: Diagnostic contains: parameter other is @NonNull, but parameter in superclass method
                    String other);
                // BUG: Diagnostic contains: parameter other is @NonNull, but parameter in superclass method
                @Override public abstract java.util.List rawReturn(String other);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void retainsDifferentNullnessInsideWildcardsAndArrays() {
    makeTestHelperWithArgs(
            JSpecifyJavacConfig.withJSpecifyModeArgs(
                List.of("-XepOpt:NullAway:OnlyNullMarked=true")))
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.Nullable;
            import org.jspecify.annotations.NullMarked;
            @NullMarked
            class Test {
              interface Box<T extends @Nullable Object> {}
              interface Root<T extends @Nullable Object> { T get(); }
              interface NullableElements extends Root<Box<? extends @Nullable String[]>> {}
              interface NonNullElements extends Root<Box<? extends String[]>> {}
              abstract static class Incompatible implements NullableElements, NonNullElements {
                // BUG: Diagnostic contains: mismatched type parameter nullability
                @Override public abstract Box<? extends @Nullable String[]> get();
              }
              abstract static class Compatible implements NullableElements, NonNullElements {
                @Override public abstract Box<? extends String[]> get();
              }
            }
            """)
        .doTest();
  }
}
