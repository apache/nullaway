package com.uber.nullaway.generics;

import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;

import com.google.errorprone.VisitorState;
import com.sun.tools.javac.code.Type;
import com.sun.tools.javac.file.JavacFileManager;
import com.sun.tools.javac.util.Context;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

/** Exercises first use of the synthetic annotations across independent compiler contexts. */
public class SyntheticAnnotationTests {
  private record Qualifiers(Type nullable, Type nonNull) {}

  /** Loads a fresh copy of the singleton owner without resetting state used by other tests. */
  private static class FreshLoader extends ClassLoader {
    FreshLoader() {
      super(GenericsChecks.class.getClassLoader());
    }

    Class<?> freshChecks() throws IOException {
      try (var stream = GenericsChecks.class.getResourceAsStream("GenericsChecks.class")) {
        byte[] bytes = java.util.Objects.requireNonNull(stream).readAllBytes();
        return defineClass(GenericsChecks.class.getName(), bytes, 0, bytes.length);
      }
    }
  }

  @Test
  public void concurrentFirstUsesRemainRecognizableAfterInitialization() throws Exception {
    Class<?> checks = new FreshLoader().freshChecks();
    var nullable = checks.getMethod("getSyntheticNullableAnnotType", VisitorState.class);
    var nonNull = checks.getMethod("getSyntheticNonNullAnnotType", VisitorState.class);
    var recognized = checks.getDeclaredMethod("isSyntheticNullnessAnnotation", Type.class);
    recognized.setAccessible(true);
    int workers = 8;
    var start = new CyclicBarrier(workers);
    var pool = Executors.newFixedThreadPool(workers);
    List<Future<Qualifiers>> results = new ArrayList<>();
    try {
      for (int i = 0; i < workers; i++) {
        results.add(
            pool.submit(
                () -> {
                  var context = new Context();
                  JavacFileManager.preRegister(context);
                  var state = VisitorState.createForUtilityPurposes(context);
                  start.await(30, TimeUnit.SECONDS);
                  Type first = (Type) nullable.invoke(null, state);
                  start.await(30, TimeUnit.SECONDS);
                  return new Qualifiers(first, (Type) nonNull.invoke(null, state));
                }));
      }
      List<Qualifiers> returned = new ArrayList<>();
      for (var result : results) {
        returned.add(result.get(60, TimeUnit.SECONDS));
      }
      for (var pair : returned) {
        assertThat(pair.nullable()).isNotSameInstanceAs(pair.nonNull());
        for (Type type : List.of(pair.nullable(), pair.nonNull())) {
          assertWithMessage("Recognized after all compiler threads finished: %s", type)
              .that(recognized.invoke(null, type))
              .isEqualTo(true);
        }
      }
    } finally {
      pool.shutdownNow();
    }
  }
}
