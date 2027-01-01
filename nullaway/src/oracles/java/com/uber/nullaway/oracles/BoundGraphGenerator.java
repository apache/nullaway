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

import com.google.common.collect.ImmutableList;
import java.util.Locale;

/**
 * Generates programs whose type parameters have intersection bounds that refer to each other across
 * a number of levels, the depth, so that {@link GrowthOracle} can check one family of programs at
 * increasing depths.
 *
 * <p>Each level {@code k} of a graph from 1 to the depth declares interfaces {@code Ak} and {@code
 * Bk}, whose type parameter is bounded by {@code A(k-1)<?> & B(k-1)<?>}. Level 0 closes the graph,
 * with two components in the bound of {@code A0} and one in that of {@code B0}, and the {@link
 * Shape} decides which level they name. A program declares the graph at the top level, outside any
 * null-marked code, and uses the type of its deepest level in a {@code @NullMarked} class, the way
 * issue #2093 reported it. NullAway's checks of nested nullability compare the bounds level by
 * level, so the time of one check can grow exponentially with the depth even though the program
 * grows linearly.
 */
final class BoundGraphGenerator {

  private BoundGraphGenerator() {}

  /** How the levels of a graph refer to each other. */
  enum Shape {
    /** Level 0 is bounded by the deepest level, so every path through the bounds is a cycle. */
    BACK_EDGE,
    /**
     * Level 0 is bounded by itself ({@code A0} by {@code A0<?> & B0<?>}, {@code B0} by {@code
     * B0<?>}), so the only cycles are at level 0.
     */
    CYCLIC_LEAF,
    /**
     * A second graph of interfaces {@code Ck} and {@code Dk} extends the {@link #BACK_EDGE} graph
     * level by level, and the program converts its deepest {@code C} to the deepest {@code A}, so
     * every check first views the subtype as its supertype.
     */
    SUBTYPE,
  }

  /** Which components of each intersection bound are {@code @Nullable}. */
  enum Nullness {
    NONE,
    /**
     * Every component; in a {@link Shape#SUBTYPE} graph, the type argument of each supertype is
     * nullable as well, as in {@code C1 extends A1<@Nullable T>}.
     */
    ALL,
    /**
     * The first component of an {@code A} or {@code C} bound and the second of a {@code B} or
     * {@code D} bound; {@code B0} and {@code D0} have one component, which is not nullable.
     */
    MIXED,
  }

  /** How the program moves a value of the deepest type, each a separate path into the checks. */
  enum Use {
    ASSIGNMENT("abstract {R} get(); void use(Test t) { {L} x = t.get(); }"),
    ARGUMENT("abstract {R} get(); abstract void take({L} p); void use(Test t) { take(t.get()); }"),
    RETURN("abstract {R} get(); {L} use(Test t) { return t.get(); }"),
    OVERRIDE(
        "interface Source { {L} get(); }"
            + " abstract static class Sub implements Source { public abstract {R} get(); }"),
    INFERENCE(
        "abstract {R} get(); abstract <X> X id(X x); void use(Test t) { {L} x = id(t.get()); }"),
    LAMBDA(
        "abstract {R} get();"
            + " void use(Test t) { java.util.function.Supplier<{L}> s = () -> t.get(); }"),
    CONDITIONAL(
        "abstract {R} get(); void use(Test t, boolean b) { {L} x = b ? t.get() : t.get(); }"),
    NESTED(
        "abstract java.util.List<{R}> get();"
            + " void use(Test t) { java.util.List<? extends {L}> x = t.get(); }"),
    FIELD("final {R} f; Test({R} f) { this.f = f; } void use(Test t) { {L} x = t.f; }");

    /**
     * The members of class {@code Test}, where {@code {L}} is the type of the deepest {@code A} and
     * {@code {R}} the type the value starts as.
     */
    private final String members;

    Use(String members) {
      this.members = members;
    }
  }

  /**
   * One family of programs, which differ only in the depth of the graph.
   *
   * @param shape how the levels refer to each other
   * @param nullness which bound components are {@code @Nullable}
   * @param use how the program moves a value of the deepest type
   */
  record Family(Shape shape, Nullness nullness, Use use) {

    /** Returns the family's name, such as {@code back-edge none assignment}. */
    String name() {
      return String.join(" ", word(shape), word(nullness), word(use));
    }

    /**
     * Returns the program whose graph has levels 0 to {@code depth}.
     *
     * @throws IllegalArgumentException if {@code depth} is less than 1
     */
    Source source(int depth) {
      if (depth < 1) {
        throw new IllegalArgumentException("depth must be at least 1, found " + depth);
      }
      StringBuilder text =
          new StringBuilder(
              """
              package com.uber.gen;
              import org.jspecify.annotations.NullMarked;
              import org.jspecify.annotations.Nullable;
              """);
      // The level that bounds level 0; the deepest one closes the graph with an edge back to it.
      int closing = shape == Shape.CYCLIC_LEAF ? 0 : depth;
      declareGraph(text, "A", "B", closing, depth, false);
      if (shape == Shape.SUBTYPE) {
        declareGraph(text, "C", "D", closing, depth, true);
      }
      String rhs = (shape == Shape.SUBTYPE ? "C" : "A") + depth + "<?>";
      text.append("@NullMarked\nabstract class Test {\n")
          .append(use.members.replace("{L}", "A" + depth + "<?>").replace("{R}", rhs))
          .append("\n}\n");
      return new Source("com/uber/gen/Test.java", text.toString());
    }

    /**
     * Declares the interfaces {@code first} and {@code second} of levels 0 to {@code depth}.
     *
     * @param closing the level that bounds level 0
     * @param subtype whether each interface extends the one of its level in the {@code A} and
     *     {@code B} graph
     */
    private void declareGraph(
        StringBuilder text, String first, String second, int closing, int depth, boolean subtype) {
      String argument = nullness == Nullness.ALL ? "<@Nullable T>" : "<T>";
      for (int k = 0; k <= depth; k++) {
        int bounding = k == 0 ? closing : k - 1;
        String one = first + bounding + "<?>";
        String two = second + bounding + "<?>";
        String secondBound =
            k > 0 ? bBound(one, two) : (nullness == Nullness.ALL ? "@Nullable " : "") + two;
        declare(text, first + k, aBound(one, two), subtype ? "A" + k + argument : "");
        declare(text, second + k, secondBound, subtype ? "B" + k + argument : "");
      }
    }

    /** Returns the bound of an {@code A} or {@code C} interface over two components. */
    private String aBound(String first, String second) {
      return switch (nullness) {
        case NONE -> first + " & " + second;
        case ALL -> "@Nullable " + first + " & @Nullable " + second;
        case MIXED -> "@Nullable " + first + " & " + second;
      };
    }

    /** Returns the bound of a {@code B} or {@code D} interface over two components. */
    private String bBound(String first, String second) {
      return switch (nullness) {
        case NONE -> first + " & " + second;
        case ALL -> "@Nullable " + first + " & @Nullable " + second;
        case MIXED -> first + " & @Nullable " + second;
      };
    }

    private static void declare(StringBuilder text, String name, String bound, String supertype) {
      text.append("interface ").append(name).append("<T extends ").append(bound).append(">");
      if (!supertype.isEmpty()) {
        text.append(" extends ").append(supertype);
      }
      text.append(" {}\n");
    }
  }

  /**
   * Returns the word a {@link Family#name()} has for a {@link Shape}, a {@link Nullness}, or a
   * {@link Use}, such as {@code back-edge}.
   */
  static String word(Enum<?> constant) {
    return constant.name().toLowerCase(Locale.ROOT).replace('_', '-');
  }

  /** Returns every combination of a shape, a nullness, and a use, in declaration order. */
  static ImmutableList<Family> families() {
    ImmutableList.Builder<Family> result = ImmutableList.builder();
    for (Shape shape : Shape.values()) {
      for (Nullness nullness : Nullness.values()) {
        for (Use use : Use.values()) {
          result.add(new Family(shape, nullness, use));
        }
      }
    }
    return result.build();
  }
}
