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

import com.google.errorprone.FileObjects;
import java.net.URI;
import java.net.URISyntaxException;
import javax.tools.JavaFileObject;

/**
 * One compilation unit of a seed or of a variant derived from it.
 *
 * @param path the relative path javac reports the unit under, such as {@code com/uber/Foo.java}
 * @param text the unit's full source text
 */
record Source(String path, String text) {

  /**
   * Returns the file object javac reads the unit from, whatever characters {@link #path} has.
   *
   * @throws IllegalArgumentException if {@link #path} is absolute
   */
  JavaFileObject toFileObject() {
    if (path.startsWith("/")) {
      throw new IllegalArgumentException("Not a relative path: " + path);
    }
    try {
      // forSourceLines parses the path as a part of a URI.
      String encoded = new URI(null, null, "/" + path, null).getRawPath().substring(1);
      return FileObjects.forSourceLines(encoded, text);
    } catch (URISyntaxException e) {
      throw new IllegalArgumentException("Not a path: " + path, e);
    }
  }

  /** Returns a unit with the same path and {@code newText} as its source. */
  Source withText(String newText) {
    return new Source(path, newText);
  }
}
