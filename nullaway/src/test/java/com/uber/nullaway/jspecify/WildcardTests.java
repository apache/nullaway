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

import com.google.errorprone.CompilationTestHelper;
import com.uber.nullaway.NullAwayTestsBase;
import com.uber.nullaway.generics.JSpecifyJavacConfig;
import java.util.Arrays;
import java.util.List;
import org.junit.Assume;
import org.junit.Test;

public class WildcardTests extends NullAwayTestsBase {

  /**
   * Regression for <a href="https://github.com/uber/NullAway/issues/2103">#2103</a>: restoring
   * annotations after inference with F-bounded wildcards must handle a recursive bound that refers
   * to a second type parameter without crashing.
   */
  @Test
  public void fBoundedWildcardWithSecondTypeParameterDoesNotCrash() {
    makeHelper()
        .addSourceLines(
            "Repro.java",
            """
            import org.jspecify.annotations.NullMarked;

            @NullMarked
            class Repro {
              interface A<S extends A<S, T>, T> {}
              interface B<S extends B<S>> extends A<S, String> {}
              interface C<S extends C<S>> extends A<S, String> {}

              static <T> T pick(T a, T b, T c) {
                return a;
              }

              A<?, ?> repeatedSecondArgument(B<?> b, C<?> c) {
                return pick(b, c, c);
              }

              A<?, ?> repeatedFirstArgument(B<?> b, C<?> c) {
                return pick(b, b, c);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void issue1909FBoundedWildcardReturnDoesNotCrash() {
    makeHelper()
        .addSourceLines(
            "Repro.java",
            """
            import org.jspecify.annotations.NullMarked;

            @NullMarked
            class Repro {
              abstract static class Base<S extends Base<S>> {}
              abstract static class X<S extends X<S>> extends Base<S> {}
              abstract static class Y<S extends Y<S>> extends Base<S> {}

              static <T> T pick(T a, T b, T c) {
                return a;
              }

              static <T> T pick(T a, T b) {
                return a;
              }

              Base<?> repeatedSecondArgument(X<?> x, Y<?> y) {
                return pick(x, y, y);
              }

              Base<?> repeatedFirstArgument(X<?> x, Y<?> y) {
                return pick(x, y, x);
              }

              Base<?> twoArguments(X<?> x, Y<?> y) {
                return pick(x, y);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void genericCallOnWildcardReceiver() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;

            @NullMarked
            class Test {
              interface Box<T extends @Nullable Object> {
                <R extends @Nullable Object> R put(T value, R result);
              }

              void test(Box<? super String> box, Box<? extends Object> nonNullBox,
                  @Nullable String nullableValue) {
                // Substituting Box.T makes put's first parameter a top-level wildcard.
                String result = box.put("value", "result");
                result.length();
                // BUG: Diagnostic contains: passing @Nullable parameter 'null' where @NonNull is required
                nonNullBox.put(null, "result").length();
                var nullableResult = box.put("value", nullableValue);
                // BUG: Diagnostic contains: dereferenced expression 'nullableResult' is @Nullable
                nullableResult.length();
              }
            }
            """)
        .doTest();
  }

  @Test
  public void issue1934GenericCallWithSelfBoundedWildcardTarget() {
    makeHelper()
        .addSourceLines(
            "Repro.java",
            """
            import org.jspecify.annotations.NullMarked;

            @NullMarked
            class Repro {
              abstract static class Base<SELF extends Base<SELF>> {}
              static class Impl<A> extends Base<Impl<A>> {}

              static <T> Impl<T> make() {
                throw new RuntimeException();
              }

              void m() {
                Base<?> b = make();
                Base<?> explicit = Repro.<String>make();
              }

              Base<?> returnValue() {
                return make();
              }
            }
            """)
        .doTest();
  }

  @Test
  public void selfBoundedWildcardTargetPreservesInferenceConstraints() {
    makeHelper()
        .addSourceLines(
            "Repro.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;

            @NullMarked
            class Repro {
              abstract static class Base<SELF extends Base<SELF, ?>, V extends @Nullable Object> {}
              static class Impl<A extends @Nullable Object> extends Base<Impl<A>, A> {}

              static <T extends @Nullable Object> Impl<T> make(T value) {
                throw new RuntimeException();
              }

              void m() {
                Base<?, @Nullable String> nullable = make(null);
                Base<?, String> nonNull = make("value");
                // BUG: Diagnostic contains: inference failure: type variable T constrained to be both @NonNull and @Nullable
                Base<?, String> invalid = make(null);
              }

              Base<?, @Nullable String> nullableReturn() {
                return make(null);
              }

              Base<?, String> invalidReturn() {
                // BUG: Diagnostic contains: inference failure: type variable T constrained to be both @NonNull and @Nullable
                return make(null);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void issue1897WildcardWithRawGenericBoundDoesNotCrash() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;

            @NullMarked
            class Test {
              static class InitActivity<T> {}

              abstract static class ActivityPlace<T extends InitActivity> {
                abstract T getActivity();
              }

              abstract static class AbstractTabPlace<T extends InitActivity<?>>
                  extends ActivityPlace<T> {}

              static Object getActivity(AbstractTabPlace<?> tabPlace) {
                // Regression for #1897: attempting to restore annotations from ActivityPlace's raw
                // InitActivity upper bound for T onto the captured InitActivity<?> return type
                // previously caused a crash.
                return tabPlace.getActivity();
              }
            }
            """)
        .doTest();
  }

  @Test
  public void nonNullTypeVariableThroughWildcardCapture() {
    // https://github.com/uber/NullAway/issues/1823
    // Reproducer from https://github.com/ben-manes/caffeine/issues/2004#issuecomment-5467003874
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.concurrent.ConcurrentMap;
            import org.jspecify.annotations.*;
            @NullMarked
            class Test {
              interface Holder<V extends @Nullable Object> {
                // IMPORTANT: Explicit @NonNull annotation on these methods:
                @NonNull V value();
                ConcurrentMap<String, @NonNull V> asMap();
              }

              static void takesNonNull(Object value) {}

              static void explicitNullableArgument(Holder<@Nullable Object> holder) {
                takesNonNull(holder.value());
                holder.asMap().entrySet().forEach(e -> takesNonNull(e.getValue()));
              }

              static void nonNullBoundedWildcard(Holder<? extends Object> holder) {
                takesNonNull(holder.value());
                holder.asMap().entrySet().forEach(e -> takesNonNull(e.getValue()));
              }

              static void unboundedWildcard(Holder<?> holder) {
                takesNonNull(holder.value());
                holder.asMap().entrySet().forEach(e -> takesNonNull(e.getValue()));
              }

              static void nullableBoundedWildcard(Holder<? extends @Nullable Object> holder) {
                takesNonNull(holder.value());
                holder.asMap().entrySet().forEach(e -> takesNonNull(e.getValue()));
              }

              static void superBoundedWildcard(Holder<? super String> holder) {
                takesNonNull(holder.value());
                holder.asMap().entrySet().forEach(e -> takesNonNull(e.getValue()));
              }
            }
            """)
        .doTest();
  }

  /**
   * Checks that inherited {@code @NonNull V} returns remain non-null through unbounded and super
   * wildcards. Interleaving calls to an inherited plain {@code V} return checks that restoring
   * {@code @NonNull} does not mutate shared wildcard bounds: the plain return must remain nullable,
   * and subsequent explicitly non-null returns must still be accepted.
   */
  @Test
  public void nonNullWildcardMemberDoesNotChangeOtherInheritedMembers() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.*;
            @NullMarked
            class Test {
              interface Holder<V extends @Nullable Object> {
                @NonNull V nonNullValue();
                V value();
              }
              interface Child<V extends @Nullable Object> extends Holder<V> {}

              static void takesNonNull(Object value) {}

              static void unbounded(Child<?> holder) {
                takesNonNull(holder.nonNullValue());
                // BUG: Diagnostic contains: passing @Nullable parameter 'holder.value()'
                takesNonNull(holder.value());
              }

              static void superBounded(Child<? super String> holder) {
                takesNonNull(holder.nonNullValue());
                // BUG: Diagnostic contains: passing @Nullable parameter 'holder.value()'
                takesNonNull(holder.value());
              }
            }
            """)
        .doTest();
  }

  @Test
  public void simpleWildcardNoInference() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.*;
            @NullMarked
            class Test {
              class Foo<T extends @Nullable Object> {}
              String nullableWildcard(Foo<? extends @Nullable String> foo) { throw new RuntimeException(); }
              String nonnullWildcard(Foo<? extends String> foo) { throw new RuntimeException(); }
              void testNegative(Foo<@Nullable String> f, Foo<String> f2) {
                // this is legal since the wildcard upper bound is @Nullable
                String s = nullableWildcard(f);
                // also legal
                String s2 = nullableWildcard(f2);
              }
              void testPositive(Foo<@Nullable String> f, Foo<String> f2) {
                // not legal since the wildcard upper bound is non-null
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for T of Foo: source has @Nullable String where target requires String
                String s = nonnullWildcard(f);
                // legal
                String s2 = nonnullWildcard(f2);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void simpleWildcard() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.*;
            @NullMarked
            class Test {
              class Foo<T extends @Nullable Object> {}
              <U> U nullableWildcard(Foo<? extends @Nullable U> foo) { throw new RuntimeException(); }
              <U> U nonnullWildcard(Foo<? extends U> foo) { throw new RuntimeException(); }
              void testNegative(Foo<@Nullable String> f) {
                // this is legal since the wildcard upper bound is @Nullable
                String s = nullableWildcard(f);
                s.hashCode();
              }
              void testPositive(Foo<@Nullable String> f) {
                // not legal since the wildcard upper bound is non-null
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for T of Foo: source has @Nullable String where target requires String
                String s = nonnullWildcard(f);
                s.hashCode();
              }
            }
            """)
        .doTest();
  }

  @Test
  public void nestedTypeArgsInWildcardBoundNoInference() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.*;
            @NullMarked
            class Test {
              class Foo<T extends @Nullable Object> {}
              class Bar<T extends @Nullable Object> {}
              String nullableWildcard(Foo<? extends Bar<@Nullable String>> foo) {
                throw new RuntimeException();
              }
              String nonnullWildcard(Foo<? extends Bar<String>> foo) {
                throw new RuntimeException();
              }
              void testNegative(Foo<Bar<@Nullable String>> f) {
                String s = nullableWildcard(f);
                s.hashCode();
              }
              void testPositive(Foo<Bar<@Nullable String>> f) {
                // BUG: Diagnostic contains: incompatible nullability in nested type argument for T of Bar: source has @Nullable String where target requires String
                String s = nonnullWildcard(f);
                s.hashCode();
              }
            }
            """)
        .doTest();
  }

  @Test
  public void deeplyNestedTypeArgsInWildcardBoundNoInference() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.*;
            @NullMarked
            class Test {
              class Foo<T extends @Nullable Object> {}
              class Bar<T extends @Nullable Object> {}
              class Baz<T extends @Nullable Object> {}
              String nullableWildcard(Foo<? extends Bar<Baz<@Nullable String>>> foo) {
                throw new RuntimeException();
              }
              String nonnullWildcard(Foo<? extends Bar<Baz<String>>> foo) {
                throw new RuntimeException();
              }
              void testNegative(Foo<Bar<Baz<@Nullable String>>> f) {
                String s = nullableWildcard(f);
                s.hashCode();
              }
              void testPositive(Foo<Bar<Baz<@Nullable String>>> f) {
                // BUG: Diagnostic contains: incompatible nullability in nested type argument for T of Baz: source has @Nullable String where target requires String
                String s = nonnullWildcard(f);
                s.hashCode();
              }
            }
            """)
        .doTest();
  }

  @Test
  public void intermediateNestedTypeArgsInWildcardBoundNoInference() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.*;
            @NullMarked
            class Test {
              class Foo<T extends @Nullable Object> {}
              class Bar<T extends @Nullable Object> {}
              class Baz<T extends @Nullable Object> {}
              String nullableWildcard(Foo<? extends @Nullable Bar<Baz<String>>> foo) {
                throw new RuntimeException();
              }
              String nonnullWildcard(Foo<? extends Bar<Baz<String>>> foo) {
                throw new RuntimeException();
              }
              void testNegative(Foo<@Nullable Bar<Baz<String>>> f) {
                String s = nullableWildcard(f);
                s.hashCode();
              }
              void testPositive(Foo<@Nullable Bar<Baz<String>>> f) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for T of Foo: source has Test.@Nullable Bar<Test.Baz<String>> where target requires Test.Bar<Test.Baz<String>>
                String s = nonnullWildcard(f);
                s.hashCode();
              }
            }
            """)
        .doTest();
  }

  @Test
  public void wildcardActualArgumentNoInference() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.*;
            @NullMarked
            class Test {
              class Foo<T extends @Nullable Object> {}
              String nullableWildcard(Foo<? extends @Nullable String> foo) {
                throw new RuntimeException();
              }
              String nonnullWildcard(Foo<? extends String> foo) {
                throw new RuntimeException();
              }
              void testNegative(Foo<? extends @Nullable String> f) {
                String s = nullableWildcard(f);
                s.hashCode();
              }
              void testPositive(Foo<? extends @Nullable String> f) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for T of Foo: source has @Nullable String where target requires String
                String s = nonnullWildcard(f);
                s.hashCode();
              }
            }
            """)
        .doTest();
  }

  @Test
  public void wildcardCheckingForReturnsAndAssignments() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.*;
            @NullMarked
            class Test {
              class Foo<T extends @Nullable Object> {}
              Foo<? extends String> nonnullField;
              Foo<? extends @Nullable String> nullableField;
              Test(Foo<? extends @Nullable String> f) {
                nullableField = f;
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for T of Foo: source has @Nullable String where target requires String
                nonnullField = f;
              }
              Foo<? extends @Nullable String> nullableReturn(Foo<? extends @Nullable String> f) {
                return f;
              }
              Foo<? extends String> nonnullReturn(Foo<? extends @Nullable String> f) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for T of Foo: source has @Nullable String where target requires String
                return f;
              }
              void testLocal(Foo<? extends @Nullable String> f) {
                Foo<? extends @Nullable String> ok = f;
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for T of Foo: source has @Nullable String where target requires String
                Foo<? extends String> bad = f;
                var f2 = f;
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for T of Foo: source has @Nullable String where target requires String
                Foo<? extends String> bad2 = f2;
              }
            }
            """)
        .doTest();
  }

  @Test
  public void wildcardSuperFormalNoInference() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.*;
            @NullMarked
            class Test {
              class Foo<T extends @Nullable Object> {}
              void testLocals(
                  Foo<Object> objectFoo,
                  Foo<@Nullable Object> nullableObjectFoo,
                  Foo<@Nullable String> nullableStringFoo,
                  Foo<? super String> nonnullSuperFoo,
                  Foo<? super @Nullable String> nullableSuperFoo) {
                Foo<? super String> nonnullSuperLocal = nullableObjectFoo;
                Foo<? super @Nullable String> nullableSuperLocal = nullableObjectFoo;
                Foo<? super @Nullable String> nullableSuperLocal2 = nullableStringFoo;
                // BUG: Diagnostic contains: incompatible nullability in wildcard lower bound for T of Foo: source has Object where target requires a supertype of @Nullable String
                Foo<? super @Nullable String> nullableSuperLocal3 = objectFoo;
                Foo<? super String> nonnullSuperFromNullableSuper = nullableSuperFoo;
                // BUG: Diagnostic contains: incompatible nullability in wildcard lower bound for T of Foo: source has String where target requires a supertype of @Nullable String
                Foo<? super @Nullable String> nullableSuperFromNonnullSuper = nonnullSuperFoo;
              }
            }
            """)
        .doTest();
  }

  @Test
  public void superOrUnboundedWildcardAssignedToExtendsBoundedWildcard() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.*;
            @NullMarked
            class Test {
              class Foo<T extends @Nullable Object> {}
              void testLocals(
                  Foo<? super String> nonnullSuperFoo,
                  Foo<? super @Nullable String> nullableSuperFoo,
                  Foo<?> unboundedFoo) {
                Foo<? extends @Nullable Object> fromNonnullSuper = nonnullSuperFoo;
                Foo<? extends @Nullable Object> fromNullableSuper = nullableSuperFoo;
                Foo<? extends @Nullable Object> fromUnbounded = unboundedFoo;
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for T of Foo: source has @Nullable Object where target requires Object
                Foo<? extends Object> badFromNonnullSuper = nonnullSuperFoo;
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for T of Foo: source has @Nullable Object where target requires Object
                Foo<? extends Object> badFromNullableSuper = nullableSuperFoo;
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for T of Foo: source has @Nullable Object where target requires Object
                Foo<? extends Object> badFromUnbounded = unboundedFoo;
              }
            }
            """)
        .doTest();
  }

  @Test
  public void unboundedWildcardFormalWithNonNullTypeParameterBound() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.*;
            @NullMarked
            class Test {
              class NonNullBoundFoo<T extends Object> {}
              void testLocals(
                  NonNullBoundFoo<Object> nonnullObjectFoo,
                  NonNullBoundFoo<? extends Object> nonnullExtendsObjectFoo,
                  NonNullBoundFoo<? extends @Nullable Object> nullableExtendsObjectWithNonnullBoundFoo,
                  NonNullBoundFoo<? super String> nonnullSuperStringFoo) {
                NonNullBoundFoo<?> fromNonnull = nonnullObjectFoo;
                NonNullBoundFoo<?> fromNonnullExtends = nonnullExtendsObjectFoo;
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for T of NonNullBoundFoo: source has @Nullable Object where target requires Object
                NonNullBoundFoo<?> fromNullableExtends = nullableExtendsObjectWithNonnullBoundFoo;
                NonNullBoundFoo<?> fromSuper = nonnullSuperStringFoo;
              }
            }
            """)
        .doTest();
  }

  @Test
  public void unboundedWildcardUsesSubstitutedDependentFormalBound() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.*;
            @NullMarked
            class Test {
              static class Pair<T extends @Nullable Object, U extends T> {}

              static void nonNullFirstArgument(Pair<String, ?> pair) {
                Pair<String, ? extends String> target = pair;
              }

              static void nullableFirstArgument(Pair<@Nullable String, ?> pair) {
                Pair<@Nullable String, ? extends @Nullable String> target = pair;
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for U of Pair: source has @Nullable String where target requires String
                Pair<@Nullable String, ? extends String> invalid = pair;
              }

              static void capturedFirstArgument(Pair<?, ?> pair) {
                Pair<?, ? extends @Nullable Object> target = pair;
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for U of Pair: source has @Nullable Object where target requires Object
                Pair<?, ? extends Object> invalid = pair;
              }

              @NullUnmarked
              static class UnmarkedPair<T, U extends T> {}

              static void capturedFirstArgumentFromUnmarkedCode(UnmarkedPair<?, ?> pair) {
                UnmarkedPair<?, ? extends @Nullable Object> target = pair;
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for U of UnmarkedPair: source has @Nullable Object where target requires Object
                UnmarkedPair<?, ? extends Object> invalid = pair;
              }
            }
            """)
        .doTest();
  }

  @Test
  public void unboundedWildcardFormalWithNullableTypeParameterBound() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.*;
            @NullMarked
            class Test {
              class NullableBoundFoo<T extends @Nullable Object> {}
              void testLocals(
                  NullableBoundFoo<Object> nonnullObjectWithNullableBoundFoo,
                  NullableBoundFoo<@Nullable Object> nullableObjectFoo,
                  NullableBoundFoo<? extends Object> nonnullExtendsObjectWithNullableBoundFoo,
                  NullableBoundFoo<? extends @Nullable Object> nullableExtendsObjectFoo,
                  NullableBoundFoo<? super String> nullableBoundSuperStringFoo) {
                NullableBoundFoo<?> fromNonnull = nonnullObjectWithNullableBoundFoo;
                NullableBoundFoo<?> fromNullable = nullableObjectFoo;
                NullableBoundFoo<?> fromNonnullExtends = nonnullExtendsObjectWithNullableBoundFoo;
                NullableBoundFoo<?> fromNullableExtends = nullableExtendsObjectFoo;
                NullableBoundFoo<?> fromSuper = nullableBoundSuperStringFoo;
              }
            }
            """)
        .doTest();
  }

  @Test
  public void wildcardCaptureParameters() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Foo<T extends @Nullable Object> {
                void set(T t) {}
              }
              static void testNullableExtendsBound(Foo<? extends @Nullable Object> f) {
                // BUG: Diagnostic contains: passing @Nullable parameter 'null'
                f.set(null);
              }
              static void testNonNullExtendsBound(Foo<? extends Object> f) {
                // BUG: Diagnostic contains: passing @Nullable parameter 'null'
                f.set(null);
              }
              static void testNullableSuperBound(Foo<? super @Nullable String> f) {
                // this is legal
                f.set(null);
              }
              static void testNonNullSuperBound(Foo<? super String> f) {
                // BUG: Diagnostic contains: passing @Nullable parameter 'null'
                f.set(null);
              }
            }\
            """)
        .doTest();
  }

  @Test
  public void wildcardCaptureReturns() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Foo<T extends @Nullable Object> {
                T get() { throw new RuntimeException(); }
              }
              static void testNullableExtendsBound(Foo<? extends @Nullable Object> f) {
                // BUG: Diagnostic contains: dereferenced expression 'f.get()' is @Nullable
                f.get().hashCode();
              }
              static void testNonNullExtendsBound(Foo<? extends Object> f) {
                // this is legal
                f.get().hashCode();
              }
              static void testNullableSuperBound(Foo<? super @Nullable String> f) {
                // BUG: Diagnostic contains: dereferenced expression 'f.get()' is @Nullable
                f.get().hashCode();
              }
              static void testNonNullSuperBound(Foo<? super String> f) {
                // BUG: Diagnostic contains: dereferenced expression 'f.get()' is @Nullable
                f.get().hashCode();
              }
            }\
            """)
        .doTest();
  }

  @Test
  public void wildcardCaptureReturnPreservesNestedNullability() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Box<T extends @Nullable Object> {}
              static class Holder<T extends @Nullable Object> {
                T get() {
                  throw new RuntimeException();
                }
              }
              static void test(Holder<? extends Box<@Nullable String>> holder) {
                // BUG: Diagnostic contains: incompatible nullability in type argument for T of Box: source has @Nullable String where target requires String
                Box<String> box = holder.get();
              }
            }
            """)
        .doTest();
  }

  @Test
  public void wildcardCaptureReadsClassLeadingIntersectionBounds() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.*;

            @NullMarked
            class Test {
              static class Base {}
              interface Marker {}
              interface NullableHolder<T extends @Nullable Base & @Nullable Marker> {
                T value();
                @NonNull T nonNullValue();
              }
              interface NonNullHolder<T extends Base & Marker> {
                T value();
              }

              static void takesNonNull(Object value) {}

              static void nullable(NullableHolder<?> holder) {
                // BUG: Diagnostic contains: passing @Nullable parameter 'holder.value()'
                takesNonNull(holder.value());
                takesNonNull(holder.nonNullValue());
                // Restoring @NonNull on one member must not narrow the other member's capture.
                // BUG: Diagnostic contains: passing @Nullable parameter 'holder.value()'
                takesNonNull(holder.value());
              }

              static void nonNull(NonNullHolder<?> holder) {
                takesNonNull(holder.value());
                holder.value().hashCode();
              }
            }
            """)
        .doTest();
  }

  @Test
  public void wildcardCaptureReadsInterfaceOnlyIntersectionBounds() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.*;

            @NullMarked
            class Test {
              interface First {}
              interface Second {}
              interface NullableHolder<T extends @Nullable First & @Nullable Second> {
                T value();
                @NonNull T nonNullValue();
              }
              interface NonNullHolder<T extends First & Second> {
                T value();
              }

              static void takesNonNull(Object value) {}

              static void nullable(NullableHolder<?> holder) {
                // BUG: Diagnostic contains: passing @Nullable parameter 'holder.value()'
                takesNonNull(holder.value());
                holder.nonNullValue().hashCode();
                // BUG: Diagnostic contains: passing @Nullable parameter 'holder.value()'
                takesNonNull(holder.value());
                // BUG: Diagnostic contains: dereferenced expression 'holder.value()' is @Nullable
                holder.value().hashCode();
              }

              static void nonNull(NonNullHolder<?> holder) {
                holder.value().hashCode();
              }
            }
            """)
        .doTest();
  }

  @Test
  public void intersectionCapturePreservesNestedNullabilityAfterNarrowing() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.*;

            @NullMarked
            class Test {
              interface Marker {}
              static class Box<E extends @Nullable Object> {
                E get() {
                  throw new RuntimeException();
                }
                Box<? extends @NonNull E> nonNullElements() {
                  throw new RuntimeException();
                }
              }
              interface NullableHolder<
                  T extends @Nullable Box<@Nullable String> & @Nullable Marker> {
                T value();
                @NonNull T nonNullValue();
              }
              interface NonNullHolder<T extends Box<String> & Marker> {
                T value();
              }

              static void takesNonNull(Object value) {}

              static void nullable(NullableHolder<?> holder) {
                var box = holder.nonNullValue();
                // BUG: Diagnostic contains: passing @Nullable parameter 'box.get()'
                takesNonNull(box.get());
                box.nonNullElements().get().length();
                // BUG: Diagnostic contains: dereferenced expression 'box.get()' is @Nullable
                box.get().length();
                Box<@Nullable String> compatible = holder.nonNullValue();
                // BUG: Diagnostic contains: incompatible nullability in type argument for E of Box: source has @Nullable String where target requires String
                Box<String> incompatible = holder.nonNullValue();
                // BUG: Diagnostic contains: dereferenced expression 'holder.value()' is @Nullable
                holder.value().hashCode();
              }

              static void nonNull(NonNullHolder<?> holder) {
                holder.value().get().length();
                Box<String> compatible = holder.value();
              }
            }
            """)
        .doTest();
  }

  @Test
  public void annotationRestoredFromUpperBoundToCapturedWildcard() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Nested<T extends @Nullable Object> {
                Nested<T> self() {
                  return this;
                }
                Nested<? extends @Nullable T> wildcardUpperTypeVariable() {
                  throw new RuntimeException();
                }
              }

              Nested<? extends String> testDirect(Nested<? extends String> receiver) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for T of Nested: source has @Nullable String where target requires String
                return receiver.wildcardUpperTypeVariable();
              }

              Nested<? extends String> testWithSelf(Nested<? extends String> receiver) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for T of Nested: source has @Nullable String where target requires String
                return receiver.self().wildcardUpperTypeVariable();
              }

              Nested<? extends String> testWithVar(Nested<? extends String> receiver) {
                var local = receiver;
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for T of Nested: source has @Nullable String where target requires String
                return local.wildcardUpperTypeVariable();
              }

              Nested<? extends @Nullable String> testWithVarSafe(Nested<? extends String> receiver) {
                var local = receiver;
                // safe
                return local.wildcardUpperTypeVariable();
              }
            }
            """)
        .doTest();
  }

  @Test
  public void annotationRestoredFromUpperBoundToCapturedUnboundedWildcard() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Nested<T extends @Nullable Object> {
                Nested<T> self() {
                  return this;
                }
                Nested<? extends @Nullable T> wildcardUpperTypeVariable() {
                  throw new RuntimeException();
                }
              }

              Nested<? extends Object> testDirect(Nested<?> receiver) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for T of Nested: source has @Nullable Object where target requires Object
                return receiver.wildcardUpperTypeVariable();
              }

              Nested<? extends Object> testWithSelf(Nested<?> receiver) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for T of Nested: source has @Nullable Object where target requires Object
                return receiver.self().wildcardUpperTypeVariable();
              }

              Nested<? extends Object> testWithVar(Nested<?> receiver) {
                var local = receiver;
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for T of Nested: source has @Nullable Object where target requires Object
                return local.wildcardUpperTypeVariable();
              }

              Nested<? extends @Nullable Object> testCompatible(Nested<?> receiver) {
                return receiver.wildcardUpperTypeVariable();
              }
            }
            """)
        .doTest();
  }

  @Test
  public void wildcardCaptureReturnWithTypeVariableUpperBound() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Foo<T extends @Nullable Object> {
                T get() { throw new RuntimeException(); }
              }
              static class NullableBound<U extends @Nullable Object> {
                void test(Foo<? extends U> f) {
                  // BUG: Diagnostic contains: dereferenced expression 'f.get()' is @Nullable
                  f.get().hashCode();
                }
              }
              static class NonNullBound<U> {
                void test(Foo<? extends U> f) {
                  // this is legal
                  f.get().hashCode();
                }
              }
            }\
            """)
        .doTest();
  }

  @Test
  public void issue1715() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              interface I1<X> {}
              interface I2<X, Y extends I1<X>> {
                Y get();
              }
              I1<Object> crash(I2<Object, ?> i2) {
                var i2var = i2;
                return i2var.get();
              }

              interface NullableI1<X extends @Nullable Object> {}
              interface NullableI2<
                  X extends @Nullable Object, Y extends NullableI1<@Nullable X>> {
                Y get();
              }
              NullableI1<Object> incompatible(NullableI2<Object, ?> i2) {
                var i2var = i2;
                // BUG: Diagnostic contains: incompatible nullability in type argument for X of NullableI1: source has @Nullable Object where target requires Object
                return i2var.get();
              }
            }
            """)
        .doTest();
  }

  @Test
  public void wildcardCaptureLocals() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Foo<T extends @Nullable Object> {
                T get() { throw new RuntimeException(); }
              }
              static void testNullableExtendsBound(Foo<? extends @Nullable Object> f) {
                Object x = f.get();
                // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                x.hashCode();
              }
              static void testNonNullExtendsBound(Foo<? extends Object> f) {
                Object x = f.get();
                // this is legal
                x.hashCode();
              }
              static void testNullableSuperBound(Foo<? super @Nullable String> f) {
                Object x = f.get();
                // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                x.hashCode();
              }
              static void testNonNullSuperBound(Foo<? super String> f) {
                Object x = f.get();
                // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                x.hashCode();
              }
            }\
            """)
        .doTest();
  }

  @Test
  public void wildcardSuperBoundsAndInference() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<V> {
              public interface BiFunction<T extends @Nullable Object, U extends @Nullable Object, R extends @Nullable Object> {
                  R apply(T t, U u);
              }
              void test1(BiFunction<Object, ? super @Nullable V, ? extends @Nullable V> f) {
                BiFunction<Object, ? super V, ? extends @Nullable V> g = f;
              }
              static <T, U, R> BiFunction<? super T, ? super U, ? extends @Nullable R> id(
                  BiFunction<? super T, ? super U, ? extends @Nullable R> f) {
                return f;
              }
              void test2(BiFunction<? super String, ? super @Nullable V, ? extends @Nullable V> f) {
                BiFunction<? super String, ? super V, ? extends @Nullable V> g = id(f);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void superWildcardToConcreteTypeVariable() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              interface Box<T extends @Nullable Object> {}
              static <T extends @Nullable Object> void take(Box<T> box) {}
              static <T extends @Nullable Object> T get(Box<T> box) {
                throw new RuntimeException();
              }
              Object field = new Object();
              void test(Box<? super @Nullable String> nullableBox, Box<? super String> nonNullBox) {
                take(nullableBox);
                take(nonNullBox);
                // BUG: Diagnostic contains: inference failure: type variable T constrained to be both @NonNull and @Nullable
                field = get(nullableBox);
                field = get(nonNullBox);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void methodRefParameterExtendsWildcardToConcreteParameter() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              interface Consumer<T extends @Nullable Object> {
                void accept(T t);
              }
              static void acceptNullable(@Nullable String s) {}
              static void acceptNonNull(String s) {}
              static <T extends @Nullable Object> void use(Consumer<? extends T> consumer) {}
              static void useNullable(Consumer<? extends @Nullable String> consumer) {}
              void test() {
                use(Test::acceptNullable);
                // BUG: Diagnostic contains: parameter s of referenced method is @NonNull
                useNullable(Test::acceptNonNull);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void genericMethodLambdaArgWildCard() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.*;
            import java.util.function.Function;
            @NullMarked
            class Test {
                static <T, R> R invokeWithReturn(Function <? super T, ? extends @Nullable R> mapper) {
                    throw new RuntimeException();
                }
                static void test() {
                    // legal, should infer R -> Object but then the type of the lambda as
                    //  Function<Object, @Nullable Object> via wildcard upper bound
                    Object x = invokeWithReturn(t -> null);
                    x.hashCode();
                }
            }
            """)
        .doTest();
  }

  @Test
  public void issue1522() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.*;
            import java.util.function.Function;
            import java.util.Optional;
            @NullMarked
            class Test {
              static class Foo<T> {
                public final <V> Foo<V> mapNotNull(Function<? super T, ? extends @Nullable V> mapper) {
                  throw new RuntimeException();
                }
              }
              static <T> Foo<T> after(Foo<Optional<T>> foo) {
                return foo.mapNotNull(x -> x.orElse(null));
              }
            }
            """)
        .doTest();
  }

  @Test
  public void issue1522SelfContained() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.*;
            @NullMarked
            class Test {
              interface Function<T extends @Nullable Object, U extends @Nullable Object> {
                U apply(T t);
              }
              static class Optional<T> {
                public @Nullable T orElse(@Nullable T other) {
                    throw new RuntimeException();
                }
              }
              static class Foo<T> {
                public final <V> Foo<V> mapNotNull(Function<? super T, ? extends @Nullable V> mapper) {
                  throw new RuntimeException();
                }
              }
              static <T> Foo<T> after(Foo<Optional<T>> foo) {
                return foo.mapNotNull(x -> x.orElse(null));
              }
            }
            """)
        .doTest();
  }

  @Test
  public void issue1522SelfContainedWithMethodReference() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.*;
            @NullMarked
            class Test {
              interface Function<T extends @Nullable Object, U extends @Nullable Object> {
                U apply(T t);
              }
              static class Optional<T> {
                public @Nullable T orElse(@Nullable T other) {
                    throw new RuntimeException();
                }
              }
              static class Foo<T> {
                public final <V> Foo<V> mapNotNull(Function<? super T, ? extends @Nullable V> mapper) {
                  throw new RuntimeException();
                }
              }
              static <T> @Nullable T orElseNull(Optional<T> optional) {
                return optional.orElse(null);
              }
              static <T> Foo<T> after(Foo<Optional<T>> foo) {
                return foo.mapNotNull(Test::orElseNull);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void groundTargetTypePreservesNestedWildcards() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.*;
            @NullMarked
            class Test {
              interface Function<T extends @Nullable Object, R extends @Nullable Object> {
                R apply(T t);
              }
              static class Box<T extends @Nullable Object> {
                T get() {
                  throw new RuntimeException();
                }
              }
              static <R extends @Nullable Object> R invokeNested(
                  Function<Box<? super String>, R> mapper) {
                throw new RuntimeException();
              }
              static <R extends @Nullable Object> R invokeNestedWithUpperBound(
                  Function<Box<? extends String>, R> mapper) {
                throw new RuntimeException();
              }
              static <R extends @Nullable Object> R invokeTopLevelWildcard(
                  Function<? super Box<? super String>, R> mapper) {
                throw new RuntimeException();
              }
              static <R extends @Nullable Object> R invokeArray(
                  Function<Box<? super String>[], R> mapper) {
                throw new RuntimeException();
              }
              static void testNestedWildcard() {
                invokeNested(box -> {
                  // BUG: Diagnostic contains: dereferenced expression 'box.get()' is @Nullable
                  box.get().hashCode();
                  return null;
                });
                invokeNestedWithUpperBound(box -> {
                  // safe since the upper bound of the Box type variable is @NonNull String,
                  // so box.get() cannot be null
                  box.get().hashCode();
                  return null;
                });
              }
              static void testTopLevelWildcardBound() {
                invokeTopLevelWildcard(box -> {
                  // BUG: Diagnostic contains: dereferenced expression 'box.get()' is @Nullable
                  box.get().hashCode();
                  return null;
                });
              }
              static void testArrayWithNestedWildcard() {
                invokeArray(boxes -> {
                  // BUG: Diagnostic contains: dereferenced expression 'boxes[0].get()' is @Nullable
                  boxes[0].get().hashCode();
                  return null;
                });
              }
            }
            """)
        .doTest();
  }

  @Test
  public void groundTargetTypePreservesNestedWildcardsForMethodReferences() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.*;
            @NullMarked
            class Test {
              interface Function<T extends @Nullable Object, R extends @Nullable Object> {
                R apply(T t);
              }
              static class Box<T extends @Nullable Object> {}
              static <R extends @Nullable Object> R invokeExtendsNullable(
                  Function<Box<? extends @Nullable String>, R> mapper) {
                throw new RuntimeException();
              }
              static @Nullable Object needsBoxExtendsString(Box<? extends String> box) {
                return null;
              }
              static void test() {
                // BUG: Diagnostic contains: parameter type of referenced method is Box<? extends String>
                invokeExtendsNullable(Test::needsBoxExtendsString);
              }
            }
            """)
        .doTest();
  }

  /**
   * Extracted from Caffeine; exposed some subtle bugs in substitutions involving identity of {@code
   * Type} objects
   */
  @Test
  public void nullableWildcardFromCaffeine() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            public class Test {
                public interface CacheLoader<K, V extends @Nullable Object> {}
                static class JCacheLoaderAdapter<K, V> implements CacheLoader<K, @Nullable Expirable<V>> {}
                static class Expirable<V> {}
                static class Caffeine<K, V> {
                    public <K1 extends K, V1 extends @Nullable V> Object build(
                            CacheLoader<? super K1, V1> loader) {
                        throw new RuntimeException();
                    }
                }
                class Builder<K, V> {
                    Caffeine<Object, Object> caffeine = new Caffeine<>();
                    void test() {
                        JCacheLoaderAdapter<K, V> adapter = new JCacheLoaderAdapter<>();
                        caffeine.<K, @Nullable Expirable<V>>build(adapter);
                        // also works with inference
                        Object o = caffeine.build(adapter);
                    }
                }
            }
            """)
        .doTest();
  }

  @Test
  public void mapStreamValuesToNullable() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.*;
            @NullMarked
            class Test {
                interface List<T extends @Nullable Object> {
                    Stream<T> stream();
                }
                interface Stream<T extends @Nullable Object> {
                    <R extends @Nullable Object> Stream<R> map(Function<? super T, ? extends R> mapper);
                    void forEach(Consumer<? super T> action);
                }
                interface Function<T extends @Nullable Object, R extends @Nullable Object> {
                    R apply(T t);
                }
                interface Consumer<T extends @Nullable Object> {
                    void accept(T t);
                }
                static @Nullable String mapToNull(String s) {
                    return null;
                }
                static String id(String s) { return s; }
                static void callHashCode(Object o) { o.hashCode(); }
                static void doNothing(@Nullable Object o) {}
                static void testPositive(List<String> list) {
                    list.stream().map(Test::mapToNull).forEach(s -> {
                        // BUG: Diagnostic contains: dereferenced expression 's' is @Nullable
                        s.hashCode();
                    });
                    // BUG: Diagnostic contains: parameter o of referenced method is @NonNull, but parameter in functional interface method Test.Consumer.accept(@Nullable String) is @Nullable
                    list.stream().map(Test::mapToNull).forEach(Test::callHashCode);
                }
                static void testNegative(List<String> list) {
                    list.stream().map(Test::mapToNull).forEach(s -> {
                        if (s != null) { s.hashCode(); }
                    });
                    list.stream().map(Test::mapToNull).forEach(Test::doNothing);
                    list.stream().map(Test::id).forEach(Test::callHashCode);
                }
            }\
            """)
        .doTest();
  }

  @Test
  public void issue1500() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.*;
            @NullMarked
            class Test {
              static class Foo<T extends @Nullable Object> {
                public static <T extends @Nullable Object> Foo<T> of(Foo<? super T> foo) {
                    return new Foo<>();
                }

                public static <T extends @Nullable Object> Foo<T> ofNoWildcard(Foo<T> foo) {
                    return new Foo<>();
                }

                public Foo<T> or(Foo<? super T> other) {
                    return this;
                }
              }
              // We report an error here since we do not infer Foo<@Nullable Void> as the type of the Foo.of call;
              // javac itself has a similar inference limitation, see https://godbolt.org/z/Y875ahYMx
              // BUG: Diagnostic contains: incompatible nullability in type argument for T of Foo: a non-wildcard type argument must have the same nullability in source and target; source has Void where target requires @Nullable Void
              static final Foo<@Nullable Void> FOO = Foo.of(new Foo<@Nullable Void>()).or(new Foo<@Nullable Void>());

              // This works due to the explicit type argument
              static final Foo<@Nullable Void> FOO2 = Foo.<@Nullable Void>of(new Foo<@Nullable Void>()).or(new Foo<@Nullable Void>());

              // This works since ofNoWildcard does not use a lower-bounded wildcard in its parameter type
              static final Foo<@Nullable Void> FOO3 = Foo.ofNoWildcard(new Foo<@Nullable Void>()).or(new Foo<@Nullable Void>());
            }\
            """)
        .doTest();
  }

  @Test
  public void unboundWildcardTypeVarUnmarked() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.NullUnmarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              @NullUnmarked
              interface Foo<V> {}
              Foo<?> test(Foo<@Nullable Void> foo) {
                // legal since Foo is @NullUnmarked, so its V type variable
                // is treated as having a @Nullable upper bound
                return foo;
              }
            }
            """)
        .doTest();
  }

  @Test
  public void capturedSuperWildcardReturnCheckedForContainment() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              interface Box<T extends @Nullable Object> {}
              static <T extends @Nullable Object> Box<T> identity(Box<T> box) {
                return box;
              }
              void test(
                  Box<? super String> nonNullBoundBox,
                  Box<? super @Nullable String> nullableBoundBox) {
                Box<? super String> ok = identity(nullableBoundBox);
                // BUG: Diagnostic contains: incompatible nullability in wildcard lower bound for T of Box: source has String where target requires a supertype of @Nullable String
                Box<? super @Nullable String> bad = identity(nonNullBoundBox);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void capturedSuperWildcardReturnCheckedRecursively() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              interface Box<T extends @Nullable Object> {}
              interface Nested<T extends @Nullable Object> {}
              static <T extends @Nullable Object> Box<T> identity(Box<T> box) {
                return box;
              }
              void test(Box<? super Nested<String>> box) {
                // BUG: Diagnostic contains: incompatible nullability in nested type argument for T of Nested: a non-wildcard type argument must have the same nullability in source and target; source has String where target requires @Nullable String
                Box<? super Nested<@Nullable String>> bad = identity(box);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void capturedLhsWithFBoundedTypeParametersDoesNotRecurse() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            @NullMarked
            class Test {
              interface Value<V extends Value<V>> {}
              interface Store<S extends Store<S>> {}
              interface Transfer<V extends Value<V>, S extends Store<S>> {}
              static class Analysis<
                  V extends Value<V>,
                  S extends Store<S>,
                  T extends Transfer<V, S>> {
                Analysis(T transfer) {}
              }
              static Analysis<?, ?, ?> create(Transfer<?, ?> transfer) {
                return new Analysis<>(transfer);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void annotationRestorationForUnboundedWildcardWithFBoundedFormalDoesNotRecurse() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            @NullMarked
            class Test {
              interface Value<V extends Value<V>> {}
              interface Store<S extends Store<S>> {}
              interface Transfer<V extends Value<V>, S extends Store<S>> {}
              static class Analysis<
                  V extends Value<V>,
                  S extends Store<S>,
                  T extends Transfer<V, S>> {}
              static class Cache<K, V> {
                V getUnchecked(K key) {
                  throw new UnsupportedOperationException();
                }
              }
              final Cache<Object, Analysis<?, ?, ?>> cache = new Cache<>();
              void test(Object key) {
                Analysis<?, ?, ?> analysis = cache.getUnchecked(key);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void annotationRestorationForFBoundedWildcardPreservesInferredNullableTypeArgument() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              interface Value<V extends Value<V>> {}
              interface Store<S extends Store<S>> {}
              interface Transfer<V extends Value<V>, S extends Store<S>> {}
              static class Analysis<
                  V extends Value<V>,
                  S extends Store<S>,
                  T extends Transfer<V, S>,
                  R extends @Nullable Object> {
                R value() {
                  throw new UnsupportedOperationException();
                }
              }
              static <R extends @Nullable Object> Analysis<?, ?, ?, R> make(R value) {
                throw new UnsupportedOperationException();
              }
              void test() {
                make(new Object()).value().hashCode();
                // BUG: Diagnostic contains: dereferenced expression 'make(null).value()' is @Nullable
                make(null).value().hashCode();
              }
            }
            """)
        .doTest();
  }

  /** ensures we avoid a crash related to wildcards when wildcard handling is disabled */
  @Test
  public void methodRefParameterSuperWildcardWithHandlingDisabled() {
    makeTestHelperWithArgs(
            List.of(
                "-XepOpt:NullAway:OnlyNullMarked=true",
                JSpecifyJavacConfig.JSPECIFY_MODE_FLAG,
                JSpecifyJavacConfig.ADD_TYPE_ANNOTATIONS_FLAG))
        .addSourceLines(
            "Test.java",
            """
            import java.util.function.Function;
            import org.jspecify.annotations.NullMarked;
            @NullMarked
            final class Test {
                static void reproduce() {
                    getOrThrow(Test::throwAsUncheckedException);
                }
                private static void getOrThrow(Function<? super Exception, RuntimeException> exceptionTransformer) {
                }
                private static RuntimeException throwAsUncheckedException(Throwable throwable) {
                    return new RuntimeException(throwable);
                }
            }
            """)
        .doTest();
  }

  /** reduced from a crasher found when checking junit */
  @Test
  public void methodRefReturnUnboundedWildcard() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            package repro;
            import java.util.concurrent.FutureTask;
            import java.util.function.Supplier;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            final class Test {
                private final FutureTask<@Nullable Object> task;
                Test(Supplier<?> delegate) {
                    this.task = new FutureTask<>(delegate::get);
                }
            }
            """)
        .doTest();
  }

  @Test
  public void nullableOnWildcard() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.Nullable;
            import java.util.function.Function;
            @NullMarked
            class Test<K,V> {
              @Nullable V testPositive(@Nullable K k,
                Function<
                  // BUG: Diagnostic contains: illegal location for annotation
                  @Nullable ? super K,
                  // BUG: Diagnostic contains: illegal location for annotation
                  @NonNull ? extends V> function) {
                // BUG: Diagnostic contains: passing @Nullable parameter 'k' where @NonNull is required
                return function.apply(k);
              }

              @Nullable V testNegative(@Nullable K k, Function<? super @Nullable K, ? extends @Nullable V> function) {
                return function.apply(k);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void inferredCaptureRetainsOriginFormalNullabilityAcrossGenericTypes() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.NullUnmarked;
            @NullMarked
            final class Test {
              // Source.E has a @NonNull upper bound.
              static final class Source<E> {}
              // Result.R has a @Nullable upper bound.
              @NullUnmarked
              static final class Result<R> {}
              static <X> Result<X> convert(Source<? extends X> source) {
                throw new RuntimeException();
              }
              static Result<? extends Object> exercise(Source<?> source) {
                // Inference succeeds with X as the capture of Source<?>. The capture keeps
                // Source.E's @NonNull upper bound when it moves into Result<X>.
                return convert(source);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void inferredCaptureBoundTakesPrecedenceOverDestinationFormalBound() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            final class Test {
              static final class Source<E> {}
              static final class Result<R extends @Nullable Object> {}
              static <X> Result<X> convert(Source<? extends X> source) {
                throw new RuntimeException();
              }
              static Result<? extends Object> exercise(Source<?> source) {
                // Inference gives the capture of Source<?> a @NonNull upper bound. Result.R's
                // declaration permits @Nullable arguments, but does not make this capture nullable.
                return convert(source);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void weirdErrorMessageReducedFromSpring() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.NullUnmarked;
            @NullMarked
            final class Test {
              static final class Flux<T> {}
              // unmarked, so NullAway treats U as having a @Nullable upper bound
              @NullUnmarked
              static final class Flow<U> {}
              static <V> Flux<V> asFlux(Flow<? extends V> flow) {
                throw new RuntimeException();
              }
              static Flux<?> convert(Object source) {
                // inference fails since for Flow<?>, the upper bound of the wildcard is @Nullable, but
                // asFlux requires V to be @NonNull
                // BUG: Diagnostic contains: inference failure: type variable V is constrained to be @Nullable
                return asFlux((Flow<?>) source);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void identicalLookingWildcardNestedInArrayErrorMessage() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.NullUnmarked;
            @NullMarked
            final class Test {
              static final class Flux<T> {}
              @NullUnmarked
              static final class Flow<U> {}
              static <V> Flux<V>[] asFluxArray(Flow<? extends V> flow) {
                throw new RuntimeException();
              }
              static Flux<?>[] convert(Object source) {
                // inference fails since for Flow<?>, the upper bound of the wildcard is @Nullable, but
                // asFlux requires V to be @NonNull
                // BUG: Diagnostic contains: inference failure: type variable V is constrained to be @Nullable
                return asFluxArray((Flow<?>) source);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void lambdaInferenceUsesGenericInstanceMethodReceiverType() {
    makeHelper()
        .addSourceLines(
            "Repro.java",
            """
            import java.util.List;
            import java.util.function.Function;
            import org.jspecify.annotations.*;
            @NullMarked
            final class Repro {
                static List<?> readValues(List<String> inputs) {
                    return inputs.stream()
                            // no error here: the lambda returns @Nullable Object, so we
                            // should infer type variable R of Stream.map to be @Nullable Object
                            .map(input -> nullableBox().getOrThrow(RuntimeException::new))
                            .toList();
                }
                private static Box<@Nullable Object> nullableBox() {
                    return new Box<>(null);
                }
                private record Box<V extends @Nullable Object>(V value) {
                    <E extends Exception> V getOrThrow(Function<? super Exception, E> exceptionTransformer) throws E {
                        return value;
                    }
                }
            }
            """)
        .doTest();
  }

  @Test
  public void issue1671() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.springframework.http.ResponseEntity;
            import org.springframework.web.reactive.function.client.WebClient;
            import reactor.core.publisher.Mono;
            import tools.jackson.databind.JsonNode;
            import org.jspecify.annotations.NullMarked;

            @NullMarked
            public class Test {

              public static Mono<String> testJSpecify() {
                return WebClient.create()
                    .post()
                    .uri("https://example.com")
                    .retrieve()
                    .toEntity(JsonNode.class)
                    .mapNotNull(ResponseEntity::getBody)
                    .mapNotNull(jsonNode -> jsonNode.get("access_token").asString())
                    .switchIfEmpty(Mono.error(() -> new IllegalStateException("Unable to get access token")));
              }
            }
            """)
        .doTest();
  }

  @Test
  public void issue1760() {
    makeHelper()
        .addSourceLines(
            "Main.java",
            """
            package org.example;

            import java.util.List;
            import org.jspecify.annotations.NullMarked;

            @NullMarked
            class Main {
              abstract static class Settings<S extends Settings<? extends S>> {}

              static List<? extends Settings<?>> pass(List<? extends Settings<?>> in) {
                return in;
              }
            }
            """)
        .doTest();
  }

  @Test
  public void issue1842() {
    makeHelper()
        .addSourceLines(
            "Node.java",
            """
            package org.example;

            public class Node<N extends Node<?>> {}
            """)
        .addSourceLines(
            "Main.java",
            """
            package org.example;

            import java.util.List;
            import org.jspecify.annotations.NullMarked;

            @NullMarked
            class Main {
              static <T> T take(List<? extends Node<?>> in, T t) {
                return t;
              }

              static String test(List<Node<?>> nodes) {
                return take(nodes, "x");
              }
            }
            """)
        .doTest();
  }

  @Test
  public void issue1851SourceOnly() {
    makeHelper()
        .addSourceLines(
            "Self.java",
            """
            package org.example;

            public class Self<S extends Self<? extends S>> {}
            """)
        .addSourceLines(
            "Test.java",
            """
            package org.example;

            import org.jspecify.annotations.NullMarked;

            @NullMarked
            class Test {
              static void consume(Self<?> value) {}

              static void exercise(Self<?> value) {
                consume(identity(value));
              }

              static <T> T identity(T value) {
                return value;
              }
            }
            """)
        .doTest();
  }

  @Test
  public void issue1846() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;

            @NullMarked
            class Test {
              interface Node<T extends Comparable<Integer>> {
                T get();
              }

              interface NullableNode<T extends @Nullable Comparable<Integer>> {
                T get();
              }

              static void takesObject(Object value) {}

              static void superBounded(Node<? super Integer> node) {
                takesObject(node.get());
              }

              static void nullableSuperBounded(NullableNode<? super Integer> node) {
                // BUG: Diagnostic contains: passing @Nullable parameter 'node.get()'
                takesObject(node.get());
              }
            }
            """)
        .doTest();
  }

  @Test
  public void issue1991WildcardReceiversWithWildcardHandlingDisabled() {
    makeTestHelperWithArgs(
            List.of(
                "-XepOpt:NullAway:OnlyNullMarked=true",
                JSpecifyJavacConfig.JSPECIFY_MODE_FLAG,
                JSpecifyJavacConfig.ADD_TYPE_ANNOTATIONS_FLAG))
        .addSourceLines(
            "Test.java",
            """
            import java.util.ArrayList;
            import java.util.List;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;

            @NullMarked
            class Test {
              interface Node<T extends Comparable<Integer>> {
                T get();
              }

              interface NullableNode<T extends @Nullable Comparable<Integer>> {
                T get();
              }

              interface ListNode<T extends List<@Nullable String>> {
                T get();
              }

              static void takesObject(Object value) {}

              static void takesList(List<String> value) {}

              static void superBounded(Node<? super Integer> node) {
                takesObject(node.get());
              }

              static void extendsBounded(Node<? extends Integer> node) {
                takesObject(node.get());
              }

              static void unbounded(Node<?> node) {
                takesObject(node.get());
              }

              static void nullableSuperBounded(NullableNode<? super Integer> node) {
                // without wildcard handling, no read through a wildcard of NullableNode is
                // reported as nullable
                takesObject(node.get());
              }

              static void superBoundedNullableElements(ListNode<? super ArrayList<String>> node) {
                // BUG: Diagnostic contains: incompatible nullability in type argument for E of List: source has @Nullable String where target requires String
                takesList(node.get());
              }
            }
            """)
        .doTest();
  }

  @Test
  public void nullableTypeParameterEnhancedForLoopWithWildcardHandlingDisabled() {
    makeTestHelperWithArgs(
            List.of(
                "-XepOpt:NullAway:OnlyNullMarked=true",
                JSpecifyJavacConfig.JSPECIFY_MODE_FLAG,
                JSpecifyJavacConfig.ADD_TYPE_ANNOTATIONS_FLAG))
        .addSourceLines(
            "Repro.java",
            """
            import java.util.Collection;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;

            @NullMarked
            class Repro<E extends @Nullable Object> {

              boolean add(E element) {
                return false;
              }

              boolean addAll(Collection<? extends E> elements) {
                boolean changed = false;
                for (E element : elements) {
                  if (add(element)) {
                    changed = true;
                  }
                }
                return changed;
              }
            }
            """)
        .doTest();
  }

  private CompilationTestHelper makeHelper() {
    return makeTestHelperWithArgs(
        JSpecifyJavacConfig.withJSpecifyModeArgs(
            Arrays.asList("-XepOpt:NullAway:OnlyNullMarked=true")));
  }

  /** Creates a helper with HandleWildcardGenerics on and the rest of JSpecifyExperimental off. */
  private CompilationTestHelper makeHelperWithoutJSpecifyExperimental() {
    return makeTestHelperWithArgs(
        List.of(
            "-XepOpt:NullAway:OnlyNullMarked=true",
            JSpecifyJavacConfig.JSPECIFY_MODE_FLAG,
            JSpecifyJavacConfig.ADD_TYPE_ANNOTATIONS_FLAG,
            "-XepOpt:NullAway:HandleWildcardGenerics=true"));
  }

  @Test
  public void aTypeVariableIsJudgedByItsBoundAgainstAConcreteWildcardRequirement() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.List;
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Box<E extends @Nullable Object> {}
              static void takeNonNull(Box<? extends Object> b) {}
              static void takeNullable(Box<? extends @Nullable Object> b) {}
              static void takeAny(Box<?> b) {}
              static void takeNonNullList(List<? extends Object> l) {}
              static <T extends @Nullable Object> void nullableBoundIntoNonNull(Box<T> b) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has T where target requires Object
                takeNonNull(b);
              }
              static <T> void nonNullBoundIntoNonNull(Box<T> b) {
                takeNonNull(b);
              }
              static <T extends @Nullable Object> void nullableBoundIntoNullable(Box<T> b) {
                takeNullable(b);
              }
              static <T extends @Nullable Object> void nullableBoundIntoUnbounded(Box<T> b) {
                takeAny(b);
              }
              static class NonNullParameter<X> {}
              static void takeAnyNonNullParameter(NonNullParameter<?> b) {}
              static void takeNonNullOfNonNullParameter(NonNullParameter<? extends Object> b) {}
              static void takeExplicitlyNonNullOfNonNullParameter(
                  NonNullParameter<? extends @NonNull Object> b) {}
              // NonNullParameter<T> is not a well-formed type here, which is a check of its own (#1946)
              static <T extends @Nullable Object> void nullableBoundIntoUnboundedNonNullParameter(
                  NonNullParameter<T> b) {
                takeAnyNonNullParameter(b);
              }
              static <T extends @Nullable Object> void nullableBoundIntoNonNullParameterBound(
                  NonNullParameter<T> b) {
                takeNonNullOfNonNullParameter(b);
                takeExplicitlyNonNullOfNonNullParameter(b);
              }
              static <T> void nullableUseIntoNonNullParameterBound(
                  NonNullParameter<? extends @Nullable T> b) {
                // BUG: Diagnostic contains: source has @Nullable T where target requires Object
                takeNonNullOfNonNullParameter(b);
              }
              static <T extends @Nullable Object> void nullableBoundIntoUnannotatedNonNullRequirement(
                  List<T> l) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of List: source has T where target requires Object
                takeNonNullList(l);
              }
              static <T extends @Nullable Object> boolean nullableBoundIntoClassOfAnything(
                  Class<?> other, Class<T> type) {
                return other.isAssignableFrom(type);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void nullnessWrittenOnATypeVariableUseOverridesItsBound() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Box<E extends @Nullable Object> {}
              static void takeNonNull(Box<? extends Object> b) {}
              static void takeNullable(Box<? extends @Nullable Object> b) {}
              static <T> void nullableUseIntoNonNull(Box<@Nullable T> b) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has @Nullable T where target requires Object
                takeNonNull(b);
              }
              static <T> void nullableUseIntoNullable(Box<@Nullable T> b) {
                takeNullable(b);
              }
              static <T extends @Nullable Object> void nonNullUseIntoNonNull(Box<@NonNull T> b) {
                takeNonNull(b);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aBoundReachedThroughAnotherVariableOrAWildcardDecidesAgainstAConcreteRequirement() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Box<E extends @Nullable Object> {}
              static void takeNonNull(Box<? extends Object> b) {}
              static <T extends @Nullable Object, S extends T> void variableOverNullableBound(
                  Box<S> b) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has S where target requires Object
                takeNonNull(b);
              }
              static <T, S extends T> void variableOverNonNullBound(Box<S> b) {
                takeNonNull(b);
              }
              static <T extends @Nullable Object, S extends @NonNull T>
                  void nonNullVariableOverNullableBound(Box<S> b) {
                takeNonNull(b);
              }
              static <T extends @Nullable Object> void wildcardOverNullableBound(Box<? extends T> b) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has T where target requires Object
                takeNonNull(b);
              }
              static <T> void wildcardOverNonNullBound(Box<? extends T> b) {
                takeNonNull(b);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aTypeVariableDeclaredInUnannotatedCodeAdmitsNullOnlyWhenItsBoundSaysSo() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.NullUnmarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Box<E extends @Nullable Object> {}
              static void takeNonNull(Box<? extends Object> b) {}
              @NullUnmarked
              static class Unannotated<T> {
                @NullMarked
                void unannotatedDeclarationIntoNonNull(Box<T> b) {
                  takeNonNull(b);
                }
                @NullMarked
                <U extends T> void variableOverADefaultBound(Box<U> b) {
                  takeNonNull(b);
                }
              }
              @NullUnmarked
              static class UnannotatedNullableBound<T extends @Nullable Object> {
                @NullMarked
                void explicitNullableBoundIntoNonNull(Box<T> b) {
                  // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has T where target requires Object
                  takeNonNull(b);
                }
                @NullMarked
                <U extends T> void variableOverAnExplicitNullableBound(Box<U> b) {
                  // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has U where target requires Object
                  takeNonNull(b);
                }
              }
              static class Annotated<T> {
                void annotatedDeclarationIntoNonNull(Box<T> b) {
                  takeNonNull(b);
                }
              }
              @NullUnmarked
              static class UnannotatedNonNullBound<T extends @NonNull Object> {
                @NullMarked
                void explicitNonNullBoundIntoNonNull(Box<T> b) {
                  takeNonNull(b);
                }
                @NullMarked
                <U extends T> void variableOverAnExplicitNonNullBound(Box<U> b) {
                  takeNonNull(b);
                }
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aTypeVariableIsJudgedByItsBoundAgainstAWildcardWithALowerBound() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Box<E extends @Nullable Object> {
                void set(E e) {}
              }
              static class NullableBound<T extends @Nullable Object> {
                void takeSuperT(Box<? super T> b, T t) {
                  b.set(t);
                }
                void nonNullArgument(Box<Object> b, T t) {
                  // BUG: Diagnostic contains: incompatible nullability in wildcard lower bound for E of Box: source has Object where target requires a supertype of T
                  takeSuperT(b, t);
                }
                void nonNullLowerBound(Box<? super Object> b, T t) {
                  // BUG: Diagnostic contains: incompatible nullability in wildcard lower bound for E of Box: source has Object where target requires a supertype of T
                  takeSuperT(b, t);
                }
                void sameVariable(Box<T> b, T t) {
                  takeSuperT(b, t);
                }
                void nullableUse(Box<@Nullable T> b, T t) {
                  takeSuperT(b, t);
                }
                void nullableArgument(Box<@Nullable Object> b, T t) {
                  takeSuperT(b, t);
                }
              }
              static class NonNullBound<T> {
                void takeSuperT(Box<? super T> b, T t) {
                  b.set(t);
                }
                void nonNullArgument(Box<Object> b, T t) {
                  takeSuperT(b, t);
                }
                void nonNullLowerBound(Box<? super Object> b, T t) {
                  takeSuperT(b, t);
                }
              }
            }
            """)
        .doTest();
  }

  @Test
  public void theTypeArgumentsOfATypeVariableBoundAreComparedAgainstAConcreteRequirement() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.List;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Box<E extends @Nullable Object> {}
              static void takeNonNullElements(Box<? extends List<String>> b) {}
              static <S extends List<@Nullable String>> void nullableElements(Box<S> b) {
                // BUG: Diagnostic contains: incompatible nullability in nested type argument for E of List: source has @Nullable String where target requires String
                takeNonNullElements(b);
              }
              static <S extends List<String>> void nonNullElements(Box<S> b) {
                takeNonNullElements(b);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void anIntersectionAdmitsNullOnlyWhereEveryElementDoes() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.io.Serializable;
            import java.util.List;
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.NullUnmarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Box<E extends @Nullable Object> {}
              static void takeNonNull(Box<? extends Object> b) {}
              static <T extends @Nullable Object & @Nullable Serializable> void everyElementNullable(
                  Box<T> b) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has T where target requires Object
                takeNonNull(b);
              }
              static <T extends @Nullable Object & Serializable> void oneElementNonNull(Box<T> b) {
                takeNonNull(b);
              }
              static void takeNonNullList(List<? extends Object> l) {}
              static void leastUpperBound(boolean c, List<Integer> integers, List<String> strings) {
                var either = c ? integers : strings;
                takeNonNullList(either);
              }
              @NullUnmarked
              static class Unannotated {
                @NullMarked
                static <T extends @Nullable Object & @Nullable Serializable> void everyElementNullable(
                    Box<T> b) {
                  // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has T where target requires Object
                  takeNonNull(b);
                }
                @NullMarked
                static <T extends @Nullable Object & @NonNull Serializable> void oneElementNonNull(
                    Box<T> b) {
                  takeNonNull(b);
                }
                @NullMarked
                static <T extends @Nullable Object & Serializable> void oneElementBare(Box<T> b) {
                  takeNonNull(b);
                }
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aTypeVariableIsJudgedByItsBoundChainAgainstAWildcardBoundedByATypeVariable() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.NullUnmarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Box<E extends @Nullable Object> {}
              static class NullableBound<T extends @Nullable Object> {
                void takeExtendsT(Box<? extends T> b) {}
                Box<? extends T> sameVariable(Box<T> b) {
                  return b;
                }
                <S extends T> void variableThatExtendsIt(Box<S> b) {
                  takeExtendsT(b);
                }
                void nullableUse(Box<@Nullable T> b) {
                  // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has @Nullable T where target requires T
                  takeExtendsT(b);
                }
                <S extends @Nullable T> void variableThatAdmitsNullBeyondIt(Box<S> b) {
                  // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has S where target requires T
                  takeExtendsT(b);
                }
                <S extends @Nullable T, R extends S> void variableReachingItThroughANullableLink(
                    Box<R> b) {
                  // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has R where target requires T
                  takeExtendsT(b);
                }
                <S extends @NonNull T> void variableReachingItThroughANonNullLink(Box<S> b) {
                  takeExtendsT(b);
                }
                <S extends @Nullable T> void nonNullUseOfAVariableThatAdmitsNull(Box<@NonNull S> b) {
                  takeExtendsT(b);
                }
                <S extends @NonNull T, R extends @Nullable S> void nullableLinkAboveANonNullLink(
                    Box<R> b) {
                  // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has R where target requires T
                  takeExtendsT(b);
                }
                void takeExtendsNullableT(Box<? extends @Nullable T> b) {}
                void nullableUseIntoNullableProjection(Box<@Nullable T> b) {
                  takeExtendsNullableT(b);
                }
                @NullUnmarked
                class Unannotated<S extends T> {
                  @NullMarked
                  void variableDeclaredInUnannotatedCode(Box<S> b) {
                    takeExtendsT(b);
                  }
                }
                @NullUnmarked
                class UnannotatedNullableLink<S extends @Nullable T> {
                  @NullMarked
                  void explicitNullableLinkDeclaredInUnannotatedCode(Box<S> b) {
                    // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has S where target requires T
                    takeExtendsT(b);
                  }
                }
                @NullUnmarked
                class UnannotatedNonNullLink<S extends @NonNull T> {
                  @NullMarked
                  void explicitNonNullLinkDeclaredInUnannotatedCode(Box<S> b) {
                    takeExtendsT(b);
                  }
                }
              }
              static class NonNullBound<T> {
                void takeExtendsT(Box<? extends T> b) {}
                <S extends @Nullable T> void variableThatAdmitsNull(Box<S> b) {
                  // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has S where target requires T
                  takeExtendsT(b);
                }
                <S extends T> void variableThatAdmitsNoNull(Box<S> b) {
                  takeExtendsT(b);
                }
                <S extends @NonNull T, R extends @Nullable S> void nullableLinkAboveANonNullLink(
                    Box<R> b) {
                  // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has R where target requires T
                  takeExtendsT(b);
                }
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aTypeVariableThatMayBeNullFailsANonNullProjectionOfATypeVariable() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.NullUnmarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Box<E extends @Nullable Object> {}
              static class NullableBound<T extends @Nullable Object> {
                void takeExtendsNonNullT(Box<? extends @NonNull T> b) {}
                void bareUse(Box<T> b) {
                  // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has T where target requires @NonNull T
                  takeExtendsNonNullT(b);
                }
                void wildcardUse(Box<? extends T> b) {
                  // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has T where target requires @NonNull T
                  takeExtendsNonNullT(b);
                }
              }
              static class NonNullBound<T> {
                void takeExtendsNonNullT(Box<? extends @NonNull T> b) {}
                void bareUse(Box<T> b) {
                  takeExtendsNonNullT(b);
                }
              }
              @NullUnmarked
              static class UnannotatedDefaultBound<T> {
                @NullMarked
                Box<? extends @NonNull T> bareUse(Box<T> b) {
                  return b;
                }
              }
              @NullUnmarked
              static class UnannotatedNullableBound<T extends @Nullable Object> {
                @NullMarked
                Box<? extends @NonNull T> bareUse(Box<T> b) {
                  // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has T where target requires @NonNull T
                  return b;
                }
              }
              @NullUnmarked
              static class UnannotatedNonNullBound<T extends @NonNull Object> {
                @NullMarked
                Box<? extends @NonNull T> bareUse(Box<T> b) {
                  return b;
                }
              }
            }
            """)
        .doTest();
  }

  /**
   * Taken from Caffeine's {@code CacheLoader.asyncReload}: {@code CompletableFuture.supplyAsync}
   * infers {@code CompletableFuture<V>} against {@code CompletableFuture<? extends V>}.
   */
  @Test
  public void aTypeVariableMeetsAWildcardBoundedByThatSameTypeVariableUnderInference() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.concurrent.CompletableFuture;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            interface Test<V extends @Nullable Object> {
              V load();
              CompletableFuture<V> loadFuture();
              default CompletableFuture<? extends V> asyncLoad() {
                return CompletableFuture.supplyAsync(() -> load());
              }
              default CompletableFuture<? extends Object> nonNullFuture() {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for T of CompletableFuture: source has V where target requires Object
                return loadFuture();
              }
            }
            """)
        .doTest();
  }

  @Test
  public void anInferredTypeArgumentMeetsAWildcardBoundedByTheSameTypeVariable() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.ArrayList;
            import java.util.Collection;
            import java.util.Collections;
            import java.util.HashSet;
            import java.util.List;
            import java.util.Set;
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              static <E extends @Nullable Object> List<E> copyOf(Collection<? extends E> c) {
                throw new UnsupportedOperationException();
              }
              static <E extends @Nullable Object> List<E> copyNonNull(
                  Collection<? extends @NonNull E> c) {
                throw new UnsupportedOperationException();
              }
              void genericMethod(List<T> in) {
                List<T> copy = copyOf(in);
              }
              void writtenNonNullProjection(List<T> in) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Collection: source has T where target requires @NonNull T
                List<T> copy = copyNonNull(in);
              }
              void diamond(List<T> in) {
                Set<T> set = new HashSet<>(in);
              }
              static <U extends @Nullable Object> void methodTypeVariable(List<U> in) {
                List<U> copy = new ArrayList<>(in);
                List<? extends @Nullable Object> view = Collections.unmodifiableList(in);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void inferenceAddsNoReportAgainstAConcreteWildcard() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.List;
            import java.util.Map;
            import java.util.concurrent.CompletableFuture;
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<V extends @Nullable Object> {
              static class Box<E extends @Nullable Object> {
                Box(E e) {}
              }
              static <U extends @Nullable Object> U id(U u) {
                return u;
              }
              static <U extends @Nullable Object> void takeWithValue(U u, Box<? extends U> b) {}
              List<? extends @NonNull V> nonNullElements() {
                throw new UnsupportedOperationException();
              }
              Map<String, ? extends @NonNull V> nonNullValues() {
                throw new UnsupportedOperationException();
              }
              List<V> elements() {
                throw new UnsupportedOperationException();
              }
              List<? extends Object> captureThroughGenericMethod() {
                return id(nonNullElements());
              }
              List<? extends Object> noCaptureThroughGenericMethod() {
                // not reported, a known false negative: inference drops the annotations that would
                // tell List<V> from List<@NonNull V> (#1585, #2195)
                return id(elements());
              }
              Box<? extends List<? extends Object>> captureThroughDiamond() {
                return new Box<>(nonNullElements());
              }
              CompletableFuture<? extends Map<String, ? extends Object>> captureThroughLambda() {
                return CompletableFuture.supplyAsync(() -> nonNullValues());
              }
              static <T extends @Nullable Object> void boundInferredFromAnotherArgument(Box<T> b) {
                takeWithValue("x", b);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void anInferenceVariableFixedByTheTargetExcludesNullAndOneLeftToTheArgumentDoesNot() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.ArrayList;
            import java.util.List;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Box<E extends @Nullable Object> {}
              static <U extends @Nullable Object> Box<U> idBox(Box<U> b) {
                return b;
              }
              static <T extends @Nullable Object> void variableFixedByAWildcardTarget(Box<T> b) {
                // not reported, a known false negative (#1945): the target fixes U as non-null, which
                // makes the parameter type Box<@NonNull T>, and the comparison of a Box<T> with it
                // rejects only a @Nullable annotation
                Box<? extends Object> x = idBox(b);
              }
              static <U extends @Nullable Object> U first(Box<? extends U> b) {
                throw new UnsupportedOperationException();
              }
              static <T extends @Nullable Object> Object variableFixedByTheReturnTarget(Box<T> b) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has T where target requires @NonNull T
                return first(b);
              }
              static <T extends @Nullable Object> void variableLeftToTheArgumentThenDereferenced(
                  Box<T> b) {
                first(b).toString();
              }
              static <T extends @Nullable Object> void variableFixedByTheTarget(List<T> in) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Collection: source has T where target requires Object
                List<Object> copy = new ArrayList<>(in);
              }
              static <T extends @Nullable Object> void variableLeftToTheArgument(List<T> in) {
                List<T> copy = new ArrayList<>(in);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void anInferenceResultFixedNonNullKeepsNullOutOfALowerBound() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              static class Box<E extends @Nullable Object> {
                E e;
                Box(E e) { this.e = e; }
                void set(E e) { this.e = e; }
                E get() { return e; }
              }
              static <E extends @Nullable Object> Box<E> id(Box<E> box) {
                return box;
              }
              static <E extends @Nullable Object> Box<E> wrap(E e) {
                return new Box<>(e);
              }
              static void leastSolutionOfANonNullArgument() {
                var inferred = wrap(new Object());
                // BUG: Diagnostic contains: incompatible nullability in wildcard lower bound for E of Box: source has Object where target requires a supertype of @Nullable String
                Box<? super @Nullable String> sink = inferred;
                sink.set(null);
                inferred.get().toString();
              }
              static void fixedByTheArgument(Box<Object> original) {
                var inferred = id(original);
                // BUG: Diagnostic contains: incompatible nullability in wildcard lower bound for E of Box: source has Object where target requires a supertype of @Nullable String
                Box<? super @Nullable String> sink = inferred;
                sink.set(null);
                original.get().toString();
              }
              void fixedByAProjection(Box<@NonNull T> original) {
                var inferred = id(original);
                // BUG: Diagnostic contains: incompatible nullability in wildcard lower bound for E of Box: source has @NonNull T where target requires a supertype of @Nullable T
                Box<? super @Nullable T> sink = inferred;
              }
            }
            """)
        .doTest();
  }

  /**
   * Where javac infers a type argument as a type variable in scope, as {@code E := T} in {@code var
   * inferred = id(original)}, the result stays {@code Box<T>}. {@code T} can be {@code Object}, so
   * a sink that takes null, {@code Box<? super @Nullable T>}, does not accept it.
   */
  @Test
  public void anInferenceResultLeftToATypeVariableIsJudgedAsThatTypeVariable() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.ArrayList;
            import java.util.List;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              static class Box<E extends @Nullable Object> {
                void set(E e) {}
              }
              static <E extends @Nullable Object> Box<E> id(Box<E> box) {
                return box;
              }
              static <E extends @Nullable Object> Box<Box<E>> nest(Box<E> box) {
                throw new UnsupportedOperationException();
              }
              void intoTheSameTypeVariable(Box<T> original) {
                var inferred = id(original);
                Box<? super T> sink = inferred;
                Box<? extends @Nullable Object> source = inferred;
              }
              void intoANullableLowerBound(Box<T> original) {
                var inferred = id(original);
                // BUG: Diagnostic contains: incompatible nullability in wildcard lower bound for E of Box: source has T where target requires a supertype of @Nullable T
                Box<? super @Nullable T> sink = inferred;
                sink.set(null);
              }
              void intoANonNullUpperBound(Box<T> original) {
                var inferred = id(original);
                // not reported, a known false negative: inference drops the annotations that would
                // tell Box<T> from Box<@NonNull T> (#1585, #2195)
                Box<? extends Object> source = inferred;
              }
              void throughADiamond(List<T> original) {
                var inferred = new ArrayList<>(original);
                List<? super T> sink = inferred;
                // BUG: Diagnostic contains: incompatible nullability in wildcard lower bound for E of List: source has T where target requires a supertype of @Nullable T
                List<? super @Nullable T> nullableSink = inferred;
              }
              void inANestedTypeArgument(Box<T> original) {
                var inferred = nest(original);
                Box<? extends Box<? super T>> sink = inferred;
                // BUG: Diagnostic contains: incompatible nullability in nested wildcard lower bound for E of Box: source has T where target requires a supertype of @Nullable T
                Box<? extends Box<? super @Nullable T>> nullableSink = inferred;
              }
              void ofACapturedWildcard(Box<? super @Nullable String> original) {
                var inferred = id(original);
                Box<? super @Nullable String> sink = inferred;
              }
            }
            """)
        .doTest();
  }

  /**
   * Where javac inferred a class type, such as {@code Object} for the least upper bound of {@code
   * T} and {@code String}, an inference variable that a {@code T} whose bound admits null reached
   * is {@code @Nullable}: no other nullness of {@code Object} holds a null {@code T}. Every reader
   * of the result sees the same {@code @Nullable}, so a list that accepts a null through {@code
   * sink} also reports the null read back from it. Where javac inferred {@code T} itself, the
   * result is {@code T} and is dereferenced without a report, as {@code t} is (#1727). A
   * {@code @NonNull} written on the variable's use keeps that use non-null.
   */
  @Test
  public void anInferenceResultInferredAsAClassTypeHoldsTheNullOfTheTypeVariable() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.List;
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              static <E extends @Nullable Object> List<E> of(E a, E b) {
                throw new UnsupportedOperationException();
              }
              static <U extends @Nullable Object> U pick(U a, U b) {
                return a;
              }
              static <U extends @Nullable Object> @NonNull U pickNonNull(U a, U b) {
                throw new UnsupportedOperationException();
              }
              static <U extends @Nullable Object> List<@NonNull U> ofNonNull(U a, U b) {
                throw new UnsupportedOperationException();
              }
              static void takeObjects(List<Object> objects) {}
              void throughALocal(T t) {
                var inferred = of(t, "x");
                List<? super @Nullable Object> sink = inferred;
                sink.add(null);
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of List: source has @Nullable Object where target requires Object
                List<? extends Object> source = inferred;
                // BUG: Diagnostic contains: dereferenced expression 'inferred.get(0)' is @Nullable
                inferred.get(0).toString();
                // BUG: Diagnostic contains: incompatible nullability in type argument for E of List: source has @Nullable Object where target requires Object
                takeObjects(inferred);
              }
              void throughTheCall(T t) {
                List<? super @Nullable Object> sink = of(t, "x");
                // BUG: Diagnostic contains: dereferenced expression 'pick(t, "x")' is @Nullable
                pick(t, "x").toString();
                // BUG: Diagnostic contains: dereferenced expression 'of(t, "x").get(0)' is @Nullable
                of(t, "x").get(0).toString();
              }
              void explicitlyNonNull(T t) {
                pickNonNull(t, "x").toString();
                ofNonNull(t, "x").get(0).toString();
              }
              void inferredAsTheTypeVariable(T t) {
                pick(t, t).toString();
              }
            }
            """)
        .doTest();
  }

  /**
   * The {@code @Nullable} inferred for a class-type result reaches a lambda parameter, an
   * enhanced-for variable, and the receiver of a call on the result, which read the inferred type
   * rather than the call's return nullness.
   */
  @Test
  public void aClassTypeResultIsNullableInLambdasLoopsAndReceivers() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.List;
            import java.util.function.Consumer;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              static class Box<E extends @Nullable Object> {
                E get() {
                  throw new UnsupportedOperationException();
                }
              }
              static <E extends @Nullable Object> List<E> of(E a, E b) {
                throw new UnsupportedOperationException();
              }
              static <U extends @Nullable Object> U pick(U a, U b) {
                return a;
              }
              static <E extends @Nullable Object> Box<E> wrap(E e) {
                throw new UnsupportedOperationException();
              }
              static <U extends @Nullable Object> void with(U a, U b, Consumer<U> c) {}
              void lambdaParameter(T t) {
                with(t, "x", u -> {
                  // BUG: Diagnostic contains: dereferenced expression 'u' is @Nullable
                  u.toString();
                });
              }
              void loopVariable(T t) {
                for (Object o : of(t, "x")) {
                  // BUG: Diagnostic contains: dereferenced expression 'o' is @Nullable
                  o.hashCode();
                }
              }
              void receiver(T t) {
                // BUG: Diagnostic contains: dereferenced expression 'wrap(pick(t, "x")).get()' is @Nullable
                wrap(pick(t, "x")).get().toString();
              }
            }
            """)
        .doTest();
  }

  /**
   * The {@code @Nullable} inferred for a class-type result reaches a wildcard in the result type
   * and a wildcard that a member of a diamond's class returns, where javac's type carries a capture
   * or a wildcard bound that the inferred nullness has to be copied into.
   */
  @Test
  public void aClassTypeResultIsNullableInsideAWildcard() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              static class Box<E extends @Nullable Object> {
                Box(E a, E b) {}
                Box<? extends E> self() {
                  throw new UnsupportedOperationException();
                }
                Box<? super E> sink() {
                  throw new UnsupportedOperationException();
                }
                E get() {
                  throw new UnsupportedOperationException();
                }
                void set(E e) {}
              }
              static <U extends @Nullable Object> Box<? extends U> wrap(U a, U b) {
                throw new UnsupportedOperationException();
              }
              static <U extends @Nullable Object> Box<? super U> sinkOf(U a, U b) {
                throw new UnsupportedOperationException();
              }
              void f(T t) {
                // BUG: Diagnostic contains: dereferenced expression 'wrap(t, "x").get()' is @Nullable
                wrap(t, "x").get().toString();
                sinkOf(t, "x").set(null);
                var box = new Box<>(t, "x");
                // BUG: Diagnostic contains: dereferenced expression 'box.self().get()' is @Nullable
                box.self().get().toString();
                box.sink().set(null);
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has @Nullable Object where target requires Object
                Box<? extends Object> nonNull = box.self();
              }
            }
            """)
        .doTest();
  }

  /**
   * A class-type result is {@code @Nullable} only where the bound of the type variable that reached
   * it and the bound of the inference variable itself are explicitly nullable, directly or through
   * another type variable. Elsewhere it is non-null, the least solution: a type variable from
   * unannotated code and an unannotated callee are read optimistically, and a {@code @NonNull}
   * written in unannotated code still excludes null.
   */
  @Test
  public void aClassTypeResultIsNullableOnlyThroughExplicitlyNullableBounds() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.List;
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.NullUnmarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static <E extends @Nullable Object> List<E> of(E a, E b) {
                throw new UnsupportedOperationException();
              }
              static <E extends F, F extends @Nullable Object> List<E> ofThroughAVariable(E a, E b) {
                throw new UnsupportedOperationException();
              }
              static <E extends F, F> List<E> ofThroughANonNullVariable(E a, E b) {
                throw new UnsupportedOperationException();
              }
              static <U extends @Nullable Object> U pick(U a, U b) {
                return a;
              }
              static <E> List<E> nonNullOf(E a, E b) {
                throw new UnsupportedOperationException();
              }
              @NullUnmarked
              static class Lib {
                static <E> List<E> unannotatedOf(E a, E b) {
                  throw new UnsupportedOperationException();
                }
                static <E extends @NonNull Object> List<E> nonNullOf(E a, E b) {
                  throw new UnsupportedOperationException();
                }
              }
              static <T extends @Nullable Object> void boundNullableThroughAVariable(T t) {
                // BUG: Diagnostic contains: dereferenced expression 'ofThroughAVariable(t, "x").get(0)' is @Nullable
                ofThroughAVariable(t, "x").get(0).toString();
              }
              static <R, T extends @Nullable R> void inferredTypeVariableWhoseBoundExcludesNull(
                  T t, R r) {
                // BUG: Diagnostic contains: dereferenced expression 'pick(t, r)' is @Nullable
                pick(t, r).toString();
              }
              static <R extends @Nullable Object, T extends R> void inferredTypeVariableWhoseBoundAdmitsNull(
                  T t, R r) {
                // a false negative: R takes no synthetic annotation, and dataflow reads it as non-null (#1727)
                pick(t, r).toString();
              }
              static <T extends @Nullable Object> void boundNonNullThroughAVariable(T t) {
                ofThroughANonNullVariable(t, "x").get(0).toString();
              }
              static <T extends @Nullable Object> void ownBoundExcludesNull(T t) {
                nonNullOf(t, "x").get(0).toString();
              }
              static <T extends @Nullable Object> void unannotatedCallee(T t) {
                Lib.unannotatedOf(t, "x").get(0).toString();
                var inferred = Lib.nonNullOf(t, "x");
                inferred.get(0).toString();
                // BUG: Diagnostic contains: incompatible nullability in wildcard lower bound for E of List: source has Object where target requires a supertype of @Nullable Object
                List<? super @Nullable Object> sink = inferred;
              }
              @NullUnmarked
              static class Unmarked<T> {
                @NullMarked
                void unannotatedTypeVariable(T t) {
                  var inferred = of(t, "x");
                  inferred.get(0).toString();
                  // BUG: Diagnostic contains: incompatible nullability in wildcard lower bound for E of List: source has Object where target requires a supertype of @Nullable Object
                  List<? super @Nullable Object> sink = inferred;
                }
                @NullMarked
                <N extends @Nullable Object> void nullableBoundInsideUnannotatedOutside(N n, T t) {
                  // BUG: Diagnostic contains: dereferenced expression 'pick(pick(n, "x"), t)' is @Nullable
                  pick(pick(n, "x"), t).toString();
                }
                @NullMarked
                <N extends @Nullable Object> void unannotatedInsideNullableBoundOutside(N n, T t) {
                  // BUG: Diagnostic contains: dereferenced expression 'pick(pick(t, "x"), n)' is @Nullable
                  pick(pick(t, "x"), n).toString();
                }
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aNullableTypeVariableFlowsThroughADeclaredBoundToAnotherInferenceVariable() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.List;
            import java.util.function.Function;
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              static <R extends @Nullable Object> R direct(R a, R b) {
                return a;
              }
              static <R extends @Nullable Object, U extends R> R viaBound(U a, U b) {
                return a;
              }
              static <R extends @Nullable Object, U extends R> R viaBoundOne(U a) {
                return a;
              }
              static <Q extends @Nullable Object, R extends Q, U extends R> Q deep(U a, U b) {
                return a;
              }
              static <R extends @Nullable Object, U extends @Nullable R> R viaNullableBound(U a) {
                throw new UnsupportedOperationException();
              }
              static <R, U extends R> R viaNonNullBound(U a) {
                return a;
              }
              static <R extends @Nullable Object, U extends R> U viaBoundReturningU(U a, R r) {
                return a;
              }
              void sameVariable(T t) {
                // BUG: Diagnostic contains: dereferenced expression 'direct(t, "x")' is @Nullable
                direct(t, "x").hashCode();
              }
              void throughABound(T t) {
                // BUG: Diagnostic contains: dereferenced expression 'viaBound(t, "x")' is @Nullable
                viaBound(t, "x").hashCode();
              }
              static <R extends @Nullable Object> R directOne(R a) {
                return a;
              }
              void inferredAsTheTypeVariable(T t) {
                // false negatives: javac infers T for R, and dataflow reads T as non-null (#1727)
                directOne(t).hashCode();
                viaBoundOne(t).hashCode();
              }
              void throughAChainOfBounds(T t) {
                // BUG: Diagnostic contains: dereferenced expression 'deep(t, "x")' is @Nullable
                deep(t, "x").hashCode();
              }
              void explicitNullThroughABound() {
                // BUG: Diagnostic contains: dereferenced expression 'viaBoundOne(null)' is @Nullable
                viaBoundOne(null).hashCode();
              }
              void explicitNullThroughANullableBound() {
                viaNullableBound(null).hashCode();
              }
              void explicitNullThroughANonNullBound() {
                // BUG: Diagnostic contains: passing @Nullable parameter
                viaNonNullBound(null).hashCode();
              }
              Object throughABoundIntoANonNullTarget() {
                // BUG: Diagnostic contains: inference failure: type variable U constrained to be both @NonNull and @Nullable
                return viaBoundOne(null);
              }
              void notUpward(T t) {
                viaBoundReturningU("x", t).hashCode();
              }
              static <R extends @Nullable Object, U extends R> R fromNonNull(U u, List<U> v) {
                return u;
              }
              void throughABoundFromAVariableFixedNonNull(T t, List<Object> v) {
                // a null t still reaches R: passing t where U is @NonNull Object is not reported (#1727)
                // BUG: Diagnostic contains: dereferenced expression 'fromNonNull(t, v)' is @Nullable
                fromNonNull(t, v).hashCode();
              }
              static <U extends @Nullable Object, R extends @Nullable Object> R map(
                  U u, List<U> v, Function<U, R> f) {
                return f.apply(u);
              }
              void throughALambdaFromAVariableFixedNonNull(T t, List<Object> v) {
                // BUG: Diagnostic contains: dereferenced expression 'map(t, v, x -> x)' is @Nullable
                map(t, v, x -> x).hashCode();
              }
              static <R, U extends R, V extends @Nullable Object> V throughNonNullBound(
                  U a, U b, Function<R, V> f) {
                return f.apply(a);
              }
              static <R, V extends @Nullable Object> V directNonNullBound(
                  R a, R b, Function<R, V> f) {
                return f.apply(a);
              }
              void throughAVariableWhoseBoundExcludesNull(T t) {
                // BUG: Diagnostic contains: dereferenced expression 'directNonNullBound(t, "x", x -> x)' is @Nullable
                directNonNullBound(t, "x", x -> x).hashCode();
                // BUG: Diagnostic contains: dereferenced expression 'throughNonNullBound(t, "x", x -> x)' is @Nullable
                throughNonNullBound(t, "x", x -> x).hashCode();
              }
              static <R extends @Nullable Object, U extends @NonNull R> R viaNonNullAnnotatedBound(U a) {
                return a;
              }
              Object explicitNullThroughANonNullAnnotatedBound() {
                // BUG: Diagnostic contains: passing @Nullable parameter 'null'
                return viaNonNullAnnotatedBound(null);
              }
              static <R extends @Nullable Object, U extends @NonNull R> R viaNonNullAnnotatedBoundOfTwo(
                  U a, U b) {
                return a;
              }
              void throughANonNullAnnotatedBound(T t) {
                viaNonNullAnnotatedBoundOfTwo(t, "x").hashCode();
              }
              static <R extends @Nullable Object, U extends List<? extends R>> R nestedBound(
                  U u, R r) {
                throw new UnsupportedOperationException();
              }
              static <R extends @Nullable Object> R nestedArgument(List<? extends R> l, R r) {
                throw new UnsupportedOperationException();
              }
              void throughABoundThatNestsTheVariable(List<T> l) {
                // BUG: Diagnostic contains: dereferenced expression 'nestedArgument(l, "x")' is @Nullable
                nestedArgument(l, "x").hashCode();
                // a false negative: inference takes no constraint from a bound that nests R (#2192)
                nestedBound(l, "x").hashCode();
              }
              Object throughAnUnmarkedBound() {
                // inference reads no U <: R where U is declared in unannotated code
                return Legacy.choose("fallback", null);
              }
            }
            """)
        .addSourceLines(
            "ModeledDeclaredBound.java",
            """
            package com.uber;
            import org.jspecify.annotations.NullMarked;
            @NullMarked
            class ModeledDeclaredBound {
              // The test library model makes the bound of U nullable, so inference reads no U <: R.
              static <R, U extends R> R choose(R r, U u) {
                return r;
              }
              Object throughAModeledBound() {
                return choose("fallback", null);
              }
            }
            """)
        .addSourceLines(
            "Legacy.java",
            """
            import org.jspecify.annotations.NullUnmarked;
            @NullUnmarked
            class Legacy {
              static <R, U extends R> R choose(R r, U unused) {
                return r;
              }
            }
            """)
        .doTest();
  }

  /**
   * A generic method reference and a generic constructor are judged against the types javac
   * inferred for them, as a generic method call is, so the {@code @Nullable} inferred for {@code U}
   * on the referenced method and on the constructor is the one its parameters are checked with.
   */
  @Test
  public void aGenericMethodReferenceAndAGenericConstructorTakeTheInferredClassType() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.List;
            import java.util.function.Consumer;
            import java.util.function.Function;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              static class Box<E extends @Nullable Object> {
                <U extends @Nullable Object> Box(Box<? extends U> input, U hint) {}
              }
              static class Taker<E extends @Nullable Object> {
                <U extends @Nullable Object> Taker(U a, U b, Consumer<U> c) {}
              }
              class InnerTaker<E extends @Nullable Object> {
                <U extends @Nullable Object> InnerTaker(U a, U b) {}
              }
              static class Holder<E extends @Nullable Object> {
                Holder(E a, E b, Function<E, List<E>> function) {}
              }
              static <U extends @Nullable Object> void use(U a, U b, Function<U, List<U>> function) {}
              static <V extends @Nullable Object> List<V> singleton(V value) {
                throw new UnsupportedOperationException();
              }
              static <V> List<V> nonNullSingleton(V value) {
                throw new UnsupportedOperationException();
              }
              void methodReference(T t) {
                use(t, new Object(), Test::singleton);
              }
              static class GenericConstructor {
                <W> GenericConstructor(W w) {}
              }
              static <U extends @Nullable Object, R> R map(U a, U b, Function<U, R> function) {
                throw new UnsupportedOperationException();
              }
              void constructorReference(T t) {
                // W takes no inference constraint from a constructor reference, so it stays non-null
                // (#1468)
                // BUG: Diagnostic contains: parameter w of referenced method is @NonNull, but parameter in functional interface method java.util.function.Function.apply(@Nullable Object) is @Nullable
                map(t, new Object(), GenericConstructor::new);
              }
              void methodReferenceToANonNullVariable(T t) {
                // BUG: Diagnostic contains: parameter value of referenced method is @NonNull
                use(t, new Object(), Test::nonNullSingleton);
              }
              void lambdaPassedToAConstructor(T t) {
                new Taker<>(t, "x", u -> {
                  // BUG: Diagnostic contains: dereferenced expression 'u' is @Nullable
                  u.toString();
                });
              }
              void anonymousSubclassOfAnInnerClass(T t) {
                this.new InnerTaker<>(t, "x") {};
              }
              void methodReferenceIntoADiamond(T t) {
                var holder = new Holder<>(t, new Object(), Test::singleton);
              }
              void constructor(Box<T> input) {
                var result = new Box<>(input, new Object());
              }
              static class ListAndElement<E> {
                <W extends @Nullable Object> ListAndElement(List<W> ws, W w, E e) {}
              }
              static class Mapped<E extends @Nullable Object> {
                <W extends @Nullable Object> Mapped(W w, Function<W, E> f) {}
              }
              static <U extends @Nullable Object> U identity(U u) {
                return u;
              }
              void constructorTakingAListOfNullableElements(List<@Nullable String> l) {
                var c =
                    new ListAndElement<>(
                        l,
                        // a false positive: the check of a null argument ignores the nullness inferred for W (#1825)
                        // BUG: Diagnostic contains: passing @Nullable parameter 'null' where @NonNull is required
                        null,
                        "x");
              }
              void constructorTakingAGenericMethodReference(@Nullable String s) {
                var c =
                    new Mapped<>(
                        // a false positive: the check of a null argument ignores the nullness inferred for W (#1825)
                        // BUG: Diagnostic contains: passing @Nullable parameter 's' where @NonNull is required
                        s,
                        Test::identity);
              }
              void methodReferenceOutsideACall() {
                Function<String, List<String>> f = Test::singleton;
                f = (Test::singleton);
              }
              static class TwoLists<E> {
                <U> TwoLists(U a, U b) {}
              }
              static <V> V nonNullIdentity(V v) {
                return v;
              }
              <X> void takeFn(X x, Function<List<T>, List<@Nullable T>> f) {}
              void genericConstructorAtADiamondTakingTwoLists(List<T> a, List<@Nullable T> b) {
                // BUG: Diagnostic contains: incompatible nullability in type argument for E of List: source has @Nullable T where target requires T
                var c = new TwoLists<>(a, b);
              }
              void genericMethodReferenceUnderAGenericCall() {
                // BUG: Diagnostic contains: referenced method returns List<T>, but functional interface method returns List<@Nullable T>
                takeFn("x", Test::nonNullIdentity);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aClassTypeResultIsNullableThroughNestedCallsOfOneMethod() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              static class Box<E extends @Nullable Object> {
                final E value;
                Box(E value) {
                  this.value = value;
                }
                E get() {
                  return value;
                }
              }
              static <U extends @Nullable Object> U pick(U a, U b) {
                return a;
              }
              void nestedDiamonds(T t) {
                new Box<>(new Box<>(t)).get().toString();
              }
              void nestedCallsOfOneMethod(T t) {
                // BUG: Diagnostic contains: dereferenced expression 'pick(pick(t, "x"), "y")' is @Nullable
                pick(pick(t, "x"), "y").toString();
              }
            }
            """)
        .doTest();
  }

  /**
   * Dataflow reads a {@code T} whose bound admits null as non-null whether or not the code checked
   * it (#1727), so inference cannot tell a checked {@code t} from an unchecked one, and a
   * class-type result is {@code @Nullable} after a null check or {@code requireNonNull} too. These
   * are false positives; an explicit type argument skips inference and avoids them.
   */
  @Test
  public void aNullCheckOfATypeVariableDoesNotReachInference() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.Objects;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              static <U extends @Nullable Object> U pick(U a, U b) {
                return a;
              }
              void nullCheck(T t) {
                if (t != null) {
                  // BUG: Diagnostic contains: dereferenced expression 'pick(t, "x")' is @Nullable
                  pick(t, "x").toString();
                }
              }
              void requireNonNull(T t) {
                T checked = Objects.requireNonNull(t);
                // BUG: Diagnostic contains: dereferenced expression 'pick(checked, "x")' is @Nullable
                pick(checked, "x").toString();
              }
              void explicitTypeArgument(T t) {
                if (t != null) {
                  Test.<Object>pick(t, "x").toString();
                }
              }
            }
            """)
        .doTest();
  }

  /**
   * Where javac inferred an intersection type, such as the least upper bound of two classes that
   * implement {@code Runnable} and {@code Serializable}, the result carries no annotation, since
   * the root of an intersection takes the nullness of its elements, so it stays non-null even where
   * a {@code T} that admits null reached it.
   */
  @Test
  public void aClassTypeResultInferredAsAnIntersectionStaysNonNull() {
    // on JDK 17, javac refuses to annotate an intersection type, and NullAway fails on this source
    // whether or not this change is applied
    Assume.assumeTrue(Runtime.version().feature() > 17);
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.io.Serializable;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends Test.@Nullable A> {
              static class A implements Runnable, Serializable {
                public void run() {}
              }
              static class B implements Runnable, Serializable {
                public void run() {}
              }
              static <E extends @Nullable Object> E pick(E a, E b) {
                return a;
              }
              void intersection(T t) {
                pick(t, new B()).run();
              }
              void classType(T t) {
                // BUG: Diagnostic contains: dereferenced expression 'pick(t, new A())' is @Nullable
                pick(t, new A()).run();
              }
            }
            """)
        .doTest();
  }

  /**
   * Without wildcard handling, a capture flows into an inference variable as a type variable, so a
   * capture whose bound admits null is as parametric as a type variable {@code T} whose bound
   * admits null, and the call keeps it as javac inferred it.
   */
  @Test
  public void aCaptureWhoseBoundAdmitsNullStaysAsInferredWithWildcardHandlingDisabled() {
    makeTestHelperWithArgs(
            JSpecifyJavacConfig.withJSpecifyModeArgs(
                Arrays.asList(
                    "-XepOpt:NullAway:OnlyNullMarked=true",
                    "-XepOpt:NullAway:HandleWildcardGenerics=false")))
        .addSourceLines(
            "Test.java",
            """
            import java.util.function.BiPredicate;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              interface Action<R extends @Nullable Object> {
                R run() throws Exception;
              }
              static <R extends @Nullable Object> R call(Action<R> action) {
                throw new UnsupportedOperationException();
              }
              interface Seq<E extends @Nullable Object> extends Iterable<E> {
                Seq<E> seq();
                default <U extends @Nullable Object> boolean corresponds(
                    Iterable<U> that, BiPredicate<? super E, ? super U> predicate) {
                  return true;
                }
              }
              static <U extends @Nullable Object> U first(Iterable<U> elements) {
                throw new UnsupportedOperationException();
              }
              static <U extends @Nullable Object> U pick(U a, U b) {
                return a;
              }
              Seq<?> anySeq() {
                throw new UnsupportedOperationException();
              }
              Seq<? extends T> seqOfT() {
                throw new UnsupportedOperationException();
              }
              Seq<@Nullable String> nullableStrings() {
                throw new UnsupportedOperationException();
              }
              void castToAWildcardType() {
                call((Action<?>) () -> {
                  throw new Exception();
                });
              }
              void receiverOfAWildcardType(Seq<String> self, Seq<?> that) {
                self.seq().corresponds(that.seq(), (a, b) -> true);
              }
              void unboundedWildcard() {
                first(anySeq()).hashCode();
              }
              void wildcardBoundedByATypeVariable() {
                T t = first(seqOfT());
              }
              void wildcardBoundedByATypeVariableIntoAClassTypeResult() {
                // BUG: Diagnostic contains: dereferenced expression 'pick(first(seqOfT()), "x")' is @Nullable
                pick(first(seqOfT()), "x").toString();
              }
              void nullableTypeArgument() {
                // BUG: Diagnostic contains: dereferenced expression 'first(nullableStrings())' is @Nullable
                first(nullableStrings()).hashCode();
              }
            }
            """)
        .doTest();
  }

  /**
   * A value read through {@code ? extends T}, where the bound of {@code T} admits null, may be
   * null. A generic call that javac infers to return the capture of that wildcard returns such a
   * value too, as reading the element directly does.
   */
  @Test
  public void aCallReturningACaptureOfAWildcardBoundedByATypeVariableMayReturnNull() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.List;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              static class NullableBox<E extends @Nullable Object> implements Iterable<E> {
                public java.util.Iterator<E> iterator() {
                  throw new UnsupportedOperationException();
                }
              }
              static class NonNullBox<E> implements Iterable<E> {
                public java.util.Iterator<E> iterator() {
                  throw new UnsupportedOperationException();
                }
              }
              static class Box<E extends @Nullable Object> {
                E get() {
                  throw new UnsupportedOperationException();
                }
              }
              static <U extends @Nullable Object> U first(Iterable<U> it) {
                throw new UnsupportedOperationException();
              }
              static <U extends @Nullable Object> U get(Box<U> b) {
                throw new UnsupportedOperationException();
              }
              static <U extends @Nullable Object> U getThroughWildcard(Box<? extends U> b) {
                throw new UnsupportedOperationException();
              }
              static <U> U firstNonNull(Iterable<U> it) {
                throw new UnsupportedOperationException();
              }
              void readDirectly(Box<? extends T> b, List<? extends T> l) {
                // BUG: Diagnostic contains: dereferenced expression 'b.get()' is @Nullable
                b.get().toString();
                // BUG: Diagnostic contains: dereferenced expression 'l.get(0)' is @Nullable
                l.get(0).toString();
              }
              void throughAContainerWhoseParameterAdmitsNull(NullableBox<? extends T> b) {
                // BUG: Diagnostic contains: dereferenced expression 'first(b)' is @Nullable
                first(b).toString();
              }
              void throughAContainerWhoseParameterExcludesNull(NonNullBox<? extends T> b) {
                // BUG: Diagnostic contains: dereferenced expression 'first(b)' is @Nullable
                first(b).toString();
              }
              void throughTheSameContainer(Box<? extends T> b) {
                // BUG: Diagnostic contains: dereferenced expression 'get(b)' is @Nullable
                get(b).toString();
              }
              void throughAWildcardParameter(Box<? extends T> b) {
                // BUG: Diagnostic contains: dereferenced expression 'getThroughWildcard(b)' is @Nullable
                getThroughWildcard(b).toString();
              }
              void intoAVariableWhoseBoundExcludesNull(NullableBox<? extends T> b) {
                // the call that passes b for U goes unchecked (#2189), and the value still reads
                // through ? extends T
                // BUG: Diagnostic contains: dereferenced expression 'firstNonNull(b)' is @Nullable
                firstNonNull(b).toString();
              }
              void theTypeVariableItself(Box<T> b, NullableBox<T> n) {
                get(b).toString();
                first(n).toString();
              }
              void aWildcardWhoseBoundExcludesNull(Box<? extends String> b) {
                get(b).toString();
              }
            }
            """)
        .doTest();
  }

  @Test
  public void
      aCallResultTypedAsACaptureOfAWildcardBoundedByATypeVariablePassesWhereThatCaptureIsExpected() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.List;
            import java.util.function.Consumer;
            import java.util.function.Function;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              static class Box<E extends @Nullable Object> {
                E get() {
                  throw new UnsupportedOperationException();
                }
              }
              static class Holder<W extends @Nullable Object> {
                Holder(W w) {}
              }
              static class Sink {
                <X extends @Nullable Object> void take(X x) {}
              }
              static <U extends @Nullable Object> U first(List<U> list) {
                throw new UnsupportedOperationException();
              }
              static <U extends @Nullable Object> U get(Box<U> b) {
                throw new UnsupportedOperationException();
              }
              static <U extends @Nullable Object> U getThroughWildcard(Box<? extends U> b) {
                throw new UnsupportedOperationException();
              }
              static <X extends @Nullable Object> void accept(X x) {}
              static <X extends @Nullable Object> X ret(X x) {
                return x;
              }
              @SafeVarargs
              static <X extends @Nullable Object> void acceptAll(X... xs) {}
              static <X extends @Nullable Object> void acceptTwo(X a, X b) {}
              static <A extends @Nullable Object, B extends @Nullable Object> B apply(
                  A a, Function<A, B> f) {
                return f.apply(a);
              }
              static <X> void acceptNonNull(X x) {}
              static <V extends @Nullable Object> V identity(V v) {
                return v;
              }
              void fromAList(List<? extends T> list) {
                accept(first(list));
              }
              void fromTheSameContainer(Box<? extends T> b) {
                accept(get(b));
              }
              void fromAWildcardParameter(Box<? extends T> b) {
                accept(getThroughWildcard(b));
              }
              void intoAGenericMethodWhoseResultIsUnused(List<? extends T> list) {
                ret(first(list));
              }
              void throughTwoNestedCalls(List<? extends T> list) {
                accept(ret(ret(first(list))));
              }
              void intoAnInstanceMethod(Sink sink, List<? extends T> list) {
                sink.take(first(list));
              }
              void intoVarargs(List<? extends T> list) {
                acceptAll(first(list));
              }
              void twoCapturesOfOneWildcardType(List<? extends T> a, List<? extends T> b) {
                acceptTwo(first(a), first(b));
              }
              void intoADiamondConstructor(List<? extends T> list) {
                new Holder<>(first(list));
              }
              void besideAMethodReference(List<? extends T> list) {
                apply(first(list), Test::identity);
              }
              void returnedAsTheTypeVariable(List<? extends T> list) {
                accept(returnFirst(list));
              }
              T returnFirst(List<? extends T> list) {
                return first(list);
              }
              void readByAMemberCall(Box<? extends T> b) {
                accept(b.get());
              }
              static class Cell<X extends @Nullable Object> {
                X get() {
                  throw new UnsupportedOperationException();
                }
                void set(X x) {}
                void each(Consumer<Cell<X>> f) {}
              }
              void readByAMemberCallIntoItsOwnContainer(Cell<? extends T> c) {
                c.each(k -> k.set(k.get()));
              }
              void intoAVariableWhoseBoundExcludesNull(List<? extends T> list) {
                // BUG: Diagnostic contains: passing @Nullable parameter 'first(list)'
                acceptNonNull(first(list));
              }
              void dereferenced(List<? extends T> list) {
                // BUG: Diagnostic contains: dereferenced expression 'ret(first(list))' is @Nullable
                ret(first(list)).toString();
              }
            }
            """)
        .doTest();
  }

  /**
   * The JSpecify JDK models decide the bound of the inference variable: {@code Arrays.asList}
   * admits null and {@code List.of} does not.
   */
  @Test
  public void aClassTypeResultFromTheJdkFollowsTheModelsBound() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.Arrays;
            import java.util.List;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              void f(T t) {
                // BUG: Diagnostic contains: dereferenced expression 'Arrays.asList(t, "x").get(0)' is @Nullable
                Arrays.asList(t, "x").get(0).toString();
                List.of(t, "x").get(0).toString();
              }
            }
            """)
        .doTest();
  }

  @Test
  public void inferenceCannotFitATypeVariableWhoseBoundAdmitsNullIntoANonNullVariable() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.ArrayList;
            import java.util.List;
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.NullUnmarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Box<E extends @Nullable Object> {}
              static <U> U nonNullVariable(Box<? extends U> b) {
                throw new UnsupportedOperationException();
              }
              static <U extends @Nullable Object> U nullableVariable(Box<? extends U> b) {
                throw new UnsupportedOperationException();
              }
              static <U extends @Nullable Object> U intoAWildcardOfAFixedType(
                  Box<? extends @Nullable Object> b, U u) {
                return u;
              }
              static <U, V extends @Nullable Object> V pair(Box<? extends U> b, V v) {
                throw new UnsupportedOperationException();
              }
              static <U> U nonNullVariableWithValue(Box<? extends U> b, U u) {
                return u;
              }
              static <T extends @Nullable Object> void intoNonNullVariable(Box<T> b) {
                // BUG: Diagnostic contains: inference failure: type variable U of Test.nonNullVariable is constrained to be @Nullable, but its upper bound requires it to be @NonNull; the type argument T for ? extends U admits null, since T of Test.intoNonNullVariable has a @Nullable upper bound
                Object o = nonNullVariable(b);
              }
              static <T extends @Nullable Object> void intoNonNullVariableThroughAWildcard(
                  Box<? extends T> b) {
                // a false negative: a wildcard bounded by T is not checked against the bound of U (#2189)
                Object o = nonNullVariable(b);
              }
              static class Holder<T extends @Nullable Object> {
                Box<? extends T> wildBox() {
                  throw new UnsupportedOperationException();
                }
                List<? extends T> wildList() {
                  throw new UnsupportedOperationException();
                }
              }
              static <T extends @Nullable Object> void intoNonNullVariableThroughACapture(
                  Holder<T> h) {
                // a false negative: a capture bounded by T is not checked against the bound of U (#2189)
                Object o = nonNullVariable(h.wildBox());
              }
              static class BoundedByANullableVariable<T extends @Nullable Object, X extends T> {
                Box<X> box() {
                  throw new UnsupportedOperationException();
                }
              }
              static <T extends @Nullable Object> void captureOfATypeParameterBoundedByANullableVariable(
                  BoundedByANullableVariable<T, ?> h) {
                // a false negative: a capture whose bound reaches T is not checked against the bound of U (#2189)
                Object o = nonNullVariable(h.box());
              }
              static class Set {
                <E extends @Nullable Object> void copyOf(java.util.Collection<E> in) {
                  // BUG: Diagnostic contains: type variable E of java.util.Set.copyOf is constrained to be @Nullable, but its upper bound requires it to be @NonNull; the type argument E for ? extends E admits null, since E of Test$Set.copyOf has a @Nullable upper bound
                  java.util.Set<E> copy = java.util.Set.copyOf(in);
                }
              }
              static <T extends @Nullable Object> void intoJdkCopyOfThroughACapture(Holder<T> h) {
                // a false negative: a capture bounded by T is not checked against the bound of E (#2189)
                List<? extends T> copy = List.copyOf(h.wildList());
              }
              static class Base<E extends @Nullable Object> {}
              static class Sub<X> extends Base<X> {}
              static class NonNullList<X> extends ArrayList<X> {}
              static <U> void intoBase(Base<? extends U> b) {}
              static <T extends @Nullable Object> void wildcardOfASubclassWhoseTypeParameterExcludesNull(
                  Sub<? extends T> s) {
                intoBase(s);
              }
              static <T extends @Nullable Object> void wildcardOfANonNullListIntoJdkCopyOf(
                  NonNullList<? extends T> nl) {
                List<? extends T> copy = List.copyOf(nl);
              }
              static class Pair<A extends @Nullable Object, B extends A> {}
              static <U> void intoSelfPair(Pair<U, ? extends U> p) {}
              static <S, X extends @Nullable S> void wildcardOfAPairWhoseSiblingIsNonNull(
                  Pair<S, ? extends X> p) {
                intoSelfPair(p);
              }
              static <X extends @Nullable Object> void wildcardOfAPairWhoseSiblingAdmitsNull(
                  Pair<X, ? extends X> p) {
                // a false negative: a wildcard bounded by X is not checked against the bound of U (#2189)
                intoSelfPair(p);
              }
              static <T extends @Nullable Object> void intoNullableVariable(Box<T> b) {
                nullableVariable(b).toString();
              }
              static <T extends @Nullable Object> void intoAWildcardThatIsNotAnInferenceVariable(
                  Box<T> b) {
                Object o = intoAWildcardOfAFixedType(b, "x");
              }
              static <T> void nonNullBoundIntoNonNullVariable(Box<T> b) {
                Object o = nonNullVariable(b);
              }
              static <A extends @Nullable Object, B extends @Nullable Object> B apply(
                  A a, java.util.function.Function<A, B> f) {
                throw new UnsupportedOperationException();
              }
              static <T extends @Nullable Object> void intoJdkCopyOfThroughAMethodReference(
                  List<T> in) {
                // a false negative: T reaches copyOf through another generic call (#1947)
                List<T> copy = apply(in, List::copyOf);
              }
              static <T extends @Nullable Object> void intoJdkCopyOfInsideALambda(List<T> in) {
                // a false negative: T reaches copyOf through another generic call (#1947)
                List<T> copy = apply(in, l -> List.copyOf(l));
              }
              static <T extends @Nullable Object> void bareTypeVariableIntoJdkListOf(T t) {
                // a false negative: only a ? extends U formal makes inference fail for a T that admits null (#2196)
                List<T> list = List.of(t);
              }
              static <U extends @Nullable Object> List<U> copy(Box<? extends U> b) {
                throw new UnsupportedOperationException();
              }
              static <T extends @Nullable Object> void intoNullableVariableThatTheContextMakesNonNull(
                  Box<T> b) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has T where target requires Object
                List<Object> c = copy(b);
              }
              static <T extends @Nullable Object> void intoNonNullVariableByAnExplicitTypeArgument(
                  Box<T> b) {
                // a false negative: only a type argument annotated @Nullable is checked against the bound of U (#1946)
                Object o = Test.<T>nonNullVariable(b);
              }
              static <T extends @Nullable Object> void nonNullTypeVariableIntoNonNullVariable(
                  Box<@NonNull T> b) {
                Object o = nonNullVariable(b);
              }
              static <T extends @Nullable Object> void failureDiscardsTheOtherVariablesOfTheCall(
                  Box<T> b) {
                // BUG: Diagnostic contains: inference failure: type variable U of Test.pair is constrained to be @Nullable
                pair(b,
                        // BUG: Diagnostic contains: passing @Nullable parameter 'null' where @NonNull is required
                        null)
                    .hashCode();
              }
              @NullUnmarked
              static class Legacy {
                static <E> List<E> identity(List<E> xs) {
                  return xs;
                }
              }
              static <T extends @Nullable Object> void intoJdkCopyOfThroughAnUnmarkedCall(
                  List<T> in) {
                var inferred = Legacy.identity(in);
                // BUG: Diagnostic contains: inference failure: type variable E of List.copyOf is constrained to be @Nullable
                List<T> copy = List.copyOf(inferred);
              }
              static <T extends @Nullable Object> void intoJdkCopyOfNestingAnUnmarkedCall(
                  List<T> in) {
                // a false negative: the unmarked call's result reaches copyOf without a local (#1947)
                List<T> copy = List.copyOf(Legacy.identity(in));
              }
              static <V extends @Nullable Object> List<V> markedIdentity(List<V> xs) {
                return xs;
              }
              static <T extends @Nullable Object> void intoJdkCopyOfNestingAMarkedCall(
                  List<T> in) {
                // a false negative: the marked call's result reaches copyOf without a local (#1947)
                List<T> copy = List.copyOf(markedIdentity(in));
              }
              static <T extends @Nullable Object> void intoJdkCopyOfThroughADiamond(List<T> in) {
                // a false negative: the diamond's result reaches copyOf without a local (#1947)
                List<T> copy = List.copyOf(new ArrayList<>(in));
              }
              static <T extends @Nullable Object> void intoNonNullVariableFixedByAnotherArgument(
                  Box<T> b) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has T where target requires Object
                Object o = nonNullVariableWithValue(b, new Object());
              }
              static <T extends @Nullable Object> void intoJdkCopyOf(List<T> in) {
                // BUG: Diagnostic contains: inference failure: type variable E of List.copyOf is constrained to be @Nullable, but its upper bound requires it to be @NonNull; the type argument T for ? extends E admits null, since T of Test.intoJdkCopyOf has a @Nullable upper bound
                List<T> copy = List.copyOf(in);
              }
              static <E extends @Nullable Object> void sameNameAsTheVariableOfCopyOf(List<E> in) {
                // BUG: Diagnostic contains: type variable E of List.copyOf is constrained to be @Nullable, but its upper bound requires it to be @NonNull; the type argument E for ? extends E admits null, since E of Test.sameNameAsTheVariableOfCopyOf has a @Nullable upper bound
                List<E> copy = List.copyOf(in);
              }
              static void genericMethodOfAnAnonymousClass() {
                new Object() {
                  <E extends @Nullable Object> void copy(List<E> in) {
                    // BUG: Diagnostic contains: since E of Test$1.copy has a @Nullable upper bound
                    List<E> copy = List.copyOf(in);
                  }
                };
              }
              static class GenericConstructor<C extends @Nullable Object> {
                <W> GenericConstructor(Box<? extends W> b) {}
              }
              static <T extends @Nullable Object> void intoAGenericConstructor(Box<T> b) {
                // BUG: Diagnostic contains: type variable W of the constructor of GenericConstructor is constrained to be @Nullable
                GenericConstructor<String> c = new GenericConstructor<>(b);
              }
              static class NonGenericClass {
                <W> NonGenericClass(Box<? extends W> b) {}
              }
              static <T extends @Nullable Object> void intoAGenericConstructorWithoutADiamond(
                  Box<T> b) {
                // a false negative: W is not inferred without a diamond (#2191)
                new NonGenericClass(b);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void anInferenceFailureNamesTheTypeVariableWhoseBoundIsNullable() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.List;
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              void classTypeVariable(List<T> in) {
                // BUG: Diagnostic contains: the type argument T for ? extends E admits null, since T of Test has a @Nullable upper bound
                List<T> copy = List.copyOf(in);
              }
              static <R extends @Nullable Object, S extends R> void boundedByATypeVariable(
                  List<S> in) {
                // BUG: Diagnostic contains: the type argument S for ? extends E admits null, since S of Test.boundedByATypeVariable extends R of Test.boundedByATypeVariable, which has a @Nullable upper bound
                List<S> copy = List.copyOf(in);
              }
              static <Q extends @Nullable Object, R extends Q, S extends R>
                  void boundedThroughTwoTypeVariables(List<S> in) {
                // BUG: Diagnostic contains: since S of Test.boundedThroughTwoTypeVariables extends Q of Test.boundedThroughTwoTypeVariables, which has a @Nullable upper bound
                List<S> copy = List.copyOf(in);
              }
              <S extends T> void boundedByTheClassTypeVariable(List<S> in) {
                // BUG: Diagnostic contains: since S of Test.boundedByTheClassTypeVariable extends T of Test, which has a @Nullable upper bound
                List<S> copy = List.copyOf(in);
              }
              static <R extends @Nullable Object, S extends @NonNull R> void boundedByANonNullUse(
                  List<S> in) {
                List<S> copy = List.copyOf(in);
              }
              static class Source {
                static class Box {
                  static <U> List<U> copy(List<? extends U> in) {
                    throw new UnsupportedOperationException();
                  }
                }
              }
              static class Target {
                static class Box {
                  static <R extends @Nullable Object, U extends R> void copy(List<U> in) {
                    // BUG: Diagnostic contains: type variable U of Test$Source$Box.copy is constrained to be @Nullable, but its upper bound requires it to be @NonNull; the type argument U for ? extends U admits null, since U of Test$Target$Box.copy extends R of Test$Target$Box.copy, which has a @Nullable upper bound
                    List<U> copy = Source.Box.copy(in);
                  }
                }
              }
              static class Witness {
                static class Box {
                  static <U extends @Nullable Object, S extends U> void copy(List<S> in) {
                    // BUG: Diagnostic contains: type variable U of Test$Source$Box.copy is constrained to be @Nullable, but its upper bound requires it to be @NonNull; the type argument S for ? extends U admits null, since S of Test$Witness$Box.copy extends U of Test$Witness$Box.copy, which has a @Nullable upper bound
                    List<S> copy = Source.Box.copy(in);
                  }
                }
              }
              static class Overloads {
                interface Box<V extends @Nullable Object> {}
                static <U> void copy(Box<? extends U> in) {}
                static <U extends @Nullable Object> void copy(Box<U> in, int unused) {
                  // BUG: Diagnostic contains: type variable U of Test$Overloads.copy(Box<? extends U>) is constrained to be @Nullable, but its upper bound requires it to be @NonNull; the type argument U for ? extends U admits null, since U of Test$Overloads.copy(Box<U>, int) has a @Nullable upper bound
                  copy(in);
                }
                static <U extends @Nullable Object, S extends U> void copy(Box<S> in, long unused) {
                  // BUG: Diagnostic contains: type variable U of Test$Overloads.copy(Box<? extends U>) is constrained to be @Nullable, but its upper bound requires it to be @NonNull; the type argument S for ? extends U admits null, since S of Test$Overloads.copy(Box<S>, long) extends U of Test$Overloads.copy(Box<S>, long), which has a @Nullable upper bound
                  copy(in);
                }
              }
              static class Constructors<E> {
                interface Box<V extends @Nullable Object> {}
                <W> Constructors(Box<? extends W> in, E e) {}
                <W extends @Nullable Object> Constructors(Box<W> in, E e, int unused) {
                  // BUG: Diagnostic contains: type variable W of the constructor of Test$Constructors(Box<? extends W>, E) is constrained to be @Nullable, but its upper bound requires it to be @NonNull; the type argument W for ? extends W admits null, since W of the constructor of Test$Constructors(Box<W>, E, int) has a @Nullable upper bound
                  new Constructors<>(in, "x");
                }
              }
              static class FromTheTarget<X extends @Nullable Object> {
                interface Box<V extends @Nullable Object> {}
                static <U> Box<? super Box<? extends U>> make() {
                  throw new UnsupportedOperationException();
                }
                void assigned() {
                  // BUG: Diagnostic contains: the type argument X for ? extends U admits null, since X of FromTheTarget has a @Nullable upper bound
                  Box<? super Box<X>> box = make();
                }
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aTypeVariableUnderInferenceInAnEnclosingCallDoesNotCountAsAdmittingNull() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.AbstractMap;
            import java.util.List;
            import java.util.Map;
            import java.util.PriorityQueue;
            import java.util.function.Function;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              static <A extends @Nullable Object, B extends @Nullable Object> B apply(A a, Function<A, B> f) {
                return f.apply(a);
              }
              static <E extends @Nullable Object, R extends @Nullable Object> R withList(
                  List<E> list, Function<List<E>, R> f) {
                return f.apply(list);
              }
              static <E extends @Nullable Object, R extends @Nullable Object> R withWildcardList(
                  List<? extends E> list, Function<List<? extends E>, R> f) {
                return f.apply(list);
              }
              static <K, V extends @Nullable Object, R extends @Nullable Object> R withMap(
                  Map<K, V> map, Function<Map<K, V>, R> f) {
                return f.apply(map);
              }
              static <U extends @Nullable Object> U identity(U u) {
                return u;
              }
              static int typeArgumentIntoACopy(List<String> list) {
                return withList(list, l -> List.copyOf(l).size());
              }
              static int wildcardTypeArgumentIntoACopy(List<String> list) {
                return withWildcardList(list, l -> List.copyOf(l).size());
              }
              static int typeArgumentIntoAMapCopy(Map<String, String> map) {
                return withMap(map, m -> Map.copyOf(m).size());
              }
              static int typeArgumentIntoADiamond(List<String> list) {
                return withList(list, l -> new PriorityQueue<>(l).size());
              }
              static int valueThroughACall(String s) {
                return apply(s, x -> List.of(x).get(0)).length();
              }
              static int valueThroughADiamond(String s) {
                return apply(s, x -> new AbstractMap.SimpleEntry<>(x, 1).getKey()).length();
              }
              static int valueThroughALocal(String s) {
                return apply(s, x -> {
                  var y = identity(x);
                  return y;
                }).length();
              }
              static <U extends @Nullable Object> U pick(U a, U b) {
                return a;
              }
              static int valueJoinedWithAnotherType(String s) {
                return apply(s, x -> pick(x, 1).hashCode());
              }
              static int valueOfAWildcardTypeJoinedWithAnotherType(List<String> list) {
                return withWildcardList(list, l -> pick(l.get(0), 1).hashCode());
              }
              static int nullableTypeArgumentIntoACopy(List<@Nullable String> list) {
                // BUG: Diagnostic contains: inference failure
                return withList(list, l -> List.copyOf(l).size());
              }
              void declaredTypeVariableIntoACopy(List<T> list) {
                // BUG: Diagnostic contains: inference failure
                List.copyOf(list);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void anInferredSelfReferentialWildcardArgumentIsCheckedOnce() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.List;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              interface Node<V extends @Nullable Object, N extends Node<?, ?>> {}
              static class Holder<E> {
                <W> Holder(List<W> list, E e) {}
              }
              static class NullableHolder<E extends @Nullable Object> {
                <W> NullableHolder(List<W> list, E e) {}
              }
              Object listOfNodes(List<Node<?, ?>> list) {
                return new Holder<>(list, "x");
              }
              Object listOfListsOfNodes(List<List<Node<?, ?>>> list) {
                return new Holder<>(list, "x");
              }
              Object listOfNullableNodes(List<@Nullable Node<?, ?>> list) {
                // BUG: Diagnostic contains: inference failure
                return new Holder<>(list, "x");
              }
            }
            """)
        .doTest();
  }

  @Test
  public void
      anEnhancedForOverAnInferredContainerWhoseElementTypeExcludesNullReadsANonNullElement() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.ArrayList;
            import java.util.List;
            import java.util.Map;
            import java.util.Objects;
            import java.util.Set;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.NullUnmarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              static <E extends @Nullable Object> List<E> nullableListOf(E e) {
                throw new UnsupportedOperationException();
              }
              static <E> List<E> nonNullListOf(E e) {
                throw new UnsupportedOperationException();
              }
              static <E> List<? extends E> nonNullWildcardListOf(E e) {
                throw new UnsupportedOperationException();
              }
              void callResult(T t) {
                if (t != null) {
                  for (var x : nonNullListOf(t)) {
                    x.hashCode();
                  }
                }
              }
              void callResultWithAWildcard(T t) {
                if (t != null) {
                  for (var x : nonNullWildcardListOf(t)) {
                    x.hashCode();
                  }
                }
              }
              void callResultWithADeclaredLoopVariable(T t) {
                if (t != null) {
                  for (T x : List.of(t)) {
                    x.hashCode();
                  }
                }
              }
              void callResultAfterRequireNonNull(T t) {
                T checked = Objects.requireNonNull(t);
                for (var x : Set.of(checked)) {
                  x.hashCode();
                }
              }
              void memberOfACallResult(T t) {
                if (t != null) {
                  for (var x : Map.of("k", t).values()) {
                    x.hashCode();
                  }
                }
              }
              void inferredLocal(T t) {
                if (t != null) {
                  var list = List.of(t);
                  for (var x : list) {
                    x.hashCode();
                  }
                }
              }
              static <I extends @Nullable Integer> int unboxed(I i) {
                int sum = 0;
                if (i != null) {
                  for (int x : List.of(i)) {
                    sum += x;
                  }
                }
                return sum;
              }
              static class Holder<E> {
                List<E> elements() {
                  throw new UnsupportedOperationException();
                }
                List<@Nullable E> nullableElements() {
                  throw new UnsupportedOperationException();
                }
              }
              static <E> Holder<E> holderOf(E e) {
                throw new UnsupportedOperationException();
              }
              @NullUnmarked
              static class Legacy {
                static <E> List<E> listOf(E e) {
                  throw new UnsupportedOperationException();
                }
              }
              void inferredLocalPassedToAnotherCall(T t) {
                if (t != null) {
                  var list = List.of(t);
                  // a false positive: the type of the local does not tell that it holds no null
                  // BUG: Diagnostic contains: the type argument T for ? extends E admits null
                  List.copyOf(list);
                }
              }
              void declaredLocalPassedToAnotherCall(T t) {
                if (t != null) {
                  List<T> list = List.of(t);
                  // BUG: Diagnostic contains: the type argument T for ? extends E admits null
                  List.copyOf(list);
                }
              }
              void copyThatAdmitsNull(T t, T other) {
                if (t != null) {
                  var list = new ArrayList<>(List.of(t));
                  list.add(other);
                  for (var x : list) {
                    // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                    x.hashCode();
                  }
                }
              }
              void callResultOfUnmarkedCode(T t) {
                if (t != null) {
                  for (var x : Legacy.listOf(t)) {
                    // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                    x.hashCode();
                  }
                }
              }
              void memberOfACallResultWithAnAnnotatedElementType(T t) {
                if (t != null) {
                  for (var x : holderOf(t).elements()) {
                    x.hashCode();
                  }
                  for (var x : holderOf(t).nullableElements()) {
                    // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                    x.hashCode();
                  }
                }
              }
              void callResultWhoseElementTypeAdmitsNull(T t) {
                if (t != null) {
                  for (var x : nullableListOf(t)) {
                    // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                    x.hashCode();
                  }
                }
              }
              void declaredLocal(T t) {
                if (t != null) {
                  List<T> list = List.of(t);
                  for (var x : list) {
                    // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                    x.hashCode();
                  }
                }
              }
              void parameter(List<T> list) {
                for (var x : list) {
                  // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                  x.hashCode();
                }
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aLoopOverACallResultReadsANonNullElementOnlyWhereNoArgumentCanHideANull() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.Collection;
            import java.util.Comparator;
            import java.util.List;
            import java.util.function.Supplier;
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              static class Box<E> {
                Box(E e) {}
                Box(List<E> list, int size) {}
                Box(Collection<? extends E> c, String name) {}
                List<E> all() {
                  throw new UnsupportedOperationException();
                }
                List<E> plus(List<E> list) {
                  throw new UnsupportedOperationException();
                }
                List<E> plusAll(Collection<? extends E> c) {
                  throw new UnsupportedOperationException();
                }
                List<E> plusAllNullable(Collection<? extends @Nullable E> c) {
                  throw new UnsupportedOperationException();
                }
                List<E> sortedBy(Comparator<? super E> c) {
                  throw new UnsupportedOperationException();
                }
              }
              List<T> values = List.of();
              static <E> List<E> sameList(List<E> list) {
                throw new UnsupportedOperationException();
              }
              static <E> List<E> copy(Collection<? extends E> c) {
                throw new UnsupportedOperationException();
              }
              static <E> List<E> withoutNulls(E e, Collection<? extends @Nullable E> c) {
                throw new UnsupportedOperationException();
              }
              static <E> List<E> supplied(Supplier<? extends E> s) {
                throw new UnsupportedOperationException();
              }
              static <E> List<E> sorted(E e, Comparator<? super E> c) {
                throw new UnsupportedOperationException();
              }
              static <E> List<E> listOfArray(E[] array) {
                throw new UnsupportedOperationException();
              }
              @SafeVarargs
              static <E> List<E> listOfAll(E... values) {
                throw new UnsupportedOperationException();
              }
              static <E> List<E> listWithOptional(E e, @Nullable Collection<? extends E> c) {
                throw new UnsupportedOperationException();
              }
              static <E, F extends @Nullable Object> List<E> listBesideAnother(E e, List<F> other) {
                throw new UnsupportedOperationException();
              }
              static <E> List<E> flatten(List<? extends List<E>> lists) {
                throw new UnsupportedOperationException();
              }
              static <E> List<@Nullable E> listOfNullable(E e) {
                throw new UnsupportedOperationException();
              }
              @SafeVarargs
              static <E> List<E> join(List<E> first, E... rest) {
                throw new UnsupportedOperationException();
              }
              static <U extends @Nullable Object> List<U> nullableSameList(List<U> list) {
                throw new UnsupportedOperationException();
              }
              void nestedCallThatExcludesNull(T t) {
                if (t != null) {
                  for (var x : copy(List.of(t))) {
                    x.hashCode();
                  }
                }
              }
              void nestedCallsInAConditional(T t, boolean b) {
                if (t != null) {
                  for (var x : copy(b ? List.of(t) : (List.of(t, t)))) {
                    x.hashCode();
                  }
                }
              }
              void nestedCallThatAdmitsNull(List<T> list) {
                for (var x : copy(nullableSameList(list))) {
                  // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                  x.hashCode();
                }
              }
              void oneBranchOfAConditionalThatAdmitsNull(T t, List<T> list, boolean b) {
                if (t != null) {
                  for (var x : copy(b ? List.of(t) : nullableSameList(list))) {
                    // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                    x.hashCode();
                  }
                }
              }
              void listOfTheTypeVariable(List<T> list) {
                // BUG: Diagnostic contains: the type argument T for ? extends E admits null
                for (var x : copy(list)) {
                  x.hashCode();
                }
              }
              void listOfAWildcard(List<? extends T> list) {
                for (var x : copy(list)) {
                  // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                  x.hashCode();
                }
              }
              void listOfANonNullWildcard(List<? extends @NonNull T> list) {
                for (var x : copy(list)) {
                  x.hashCode();
                }
              }
              void castToAListOfAWildcard(Object o) {
                for (var x : copy((List<? extends T>) o)) {
                  // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                  x.hashCode();
                }
              }
              @SuppressWarnings("rawtypes")
              void rawArgument(T t, List list) {
                if (t != null) {
                  for (Object x : listWithOptional(t, list)) {
                    x.hashCode();
                  }
                }
              }
              void nullLiteral(T t) {
                if (t != null) {
                  for (var x : listWithOptional(t, null)) {
                    x.hashCode();
                  }
                }
              }
              void listForATypeVariableThatTheResultDoesNotMention(T t, List<T> list) {
                if (t != null) {
                  for (var x : listBesideAnother(t, list)) {
                    x.hashCode();
                  }
                }
              }
              void nestedListForAWildcardParameter(List<List<T>> lists) {
                for (var x : flatten(lists)) {
                  // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                  x.hashCode();
                }
              }
              void nestedCallWithANullableElement(T t) {
                if (t != null) {
                  // BUG: Diagnostic contains: inference failure
                  for (var x : copy(listOfNullable(t))) {
                    // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                    x.hashCode();
                  }
                }
              }
              void listForAListParameter(List<T> list) {
                for (var x : sameList(list)) {
                  // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                  x.hashCode();
                }
              }
              void lambda(T t) {
                for (var x : supplied(() -> t)) {
                  // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                  x.hashCode();
                }
              }
              T value() {
                throw new UnsupportedOperationException();
              }
              void methodReference() {
                for (var x : supplied(this::value)) {
                  // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                  x.hashCode();
                }
              }
              void consumerOfTheElementType(T t, Comparator<T> c) {
                if (t != null) {
                  for (var x : sorted(t, c)) {
                    x.hashCode();
                  }
                }
              }
              void lambdaThatConsumesTheElementType(T t) {
                if (t != null) {
                  for (var x : sorted(t, (a, b) -> 0)) {
                    x.hashCode();
                  }
                }
              }
              void consumerPassedToAMember(T t, Comparator<T> c) {
                if (t != null) {
                  for (var x : new Box<>(t).sortedBy(c)) {
                    x.hashCode();
                  }
                }
              }
              void consumerOfAWildcard(T t, Comparator<? super T> c) {
                if (t != null) {
                  for (var x : sorted(t, c)) {
                    x.hashCode();
                  }
                }
              }
              void listBeforeVariableArguments(T t, List<T> list) {
                if (t != null) {
                  for (var x : join(list, t, t)) {
                    // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                    x.hashCode();
                  }
                }
              }
              void variableArguments(T t) {
                if (t != null) {
                  for (var x : listOfAll(t, t)) {
                    x.hashCode();
                  }
                }
              }
              void arrayForVariableArguments(T[] array) {
                for (var x : listOfAll(array)) {
                  // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                  x.hashCode();
                }
              }
              void array(T[] array) {
                for (var x : listOfArray(array)) {
                  // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                  x.hashCode();
                }
              }
              void explicitTypeArgument(T t) {
                for (var x : List.<T>of(t)) {
                  // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                  x.hashCode();
                }
              }
              void diamond(T t) {
                if (t != null) {
                  for (var x : new Box<>(t).all()) {
                    x.hashCode();
                  }
                }
              }
              void anonymousDiamond(T t) {
                if (t != null) {
                  for (var x : new Box<>(t) {}.all()) {
                    x.hashCode();
                  }
                }
              }
              void field() {
                for (var x : this.values) {
                  // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                  x.hashCode();
                }
              }
              void listPassedToAMember(T t, List<T> list) {
                if (t != null) {
                  for (var x : new Box<>(t).plus(list)) {
                    // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                    x.hashCode();
                  }
                }
              }
              void listPassedToAWildcardOfAMember(T t, List<T> list) {
                if (t != null) {
                  for (var x : new Box<>(t).plusAll(list)) {
                    // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                    x.hashCode();
                  }
                }
              }
              void nonNullListPassedToAWildcardOfAMember(T t, List<@NonNull T> list) {
                if (t != null) {
                  for (var x : new Box<>(t).plusAll(list)) {
                    x.hashCode();
                  }
                }
              }
              void nullableListPassedToAWildcardOfAMember(T t, List<@Nullable T> list) {
                if (t != null) {
                  // BUG: Diagnostic contains: source has @Nullable T where target requires T
                  for (var x : new Box<>(t).plusAll(list)) {
                    // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                    x.hashCode();
                  }
                }
              }
              void nullableListForAWildcardWithANullableBound(T t, List<@Nullable T> list) {
                if (t != null) {
                  for (var x : withoutNulls(t, list)) {
                    // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                    x.hashCode();
                  }
                }
              }
              void listForAWildcardWithANullableBound(T t, List<T> list) {
                if (t != null) {
                  for (var x : withoutNulls(t, list)) {
                    // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                    x.hashCode();
                  }
                }
              }
              void listForAWildcardWithANullableBoundOfAMember(T t, List<T> list) {
                if (t != null) {
                  for (var x : new Box<>(t).plusAllNullable(list)) {
                    // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                    x.hashCode();
                  }
                }
              }
              void nestedCallPassedToAWildcardOfAMember(T t) {
                if (t != null) {
                  for (var x : new Box<>(t).plusAll(List.of(t))) {
                    x.hashCode();
                  }
                }
              }
              void diamondTakingAWildcard(List<T> list) {
                // BUG: Diagnostic contains: the type argument T for ? extends E admits null
                for (var x : new Box<>(list, "x").all()) {
                  x.hashCode();
                }
              }
              void diamondTakingAList(List<T> list) {
                for (var x : new Box<>(list, 1).all()) {
                  // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                  x.hashCode();
                }
              }
              void explicitClassTypeArgument(T t) {
                for (var x : new Box<T>(t).all()) {
                  // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                  x.hashCode();
                }
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aMemberOfACallResultExcludesNullOnlyWhereTheTypeBeforeInferenceIsOfItsClass() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.List;
            import java.util.Objects;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              static class Box<E> {
                Box(E e) {}
                List<E> all() {
                  throw new UnsupportedOperationException();
                }
                Box<E> self() {
                  return this;
                }
              }
              interface NonNullList<E> extends List<E> {
                NonNullList<E> tail();
              }
              static <E> E same(E e) {
                return e;
              }
              static <E, B extends Box<E>> B boxOf(E e) {
                throw new UnsupportedOperationException();
              }
              void constructedBox(T t) {
                if (t != null) {
                  for (var x : new Box<>(t).all()) {
                    x.hashCode();
                  }
                }
              }
              void typeVariableBoundedByTheClass(T t) {
                if (t != null) {
                  for (var x : boxOf(t).all()) {
                    x.hashCode();
                  }
                }
              }
              void argumentReturnedAsATypeVariable(Box<T> box) {
                for (var x : same(box).all()) {
                  // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                  x.hashCode();
                }
              }
              void argumentOfRequireNonNull(Box<T> box) {
                for (var x : Objects.requireNonNull(box).all()) {
                  // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                  x.hashCode();
                }
              }
              void chainedMember(Box<T> box) {
                for (var x : same(box).self().all()) {
                  // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                  x.hashCode();
                }
              }
              void elementOfACallResult(Box<T> box) {
                for (var x : List.of(box).get(0).all()) {
                  // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                  x.hashCode();
                }
              }
              void varLocal(Box<T> box) {
                var held = same(box);
                for (var x : held.all()) {
                  // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                  x.hashCode();
                }
              }
              void listReturnedAsATypeVariable(List<T> list) {
                for (var x : same(list)) {
                  // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                  x.hashCode();
                }
              }
              void memberThatReturnsItsClass(NonNullList<T> list) {
                for (var x : same(list).tail()) {
                  // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                  x.hashCode();
                }
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aLoopOverACallResultReadsANullableElementWhereInferenceFailuresAreNotReported() {
    makeTestHelperWithArgs(
            JSpecifyJavacConfig.withJSpecifyModeArgs(
                List.of(
                    "-XepOpt:NullAway:OnlyNullMarked=true",
                    "-XepOpt:NullAway:WarnOnGenericInferenceFailure=false")))
        .addSourceLines(
            "Test.java",
            """
            import java.util.List;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              void listOfTheTypeVariable(List<T> list) {
                for (var x : List.copyOf(list)) {
                  // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                  x.hashCode();
                }
              }
              void nestedCallThatExcludesNull(T t) {
                if (t != null) {
                  for (var x : List.copyOf(List.of(t))) {
                    x.hashCode();
                  }
                }
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aLoopOverAVarLocalReadsANonNullElementOnlyWhereTheLocalIsNeverAssignedAgain() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.List;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              static <E> List<E> nonNullListOf(E e) {
                throw new UnsupportedOperationException();
              }
              static <E> List<E> sameList(List<E> list) {
                throw new UnsupportedOperationException();
              }
              void neverAssignedAgain(T t) {
                if (t != null) {
                  var list = nonNullListOf(t);
                  for (var x : list) {
                    x.hashCode();
                  }
                }
              }
              void memberOfACopy(T t) {
                if (t != null) {
                  var list = nonNullListOf(t);
                  var copy = list;
                  for (var x : copy.subList(0, 1)) {
                    x.hashCode();
                  }
                }
              }
              void loopVariable(List<List<T>> lists) {
                for (var inner : lists) {
                  for (var x : inner) {
                    // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                    x.hashCode();
                  }
                }
              }
              void assignedAgain(T t, List<T> other, boolean b) {
                if (t != null) {
                  var list = nonNullListOf(t);
                  if (b) {
                    list = other;
                  }
                  for (var x : list) {
                    // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                    x.hashCode();
                  }
                  // BUG: Diagnostic contains: the type argument T for ? extends E admits null
                  List.copyOf(list);
                }
              }
              void initializedWithAListThatAdmitsNull(List<T> other) {
                var list = sameList(other);
                for (var x : list) {
                  // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                  x.hashCode();
                }
              }
              void elementAddedLater(T t, T other) {
                if (t != null) {
                  var list = nonNullListOf(t);
                  // a false negative: passing a T for an E that excludes null is not reported (#2196)
                  list.add(other);
                  for (var x : list) {
                    x.hashCode();
                  }
                }
              }
              void elementsAddedLater(T t, List<T> other) {
                if (t != null) {
                  var list = nonNullListOf(t);
                  // a false negative: passing a List<T> for a Collection<? extends E> is not reported (#2196)
                  list.addAll(other);
                  for (var x : list) {
                    x.hashCode();
                  }
                }
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aValueOfANonNullTypeArgumentKeepsNoInferredNullnessOutsideItsLoop() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.List;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              static <E> E nonNullFirst(List<E> list) {
                throw new UnsupportedOperationException();
              }
              static <U extends @Nullable Object> U pick(U a, U b) {
                return a;
              }
              static <E> List<E> nonNullListOf(E a, E b) {
                throw new UnsupportedOperationException();
              }
              void valueReadFromAWildcard(List<? extends T> list) {
                var first = nonNullFirst(list);
                var picked = pick(first, "x");
              }
              static <R, S extends @Nullable R> void listUnderASuperWildcard(S s, R r) {
                var list = nonNullListOf(s, r);
                // BUG: Diagnostic contains: source has @NonNull R where target requires a supertype of @Nullable R
                List<? super @Nullable R> sink = list;
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aGenericMethodReferenceKeepsTheNestedAnnotationsOfTheFunctionalInterface() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.Collection;
            import java.util.List;
            import java.util.Map;
            import java.util.function.BiFunction;
            import java.util.function.Consumer;
            import java.util.function.Function;
            import java.util.function.Supplier;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              static <V> V identity(V v) {
                return v;
              }
              static <V extends @Nullable Object> V nullableIdentity(V v) {
                return v;
              }
              static <V> List<V> wrap(V v) {
                throw new UnsupportedOperationException();
              }
              static <V> V make() {
                throw new UnsupportedOperationException();
              }
              static <V> V second(V a, V b) {
                return b;
              }
              @SafeVarargs
              static <V> List<V> many(V... vs) {
                throw new UnsupportedOperationException();
              }
              static <V, W> Map<V, W> two(V v, W w) {
                throw new UnsupportedOperationException();
              }
              static <V> @Nullable V orNull(@Nullable V a, V b) {
                return a;
              }
              <V> V member(V v) {
                return v;
              }
              <X> void function(X x, Function<List<@Nullable T>, List<@Nullable T>> f) {}
              <X> void wrapping(X x, Function<List<@Nullable T>, List<List<@Nullable T>>> f) {}
              <X> void supplying(X x, Supplier<List<@Nullable T>> f) {}
              <X> void supplyingLists(X x, Supplier<List<List<@Nullable T>>> f) {}
              <X> void supplyingCollections(X x, Supplier<Collection<List<@Nullable T>>> f) {}
              <X> void consuming(X x, Consumer<List<@Nullable T>> f) {}
              <X> void combining(X x, BiFunction<List<@Nullable T>, List<@Nullable T>, List<@Nullable T>> f) {}
              <X> void collecting(
                  X x,
                  BiFunction<List<@Nullable T>, List<@Nullable T>, Collection<List<@Nullable T>>> f) {}
              <X> void mapping(
                  X x, BiFunction<List<T>, List<@Nullable T>, Map<List<T>, List<@Nullable T>>> f) {}
              <X> void nullable(
                  X x,
                  BiFunction<@Nullable List<@Nullable T>, List<@Nullable T>, @Nullable List<@Nullable T>>
                      f) {}
              <X> void unbound(X x, BiFunction<Test<T>, List<@Nullable T>, List<@Nullable T>> f) {}
              <X> void array(X x, Function<@Nullable T[], @Nullable T[]> f) {}
              void nonGeneric(Function<List<@Nullable T>, List<@Nullable T>> f) {}
              void oneAnnotationThroughout() {
                function("x", Test::identity);
                function("x", Test::nullableIdentity);
                function("x", this::member);
                wrapping("x", Test::wrap);
                supplying("x", Test::make);
                supplyingLists("x", Test::many);
                supplyingCollections("x", Test::many);
                consuming("x", Test::wrap);
                combining("x", Test::second);
                collecting("x", Test::many);
                mapping("x", Test::two);
                nullable("x", Test::orNull);
                unbound("x", Test::member);
                array("x", Test::identity);
                nonGeneric(Test::identity);
              }
              <X> void adding(X x, Function<List<T>, List<@Nullable T>> f) {}
              void nonGenericAdding(Function<List<T>, List<@Nullable T>> f) {}
              <X> void mixing(X x, BiFunction<List<@Nullable T>, List<T>, List<@Nullable T>> f) {}
              <X> void swapping(X x, BiFunction<List<T>, List<@Nullable T>, Map<List<T>, List<T>>> f) {}
              void anAnnotationThatDiffersBetweenTwoUsesOfOneVariable() {
                // BUG: Diagnostic contains: referenced method returns List<T>, but functional interface method returns List<@Nullable T>
                adding("x", Test::identity);
                // BUG: Diagnostic contains: referenced method returns List<T>, but functional interface method returns List<@Nullable T>
                nonGenericAdding(Test::identity);
                // BUG: Diagnostic contains: parameter type of referenced method is List<@Nullable T>, but parameter in functional interface method has type List<T>
                mixing("x", Test::second);
                // BUG: Diagnostic contains: referenced method returns Map<List<T>, List<@Nullable T>>, but functional interface method returns Map<List<T>, List<T>>
                swapping("x", Test::two);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aGenericMethodReferenceIsCheckedAgainstTheNestedAnnotationsOfAWildcardTarget() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.List;
            import java.util.function.Function;
            import java.util.function.Supplier;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              static <V> List<V> make() {
                throw new UnsupportedOperationException();
              }
              static <V> List<V> wrap(V v) {
                throw new UnsupportedOperationException();
              }
              void producer(Supplier<List<? extends List<@Nullable T>>> s) {}
              void consumer(Supplier<List<? super List<@Nullable T>>> s) {}
              <X extends @Nullable Object> void genericProducer(
                  X x, Supplier<List<? extends List<@Nullable X>>> s) {}
              void wrapping(Function<List<@Nullable T>, List<? extends List<@Nullable T>>> f) {}
              void dropping(Function<List<@Nullable T>, List<? extends List<T>>> f) {}
              void references(T t) {
                producer(Test::make);
                consumer(Test::make);
                genericProducer(t, Test::make);
                wrapping(Test::wrap);
                // BUG: Diagnostic contains: referenced method returns List<List<@Nullable T>>, but functional interface method returns List<? extends List<T>>
                dropping(Test::wrap);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aTypeVariableNestedBelowAWildcardOfTheTargetTakesTheAnnotationsOfTheTarget() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.ArrayList;
            import java.util.Collection;
            import java.util.List;
            import java.util.function.Function;
            import java.util.function.Supplier;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              static class Box<E> {
                class Inner {}
              }
              static <V> List<List<V>> lists() {
                throw new UnsupportedOperationException();
              }
              static <V> List<V[]> arrays() {
                throw new UnsupportedOperationException();
              }
              static <V> List<Box<V>> boxes() {
                throw new UnsupportedOperationException();
              }
              static <V> List<Box<V>.Inner> innerClasses() {
                throw new UnsupportedOperationException();
              }
              static <V> List<List<List<V>>> listsOfLists() {
                throw new UnsupportedOperationException();
              }
              static <V> List<List<V[]>> listsOfArrays() {
                throw new UnsupportedOperationException();
              }
              static <V> List<List<V>[]> arraysOfLists() {
                throw new UnsupportedOperationException();
              }
              static <V> List<List<V>> wrap(V v) {
                throw new UnsupportedOperationException();
              }
              static <V> List<V[]> wrapInArray(V v) {
                throw new UnsupportedOperationException();
              }
              void extendsList(Supplier<List<? extends List<List<@Nullable T>>>> s) {}
              void superList(Supplier<List<? super List<List<@Nullable T>>>> s) {}
              void extendsArray(Supplier<List<? extends List<@Nullable T>[]>> s) {}
              void extendsBox(Supplier<List<? extends Box<List<@Nullable T>>>> s) {}
              void extendsInner(Supplier<List<? extends Box<List<@Nullable T>>.Inner>> s) {}
              void extendsListOfLists(Supplier<List<? extends List<List<List<@Nullable T>>>>> s) {}
              void nestedWildcards(Supplier<List<? extends List<? extends List<List<@Nullable T>>>>> s) {}
              void extendsListOfArrays(Supplier<List<? extends List<List<@Nullable T>[]>>> s) {}
              void extendsArrayOfLists(Supplier<List<? extends List<List<@Nullable T>>[]>> s) {}
              void extendsSupertype(Supplier<List<? extends Collection<List<@Nullable T>>>> s) {}
              void superSubtype(Supplier<List<? super ArrayList<List<@Nullable T>>>> s) {}
              void extendsObject(Supplier<List<? extends Object>> s) {}
              void wrapping(Function<List<@Nullable T>, List<? extends List<List<@Nullable T>>>> f) {}
              void dropping(Function<List<@Nullable T>, List<? extends List<List<T>>>> f) {}
              void droppingInSuper(Function<List<@Nullable T>, List<? super List<List<T>>>> f) {}
              void droppingInArray(Function<List<@Nullable T>, List<? extends List<T>[]>> f) {}
              void references() {
                extendsList(Test::lists);
                superList(Test::lists);
                extendsArray(Test::arrays);
                extendsBox(Test::boxes);
                extendsInner(Test::innerClasses);
                extendsListOfLists(Test::listsOfLists);
                nestedWildcards(Test::lists);
                nestedWildcards(Test::listsOfLists);
                extendsListOfArrays(Test::listsOfArrays);
                extendsArrayOfLists(Test::arraysOfLists);
                extendsSupertype(Test::lists);
                superSubtype(Test::lists);
                extendsObject(Test::arrays);
                wrapping(Test::wrap);
                // BUG: Diagnostic contains: referenced method returns List<List<List<@Nullable T>>>, but functional interface method returns List<? extends List<List<T>>>
                dropping(Test::wrap);
                // BUG: Diagnostic contains: referenced method returns List<List<List<@Nullable T>>>, but functional interface method returns List<? super List<List<T>>>
                droppingInSuper(Test::wrap);
                // BUG: Diagnostic contains: referenced method returns List<List<@Nullable T> []>, but functional interface method returns List<? extends List<T> []>
                droppingInArray(Test::wrapInArray);
              }
            }
            """)
        .doTest();
  }

  /**
   * The reports on {@code identity} show that the setup reports a mismatch where javac infers the
   * class of the argument.
   */
  @Test
  public void aGenericMethodReferenceIsAcceptedWhereJavacInfersAnotherClassThanThatOfTheArgument() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.ArrayList;
            import java.util.LinkedList;
            import java.util.List;
            import java.util.function.BiConsumer;
            import java.util.function.BiFunction;
            import java.util.function.Function;
            import java.util.function.ToIntFunction;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              static <V> V identity(V v) {
                return v;
              }
              static <V> V second(V a, V b) {
                return b;
              }
              static <V> V head(List<V> list) {
                throw new UnsupportedOperationException();
              }
              static <V> List<V> same(List<V> list) {
                return list;
              }
              static <V> int size(List<? extends V> list) {
                return 0;
              }
              interface Base {}
              interface Named {}
              static class First implements Base, Named {}
              static class Second implements Base, Named {}
              interface ThreeArguments<A, B, C, R extends @Nullable Object> {
                R apply(A a, B b, C c);
              }
              static <V> V besideStrings(V v, List<? extends List<String>> strings) {
                return v;
              }
              static <V extends @Nullable Object, W> W besideCapture(List<V> list, W w) {
                return w;
              }
              static <V, W> W besideLeastUpperBound(V a, V b, W w) {
                return w;
              }
              void leastUpperBound(
                  BiFunction<ArrayList<@Nullable T>, LinkedList<@Nullable T>, List<@Nullable T>> f) {}
              void leastUpperBoundOfArguments(
                  BiConsumer<ArrayList<@Nullable T>, LinkedList<@Nullable T>> f) {}
              void leastUpperBoundWithoutATypeVariable(
                  BiFunction<ArrayList<@Nullable String>, LinkedList<String>, List<? extends @Nullable String>> f) {}
              void supertype(BiFunction<ArrayList<@Nullable T>, List<@Nullable T>, List<@Nullable T>> f) {}
              void arrays(
                  BiFunction<ArrayList<@Nullable T>[], List<@Nullable T>[], List<@Nullable T>[]> f) {}
              void capture(Function<List<? extends List<@Nullable T>>, List<@Nullable T>> f) {}
              void lowerBoundedCapture(
                  Function<List<? super List<@Nullable T>>, List<? super List<@Nullable T>>> f) {}
              void wildcardParameter(ToIntFunction<List<ArrayList<@Nullable T>>> f) {}
              void subclass(Function<ArrayList<@Nullable T>, List<@Nullable T>> f) {}
              void adding(Function<ArrayList<T>, List<@Nullable T>> f) {}
              void dropping(Function<ArrayList<@Nullable T>, List<T>> f) {}
              void droppingBesideStrings(
                  BiFunction<ArrayList<@Nullable T>, List<? extends List<String>>, List<T>> f) {}
              void droppingBesideACapture(
                  BiFunction<List<? extends T>, ArrayList<@Nullable T>, List<T>> f) {}
              void droppingBesideALeastUpperBound(
                  ThreeArguments<First, Second, ArrayList<@Nullable T>, List<T>> f) {}
              void references() {
                leastUpperBound(Test::second);
                leastUpperBoundOfArguments(Test::second);
                leastUpperBoundWithoutATypeVariable(Test::second);
                supertype(Test::second);
                arrays(Test::second);
                capture(Test::head);
                lowerBoundedCapture(Test::same);
                wildcardParameter(Test::size);
                subclass(Test::identity);
                // BUG: Diagnostic contains: referenced method returns ArrayList<T>, but functional interface method returns List<@Nullable T>
                adding(Test::identity);
                // BUG: Diagnostic contains: referenced method returns ArrayList<@Nullable T>, but functional interface method returns List<T>
                dropping(Test::identity);
                // BUG: Diagnostic contains: referenced method returns ArrayList<@Nullable T>, but functional interface method returns List<T>
                droppingBesideStrings(Test::besideStrings);
                // BUG: Diagnostic contains: referenced method returns ArrayList<@Nullable T>, but functional interface method returns List<T>
                droppingBesideACapture(Test::besideCapture);
                // BUG: Diagnostic contains: referenced method returns ArrayList<@Nullable T>, but functional interface method returns List<T>
                droppingBesideALeastUpperBound(Test::besideLeastUpperBound);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void
      aGenericMethodReferenceWhoseVariableNestsANullableTypeIsRejectedUnderAnInferredFormal() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.ArrayList;
            import java.util.Collections;
            import java.util.List;
            import java.util.function.Function;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static <X extends @Nullable Object> X head(List<X> list) {
                throw new UnsupportedOperationException();
              }
              static class Mapped<E extends @Nullable Object> {
                <P extends @Nullable Object> Mapped(P p, Function<P, E> f) {}
              }
              static <P extends @Nullable Object, E extends @Nullable Object> void map(P p, Function<P, E> f) {}
              void nullableElements(List<@Nullable String> list) {
                // false positives: no nested annotation of P reaches the type variable of the reference
                // BUG: Diagnostic contains: parameter type of referenced method is List<String>, but parameter in functional interface method has type List<@Nullable String>
                new Mapped<>(list, Test::head);
                // BUG: Diagnostic contains: parameter type of referenced method is List<? extends String>, but parameter in functional interface method has type List<@Nullable String>
                new Mapped<>(list, Collections::unmodifiableList);
                // BUG: Diagnostic contains: parameter type of referenced method is List<String>, but parameter in functional interface method has type List<@Nullable String>
                map(list, Test::head);
              }
              void constructorReference(List<@Nullable String> list) {
                new Mapped<>(list, ArrayList::new);
              }
              void nonNullElements(List<String> list) {
                new Mapped<>(list, Test::head);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aValueReadFromACaptureIsRejectedByItsOwnContainerWhereItsUpperBoundAdmitsNull() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.function.Consumer;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              interface Cell<V extends @Nullable Object> {
                V get();
                void set(V v);
              }
              static <U extends @Nullable Object> void with(Cell<U> cell, Consumer<Cell<U>> consumer) {}
              void superTypeVariable(Cell<? super T> cell) {
                // a false positive: the value has the type of the parameter, but is read as @Nullable Object
                // BUG: Diagnostic contains: passing @Nullable parameter 'c.get()' where @NonNull is required
                with(cell, c -> c.set(c.get()));
              }
              void unbounded(Cell<?> cell) {
                // a false positive, for the same reason
                // BUG: Diagnostic contains: passing @Nullable parameter 'c.get()' where @NonNull is required
                with(cell, c -> c.set(c.get()));
              }
              void extendsTypeVariable(Cell<? extends T> cell) {
                with(cell, c -> c.set(c.get()));
              }
              void dereferenced(Cell<? super T> cell) {
                // BUG: Diagnostic contains: dereferenced expression 'c.get()' is @Nullable
                with(cell, c -> c.get().hashCode());
              }
            }
            """)
        .doTest();
  }

  @Test
  public void argumentsWithDifferentTypeArgumentsAreRejectedEvenWhereAWildcardFitsBoth() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.List;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              static class Box<V extends @Nullable Object> {}
              static class Pair<E> {
                <W> Pair(W a, W b, E e) {}
              }
              static <E extends @Nullable Object> List<E> listOf(E a, E b) {
                throw new UnsupportedOperationException();
              }
              static <W> void pair(W a, W b) {}
              void nestedCallFirst(T t, List<String> strings) {
                // a false positive: List<? extends @Nullable Object> fits both arguments (#1932)
                // BUG: Diagnostic contains: incompatible nullability in type argument for E of List: a non-wildcard type argument must have the same nullability in source and target; source has String where target requires @Nullable Object
                listOf(listOf(t, "a"), strings).size();
              }
              void nestedCallLast(T t, List<String> strings) {
                // a false positive: List<? extends @Nullable Object> fits both arguments (#1932)
                // BUG: Diagnostic contains: incompatible nullability in type argument for E of List: source has @Nullable Object where target requires String
                listOf(strings, listOf(t, "a")).size();
              }
              void genericConstructor(Box<?> any, Box<String> string) {
                // a false positive: Box<? extends @Nullable Object> fits both arguments (#1932)
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for V of Box: source has @Nullable Object where target requires Object
                new Pair<>(any, string, "x");
              }
              void genericMethod(Box<?> any, Box<String> string) {
                pair(any, string);
              }
              void nestedCallWithoutATypeVariable(List<String> strings) {
                listOf(listOf(1, "a"), strings).size();
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aTypeVariableWithANullableBoundChangesNoReportWithJSpecifyModeAlone() {
    makeTestHelperWithArgs(
            List.of(
                "-XepOpt:NullAway:OnlyNullMarked=true",
                JSpecifyJavacConfig.JSPECIFY_MODE_FLAG,
                JSpecifyJavacConfig.ADD_TYPE_ANNOTATIONS_FLAG))
        .addSourceLines(
            "Test.java",
            """
            import java.util.List;
            import java.util.Objects;
            import java.util.function.Function;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              static <U extends @Nullable Object> U pick(U a, U b) {
                return a;
              }
              static <E extends @Nullable Object> List<E> of(E a, E b) {
                throw new UnsupportedOperationException();
              }
              static class C<E> {
                <U> C(U a, U b) {}
              }
              static <U> void m(U a, U b) {}
              static <V> V identity(V v) {
                return v;
              }
              <X> void takeFn(X x, Function<List<T>, List<@Nullable T>> f) {}
              static class Mapped<E extends @Nullable Object> {
                <W extends @Nullable Object> Mapped(W w, Function<W, E> f) {}
              }
              static class ListAndElement<E> {
                <W extends @Nullable Object> ListAndElement(List<W> ws, W w, E e) {}
              }
              static <U extends @Nullable Object> U nullableIdentity(U u) {
                return u;
              }
              static <A extends @Nullable Object> void apply(A a, Function<A, A> f) {}
              static <R extends @Nullable Object, U extends R> R viaBound(U a, U b) {
                return a;
              }
              static <R extends @Nullable Object, U extends R> R viaBoundOne(U a) {
                return a;
              }
              void typeVariable(T t) {
                pick(t, "x").toString();
              }
              void typeVariableThroughADeclaredBound(T t) {
                viaBound(t, "x").toString();
              }
              void nullThroughADeclaredBound() {
                viaBoundOne(null).toString();
              }
              void typeVariableAfterRequireNonNull(T t) {
                T checked = Objects.requireNonNull(t);
                pick(checked, "x").toString();
              }
              void typeVariableInAnEnhancedFor(T t) {
                for (Object o : of(t, "x")) {
                  o.toString();
                }
              }
              void nullableArgument(@Nullable String s) {
                // BUG: Diagnostic contains: dereferenced expression 'pick(s, "x")' is @Nullable
                pick(s, "x").toString();
              }
              void genericConstructorAtADiamond(List<T> a, List<@Nullable T> b) {
                var c = new C<>(a, b);
              }
              void genericMethod(List<T> a, List<@Nullable T> b) {
                // BUG: Diagnostic contains: incompatible nullability in type argument for E of List: source has @Nullable T where target requires T
                m(a, b);
              }
              void genericMethodReferenceUnderAGenericCall() {
                takeFn("x", Test::identity);
              }
              void genericMethodReferenceTakingANullableArgument(@Nullable String s) {
                apply(s, Test::nullableIdentity);
              }
              void genericConstructorTakingAListOfNullableElements(List<@Nullable String> l) {
                var c =
                    new ListAndElement<>(
                        // a false positive that JSpecifyExperimental removes
                        // BUG: Diagnostic contains: incompatible nullability in type argument for E of List: source has @Nullable String where target requires W
                        l,
                        // a false positive: the check of a null argument ignores the nullness inferred for W (#1825)
                        // BUG: Diagnostic contains: passing @Nullable parameter 'null' where @NonNull is required
                        null,
                        "x");
              }
              void genericMethodReferenceUnderADiamond(@Nullable String s) {
                var mapped =
                    new Mapped<>(
                        // a false positive: the check of a null argument ignores the nullness inferred for W (#1825)
                        // BUG: Diagnostic contains: passing @Nullable parameter 's' where @NonNull is required
                        s,
                        Test::nullableIdentity);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aCaptureOfAWildcardBoundedByATypeVariableIsReadWithoutJSpecifyExperimental() {
    makeTestHelperWithArgs(
            List.of(
                "-XepOpt:NullAway:OnlyNullMarked=true",
                JSpecifyJavacConfig.JSPECIFY_MODE_FLAG,
                JSpecifyJavacConfig.ADD_TYPE_ANNOTATIONS_FLAG,
                "-XepOpt:NullAway:HandleWildcardGenerics=true"))
        .addSourceLines(
            "Test.java",
            """
            import java.util.List;
            import java.util.function.Consumer;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              static class Box<E extends @Nullable Object> {
                E get() {
                  throw new UnsupportedOperationException();
                }
              }
              static <U extends @Nullable Object> U first(List<U> list) {
                throw new UnsupportedOperationException();
              }
              static <X extends @Nullable Object> X ret(X x) {
                return x;
              }
              static <X extends @Nullable Object> void accept(X x) {}
              static void nonNullParameter(Object o) {}
              void callResultThroughAGenericCallDereferenced(List<? extends T> list) {
                ret(first(list)).toString();
              }
              void callResultIntoAGenericParameter(List<? extends T> list) {
                accept(first(list));
              }
              void memberCallResultIntoAGenericParameter(Box<? extends T> b) {
                accept(b.get());
              }
              Object memberCallResultReturnedThroughAGenericCall(Box<? extends T> b) {
                return ret(b.get());
              }
              T memberCallResultReturnedAsTheTypeVariable(Box<? extends T> b) {
                return ret(b.get());
              }
              static class Cell<X extends @Nullable Object> {
                X get() {
                  throw new UnsupportedOperationException();
                }
                void set(X x) {}
                void each(Consumer<Cell<X>> f) {}
              }
              void memberCallResultIntoItsOwnContainer(Cell<? extends T> c) {
                c.each(k -> k.set(k.get()));
              }
              void memberCallResultIntoANonNullParameter(Box<? extends T> b) {
                // BUG: Diagnostic contains: passing @Nullable parameter 'b.get()'
                nonNullParameter(b.get());
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aTypeVariableWithANullableBoundFailsNoInferenceWithoutJSpecifyExperimental() {
    makeTestHelperWithArgs(
            List.of(
                "-XepOpt:NullAway:OnlyNullMarked=true",
                JSpecifyJavacConfig.JSPECIFY_MODE_FLAG,
                JSpecifyJavacConfig.ADD_TYPE_ANNOTATIONS_FLAG,
                "-XepOpt:NullAway:HandleWildcardGenerics=true",
                "-XepOpt:NullAway:WarnOnGenericInferenceFailure=true"))
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              static class Box<E extends @Nullable Object> {}
              static <U> U nonNullVariable(Box<? extends U> b) {
                throw new UnsupportedOperationException();
              }
              static <U extends @Nullable Object> U pick(U a, U b) {
                return a;
              }
              static class GenericConstructor<E> {
                <W> GenericConstructor(Box<? extends W> b) {}
              }
              static class NullableGenericConstructor<E> {
                <W extends @Nullable Object> NullableGenericConstructor(Box<? extends W> b) {}
              }
              static class Sink<E> {
                <W extends @Nullable Object> Sink(java.util.List<? super W> target) {}
              }
              void typeVariableIntoADiamondWhoseVariableAdmitsNull(Box<T> b) {
                var c = new NullableGenericConstructor<>(b);
                var s = new Sink<>(new java.util.ArrayList<Object>());
              }
              void typeVariable(Box<T> b) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has T where target requires @NonNull T
                Object o = nonNullVariable(b);
              }
              void typeVariableIntoADiamond(Box<T> b) {
                // not reported, a known false negative: NullAway infers no W for a generic
                // constructor without JSpecifyExperimental (#1585)
                var c = new GenericConstructor<>(b);
              }
              void nullableTypeArgumentIntoADiamond(Box<@Nullable String> b) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has @Nullable String where target requires W
                var c = new GenericConstructor<>(b);
              }
              static <R extends @Nullable Object, U extends R> R viaBound(U a, U b) {
                return a;
              }
              static <R extends @Nullable Object, U extends R> R viaBoundOne(U a) {
                return a;
              }
              void typeVariableIntoAClassTypeResult(T t) {
                pick(t, "x").toString();
              }
              void typeVariableThroughADeclaredBound(T t) {
                viaBound(t, "x").toString();
              }
              void nullThroughADeclaredBound() {
                viaBoundOne(null).toString();
              }
              void nullableTypeArgument(Box<@Nullable String> b) {
                // BUG: Diagnostic contains: inference failure
                Object o = nonNullVariable(b);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aCaptureIsJudgedByItsWildcardBoundOutsideTheInferredTypeOfAGenericCall() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.Map;
            import java.util.Set;
            import java.util.concurrent.CompletableFuture;
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Box<E extends @Nullable Object> {}
              static <U extends @Nullable Object> U id(U u) {
                return u;
              }
              interface ConcreteRequirement<T extends @Nullable Object> {
                Box<? extends T> get();
                Box<? extends @NonNull T> getNonNull();
                default Box<? extends Object> passCall() {
                  // BUG: Diagnostic contains: source: Box<capture of ? extends T>
                  return get();
                }
                default Box<? extends Object> passVariable(Box<? extends T> b) {
                  // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has T where target requires Object
                  return b;
                }
                default void assignCall() {
                  // BUG: Diagnostic contains: source: Box<capture of ? extends T>
                  Box<? extends Object> x = get();
                }
                default Box<? extends Object> passNonNullCall() {
                  return getNonNull();
                }
                default Box<? extends Object> passNonNullCallThroughInference() {
                  return id(getNonNull());
                }
                default Box<? extends Object> passParenthesizedNonNullCallThroughInference() {
                  return (id(getNonNull()));
                }
                default Box<? extends Object> passNonNullCallThroughAVarLocal() {
                  var v = id(getNonNull());
                  return v;
                }
                // not reported, a known false negative: inference drops the annotations that would
                // tell this bound from that of getNonNull() (#1585, #2195)
                default Box<? extends Object> passCallThroughInference() {
                  return id(get());
                }
              }
              static class RunnableBox<E extends @Nullable Runnable> {}
              interface IntersectionRequirement<V extends @Nullable Object> {
                RunnableBox<? extends @NonNull V> loadAll();
                // inference drops the @NonNull (#1585), and the bound of the capture is the
                // intersection V & @Nullable Runnable, which is a subtype of V
                default CompletableFuture<? extends RunnableBox<? extends V>> async() {
                  return CompletableFuture.supplyAsync(() -> loadAll());
                }
              }
              interface IntersectionDirectRequirement<V extends @Nullable Object> {
                RunnableBox<? extends V> loadAll();
                // the capture's bound is V & @Nullable Runnable, and neither element excludes null
                default RunnableBox<? extends @NonNull Runnable> pass() {
                  // BUG: Diagnostic contains: source: RunnableBox<capture of ? extends V>
                  return loadAll();
                }
              }
              interface IntersectionToItsElement<V extends @Nullable Object> {
                RunnableBox<? extends V> loadAll();
                // the capture's bound V & @Nullable Runnable reaches V through its element V
                default RunnableBox<? extends V> pass() {
                  return loadAll();
                }
              }
              interface AllInterfaceIntersection {
                RunnableBox<? extends @Nullable AutoCloseable> load();
                // the capture's bound @Nullable AutoCloseable & @Nullable Runnable has no element
                // that excludes null; javac adds an implicit Object element that is not written
                default RunnableBox<? extends @NonNull Runnable> pass() {
                  // BUG: Diagnostic contains: source: RunnableBox<capture of ? extends @Nullable AutoCloseable>
                  return load();
                }
              }
              interface IntersectionReachingNoElement<
                  W extends @Nullable Object, V extends @Nullable W> {
                RunnableBox<? extends V> loadAll();
                // V reaches W only through the nullable link V extends @Nullable W
                default RunnableBox<? extends W> pass() {
                  // BUG: Diagnostic contains: source: RunnableBox<capture of ? extends V>
                  return loadAll();
                }
              }
              interface BareRequirement<K, V extends @Nullable Object> {
                Map<? extends K, ? extends V> loadAll();
                default Map<? extends K, ? extends V> pass() {
                  return loadAll();
                }
              }
              interface NonNullProjectionOfAnIntermediateVariable<
                  V extends @Nullable Object, S extends @Nullable V> {
                Map<String, ? extends @NonNull S> loadAll();
                default CompletableFuture<? extends Map<String, ? extends V>> loadAllAsync() {
                  return CompletableFuture.supplyAsync(() -> loadAll());
                }
              }
              interface NonNullProjectionRequirement<K, V extends @Nullable Object> {
                Map<? extends K, ? extends @NonNull V> loadAll(Set<? extends K> keys);
                default CompletableFuture<? extends Map<? extends K, ? extends @NonNull V>> asyncLoadAll(
                    Set<? extends K> keys) {
                  return CompletableFuture.supplyAsync(() -> loadAll(keys));
                }
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aGenericMethodOverrideMeetsAWildcardBoundedByTheOverriddenMethodTypeVariable() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.function.Function;
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Box<E extends @Nullable Object> {}
              interface Mapper<T extends @Nullable Object> {
                <R extends @Nullable Object> Mapper<R> map(Function<? super T, ? extends R> f);
                <V extends @Nullable Object> Box<? extends V> wrap(V v);
                <V extends @Nullable Object> Box<? extends @NonNull V> get();
                <V extends @Nullable Object> Box<? extends @NonNull V> getWildcard();
              }
              abstract static class Impl<T extends @Nullable Object> implements Mapper<T> {
                @Override
                public abstract <R extends @Nullable Object> Mapper<R> map(
                    Function<? super T, ? extends R> f);
                @Override
                public abstract <V extends @Nullable Object> Box<V> wrap(V v);
              }
              abstract static class NonNullProjection<T extends @Nullable Object> implements Mapper<T> {
                @Override
                public abstract <R extends @Nullable Object> Mapper<R> map(
                    // BUG: Diagnostic contains: mismatched type parameter nullability
                    Function<? super T, ? extends @NonNull R> f);
                @Override
                public abstract <V extends @Nullable Object> Box<V> wrap(V v);
              }
              abstract static class Narrowed<T extends @Nullable Object> implements Mapper<T> {
                @Override
                // BUG: Diagnostic contains: Method type variable R has a non-null upper bound
                public abstract <R>
                    // a report on the parameter's own line would fail the test as unexpected
                    Mapper<R> map(
                        Function<? super T, ? extends R> f);
                @Override
                public abstract <V extends @Nullable Object> Box<V> wrap(V v);
                @Override
                // BUG: Diagnostic contains: Method type variable U has a non-null upper bound
                public abstract <U>
                    // a report on the method name's line would fail the test as unexpected
                    Box<U>
                    get();
                @Override
                // BUG: Diagnostic contains: Method type variable U has a non-null upper bound
                public abstract <U>
                    Box<? extends U>
                    getWildcard();
              }
            }
            """)
        .doTest();
  }

  @Test
  public void anUninferredTypeVariableRejectsOnlyAnExplicitlyNullableTypeArgument() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.List;
            import java.util.function.Consumer;
            import java.util.function.Function;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              static class Box<E extends @Nullable Object> {}
              static class NullableConsumer {
                <U extends @Nullable Object> NullableConsumer(Box<? extends U> input) {}
              }
              static class GenericNullableConsumer<E> {
                <U extends @Nullable Object> GenericNullableConsumer(Box<? extends U> input) {}
              }
              static class StrictConsumer {
                <U> StrictConsumer(Box<? extends U> input) {}
              }
              static class Copier {
                <U extends @Nullable Object> Copier(List<? extends U> source, List<? super U> target) {}
              }
              interface Sink {
                <V extends @Nullable Object> void accept(List<V> elements);
              }
              static <U extends @Nullable Object> List<U> singleton(U value) {
                use(Test::singleton);
                throw new UnsupportedOperationException();
              }
              static <U> void take(Box<? extends U> input) {}
              static <U extends @Nullable Object> void takeAny(Box<? extends U> input) {}
              static void takeNonNull(List<? extends Object> elements) {}
              static void use(Function<String, List<? extends Object>> f) {}
              static void useBoxes(Consumer<Box<@Nullable String>> c) {}
              static void useSink(Sink sink) {}
              void aTypeVariableWhoseBoundAdmitsNull(Box<T> input) {
                new NullableConsumer(input);
                new GenericNullableConsumer<String>(input);
                new NullableConsumer(input) {};
                new <T>NullableConsumer(input);
                use(Test::singleton);
              }
              void aTypeVariableWhoseBoundAdmitsNullIntoOneThatExcludesIt(Box<T> input) {
                // not reported, a known false negative: NullAway infers no U for a generic
                // constructor called without a diamond (#2191)
                new StrictConsumer(input);
              }
              void anExplicitlyNullableTypeArgument(
                  Box<@Nullable String> nullable, List<@Nullable String> source, List<String> target) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has @Nullable String where target requires U
                new StrictConsumer(nullable);
                // BUG: Diagnostic contains: source: List<@Nullable String>
                new Copier(source, target);
                // BUG: Diagnostic contains: inference failure: type variable U is constrained to be @Nullable, but its upper bound requires it to be @NonNull
                useBoxes(Test::take);
              }
              void explicitMethodReferenceTypeArguments() {
                useBoxes(Test::<@Nullable String>takeAny);
                // BUG: Diagnostic contains: parameter type of referenced method is Box<? extends String>
                useBoxes(Test::<String>takeAny);
              }
              void aTypeVariableOfAGenericFunctionalInterfaceMethodKeepsItsBound() {
                // BUG: Diagnostic contains: parameter type of referenced method is List<? extends Object>
                useSink(Test::takeNonNull);
              }
              <U extends @Nullable Object> void aTypeVariableInScope(Box<U> box) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has U where target requires Object
                Box<? extends Object> nonNull = box;
              }
              void referencedBeforeItsDeclaration() {
                use(Test::boxed);
              }
              static <U extends @Nullable Object> List<U> boxed(U value) {
                Box<U> box = new Box<>();
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has U where target requires Object
                Box<? extends Object> nonNull = box;
                throw new UnsupportedOperationException();
              }
              void constructedBeforeItsDeclaration(Box<String> input) {
                new Checked(input);
              }
              static class Checked {
                <U extends @Nullable Object> Checked(Box<? extends U> input) {
                  Box<U> box = new Box<>();
                  // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has U where target requires Object
                  Box<? extends Object> nonNull = box;
                }
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aTypeVariableInScopeIsJudgedByItsBoundWhereItsOwnDeclarationRefersToItself() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.function.Consumer;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Box<E extends @Nullable Object> {}
              static class Taker<X extends @Nullable Object> {
                void take(Consumer<Box<X>> c) {}
              }
              static class Recursive {
                <U extends @Nullable Object, S extends @Nullable U> Recursive(Box<? extends U> u, Box<S> s) {
                  new <U, U>Recursive(u(), u());
                  // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has S where target requires U
                  new <U, S>Recursive(s, s);
                  // not reported, a known false negative: NullAway infers no U for a generic
                  // constructor called without a diamond (#2191)
                  new Recursive(s, s);
                }
              }
              static class RecursiveDiamond<E extends @Nullable Object> {
                <U extends @Nullable Object, S extends @Nullable U> RecursiveDiamond(
                    Box<U> fixed, Box<? extends U> u, Box<S> s) {
                  new RecursiveDiamond<>(fixed, fixed, s);
                  // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has S where target requires U
                  new RecursiveDiamond<>(fixed, s, s);
                }
              }
              static <B extends @Nullable Object> Box<B> u() {
                throw new UnsupportedOperationException();
              }
              static <U extends @Nullable Object, S extends @Nullable U> void method(Box<? extends U> u) {
                new Taker<U>().take(Test::<U, S>method);
                // BUG: Diagnostic contains: parameter type of referenced method is Box<? extends U>
                new Taker<S>().take(Test::<U, S>method);
                new Taker<S>().take(Test::method);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void anOverrideReturnTypeMustKeepANonNullProjection() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.List;
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            interface Test<V extends @Nullable Object> {
              List<? extends @NonNull V> get();
              interface Widened<V extends @Nullable Object> extends Test<V> {
                // BUG: Diagnostic contains: Method returns List<V>, but overridden method returns List<? extends @NonNull V>, which has mismatched type parameter nullability
                @Override List<V> get();
              }
              interface Kept<V extends @Nullable Object> extends Test<V> {
                @Override List<@NonNull V> get();
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aNonNullProjectionLostInInferenceIsNotReported() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.List;
            import java.util.Objects;
            import java.util.Optional;
            import java.util.function.Consumer;
            import java.util.function.Function;
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            abstract class Test<T extends @Nullable Object> {
              static class Box<E extends @Nullable Object> {
                Box<E> field = this;
                Box<E> self() {
                  return this;
                }
                void each(Consumer<? super E> c) {}
              }
              record Cell<E extends @Nullable Object>(Box<? extends @NonNull E> box) {}
              static <U extends @Nullable Object> U id(U u) {
                return u;
              }
              static void take(Box<? extends Object> b) {}
              static void takeFunction(Function<String, ? extends Box<? extends Object>> f) {}
              static <R extends @Nullable Object> Function<String, R> wrap(Function<String, R> f) {
                return f;
              }
              abstract Box<? extends @NonNull T> nonNull();
              abstract List<@NonNull T> nonNullList();
              Box<? extends @NonNull T> nonNullFor(String s) {
                return nonNull();
              }
              void argument() {
                take(id(nonNull()));
              }
              void assignment() {
                Box<? extends Object> x = id(nonNull());
              }
              Box<? extends Object> branch(boolean c) {
                return c ? id(nonNull()) : id(nonNull());
              }
              Box<? extends Object> varOfAVar() {
                var v = id(nonNull());
                var w = v;
                return w;
              }
              void receiverOfAMethod(Consumer<Object> c) {
                take(id(nonNull()).self());
                id(nonNull()).each(c);
              }
              void receiverOfAField() {
                take(id(nonNull()).field);
              }
              void varOfAConditional(boolean c) {
                var v = c ? nonNull() : nonNull();
                take(v);
              }
              void varOfASwitch(int i) {
                var v = switch (i) {
                  case 0 -> nonNull();
                  default -> nonNull();
                };
                take(v);
              }
              void varOfALoop(List<Box<? extends @NonNull T>> boxes) {
                for (var b : boxes) {
                  take(b);
                }
              }
              void varOfAPattern(Cell<T> cell) {
                if (cell instanceof Cell<T>(var b)) {
                  take(b);
                }
              }
              void arrayElement() {
                var boxes = id(nonNullArray());
                take(boxes[0]);
              }
              abstract Box<? extends @NonNull T>[] nonNullArray();
              Box<? extends Object> assignmentExpression() {
                var v = id(nonNull());
                return v = id(nonNull());
              }
              void implicitLambdaParameter() {
                Optional.of(nonNull()).ifPresent(b -> take(b));
              }
              void explicitLambdaParameter() {
                Optional.of(nonNull()).ifPresent((Box<? extends @NonNull T> b) -> {});
              }
              void methodReference() {
                Optional.of(nonNull()).ifPresent(Test::take);
                takeFunction(wrap(this::nonNullFor));
              }
              void listOfAProjection(List<Object> all) {
                all.addAll(Objects.requireNonNull(nonNullList()));
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aTypeInferredFromDifferentTypeArgumentsIsNotReported() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.Arrays;
            import java.util.Collection;
            import java.util.List;
            import java.util.Map;
            import java.util.stream.Stream;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Cell<E extends @Nullable Object> {
                Cell(E e) {}
              }
              static <T extends @Nullable Object> void leastUpperBound(List<T> a, List<String> b) {
                for (Collection<?> c : Arrays.asList(a, b)) {
                  c.clear();
                }
                Stream.of(a, b).forEach(List::clear);
              }
              static <E extends @Nullable Object> void two(List<? extends E> a, List<? extends E> b) {}
              static <E extends @Nullable Object> void element(List<? extends E> a, E b) {}
              static class Merged<E extends @Nullable Object> {
                Merged(List<? extends E> a, List<? extends E> b) {}
              }
              @SafeVarargs
              static <E extends @Nullable Object> void any(List<? extends E>... lists) {}
              static <K extends @Nullable Object, V extends @Nullable Object> void maps(
                  Map<? extends K, ? extends V> a, Map<? extends K, ? extends V> b) {}
              static <T extends @Nullable Object> void leastUpperBoundInAParameter(
                  List<List<T>> a, List<List<String>> b, List<String> s) {
                Stream.concat(a.stream(), b.stream()).count();
                two(a, b);
                element(a, s);
                new Merged<>(a, b);
                any(a, b);
              }
              interface Node<E extends @Nullable Object> {}
              interface Named {}
              static class Leaf<E extends @Nullable Object> implements Node<E>, Named {}
              static class Tree<E extends @Nullable Object> implements Node<E>, Named {}
              static <T extends @Nullable Object> void leastUpperBoundIsAnIntersection(
                  List<Leaf<T>> a, List<Tree<String>> b) {
                two(a, b);
                new Merged<>(a, b);
              }
              static <T extends @Nullable Object> void leastUpperBoundInAnAnonymousClass(
                  List<List<T>> a, List<List<String>> b) {
                new Merged<>(a, b) {};
              }
              static class Outer<E extends @Nullable Object> {
                class Inner {}
              }
              static <E extends @Nullable Object> void inner(
                  Outer<? extends E>.Inner a, Outer<? extends E>.Inner b) {}
              static <T extends @Nullable Object> void leastUpperBoundInAnEnclosingType(
                  Outer<List<T>>.Inner a, Outer<List<String>>.Inner b) {
                inner(a, b);
              }
              static <T extends @Nullable Object> void conditionalArgumentOfADiamond(
                  boolean c, List<List<T>> a, List<List<String>> b) {
                new Merged<>(c ? a : a, b);
              }
              static <T extends @Nullable Object> void leastUpperBoundInASecondTypeArgument(
                  Map<String, List<T>> a, Map<String, List<String>> b) {
                maps(a, b);
              }
              static <T extends @Nullable Object> void assignedToAVar(
                  boolean c, List<T> a, List<String> b) {
                var x = c ? a : b;
                x = a;
              }
              static <T extends @Nullable Object> void conditionalArgument(
                  boolean c, List<T> a, List<String> b) {
                new Cell<>(c ? a : b);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aTypeVariableIsJudgedByItsBoundWhereNullMarkedCodeWritesBothTypes() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.ArrayList;
            import java.util.Collection;
            import java.util.List;
            import java.util.function.BiConsumer;
            import java.util.function.Consumer;
            import java.util.function.Function;
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.NullUnmarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              static class Box<E extends @Nullable Object> {
                Box<E> field = this;
                Box<E> self() {
                  return this;
                }
                static <E extends @Nullable Object> Box<E> make() {
                  return new Box<>();
                }
                void each(Consumer<? super E> c) {}
              }
              static void take(Box<? extends Object> b) {}
              static void takeList(List<? extends Object> l) {}
              static <U extends @Nullable Object> Box<U> create() {
                throw new UnsupportedOperationException();
              }
              void varOfAWrittenType(Box<T> b) {
                var v = b;
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has T where target requires Object
                take(v);
              }
              void varOfAVarOfAWrittenType(Box<T> b) {
                var v = b;
                var w = (v);
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has T where target requires Object
                take(w);
              }
              void varOfAnArray(Box<T>[] boxes) {
                var v = boxes;
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has T where target requires Object
                take(v[0]);
              }
              void explicitTypeArgument() {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has T where target requires Object
                take(Test.<T>create());
              }
              void constructor() {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has T where target requires Object
                take(new Box<T>());
              }
              void member(Box<T> b, Consumer<Object> c) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has T where target requires Object
                take(b.self());
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has T where target requires Object
                take(b.field);
                // BUG: Diagnostic contains: incompatible nullability in wildcard lower bound for T of Consumer: source has Object where target requires a supertype of T
                b.each(c);
              }
              static class SubBox<E extends @Nullable Object> extends Box<E> {}
              void pattern(Box<T> box) {
                if (box instanceof SubBox<T> b) {
                  // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has T where target requires Object
                  take(b);
                }
              }
              void typedLambdaParameter() {
                Consumer<Box<T>> c =
                    (Box<T> b) ->
                        // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has T where target requires Object
                        take(b);
              }
              void assignmentExpression(Box<T> b, Box<T> c) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has T where target requires Object
                take(b = c);
              }
              void conditionalInAnAssignment(boolean c, Box<T> b, Box<Object> o) {
                Box<? extends Object> x;
                x = c ? o
                    // BUG: Diagnostic contains: Conditional expression must have type Box<? extends Object>
                    : b;
              }
              void conditionalInAConditional(boolean c, Box<T> b, Box<Object> o) {
                Box<? extends Object> x = c ? o : (c ? o
                    // BUG: Diagnostic contains: Conditional expression must have type Box<? extends Object>
                    : b);
              }
              Box<? extends Object> conditionalInAReturn(boolean c, Box<T> b, Box<Object> o) {
                return c ? o
                    // BUG: Diagnostic contains: Conditional expression must have type Box<? extends Object>
                    : b;
              }
              void conditionalInAnArgument(boolean c, Box<T> b, Box<Object> o) {
                take(c ? o
                    // BUG: Diagnostic contains: Conditional expression must have type Box<? extends Object>
                    : b);
              }
              static void takeCollection(Collection<? extends Object> c) {}
              <L extends ArrayList<T>> void typeVariableThatExtendsAClass(L l) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Collection: source has T where target requires Object
                takeCollection(l);
              }
              <L extends Runnable & List<T>> void typeVariableThatExtendsAnInterface(L l) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Collection: source has T where target requires Object
                takeCollection(l);
              }
              static class Holder<E extends @Nullable Object> {
                E value;
                Holder(E value) {
                  this.value = value;
                }
                void set(E value) {}
              }
              void captureThatExtendsAClass(Holder<? extends ArrayList<T>> h) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Collection: source has T where target requires Object
                takeCollection(h.value);
              }
              void parameterDeclaredWithATypeVariableOfTheClass(Holder<Box<? extends Object>> h, Box<T> b) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has T where target requires Object
                h.set(b);
              }
              void cast(Object o) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has T where target requires Object
                take((Box<T>) o);
              }
              static class OfASuperclass<E extends @Nullable Object> extends Box<E> {
                void superMember() {
                  // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has E where target requires Object
                  take(super.self());
                }
                void qualifiedThisMember() {
                  // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has E where target requires Object
                  take(OfASuperclass.this.self());
                }
              }
              interface Sink<E extends @Nullable Object> {
                default Box<E> get() {
                  throw new UnsupportedOperationException();
                }
                default void put(Box<? extends Object> b) {}
              }
              static class OfAnInterface<E extends @Nullable Object> implements Sink<E> {
                void superMember(Box<E> b) {
                  // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has E where target requires Object
                  take(Sink.super.get());
                  // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has E where target requires Object
                  Sink.super.put(b);
                  // BUG: Diagnostic contains: referenced method returns Box<E>
                  takeSource(Sink.super::get);
                }
              }
              void anonymousDiamond(List<T> in) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Collection: source has T where target requires Object
                List<Object> copy = new ArrayList<>(in) {};
              }
              void methodReferenceQualifier(Box<T> b) {
                // BUG: Diagnostic contains: referenced method returns Box<T>
                takeSource(b::self);
                // BUG: Diagnostic contains: referenced method returns Box<T>
                takeFunction(Box<T>::self);
              }
              void takeFunction(Function<Box<T>, Box<? extends Object>> f) {}
              static class Plain {
                void put(Box<? extends Object> b) {}
              }
              void takeBiConsumer(BiConsumer<Plain, Box<T>> c) {}
              void methodReferenceQualifierThatIsNotGeneric() {
                // BUG: Diagnostic contains: parameter type of referenced method is Box<? extends Object>
                takeBiConsumer(Plain::put);
              }
              interface Source<E extends @Nullable Object> {
                Box<? extends Object> get();
              }
              static void takeSource(Source<String> s) {}
              void cloneOfAnArray(Box<T>[] boxes) {
                // BUG: Diagnostic contains: incompatible nullability in nested wildcard upper bound for E of Box: source has T where target requires Object
                Box<? extends Object>[] copy = boxes.clone();
              }
              @SafeVarargs
              static <U> void takeAll(U u, Box<? extends Object>... boxes) {}
              void variableArityParameterOfAnInferredCall(Box<Object> o, Box<T> b) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has T where target requires Object
                takeAll("", o, b);
              }
              @NullUnmarked
              static class UnmarkedBox<X> extends Box<X> {}
              void staticMemberOfAnUnmarkedSubclass() {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has T where target requires Object
                take(UnmarkedBox.<T>make());
              }
              void typedLambdaParameterOfADifferentType() {
                Consumer<Box<? extends T>> c =
                    // BUG: Diagnostic contains: Parameter has type Box<? extends @NonNull T>, but overridden method has parameter type Box<? extends T>
                    (Box<? extends @NonNull T> b) -> {};
              }
              void parameterWithTypeArgumentsOfItsOwn(List<T> in) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Collection: source has T where target requires Object
                List<Object> copy = new ArrayList<>(in);
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Collection: source has T where target requires @NonNull T
                takeList(new ArrayList<>(in));
              }
            }
            """)
        .doTest();
  }

  /**
   * Each use passes a {@code T} whose declared bound admits null where null is excluded, or the
   * other way round for a parameter. NullAway does not establish that null-marked code wrote both
   * types, for one of these reasons:
   *
   * <ul>
   *   <li>Inference or capture conversion gives one of them, and can have dropped a
   *       {@code @NonNull} (#1585, #2195).
   *   <li>It is the type of {@code super} in an anonymous class, from which javac drops the
   *       annotations.
   *   <li>An anonymous class overrides the method, and NullAway does not look whether code or
   *       inference wrote the type arguments of its supertype.
   *   <li>A lambda stands in a {@code switch}, and NullAway does not look for its target type.
   * </ul>
   */
  @Test
  public void aTypeVariableThatInferenceMayHaveStrippedIsAKnownFalseNegative() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.ArrayList;
            import java.util.List;
            import java.util.Optional;
            import java.util.function.Consumer;
            import java.util.function.Function;
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              static class Box<E extends @Nullable Object> {}
              static <U extends @Nullable Object> U id(U u) {
                return u;
              }
              static void take(Box<? extends Object> b) {}
              void argument(Box<T> b) {
                take(id(b));
              }
              void receiver(Box<T> b) {
                take(Optional.of(b).get());
              }
              void loopOverACall(Box<T> b) {
                for (var q : List.of(b)) {
                  take(q);
                }
              }
              void loopOverAWrittenType(List<Box<T>> boxes) {
                for (var q : boxes) {
                  take(q);
                }
              }
              void lambdaParameter(List<Box<T>> boxes) {
                boxes.forEach(q -> take(q));
              }
              void wildcardOfTheTargetThatInferenceRepeats(List<Box<T>> boxes) {
                List<Box<? extends Object>> copy = new ArrayList<>(boxes);
              }
              static <E extends @Nullable Object> void addAll(List<E> to, List<? extends E> from) {}
              void wildcardOfAnotherArgumentThatInferenceRepeats(
                  List<Box<? extends Object>> to, List<Box<T>> from) {
                addAll(to, from);
              }
              void explicitLambdaParameter(List<Box<? extends T>> boxes) {
                boxes.stream().map(x -> x).forEach((Box<? extends @NonNull T> b) -> {});
              }
              interface Source {
                Box<? extends Object> get();
              }
              static class Chained<E extends @Nullable Object> extends Box<E> {
                Box<E> self() {
                  return this;
                }
              }
              static void takeSource(Source s) {}
              void methodReferenceQualifier(Chained<T> c) {
                takeSource(id(c)::self);
              }
              void lambdaParameterAsAReceiver(List<T> l, Consumer<Object> c) {
                l.stream().map(x -> x).forEach(c);
              }
              void conditionalOfAVar(boolean c, Box<T> b) {
                var x = c ? b : b;
                take(x);
              }
              void conditionalAsAReceiver(boolean c, Chained<T> b) {
                take((c ? b : b).self());
              }
              void takeFunction(Function<Chained<T>, Box<? extends Object>> f) {}
              void methodReferenceQualifierWithoutTypeArguments() {
                takeFunction(Chained::self);
              }
              static class Repo<E extends @Nullable Object> {
                E get() {
                  throw new UnsupportedOperationException();
                }
              }
              void superOfAnAnonymousClass() {
                new Repo<Box<T>>() {
                  void use() {
                    take(super.get());
                  }
                };
              }
              void overrideInAnAnonymousClass() {
                new Repo<Box<? extends @NonNull T>>() {
                  @Override
                  Box<T> get() {
                    return new Box<>();
                  }
                };
              }
              static <U extends @Nullable Object> void feed(U u, Consumer<? super U> c) {}
              void typeThatInferenceFindsForATypeVariable(Box<T> b, Consumer<Box<? extends Object>> c) {
                feed(b, c);
              }
              static <U extends @Nullable Object> void copy(List<? super U> to, List<? extends U> from) {}
              void captureThatInferenceFindsForATypeVariable(List<Object> to, List<? extends T> from) {
                copy(to, from);
              }
              interface Dependent<A extends @Nullable Object, B extends Box<A>> {}
              static <A extends @Nullable Object, B extends Box<A>> void feedDependent(
                  Dependent<A, B> from, Consumer<? super B> c) {}
              void captureOfAnUnboundedWildcard(Dependent<T, ?> from, Consumer<Box<? extends Object>> c) {
                feedDependent(from, c);
              }
              abstract static class DependentReceiver<A extends @Nullable Object, B extends A> {
                abstract Box<B> box();
              }
              void wildcardWithABoundThatNamesAnotherTypeArgument(List<DependentReceiver<T, ?>> l) {
                take(l.get(0).box());
              }
              void lambdaInASwitch(int k, List<Box<? extends T>> boxes) {
                boxes.forEach(
                    switch (k) {
                      default -> (Box<? extends @NonNull T> b) -> {};
                    });
              }
            }
            """)
        .doTest();
  }

  /**
   * Each use compares a {@code T} whose declared bound admits null with a type that excludes null,
   * where one of the two types comes from an inner class of a generic class. The name {@code Inner}
   * alone spells no type argument for the class around it. NullAway compares by annotation for
   * every such class, also where the use spells the argument, as {@code Test<V>.Inner} does.
   */
  @Test
  public void aMemberOfAnInnerClassOfAGenericClassIsAKnownFalseNegative() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.ArrayList;
            import java.util.List;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              static class Box<E extends @Nullable Object> {}
              static void take(Box<? extends Object> b) {}
              interface Source<E extends @Nullable Object> {
                Box<? super E> get();
              }
              class Inner {
                Box<T> field = new Box<>();
                Inner(Box<? extends Object> b) {}
                Inner(Box<T> b, int i) {
                  this(b);
                }
                void ownField() {
                  take(field);
                }
              }
              class SubInner extends Inner {
                SubInner(Box<T> b) {
                  super(b);
                }
              }
              class Overrides implements Source<T> {
                @Override
                public Box<Object> get() {
                  return new Box<>();
                }
              }
              class ListInner extends ArrayList<T> {}
              class Diamond<Y> {
                Diamond(List<? extends T> t, Y y) {}
              }
              static <V extends @Nullable Object> void member(Test<V>.Inner inner) {
                take(inner.field);
              }
              static <V extends @Nullable Object> void constructor(Test<V> outer, Box<V> b) {
                outer.new Inner(b);
                outer.new Inner(b) {};
              }
              static <V extends @Nullable Object> void diamond(
                  Test<Box<? extends Object>> outer, List<Box<V>> boxes) {
                outer.new Diamond<>(boxes, "");
              }
              static <V extends @Nullable Object> void supertype(Test<V>.ListInner l) {
                List<? extends Object> copy = l;
              }
              static <V extends @Nullable Object> void enclosingType(Test<V>.Inner inner) {
                Test<? extends Object>.Inner copy = inner;
              }
            }
            """)
        .doTest();
  }

  /**
   * Each lambda returns a {@code Box<T>}, where {@code T} admits null, for a {@code Box<? extends
   * Object>}. NullAway compares the result of a lambda with the declared return type of the
   * interface method. In a generic interface that type can name a type variable of the interface,
   * so every result is compared by annotation.
   */
  @Test
  public void theResultOfALambdaIsAKnownFalseNegative() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Box<E extends @Nullable Object> {}
              interface Plain {
                Box<? extends Object> get();
              }
              static <T extends @Nullable Object> void expression(Box<T> b) {
                Plain p = () -> b;
              }
              static <T extends @Nullable Object> void conditional(boolean c, Box<T> b) {
                Plain p = () -> c ? b : b;
              }
              static <T extends @Nullable Object> void conditionalInABlock(boolean c, Box<T> b) {
                Plain p = () -> {
                  return c ? b : b;
                };
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aTypeThatMayHaveLostItsNonNullIsNotReported() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.function.Consumer;
            import java.util.function.Function;
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              static class Box<E extends @Nullable Object> {}
              static void take(Box<? extends Object> b) {}
              static <U extends @Nullable Object> U id(U u) {
                return u;
              }
              static class Repo<E extends @Nullable Object> {
                E item;
                Repo(E item) {
                  this.item = item;
                }
                E get() {
                  return item;
                }
                void accept(E item) {}
              }
              void superOfAnAnonymousClass(Box<? extends @NonNull T> b) {
                new Repo<Box<? extends @NonNull T>>(b) {
                  void use() {
                    take(super.item);
                    take(super.get());
                  }
                };
              }
              static class Holder<E extends @Nullable Object> {
                void accept(Consumer<E> c) {}
                void acceptFunction(Function<String, Consumer<E>> f) {}
              }
              Holder<Box<? extends @NonNull T>> holder() {
                return new Holder<>();
              }
              void lambdaParameter(int k) {
                id(holder()).accept((Box<? extends @NonNull T> b) -> {});
                id(holder()).accept(
                    switch (k) {
                      default -> (Box<? extends @NonNull T> b) -> {};
                    });
                id(holder()).acceptFunction(s -> (Box<? extends @NonNull T> b) -> {});
                id(holder()).acceptFunction(
                    s -> {
                      return (Box<? extends @NonNull T> b) -> {};
                    });
              }
              static class Outer<E extends @Nullable Object> {
                class Inner {
                  Box<E> get() {
                    return new Box<>();
                  }
                }
              }
              Outer<@NonNull T> outer() {
                return new Outer<>();
              }
              void innerClassOfAnInferredType() {
                take(id(outer()).new Inner().get());
                Outer<? extends Object>.Inner inner = id(outer()).new Inner();
              }
              static <U extends @Nullable Object> void feed(U u, Consumer<? super U> c) {}
              Box<@NonNull T> field = new Box<>();
              Box<@NonNull T> method() {
                return field;
              }
              void typeThatInferenceFindsForATypeVariable(Consumer<Box<? extends Object>> c) {
                feed(field, c);
                feed(method(), c);
              }
              static class Plain {
                class Two<E extends @Nullable Object> {
                  Two(Box<E> first, Box<? super E> second) {}
                }
              }
              Box<Box<@NonNull T>> projected() {
                return new Box<>();
              }
              Box<Box<? extends @NonNull T>> wildcard() {
                return new Box<>();
              }
              void anonymousSubclassOfAnInnerClass(Plain plain, Box<Box<? extends Object>> second) {
                plain.new Two<>(projected(), second) {};
                plain.new Two<>(wildcard(), second) {};
              }
              void takeRepoOfABox(Repo<Box<? extends @NonNull T>> r) {}
              void supertypeClauseThatInferenceWrites(Box<? extends @NonNull T> b) {
                takeRepoOfABox(
                    new Repo<>(b) {
                      @Override
                      void accept(Box<? extends @NonNull T> item) {
                        take(get());
                      }
                    });
              }
            }
            """)
        .doTest();
  }

  @Test
  public void anExplicitNullableIsReportedWhereInferenceOrUnmarkedCodeGivesTheType() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.NullUnmarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Box<E extends @Nullable Object> {
                Box<E> self() {
                  return this;
                }
              }
              @NullUnmarked
              static class Legacy {
                static Box<@Nullable String> box = new Box<>();
              }
              static <U extends @Nullable Object> U id(U u) {
                return u;
              }
              static void take(Box<? extends Object> b) {}
              void inferred(Box<@Nullable String> b) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has @Nullable String where target requires Object
                take(id(b));
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has @Nullable String where target requires Object
                take(id(b).self());
              }
              void unmarkedCode() {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has @Nullable String where target requires Object
                take(Legacy.box);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aTypeVariableInATypeFromUnmarkedCodeIsNotReported() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.Comparator;
            import java.util.List;
            import java.util.function.Function;
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.NullUnmarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Box<E extends @Nullable Object> {}
              @NullUnmarked
              static class Legacy<Q> {
                static Box<Object> box = new Box<>();
                static Box<? extends Object> anyBox = new Box<>();
                static void take(Box<? extends Object> b) {}
                static Comparator<Object> comparator() {
                  return (a, b) -> 0;
                }
                static int size(Box<? extends Object> b) {
                  return 0;
                }
                Box<Q> member() {
                  return new Box<>();
                }
              }
              static class Marked {
                static Comparator<Object> comparator() {
                  return (a, b) -> 0;
                }
                static int size(Box<? extends Object> b) {
                  return 0;
                }
              }
              interface Source<E extends @Nullable Object> {
                Box<? super E> get();
              }
              @NullUnmarked
              interface UnmarkedSource<E> extends Source<E> {}
              interface MarkedSource<E extends @Nullable Object> extends Source<E> {}
              static class OfAnUnmarkedInterface<E extends @Nullable Object> implements UnmarkedSource<E> {
                @Override
                public Box<Object> get() {
                  return new Box<>();
                }
              }
              static class OfAMarkedInterface<E extends @Nullable Object> implements MarkedSource<E> {
                @Override
                // BUG: Diagnostic contains: Method returns Box<Object>, but overridden method returns Box<? super E>
                public Box<Object> get() {
                  return new Box<>();
                }
              }
              static class Base<E extends @Nullable Object> {
                Box<E> field = new Box<>();
                Box<E> method() {
                  return field;
                }
                void accept(Box<? super E> b) {}
              }
              @NullUnmarked
              static class UnmarkedSub<X> extends Base<X> {}
              static class MarkedSub<X extends @Nullable Object> extends Base<X> {}
              <V extends @Nullable Object> void memberInheritedThroughAnUnmarkedClass(
                  UnmarkedSub<V> u, MarkedSub<V> m, Box<Object> b) {
                take(u.field);
                take(u.method());
                u.accept(b);
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has V where target requires Object
                take(m.field);
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has V where target requires Object
                take(m.method());
                // BUG: Diagnostic contains: incompatible nullability in wildcard lower bound for E of Box: source has Object where target requires a supertype of V
                m.accept(b);
              }
              static class InsideOfAnUnmarkedClass<V extends @Nullable Object> extends UnmarkedSub<V> {
                void simpleNames(Box<Object> b) {
                  take(field);
                  take(method());
                  accept(b);
                }
              }
              static class InsideOfAMarkedClass<V extends @Nullable Object> extends MarkedSub<V> {
                void simpleNames(Box<Object> b) {
                  // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has V where target requires Object
                  take(field);
                  // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has V where target requires Object
                  take(method());
                  // BUG: Diagnostic contains: incompatible nullability in wildcard lower bound for E of Box: source has Object where target requires a supertype of V
                  accept(b);
                }
              }
              <V extends @Nullable Object> void supertypeInATypeArgument(
                  Box<UnmarkedSub<V>> u, Box<MarkedSub<V>> m) {
                Box<? extends Base<? extends Object>> b = u;
                // BUG: Diagnostic contains: source has V where target requires Object
                b = m;
              }
              <V extends @Nullable Object> void supertypeInAnArray(UnmarkedSub<V>[] u, MarkedSub<V>[] m) {
                Base<? extends Object>[] b = u;
                // BUG: Diagnostic contains: source has V where target requires Object
                b = m;
              }
              <V extends @Nullable Object> void conditionalForAnInheritedMethod(
                  boolean c, UnmarkedSub<V> u, MarkedSub<V> m, Box<Object> b) {
                u.accept(c ? b : b);
                m.accept(c
                    // BUG: Diagnostic contains: Conditional expression must have type Box<? super V>
                    ? b
                    // BUG: Diagnostic contains: Conditional expression must have type Box<? super V>
                    : b);
              }
              interface Root<E extends @Nullable Object> {
                Box<E> get();
              }
              @NullUnmarked
              interface UnmarkedRoot<E> extends Root<E> {}
              interface NamesTheRootFirst<E extends @Nullable Object> extends Root<E>, UnmarkedRoot<E> {}
              <V extends @Nullable Object> void supertypeThatMarkedCodeNamesFirst(NamesTheRootFirst<V> r) {
                // BUG: Diagnostic contains: source has V where target requires Object
                take(r.get());
                // BUG: Diagnostic contains: source has V where target requires Object
                Root<? extends Object> root = r;
              }
              interface NamesTheRootLast<E extends @Nullable Object>
                  extends UnmarkedRoot<E>, Root<@NonNull E> {}
              <V extends @Nullable Object> void supertypeThatUnmarkedCodeNamesFirst(NamesTheRootLast<V> r) {
                take(r.get());
                Root<? extends Object> root = r;
              }
              static class VarOfAnEnclosingClass<V extends @Nullable Object> extends MarkedSub<V> {
                void usedInALocalClassFirst() {
                  var x = method();
                  class Local extends UnmarkedSub<String> {
                    void use() {
                      // BUG: Diagnostic contains: source has V where target requires Object
                      take(x);
                    }
                  }
                  // BUG: Diagnostic contains: source has V where target requires Object
                  take(x);
                }
              }
              static class Outer<E extends @Nullable Object> {
                class Inner implements Root<E> {
                  Box<E> field = new Box<>();
                  Inner(Box<? super E> b) {}
                  @Override
                  public Box<E> get() {
                    return field;
                  }
                }
              }
              @NullUnmarked
              static class UnmarkedOuter<E> extends Outer<E> {}
              <V extends @Nullable Object> void enclosingInstance(UnmarkedOuter<V> u, Box<Object> b) {
                u.new Inner(b);
              }
              static class InsideOfAnUnmarkedOuter<V extends @Nullable Object> extends UnmarkedOuter<V> {
                void implicitEnclosingInstance(Box<Object> b) {
                  new Inner(b);
                }
                class SubInner extends Inner {
                  SubInner(Box<Object> b) {
                    super(b);
                  }
                }
                Inner make(Box<Object> b) {
                  return new Inner(b);
                }
                void memberOfAnInnerClass(Box<Object> b, Inner parameter, List<Inner> list) {
                  take(new Inner(b).get());
                  take(make(b).get());
                  take(parameter.field);
                  Outer<? extends Object>.Inner inner = make(b);
                  List<? extends Outer<? extends Object>.Inner> inners = list;
                  Root<? extends Object> root = make(b);
                }
              }
              static class OuterOfAnInnerSubclass<E extends @Nullable Object> {
                class Child extends OuterOfAnInnerSubclass<E> {
                  Child(Box<? super E> b) {}
                }
              }
              @NullUnmarked
              static class UnmarkedOuterOfAnInnerSubclass<E> extends OuterOfAnInnerSubclass<E> {}
              static class SuperConstructor<V extends @Nullable Object>
                  extends UnmarkedOuterOfAnInnerSubclass<V> {
                class GrandChild extends Child {
                  GrandChild(Box<Object> b) {
                    super(b);
                  }
                }
              }
              static class VariablesOfAnUnmarkedMethod<V extends @Nullable Object> {
                @NullUnmarked
                void unmarked(Box<V> parameter) {
                  Box<V> local = parameter;
                  @NullMarked
                  class Local {
                    void use() {
                      take(parameter);
                      take(local);
                    }
                  }
                }
                void marked(Box<V> parameter) {
                  class Local {
                    void use() {
                      // BUG: Diagnostic contains: source has V where target requires Object
                      take(parameter);
                    }
                  }
                }
              }
              interface Sink<E extends @Nullable Object> {
                void put(Box<? extends E> b);
              }
              @NullUnmarked
              interface UnmarkedSink<E> extends Sink<E> {}
              interface MarkedSink<E extends @Nullable Object> extends Sink<E> {}
              static <V extends @Nullable Object> void unmarkedSink(UnmarkedSink<V> s) {}
              static <V extends @Nullable Object> void markedSink(MarkedSink<V> s) {}
              <V extends @Nullable Object> void functionalInterface() {
                Test.<V>unmarkedSink(Test::take);
                UnmarkedSink<V> u = (Box<? extends @NonNull V> b) -> {};
                // BUG: Diagnostic contains: parameter type of referenced method is Box<? extends Object>
                Test.<V>markedSink(Test::take);
                // BUG: Diagnostic contains: Parameter has type Box<? extends @NonNull V>
                MarkedSink<V> m = (Box<? extends @NonNull V> b) -> {};
              }
              static void take(Box<? extends Object> b) {}
              static <V extends @Nullable Object> void count(Function<Box<V>, Integer> f) {}
              <V extends @Nullable Object> void argument(List<V> list) {
                list.sort(Legacy.comparator());
                // BUG: Diagnostic contains: incompatible nullability in wildcard lower bound for T of Comparator: source has Object where target requires a supertype of V
                list.sort(Marked.comparator());
              }
              <V extends @Nullable Object> void supertypeOfAnUnmarkedClass(
                  List<V> list, java.text.Collator collator) {
                list.sort(collator);
              }
              <V extends @Nullable Object> void field() {
                Box<? super V> sink = Legacy.box;
              }
              <V extends @Nullable Object> void conditionalForAField(boolean c, Box<V> b) {
                Legacy.anyBox = c ? b : b;
                Legacy.anyBox = c ? b : (c ? b : b);
              }
              <V extends @Nullable Object> void conditionalForAParameter(boolean c, Box<V> b) {
                Legacy.take(c ? b : b);
              }
              <V extends @Nullable Object> void receiver(Legacy<V> legacy) {
                take(legacy.member());
              }
              <V extends @Nullable Object> void methodReference() {
                Test.<V>count(Legacy::size);
                // BUG: Diagnostic contains: parameter type of referenced method is Box<? extends Object>
                Test.<V>count(Marked::size);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aLambdaResultIsNotJudgedByTheTypeVariableOfItsInterface() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Box<E extends @Nullable Object> {}
              interface Source<E extends @Nullable Object> {
                Box<? extends E> get();
              }
              static <T extends @Nullable Object> void interfaceOfTheSameTypeVariable(Box<T> b) {
                Source<T> expression = () -> b;
                Source<T> statement = () -> {
                  return b;
                };
              }
              static <T extends @Nullable Object> void conditional(boolean c, Box<T> b) {
                Source<T> expression = () -> c ? b : b;
                Source<T> statement = () -> {
                  return c ? b : b;
                };
              }
              static <T extends @Nullable Object> void interfaceOfANullableType(Box<T> b) {
                Source<@Nullable Object> s = () -> b;
              }
              static <T extends @Nullable Object> void interfaceOfANonNullType(Box<T> b) {
                // not reported, a known false negative: the result is compared with Box<? extends E>, and not
                // with Box<? extends Object>
                Source<Object> s = () -> b;
              }
              static void explicitNullable(Box<@Nullable String> b) {
                // BUG: Diagnostic contains: source: Box<@Nullable String>
                Source<Object> s = () -> b;
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aTypeVariableIsJudgedByTheBoundItHasInTheSubclass() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.Collection;
            import java.util.List;
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Box<E extends @Nullable Object> {}
              interface Repo<T extends @Nullable Object> {
                <S extends T> List<? extends Object> saveAll(List<S> in);
              }
              static class OfAClass implements Repo<String> {
                @Override
                public <S extends String> List<S> saveAll(List<S> in) {
                  return in;
                }
              }
              static class OfATypeVariable<V extends @Nullable Object> implements Repo<V> {
                @Override
                // BUG: Diagnostic contains: Method returns List<S>, but overridden method returns List<? extends Object>
                public <S extends V> List<S> saveAll(List<S> in) {
                  return in;
                }
              }
              static class OfANullableClass implements Repo<@Nullable String> {
                @Override
                // BUG: Diagnostic contains: Method returns List<S>, but overridden method returns List<? extends Object>
                public <S extends @Nullable String> List<S> saveAll(List<S> in) {
                  return in;
                }
              }
              interface NullableBound<T extends @Nullable Object> {
                <S extends @Nullable T> List<? extends Object> copy(List<S> in);
                <S extends @Nullable T> Collection<? super S> sink(Class<S> c);
                <S extends @NonNull T> List<? extends Object> nonNull(List<S> in);
              }
              static class NullableBoundOfAClass implements NullableBound<String> {
                @Override
                // BUG: Diagnostic contains: Method returns List<S>, but overridden method returns List<? extends Object>
                public <S extends @Nullable String> List<S> copy(List<S> in) {
                  return in;
                }
                @Override
                // BUG: Diagnostic contains: Method returns Collection<Object>, but overridden method returns Collection<? super S>
                public <S extends @Nullable String> Collection<Object> sink(Class<S> c) {
                  throw new UnsupportedOperationException();
                }
                @Override
                public <S extends String> List<S> nonNull(List<S> in) {
                  return in;
                }
              }
              static class NullableBoundOfATypeVariable<V extends @Nullable Object>
                  implements NullableBound<V> {
                @Override
                // BUG: Diagnostic contains: Method returns List<S>, but overridden method returns List<? extends Object>
                public <S extends @Nullable V> List<S> copy(List<S> in) {
                  return in;
                }
                @Override
                // BUG: Diagnostic contains: Method returns Collection<Object>, but overridden method returns Collection<? super S>
                public <S extends @Nullable V> Collection<Object> sink(Class<S> c) {
                  throw new UnsupportedOperationException();
                }
                @Override
                public <S extends @NonNull V> List<S> nonNull(List<S> in) {
                  return in;
                }
              }
              interface Chain<T extends @Nullable Object> {
                <R extends T, S extends R> List<? extends Object> last(List<S> in);
              }
              static class ChainOfATypeVariable<V extends @Nullable Object> implements Chain<V> {
                @Override
                // BUG: Diagnostic contains: Method returns List<S>, but overridden method returns List<? extends Object>
                public <R extends V, S extends R> List<S> last(List<S> in) {
                  return in;
                }
              }
              interface Wrapper<V extends @Nullable Object> {
                <U extends V> Box<? extends V> wrap(U u);
              }
              static class WrapperOfObject implements Wrapper<Object> {
                @Override
                public <U> Box<U> wrap(U u) {
                  return new Box<>();
                }
              }
              interface Graph<N extends @Nullable Object> {
                <M extends N> Collection<? super M> collect(Class<M> t);
              }
              static class NumberGraph implements Graph<Number> {
                @Override
                public <M extends Number> Collection<Number> collect(Class<M> t) {
                  throw new UnsupportedOperationException();
                }
              }
              static class NullableGraph<W> implements Graph<@Nullable W> {
                @Override
                // BUG: Diagnostic contains: Method returns Collection<W>, but overridden method returns Collection<? super M>
                public <M extends @Nullable W> Collection<W> collect(Class<M> t) {
                  throw new UnsupportedOperationException();
                }
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aTypeVariableIsJudgedByTheBoundItHasInTheFunctionalInterfaceType() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Box<E extends @Nullable Object> {}
              interface Gen<V extends @Nullable Object> {
                <U extends V> void accept(Box<U> b);
              }
              interface Chain<V extends @Nullable Object> {
                <U extends V, W extends U> void accept(Box<W> b);
              }
              static void takeNonNull(Box<? extends Object> b) {}
              static void ofAClass(Gen<Object> g) {}
              static void ofANullableClass(Gen<@Nullable Object> g) {}
              static void chainOfAClass(Chain<Object> c) {}
              static void chainOfANullableClass(Chain<@Nullable Object> c) {}
              static class OfATypeVariable<T extends @Nullable Object, S extends @Nullable T> {
                void takeUpToT(Box<? extends T> b) {}
                void ofT(Gen<T> g) {}
                void ofS(Gen<S> g) {}
                void test() {
                  ofT(this::takeUpToT);
                  // BUG: Diagnostic contains: parameter type of referenced method is Box<? extends T>
                  ofS(this::takeUpToT);
                }
              }
              static void test() {
                ofAClass(Test::takeNonNull);
                // BUG: Diagnostic contains: parameter type of referenced method is Box<? extends Object>
                ofANullableClass(Test::takeNonNull);
                chainOfAClass(Test::takeNonNull);
                // BUG: Diagnostic contains: parameter type of referenced method is Box<? extends Object>
                chainOfANullableClass(Test::takeNonNull);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aCapturedTypeVariableIsJudgedByItsDeclaredBound() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.List;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Box<E extends @Nullable Object> {
                void drainTo(Box<? super E> sink) {}
              }
              static <T extends @Nullable Object> void nullableBound(List<Box<? extends T>> sources, Box<Object> sink) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard lower bound for E of Box: source has Object where target requires a supertype of capture of ?
                sources.get(0).drainTo(sink);
              }
              static <T> void nonNullBound(List<Box<? extends T>> sources, Box<Object> sink) {
                sources.get(0).drainTo(sink);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aCaptureThatInferenceFindsIsNotJudgedByItsBound() {
    checkCapturesThatInferenceFinds(makeHelper());
  }

  @Test
  public void aCaptureThatInferenceFindsIsNotJudgedByItsBoundWithHandleWildcardGenericsAlone() {
    checkCapturesThatInferenceFinds(makeHelperWithoutJSpecifyExperimental());
  }

  private static void checkCapturesThatInferenceFinds(CompilationTestHelper helper) {
    helper
        .addSourceLines(
            "Test.java",
            """
            import java.util.Collections;
            import java.util.List;
            import java.util.function.Consumer;
            import java.util.function.Supplier;
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            abstract class Test<T extends @Nullable Object> {
              static class Box<E extends @Nullable Object> {}
              static class Copier<E extends @Nullable Object> {
                Copier(List<? super E> to, List<? extends E> from) {}
              }
              interface Dependent<A extends @Nullable Object, B extends A> {}
              static <E extends @Nullable Object> void copy(List<? super E> to, List<? extends E> from) {}
              static <E extends @Nullable Object> void feed(List<E> from, Consumer<? super E> c) {}
              static <E extends @Nullable Object> void fill(List<E> to, Supplier<? extends E> s) {}
              static <A extends @Nullable Object, B extends A> void feedDependent(
                  Dependent<A, B> from, Consumer<? super B> c) {}
              static void take(Box<? extends Object> b) {}
              abstract List<? extends @NonNull T> items();
              abstract List<? extends Box<@NonNull T>> boxes();
              abstract List<? super @NonNull T> sink();
              abstract Dependent<@NonNull T, ?> dependent();
              final List<? extends @NonNull T> field = items();
              void method(List<Object> to, Consumer<Object> c) {
                Collections.copy(to, items());
                copy(to, items());
                feed(items(), c);
              }
              void field(List<Object> to, Consumer<Object> c) {
                Collections.copy(to, field);
                copy(to, field);
                feed(field, c);
              }
              void nested(List<Box<? extends Object>> to, Consumer<Box<? extends Object>> c) {
                copy(to, boxes());
                feed(boxes(), c);
                feed(boxes(), Test::take);
              }
              void superWildcard(Supplier<@NonNull T> s) {
                fill(sink(), s);
              }
              void unboundedWildcard(Consumer<Object> c) {
                feedDependent(dependent(), c);
              }
              void diamond(List<Object> to, List<Box<? extends Object>> toBoxes) {
                new Copier<>(to, items());
                new Copier<>(toBoxes, boxes());
              }
              void typeVariable(List<Object> to, List<T> from) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of List: source has T where target requires @NonNull T
                copy(to, from);
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of List: source has T where target requires @NonNull T
                new Copier<>(to, from);
              }
              void explicitTypeArgument(List<Object> to, List<? extends T> from) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard lower bound for E of List: source has Object where target requires a supertype of T
                Test.<T>copy(to, from);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aWildcardOfTheReceiverIsNotJudgedByABoundThatNamesAnotherTypeArgument() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.function.Consumer;
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            abstract class Test<T extends @Nullable Object, S extends T> {
              static class Box<E extends @Nullable Object> {}
              interface Dependent<A extends @Nullable Object, B extends A> {
                Box<B> box();
                void feed(Consumer<? super B> c);
              }
              interface DependentBox<A extends @Nullable Object, B extends Box<A>> {
                B get();
              }
              interface Independent<A extends @Nullable Object, B extends @Nullable Object> {
                Box<A> box();
              }
              static void take(Box<? extends Object> b) {}
              abstract Dependent<@NonNull T, ?> method();
              final Dependent<@NonNull T, ?> field = method();
              void unboundedWildcard(Consumer<Object> c) {
                take(field.box());
                take(method().box());
                method().feed(c);
              }
              abstract Dependent<@NonNull T, ? super @NonNull S> superMethod();
              void superWildcard() {
                take(superMethod().box());
              }
              abstract DependentBox<@NonNull T, ?> nestedMethod();
              final DependentBox<@NonNull T, ?> nestedField = nestedMethod();
              void nested() {
                take(nestedField.get());
              }
              void boundThatNamesNoOtherArgument(Independent<T, ?> i) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has T where target requires Object
                take(i.box());
              }
              void explicitBound(Dependent<T, ? extends T> d) {
                // BUG: Diagnostic contains: incompatible nullability in wildcard upper bound for E of Box: source has T where target requires Object
                take(d.box());
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aCapturedWildcardInALowerBoundHasTheBoundWrittenOnIt() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.List;
            import java.util.function.Consumer;
            import java.util.function.Predicate;
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              interface Node<N extends @Nullable Object> {
                List<? extends @NonNull N> children();
                List<? extends N> nullableChildren();
              }
              static <V extends @Nullable Object> void ofATypeVariable(
                  Node<V> n, Consumer<Object> c, Predicate<Object> p) {
                n.children().forEach(c);
                n.children().stream().forEach(c);
                n.children().removeIf(p);
                // BUG: Diagnostic contains: source has Object where target requires a supertype of capture of ? extends V
                n.nullableChildren().forEach(c);
                // BUG: Diagnostic contains: source has Object where target requires a supertype of capture of ? extends V
                n.nullableChildren().removeIf(p);
              }
              static void ofANullableClass(Node<@Nullable String> n, Consumer<Object> c) {
                n.children().forEach(c);
                // BUG: Diagnostic contains: source has Object where target requires a supertype of capture of ? extends @Nullable String
                n.nullableChildren().forEach(c);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aWildcardOfAVariableInALowerBoundHasTheBoundWrittenOnIt() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.ArrayList;
            import java.util.List;
            import java.util.function.Consumer;
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<V extends @Nullable Object> {
              List<? extends V> field = new ArrayList<V>();
              void parameter(List<? extends V> l, Consumer<Object> c, Consumer<V> d) {
                // BUG: Diagnostic contains: source has Object where target requires a supertype of ? extends V
                l.forEach(c);
                // BUG: Diagnostic contains: source has Object where target requires a supertype of capture of ? extends V
                l.subList(0, 1).forEach(c);
                l.forEach(d);
              }
              void nonNullParameter(List<? extends @NonNull V> l, Consumer<Object> c) {
                l.forEach(c);
              }
              void field(Consumer<Object> c) {
                // BUG: Diagnostic contains: source has Object where target requires a supertype of ? extends V
                field.forEach(c);
              }
              void unbounded(List<?> l, Consumer<Object> c) {
                l.forEach(c);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aTypeVariableFitsTheCaptureWhoseLowerBoundItIs() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.Comparator;
            import java.util.List;
            import java.util.PriorityQueue;
            import java.util.TreeSet;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static <T extends @Nullable Object> void argument(Comparator<? super T> c, List<T> l) {
                new TreeSet<>(c).addAll(l);
              }
              static <T extends @Nullable Object> void var(Comparator<? super T> c, List<T> l) {
                var q = new PriorityQueue<>(c);
                q.addAll(l);
              }
              static void nullableClass(Comparator<? super @Nullable String> c, List<@Nullable String> l) {
                new TreeSet<>(c).addAll(l);
              }
              static void nonNullLowerBound(Comparator<? super String> c, List<@Nullable String> l) {
                // BUG: Diagnostic contains: source has @Nullable String where target requires
                new TreeSet<>(c).addAll(l);
              }
              static void nestedArgument(Comparator<? super List<String>> c, List<List<@Nullable String>> l) {
                // BUG: Diagnostic contains: source has @Nullable String where target requires String
                new TreeSet<>(c).addAll(l);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void anInheritedFieldHasItsTypeInTheSubclass() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.ArrayList;
            import java.util.List;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Box<E extends @Nullable Object> {}
              abstract static class Repository<T extends @Nullable Object> {
                protected List<T> items = new ArrayList<>();
                Box<? super T> sink = new Box<T>();
                Box<T> exact = new Box<T>();
              }
              static class Names extends Repository<String> {
                List<String> copy() {
                  return new ArrayList<>(items);
                }
                List<? extends Object> assigned(List<String> l) {
                  return items = l;
                }
                void sink(Box<Object> b) {
                  sink = b;
                  (sink) = b;
                  this.sink = b;
                  super.sink = b;
                }
                class Inner {
                  void copyTo(List<String> out) {
                    out.addAll(items);
                  }
                }
              }
              static class OfATypeVariable<V extends @Nullable Object> extends Repository<V> {
                List<V> copy() {
                  return new ArrayList<>(items);
                }
                void sink(Box<? super V> b) {
                  this.sink = b;
                }
                void objectSink(Box<Object> b) {
                  // BUG: Diagnostic contains: source has Object where target requires a supertype of V
                  sink = b;
                }
              }
              static class NullableNames extends Repository<@Nullable String> {
                void exact(Box<@Nullable String> b) {
                  exact = b;
                }
                void nonNullExact(Box<String> b) {
                  // BUG: Diagnostic contains: source has String where target requires @Nullable String
                  exact = b;
                }
                List<@Nullable String> items() {
                  return items;
                }
                List<String> nonNullItems() {
                  // BUG: Diagnostic contains: source has @Nullable String where target requires String
                  return items;
                }
              }
              static Repository<String> anonymous() {
                return new Repository<String>() {
                  List<String> copy() {
                    return new ArrayList<>(items);
                  }
                };
              }
            }
            """)
        .doTest();
  }

  @Test
  public void anAssignedFieldHasItsTypeInTheReceiver() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Box<E extends @Nullable Object> {}
              static class Op<X extends @Nullable Object> {
                Box<? super X> sink = new Box<X>();
                static Box<? extends Object> shared = new Box<Object>();
              }
              static void ofAClass(Op<String> op, Box<Object> b) {
                op.sink = b;
              }
              static void ofANullableClass(Op<@Nullable String> op, Box<Object> b) {
                // BUG: Diagnostic contains: source has Object where target requires a supertype of @Nullable String
                op.sink = b;
              }
              static void ofAWildcard(Op<?> op, Box<Object> b) {
                // BUG: Diagnostic contains: source has Object where target requires a supertype of capture of ?
                op.sink = b;
              }
              static void ofANonNullWildcard(Op<? extends Object> op, Box<Object> b) {
                op.sink = b;
              }
              static void staticField(Box<String> b) {
                Op.shared = b;
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aFieldKeepsTheNonNullProjectionOfItsReceiver() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Box<E extends @Nullable Object> {
                Box<E> field = this;
              }
              static void take(Box<? extends Object> b) {}
              abstract static class Projected<V extends @Nullable Object> {
                Box<? extends @NonNull V> box = new Box<@NonNull V>();
                abstract Box<? extends @NonNull V> get();
                void receivers() {
                  take(get().field);
                  take(get().field.field);
                  take(box.field);
                  take(this.box.field);
                  var v = get();
                  take(v.field);
                }
                void bareTypeVariable(Box<? extends V> b) {
                  // BUG: Diagnostic contains: source has V where target requires Object
                  take(b.field);
                }
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aWildcardArgumentHasTheBoundOfTheParameterItInstantiates() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.ArrayList;
            import java.util.List;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              interface Pair<A extends @Nullable Object, B extends A> {}
              interface NullablePair<A extends @Nullable Object, B extends @Nullable A> {}
              interface Chain<A extends @Nullable Object, B extends A, C extends B> {}
              static class NonNullList<X> extends ArrayList<X> {}
              static class NullableList<X extends @Nullable Object> extends ArrayList<X> {}
              interface Swapped<L extends @Nullable Object, R> extends Pair<@Nullable Object, R> {}
              interface Both<A extends @Nullable Object, B extends @Nullable Object> {}
              static <T extends @Nullable Object> void siblingClass(Pair<Object, ? extends T> p) {
                Pair<Object, ? extends Object> q = p;
              }
              static <T extends @Nullable Object> void siblingNullable(Pair<@Nullable Object, ? extends T> p) {
                // BUG: Diagnostic contains: source has T where target requires Object
                Pair<@Nullable Object, ? extends Object> q = p;
              }
              static <S extends @Nullable Object, X extends @Nullable S> void siblingIsTheTarget(Pair<S, ? extends X> p) {
                Pair<S, ? extends S> q = p;
              }
              static <S extends @Nullable Object, X extends @Nullable S> void siblingAdmitsNull(Pair<S, ? extends X> p) {
                // BUG: Diagnostic contains: source has X where target requires Object
                Pair<S, ? extends Object> q = p;
              }
              static <T extends @Nullable Object> void parameterAddsNull(NullablePair<Object, ? extends T> p) {
                // BUG: Diagnostic contains: source has T where target requires Object
                NullablePair<Object, ? extends Object> q = p;
              }
              static <T extends @Nullable Object> void siblingOfASibling(Chain<Object, ? extends T, ? extends T> c) {
                Chain<Object, ? extends Object, ? extends Object> d = c;
              }
              static <T extends @Nullable Object> void subclassParameter(NonNullList<? extends T> l) {
                List<? extends Object> m = l;
              }
              static <T extends @Nullable Object> void nullableSubclassParameter(NullableList<? extends T> l) {
                // BUG: Diagnostic contains: source has T where target requires Object
                List<? extends Object> m = l;
              }
              static class ListOfStrings<X> extends ArrayList<@Nullable String> {}
              static void superclassArgumentThatIsNoParameter(ListOfStrings<?> s) {
                // BUG: Diagnostic contains: source has @Nullable String where target requires Object
                List<? extends Object> l = s;
              }
              static <T extends @Nullable Object> void subclassParameterAtAnotherPosition(Swapped<?, ? extends T> s) {
                Pair<@Nullable Object, ? extends Object> p = s;
              }
              static <T extends @Nullable Object> void besideTheSameArgumentOfTheSuperclass(
                  Both<NonNullList<? extends T>, List<? extends T>> b) {
                // BUG: Diagnostic contains: source has T where target requires Object
                Both<? extends List<? extends Object>, ? extends List<? extends Object>> c = b;
              }
            }
            """)
        .doTest();
  }

  @Test
  public void anUnboundedWildcardDoesNotJudgeTheBoundsOfItsArgument() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.Comparator;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              interface Box<T extends @Nullable Object> {}
              interface Sorted<K extends @Nullable Object, C extends Comparator<? super K>> {}
              interface BoxedElement<T extends Box<? extends Object>> {}
              interface Both<A extends @Nullable Object, B extends @Nullable Object> {}
              static Sorted<?, ?> capturesOfTheTarget(Sorted<?, ?> s) {
                return s;
              }
              static Sorted<?, ?> classes(Sorted<String, Comparator<String>> s) {
                return s;
              }
              static <K extends @Nullable Object, C extends Comparator<? super K>> Sorted<?, ?> typeVariables(Sorted<K, C> s) {
                return s;
              }
              static <T extends @Nullable Object> void nestedArgument(BoxedElement<Box<T>> b) {
                BoxedElement<?> c = b;
              }
              static void annotatedNestedArgument(BoxedElement<Box<@Nullable String>> b) {
                // BUG: Diagnostic contains: source has @Nullable String where target requires Object
                BoxedElement<?> c = b;
              }
              static <T extends @Nullable Object> void besideTheSameArgumentUnderABound(
                  Both<BoxedElement<Box<T>>, Box<T>> b) {
                // BUG: Diagnostic contains: source has T where target requires Object
                Both<? extends BoxedElement<?>, ? extends Box<? extends Object>> c = b;
              }
            }
            """)
        .doTest();
  }

  @Test
  public void anIntersectionBoundIsComparedThroughItsComponents() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              interface A {}
              interface B {}
              interface Source<T extends @Nullable Object> {
                T get();
              }
              interface NullableSource extends Source<@Nullable String> {}
              static class NullableElement<X extends @Nullable A & B> {}
              static class NonNullElement<X extends @Nullable A & @NonNull B> {}
              interface Holder<V extends @Nullable B> {
                NullableElement<? extends V> nullableElement();
                NonNullElement<? extends V> nonNullElement();
                default void test() {
                  NullableElement<?> a = nullableElement();
                  NonNullElement<?> b = nonNullElement();
                  NullableElement<? extends B> c = nullableElement();
                }
              }
              static <S extends B & NullableSource> void argumentOfAComponent(S s) {
                // BUG: Diagnostic contains: source has @Nullable String where target requires String
                Source<String> t = s;
              }
              static <S extends B & NullableSource> String memberOfAComponent(S s) {
                // BUG: Diagnostic contains: returning @Nullable expression
                return s.get();
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aTypeArgumentThatInferenceMakesNonNullByDefaultRequiresNoNonNull() {
    makeHelperWithoutJSpecifyExperimental()
        .addSourceLines(
            "Test.java",
            """
            import java.util.List;
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Box<E extends @Nullable Object> {}
              static <U extends @Nullable Object> List<U> copyOf(List<? extends U> c) {
                throw new UnsupportedOperationException();
              }
              static <U> List<U> copyOfNonNull(List<? extends U> c) {
                throw new UnsupportedOperationException();
              }
              static <U extends @Nullable Object> void take(Box<? extends U> a, Box<? extends U> b) {}
              static class Base {
                <U extends @Nullable Object> Base(List<? extends U> c) {}
              }
              static class Derived<T extends @Nullable Object> extends Base {
                Derived(List<T> l) {
                  super(l);
                }
                Derived(List<T> l, int i) {
                  <T>super(l);
                }
                Derived(List<T> l, String s) {
                  // BUG: Diagnostic contains: source has T where target requires Object
                  <Object>super(l);
                }
              }
              static class Same<E extends @Nullable Object> {
                <U extends @Nullable Object> Same(List<? extends U> c, E e) {}
                Same(List<E> l, E e, int i) {
                  this(l, e);
                }
              }
              static <T extends @Nullable Object> List<T> returned(List<T> l) {
                return copyOf(l);
              }
              static <T extends @Nullable Object> void unused(Box<T> a, Box<T> b) {
                take(a, b);
                new Same<>(List.of(a), a);
              }
              static <T extends @Nullable Object> List<Object> requiredByTheTarget(List<T> l) {
                // BUG: Diagnostic contains: source has T where target requires Object
                return copyOf(l);
              }
              static <T extends @Nullable Object> void requiredByTheBound(List<T> l) {
                // BUG: Diagnostic contains: source has T where target requires @NonNull T
                copyOfNonNull(l);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aConditionalArgumentIsJudgedLikeEachOfItsBranches() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Box<E extends @Nullable Object> {}
              static class Reader {
                <U extends @Nullable Object> Reader(Box<? extends U> b) {}
              }
              static class Writer {
                <U extends @Nullable Object> Writer(Box<? super U> b, U u) {}
              }
              static class NonNullReader {
                NonNullReader(Box<? extends Object> b) {}
              }
              static <T extends @Nullable Object> void typeVariables(Box<T> b, T t, boolean c) {
                new Reader(c ? b : b);
                new Reader((c ? b : (c ? b : b)));
                new Reader(c ? b : b) {};
                new Writer(c ? b : b, t);
              }
              static <T extends @Nullable Object> void requiredByTheParameter(Box<T> b, Box<Object> o, boolean c) {
                // BUG: Diagnostic contains: Conditional expression must have type Box<? extends Object>
                new NonNullReader(c ? b : o);
              }
              static void annotatedNullable(Box<@Nullable String> n, Box<String> s, boolean c) {
                // BUG: Diagnostic contains: Conditional expression must have type Box<? extends U>
                new Reader(c ? n : s);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void everyUninferredTypeVariableInAFormalParameterIsRecognized() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import java.util.function.Consumer;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Box<E extends @Nullable Object> {}
              static class NullableUse {
                <U> NullableUse(Box<? extends @Nullable U> b) {}
              }
              static class ReferenceTaker {
                <V extends @Nullable Object> ReferenceTaker(Consumer<Box<V>> c, Box<V> b) {}
              }
              class Inner<E> {
                <U extends @Nullable Object> Inner(Box<? extends U> b) {}
              }
              static <U extends @Nullable Object> void take(Box<? extends U> b) {}
              static void annotatedUse(Box<@Nullable String> n) {
                new NullableUse(n);
              }
              static <T extends @Nullable Object> void anonymousInnerClass(Test outer, Box<T> b) {
                Inner<String> i = outer.new Inner<>(b) {};
              }
              static <T extends @Nullable Object> void methodReferenceArgument(Box<T> b) {
                new ReferenceTaker(Test::take, b);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aMethodTypeVariableThatOnlyALibraryModelMarksRequiresNoNonNull() {
    makeHelperWithoutJSpecifyExperimental()
        .addSourceLines(
            "Test.java",
            """
            import java.util.function.Function;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              interface Fn<A extends @Nullable Object, B extends @Nullable Object> {
                <C> Fn<A, C> andThen(Fn<? super B, ? extends C> after);
              }
              static <A extends @Nullable Object, B extends @Nullable Object, C extends @Nullable Object>
                  void modeledAsNullMarked(Function<A, B> f, Function<B, C> g) {
                f.andThen(g);
              }
              static <A extends @Nullable Object, B extends @Nullable Object, C extends @Nullable Object>
                  void nullMarkedInTheCode(Fn<A, B> f, Fn<B, C> g) {
                // BUG: Diagnostic contains: source has C where target requires @NonNull C
                f.andThen(g);
              }
              static <A extends @Nullable Object, B extends @Nullable Object>
                  void nullableTypeArgument(Function<A, B> f, Function<B, @Nullable String> g) {
                // BUG: Diagnostic contains: source has @Nullable String where target requires String
                f.andThen(g);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aDiamondLeavesAConstructorTypeVariableUninferredWithoutJSpecifyExperimental() {
    makeHelperWithoutJSpecifyExperimental()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Box<E extends @Nullable Object> {}
              static class Self<E extends @Nullable Object> {
                <U extends @Nullable Object> Self(Box<? super U> b, E e, Box<Object> o) {
                  Self<String> s = new Self<>(o, "", o);
                }
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aMethodReferenceWhoseInferenceFailedLeavesItsTypeVariableUninferred() {
    makeTestHelperWithArgs(
            JSpecifyJavacConfig.withJSpecifyModeArgs(
                List.of(
                    "-XepOpt:NullAway:OnlyNullMarked=true",
                    "-XepOpt:NullAway:WarnOnGenericInferenceFailure=false")))
        .addSourceLines(
            "Test.java",
            """
            import java.util.function.Consumer;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Box<E extends @Nullable Object> {}
              static <U> void takeNonNull(Box<? extends U> b) {}
              static <T extends @Nullable Object> void use(Consumer<Box<T>> c) {}
              static <T extends @Nullable Object> void typeVariable() {
                Test.<T>use(Test::takeNonNull);
              }
              static void annotatedNullable() {
                // BUG: Diagnostic contains: parameter type of referenced method is Box<? extends U>
                Test.<@Nullable String>use(Test::takeNonNull);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void anOverrideIsComparedByAnnotationWhereTheBoundOfItsTypeVariableDiffers() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Box<E extends @Nullable Object> {}
              interface Source {
                <T extends @Nullable Object> Box<String> returned(Box<T> b);
                <T extends @Nullable Object> void parameter(Box<T> b, Box<String> s);
                <T extends @Nullable Object> Box<? extends @NonNull T> mentionsTheVariable();
                <T extends @Nullable Object> Box<T> annotatesTheVariable();
              }
              abstract static class SameBound implements Source {
                @Override
                // BUG: Diagnostic contains: Method returns Box<@Nullable String>, but overridden method returns Box<String>
                public abstract <U extends @Nullable Object> Box<@Nullable String> returned(Box<U> b);
              }
              abstract static class OtherBound implements Source {
                @Override
                // BUG: Diagnostic contains: Method type variable U has a non-null upper bound
                public abstract <U>
                    Box<@Nullable String>
                    // BUG: Diagnostic contains: Method returns Box<@Nullable String>, but overridden method returns Box<String>
                    returned(Box<U> b);
                @Override
                // BUG: Diagnostic contains: Method type variable U has a non-null upper bound
                public abstract <U>
                    void
                    parameter(
                        Box<U> b,
                        // BUG: Diagnostic contains: Parameter has type Box<@Nullable String>, but overridden method has parameter type Box<String>
                        Box<@Nullable String> s);
                @Override
                // BUG: Diagnostic contains: Method type variable U has a non-null upper bound
                public abstract <U>
                    Box<U>
                    mentionsTheVariable();
                @Override
                // BUG: Diagnostic contains: Method type variable U has a non-null upper bound
                public abstract <U>
                    Box<@Nullable U>
                    // BUG: Diagnostic contains: Method returns Box<@Nullable U>, but overridden method returns Box<T>
                    annotatesTheVariable();
              }
            }
            """)
        .doTest();
  }

  @Test
  public void anOverrideWithTheErasedSignatureOfAGenericMethodIsCompared() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Box<E extends @Nullable Object> {}
              interface Source {
                <T> Box<String> get(T key);
              }
              abstract static class Erased implements Source {
                @Override
                // BUG: Diagnostic contains: Method returns Box<@Nullable String>, but overridden method returns Box<String>
                public abstract Box<@Nullable String> get(Object key);
              }
              abstract static class ErasedSameReturn implements Source {
                @Override
                public abstract Box<String> get(Object key);
              }
              interface AnySource {
                <T> Box<? extends Object> get(T key);
              }
              abstract static class ErasedTypeVariable<V extends @Nullable Object> implements AnySource {
                @Override
                // BUG: Diagnostic contains: Method returns Box<V>, but overridden method returns Box<? extends Object>
                public abstract Box<V> get(Object key);
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aTypeArgumentOfAnAnonymousClassKeepsTheAnnotationsInAWildcardBound() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<V extends @Nullable Object> {
              static class Box<E extends @Nullable Object> {}
              interface Handler<H extends @Nullable Object> {
                void on(H h);
              }
              interface Source<H extends @Nullable Object> {
                H get();
              }
              static void take(Handler<? extends Box<? extends Object>> h) {}
              void nonNullProjection() {
                Handler<Box<? extends @NonNull V>> h =
                    new Handler<Box<? extends @NonNull V>>() {
                      @Override
                      public void on(Box<? extends @NonNull V> b) {}
                    };
                // BUG: Diagnostic contains: source has V where target requires @NonNull V
                Handler<Box<? extends @NonNull V>> unannotated = new Handler<Box<? extends V>>() {
                      @Override
                      public void on(Box<? extends V> b) {}
                    };
              }
              void nonNullProjectionAsAnArgument() {
                take(
                    new Handler<Box<? extends @NonNull V>>() {
                      @Override
                      public void on(Box<? extends @NonNull V> b) {}
                    });
                take(
                    // BUG: Diagnostic contains: source has V where target requires Object
                    new Handler<Box<? extends V>>() {
                      @Override
                      public void on(Box<? extends V> b) {}
                    });
              }
              void nullableBound(Box<? extends @Nullable String> b) {
                new Source<Box<? extends @Nullable String>>() {
                  @Override
                  public Box<? extends @Nullable String> get() {
                    return b;
                  }
                };
                new Source<Box<? extends String>>() {
                  @Override
                  // BUG: Diagnostic contains: Method returns Box<? extends @Nullable String>, but overridden method returns Box<? extends String>
                  public Box<? extends @Nullable String> get() {
                    return b;
                  }
                };
              }
              void nullableLowerBound(Box<? super @Nullable String> b) {
                new Source<Box<? super @Nullable String>>() {
                  @Override
                  public Box<? super @Nullable String> get() {
                    return b;
                  }
                };
              }
              void nestedInTheBound(Box<? extends Box<@Nullable String>> b) {
                new Source<Box<? extends Box<@Nullable String>>>() {
                  @Override
                  public Box<? extends Box<@Nullable String>> get() {
                    return b;
                  }
                };
              }
              void noBound(Box<?> b) {
                new Source<Box<?>>() {
                  @Override
                  public Box<?> get() {
                    return b;
                  }
                };
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aMessageThatComparesTwoTypesShowsTheNonNullOnATypeVariable() {
    makeHelper()
        .addSourceLines(
            "Test.java",
            """
            import org.jspecify.annotations.NonNull;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test<T extends @Nullable Object> {
              static class Box<E extends @Nullable Object> {}
              interface Source<V extends @Nullable Object> {
                void parameter(Box<? extends V> b);
              }
              interface Requires<V extends @Nullable Object> {
                Box<? extends @NonNull V> get(Box<? extends V> b);
              }
              interface Overriding<V extends @Nullable Object> extends Source<V> {
                @Override
                // BUG: Diagnostic contains: Parameter has type Box<? extends @NonNull V>, but overridden method has parameter type Box<? extends V>, which
                void parameter(Box<? extends @NonNull V> b);
              }
              void take(Requires<T> r) {}
              Box<T> sameBox(Box<? extends T> b) {
                throw new UnsupportedOperationException();
              }
              Box<? extends @NonNull T> nonNullParameter(Box<? extends @NonNull T> b) {
                return b;
              }
              void conditional(boolean c, Box<T> p, Box<@NonNull T> q) {
                // BUG: Diagnostic contains: Conditional expression must have type Box<? extends @NonNull T> but the sub-expression has type Box<T>, which
                Box<? extends @NonNull T> x = c ? p : q;
              }
              void methodReference() {
                // BUG: Diagnostic contains: referenced method returns Box<T>, but functional interface method returns Box<? extends @NonNull T>, which
                take(this::sameBox);
                // BUG: Diagnostic contains: parameter type of referenced method is Box<? extends @NonNull T>, but parameter in functional interface method has type Box<? extends T>, which
                take(this::nonNullParameter);
              }
            }
            """)
        .doTest();
  }
}
