/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.gbif.registry.ws.phylogeny;

import java.io.IOException;
import java.net.URI;

import org.apache.hadoop.fs.FSDataInputStream;
import org.apache.hadoop.fs.FileStatus;
import org.apache.hadoop.fs.Path;
import org.apache.hadoop.fs.RawLocalFileSystem;

/**
 * The local file system, with the {@value #SCHEME} scheme, that fails reading one path, like HDFS
 * when it can't be reached. Locally a file that can't be read is a FileNotFoundException, i.e.
 * missing, so it can't be simulated otherwise.
 */
public class FailingFileSystem extends RawLocalFileSystem {

  static final String SCHEME = "failing";

  /** Local path whose reads fail, null for none */
  static volatile String failing;

  @Override
  public URI getUri() {
    return URI.create(SCHEME + ":///");
  }

  @Override
  public String getScheme() {
    return SCHEME;
  }

  @Override
  public FSDataInputStream open(Path path, int bufferSize) throws IOException {
    check(path);
    return super.open(path, bufferSize);
  }

  @Override
  public FileStatus getFileStatus(Path path) throws IOException {
    check(path);
    return super.getFileStatus(path);
  }

  private static void check(Path path) throws IOException {
    if (path.toUri().getPath().equals(failing)) {
      throw new IOException("Unavailable: " + path);
    }
  }
}
