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
import static org.junit.Assert.assertThrows;

import com.google.common.truth.Expect;
import com.uber.nullaway.oracles.BoundGraphGenerator.Family;
import com.uber.nullaway.oracles.BoundGraphGenerator.Nullness;
import com.uber.nullaway.oracles.BoundGraphGenerator.Shape;
import com.uber.nullaway.oracles.BoundGraphGenerator.Use;
import java.util.ArrayList;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;

/**
 * Each graph declares two interfaces per level, bounded by the two of the level before it, and is
 * closed at level 0; a {@code SUBTYPE} program has a second graph that extends the first. Every
 * family is a program javac accepts and NullAway checks without crashing, so that the growth oracle
 * measures NullAway and not an invalid source.
 */
public class BoundGraphGeneratorTest {

  @Rule public final Expect expect = Expect.create();

  @Test
  public void aBackEdgeGraphBoundsLevelZeroByTheDeepestLevel() {
    Family family = new Family(Shape.BACK_EDGE, Nullness.NONE, Use.ASSIGNMENT);
    assertThat(family.source(2).text())
        .isEqualTo(
            """
            package com.uber.gen;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            interface A0<T extends A2<?> & B2<?>> {}
            interface B0<T extends B2<?>> {}
            interface A1<T extends A0<?> & B0<?>> {}
            interface B1<T extends A0<?> & B0<?>> {}
            interface A2<T extends A1<?> & B1<?>> {}
            interface B2<T extends A1<?> & B1<?>> {}
            @NullMarked
            abstract class Test {
            abstract A2<?> get(); void use(Test t) { A2<?> x = t.get(); }
            }
            """);
  }

  @Test
  public void aCyclicLeafGraphBoundsLevelZeroByItself() {
    Family family = new Family(Shape.CYCLIC_LEAF, Nullness.MIXED, Use.FIELD);
    assertThat(family.source(1).text())
        .isEqualTo(
            """
            package com.uber.gen;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            interface A0<T extends @Nullable A0<?> & B0<?>> {}
            interface B0<T extends B0<?>> {}
            interface A1<T extends @Nullable A0<?> & B0<?>> {}
            interface B1<T extends A0<?> & @Nullable B0<?>> {}
            @NullMarked
            abstract class Test {
            final A1<?> f; Test(A1<?> f) { this.f = f; } void use(Test t) { A1<?> x = t.f; }
            }
            """);
  }

  @Test
  public void aSubtypeGraphExtendsEachLevelOfABackEdgeGraphAndStartsFromItsDeepestLevel() {
    Family family = new Family(Shape.SUBTYPE, Nullness.ALL, Use.RETURN);
    assertThat(family.source(1).text())
        .isEqualTo(
            """
            package com.uber.gen;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            interface A0<T extends @Nullable A1<?> & @Nullable B1<?>> {}
            interface B0<T extends @Nullable B1<?>> {}
            interface A1<T extends @Nullable A0<?> & @Nullable B0<?>> {}
            interface B1<T extends @Nullable A0<?> & @Nullable B0<?>> {}
            interface C0<T extends @Nullable C1<?> & @Nullable D1<?>> extends A0<@Nullable T> {}
            interface D0<T extends @Nullable D1<?>> extends B0<@Nullable T> {}
            interface C1<T extends @Nullable C0<?> & @Nullable D0<?>> extends A1<@Nullable T> {}
            interface D1<T extends @Nullable C0<?> & @Nullable D0<?>> extends B1<@Nullable T> {}
            @NullMarked
            abstract class Test {
            abstract C1<?> get(); A1<?> use(Test t) { return t.get(); }
            }
            """);
  }

  @Test
  public void everyUseOfASubtypeProgramNamesTheSubtypeAndTheSupertype() {
    for (Use use : Use.values()) {
      String text = new Family(Shape.SUBTYPE, Nullness.NONE, use).source(1).text();
      String members = text.substring(text.indexOf("class Test"));
      expect.withMessage("%s", use).that(members).contains("A1<?>");
      expect.withMessage("%s", use).that(members).contains("C1<?>");
    }
  }

  @Test
  public void aDepthBelowOneIsRejected() {
    Family family = new Family(Shape.BACK_EDGE, Nullness.NONE, Use.ASSIGNMENT);
    assertThrows(IllegalArgumentException.class, () -> family.source(0));
  }

  /**
   * A finding and a known-findings entry are keyed by the name, so two families cannot share one.
   */
  @Test
  public void everyFamilyHasADistinctName() {
    assertThat(BoundGraphGenerator.families().stream().map(Family::name).toList())
        .containsNoDuplicates();
  }

  @Test
  public void everyShapeNullnessAndUseIsCombined() {
    assertThat(BoundGraphGenerator.families())
        .hasSize(Shape.values().length * Nullness.values().length * Use.values().length);
  }

  @Test
  public void everyFamilyCompilesAndRunsNullAwayAtDepthTwoUnderEachGrowthConfiguration() {
    Compiler compiler = new Compiler();
    List<String> failures = new ArrayList<>();
    for (String config : OracleRunner.GROWTH_CONFIGS) {
      for (Family family : BoundGraphGenerator.families()) {
        Compiler.Outcome outcome =
            compiler.runNullAway(List.of(family.source(2)), OracleRunner.CONFIGS.get(config), null);
        if (outcome.status() != Compiler.Status.OK) {
          failures.add(
              family.name()
                  + " under "
                  + config
                  + ": "
                  + outcome.status()
                  + " "
                  + outcome.detail());
        }
      }
    }
    assertThat(failures).isEmpty();
  }
}
