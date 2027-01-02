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

public class NullableIntersectionTests extends NullAwayTestsBase {

  @Test
  public void anIntersectionIsNullableOnlyWhenEveryComponentIs() {
    makeTestHelperWithArgs(
            JSpecifyJavacConfig.withJSpecifyModeArgs(
                List.of("-XepOpt:NullAway:OnlyNullMarked=true")))
        .addSourceLines(
            "Test.java",
            """
            import java.util.Map;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;

            @NullMarked
            class Test {
              interface I {}
              interface J {}
              static class A implements I, J {}
              static class B implements I, J {}

              // A and B have only I and J in common, so E is inferred as an intersection of the two
              static <E extends @Nullable Object> E[] array(E a, E b) {
                throw new RuntimeException();
              }

              void writeToArrayOfNullableIntersection(@Nullable A a, B b) {
                var xs = array(a, b);
                xs[0] = null;
              }

              void writeToArrayOfNonNullIntersection(A a, B b) {
                var xs = array(a, b);
                // BUG: Diagnostic contains: Writing @Nullable expression into array with @NonNull contents
                xs[0] = null;
              }

              void writeToArrayOfNullableClass(@Nullable A a1, A a2) {
                var xs = array(a1, a2);
                xs[0] = null;
              }

              interface NullableBox<T extends @Nullable I & @Nullable J> {
                T[] array();
              }
              interface MixedBox<T extends @Nullable I & J> {
                T[] array();
              }

              void readFromArrayOfNullableIntersection(NullableBox<?> box) {
                var xs = box.array();
                // BUG: Diagnostic contains: dereferenced expression 'xs[0]' is @Nullable
                xs[0].hashCode();
              }

              void readFromArrayOfPartlyNullableIntersection(MixedBox<?> box) {
                var xs = box.array();
                xs[0].hashCode();
              }

              void iterateOverArrayOfNullableIntersection(NullableBox<?> box) {
                var xs = box.array();
                for (var x : xs) {
                  // BUG: Diagnostic contains: dereferenced expression 'x' is @Nullable
                  x.hashCode();
                }
              }

              void iterateOverArrayOfPartlyNullableIntersection(MixedBox<?> box) {
                var xs = box.array();
                for (var x : xs) {
                  x.hashCode();
                }
              }

              interface Sink<T extends @Nullable Object> {
                void put(T t);
              }
              static class VarargsSink<T extends @Nullable Object> {
                void putAll(T... ts) {}
              }
              static <E extends @Nullable Object> Sink<E> sink(E a, E b) {
                throw new RuntimeException();
              }
              static <E extends @Nullable Object> VarargsSink<E> varargsSink(E a, E b) {
                throw new RuntimeException();
              }
              static void feed(Sink<@Nullable A> s) {}
              static <E extends @Nullable Object> void feedInferred(E a, E b, Sink<E> s) {}

              void referenceToMethodTakingNullableIntersection(@Nullable A a, B b) {
                var s = sink(a, b);
                feed(s::put);
              }

              void referenceToMethodTakingNonNullIntersection(A a, B b) {
                var s = sink(a, b);
                // BUG: Diagnostic contains: parameter t of referenced method is @NonNull
                feed(s::put);
              }

              void referenceToMethodTakingNullableClass(@Nullable A a1, A a2) {
                var s = sink(a1, a2);
                feed(s::put);
              }

              void referencePassedWhereNullableIntersectionIsInferred(@Nullable A a, B b) {
                var s = sink(a, b);
                feedInferred(a, b, s::put);
              }

              void referencePassedWhereNullableClassIsInferred(@Nullable A a1, A a2) {
                var s = sink(a1, a2);
                feedInferred(a1, a2, s::put);
              }

              void referenceToVarargsMethodTakingNullableIntersections(@Nullable A a, B b) {
                var s = varargsSink(a, b);
                feed(s::putAll);
              }

              void referenceToVarargsMethodTakingNonNullIntersections(A a, B b) {
                var s = varargsSink(a, b);
                // BUG: Diagnostic contains: parameter ts of referenced method is @NonNull
                feed(s::putAll);
              }

              // For a lambda passed as NullableCallback<String, ?>, javac replaces ? with the bound of V.
              // The attempt parameter of call() keeps the lambda from also matching the Function that
              // Map.computeIfAbsent takes. The other callbacks differ only in the bound of V.
              interface NullableCallback<K, V extends @Nullable I & @Nullable J> {
                V call(K key, int attempt);
              }
              interface NullableCache extends Map<String, Object> {
                void computeIfAbsent(String key, NullableCallback<String, ?> callback);
              }
              interface MixedCallback<K, V extends @Nullable I & J> {
                V call(K key, int attempt);
              }
              interface MixedCache extends Map<String, Object> {
                void computeIfAbsent(String key, MixedCallback<String, ?> callback);
              }
              interface NonNullCallback<K, V extends I & J> {
                V call(K key, int attempt);
              }
              interface NonNullCache extends Map<String, Object> {
                void computeIfAbsent(String key, NonNullCallback<String, ?> callback);
              }
              interface NullableClassCallback<K, V extends @Nullable A> {
                V call(K key, int attempt);
              }
              interface NullableClassCache extends Map<String, Object> {
                void computeIfAbsent(String key, NullableClassCallback<String, ?> callback);
              }

              void readAfterCallbackReturningNullableIntersection(NullableCache cache, A a) {
                cache.computeIfAbsent("key", (key, attempt) -> a);
                // BUG: Diagnostic contains: dereferenced expression 'cache.get("key")' is @Nullable
                cache.get("key").hashCode();
              }

              void readAfterCallbackReturningPartlyNullableIntersection(MixedCache cache, A a) {
                cache.computeIfAbsent("key", (key, attempt) -> a);
                cache.get("key").hashCode();
              }

              void readAfterCallbackReturningNonNullIntersection(NonNullCache cache, A a) {
                cache.computeIfAbsent("key", (key, attempt) -> a);
                cache.get("key").hashCode();
              }

              void readAfterCallbackReturningNullableClass(NullableClassCache cache, A a) {
                cache.computeIfAbsent("key", (key, attempt) -> a);
                // BUG: Diagnostic contains: dereferenced expression 'cache.get("key")' is @Nullable
                cache.get("key").hashCode();
              }
            }
            """)
        .doTest();
  }

  @Test
  public void aMapReadOutsideJSpecifyModeIsNullableOnlyWhenEveryComponentOfTheCallbackResultIs() {
    makeTestHelperWithArgs(
            List.of("-XDaddTypeAnnotationsToSymbol=true", "-XepOpt:NullAway:OnlyNullMarked=true"))
        .addSourceLines(
            "Test.java",
            """
            import java.util.Map;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;

            @NullMarked
            class Test {
              interface I {}
              interface J {}
              static class A implements I, J {}

              interface NullableBox<T extends @Nullable I & @Nullable J> {
                T get();
              }
              interface MixedBox<T extends @Nullable I & J> {
                T get();
              }
              static <V extends @Nullable Object> Map<String, V> mapOf(V value) {
                throw new RuntimeException();
              }

              void readNullableIntersectionAfterCallbackReturningNull(NullableBox<?> box) {
                var map = mapOf(box.get());
                map.computeIfAbsent("key", key -> null);
                // BUG: Diagnostic contains: dereferenced expression 'map.get("key")' is @Nullable
                map.get("key").hashCode();
              }

              void readPartlyNullableIntersectionAfterCallbackReturningNull(MixedBox<?> box) {
                var map = mapOf(box.get());
                map.computeIfAbsent("key", key -> null);
                map.get("key").hashCode();
              }

              void readNullableIntersectionAfterCallbackReturningNonNull(NullableBox<?> box) {
                var map = mapOf(box.get());
                map.computeIfAbsent("key", key -> new A());
                // Only the type of the callback is considered, not its body
                // BUG: Diagnostic contains: dereferenced expression 'map.get("key")' is @Nullable
                map.get("key").hashCode();
              }
            }
            """)
        .doTest();
  }
}
