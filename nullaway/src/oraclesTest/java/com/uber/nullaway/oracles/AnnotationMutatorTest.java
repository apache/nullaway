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
import com.google.common.collect.ImmutableSet;
import com.uber.nullaway.oracles.AnnotationMutator.Mutation;
import java.util.List;
import java.util.Random;
import org.junit.Test;

/**
 * Each candidate mutation, applied alone, adds or removes one nullness annotation, in a form javac
 * accepts.
 */
public class AnnotationMutatorTest {

  private static final String N = "@org.jspecify.annotations.Nullable";

  /** Returns the text of the single-unit seed {@code text} after each candidate mutation alone. */
  private static ImmutableList<String> singleMutations(String text) {
    Seed seed = new Seed("seed", ImmutableList.of(new Source("A.java", text)));
    return AnnotationMutator.candidates(seed).stream()
        .map(m -> TextEdit.apply(text, List.of(m.edit())))
        .collect(ImmutableList.toImmutableList());
  }

  @Test
  public void aQualifiedTypeIsAnnotatedBeforeItsLastName() {
    assertThat(singleMutations("class A { java.util.List<String> f; }"))
        .contains("class A { java.util." + N + " List<String> f; }");
  }

  @Test
  public void aTypeArgumentIsAnnotated() {
    assertThat(singleMutations("class A { java.util.List<String> f; }"))
        .contains("class A { java.util.List<" + N + " String> f; }");
  }

  @Test
  public void anArrayIsAnnotatedAtTheElementAndAtTheArrayLevel() {
    assertThat(singleMutations("class A { void m(Object[] a) {} }"))
        .containsAtLeast(
            "class A { void m(" + N + " Object[] a) {} }",
            "class A { void m(Object " + N + "[] a) {} }");
  }

  @Test
  public void anExistingNullableIsRemoved() {
    assertThat(singleMutations("class A { @Nullable Object f; }"))
        .contains("class A {  Object f; }");
  }

  @Test
  public void aPrimitiveIsNeverAnnotated() {
    assertThat(singleMutations("class A { int f; }"))
        .containsExactly("@org.jspecify.annotations.NullMarked class A { int f; }");
  }

  @Test
  public void aLocalVariableIsNeverAnnotated() {
    assertThat(singleMutations("class A { void m() { String s = null; } }"))
        .containsExactly(
            "@org.jspecify.annotations.NullMarked class A { void m() { String s = null; } }",
            "class A { @org.jspecify.annotations.NullUnmarked void m() { String s = null; } }");
  }

  @Test
  public void aNullMarkedClassIsNotMarkedAgain() {
    assertThat(singleMutations("@NullMarked class A { int f; }"))
        .containsExactly(" class A { int f; }");
  }

  @Test
  public void anAnonymousClassIsNotMarked() {
    assertThat(singleMutations("@NullMarked class A { int h = new Object() {}.hashCode(); }"))
        .containsExactly(" class A { int h = new Object() {}.hashCode(); }");
  }

  @Test
  public void everyLevelOfAnArrayIsAnnotatedAtItsOwnBrackets() {
    assertThat(
            singleMutations("@NullMarked class A { String[][] f; String g[]; int[] h[]; }").stream()
                .filter(text -> text.contains(N + "[]")))
        .containsExactly(
            "@NullMarked class A { String " + N + "[][] f; String g[]; int[] h[]; }",
            "@NullMarked class A { String[] " + N + "[] f; String g[]; int[] h[]; }",
            "@NullMarked class A { String[][] f; String g " + N + "[]; int[] h[]; }",
            "@NullMarked class A { String[][] f; String g[]; int " + N + "[] h[]; }",
            "@NullMarked class A { String[][] f; String g[]; int[] h " + N + "[]; }");
  }

  @Test
  public void aBoundOfATypeParameterOrAWildcardIsAnnotated() {
    assertThat(
            singleMutations(
                "class A<T extends Object> { java.util.List<? extends Integer> l;"
                    + " <U extends String> void m() {} }"))
        .containsAtLeast(
            "class A<T extends "
                + N
                + " Object> { java.util.List<? extends Integer> l;"
                + " <U extends String> void m() {} }",
            "class A<T extends Object> { java.util.List<? extends "
                + N
                + " Integer> l; <U extends String> void m() {} }",
            "class A<T extends Object> { java.util.List<? extends Integer> l;"
                + " <U extends "
                + N
                + " String> void m() {} }");
  }

  @Test
  public void onlyANullnessAnnotationIsRemoved() {
    String text = "class A { @x.Nullable @NonNull Object f; @Override @NullUnmarked void m() {} }";
    Seed seed = new Seed("seed", ImmutableList.of(new Source("A.java", text)));
    assertThat(
            AnnotationMutator.candidates(seed).stream()
                .filter(m -> m.edit().replacement().isEmpty())
                .map(m -> text.substring(m.edit().start(), m.edit().end())))
        .containsExactly("@x.Nullable", "@NonNull", "@NullUnmarked");
  }

  @Test
  public void mutateCombinesOnlyMutationsWhoseSpansAreDisjoint() {
    Mutation whole = mutation(4, 8, "<whole>");
    Mutation sameEnd = mutation(6, 8, "<same end>");
    Mutation sameStart = mutation(4, 6, "<same start>");
    Mutation inside = mutation(5, 5, "<inside>");
    assertThat(combinations(whole, whole)).containsExactly("abc <whole>;");
    assertThat(combinations(whole, mutation(4, 8, "<other>")))
        .containsExactly("abc <whole>;", "abc <other>;");
    assertThat(combinations(whole, sameEnd)).containsExactly("abc <whole>;", "abc de<same end>;");
    assertThat(combinations(whole, sameStart))
        .containsExactly("abc <whole>;", "abc <same start>fg;");
    assertThat(combinations(whole, inside)).containsExactly("abc <whole>;", "abc d<inside>efg;");
    assertThat(combinations(sameStart, sameEnd))
        .containsExactly("abc <same start>fg;", "abc de<same end>;", "abc <same start><same end>;");
    assertThat(combinations(whole, mutation(4, 4, "<before>")))
        .containsExactly("abc <whole>;", "abc <before>defg;", "abc <before><whole>;");
  }

  private static Mutation mutation(int start, int end, String replacement) {
    return new Mutation(0, new TextEdit(start, end, replacement), replacement);
  }

  /** Returns every text that up to two draws from {@code a} and {@code b} make of one unit. */
  private static ImmutableSet<String> combinations(Mutation a, Mutation b) {
    Seed seed = new Seed("seed", ImmutableList.of(new Source("A.java", "abc defg;")));
    ImmutableSet.Builder<String> result = ImmutableSet.builder();
    for (int i = 0; i < 100; i++) {
      result.add(
          AnnotationMutator.mutate(seed, ImmutableList.of(a, b), new Random(i), 2)
              .sources()
              .get(0)
              .text());
    }
    return result.build();
  }
}
