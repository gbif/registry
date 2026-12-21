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

/**
 * The CSVs pipelines writes for each interpreted tree, the {@code format} of the request. They are
 * stored gzipped, {@code {index}{suffix}.csv.gz}, and served as stored.
 */
public enum InterpretedTreeFormat {

  /** Every column, see {@link #FULL_COLUMNS}. The tree can be drawn from it. */
  FULL(""),

  /**
   * Only the taxonomy of each node, see {@link #SIMPLIFIED_COLUMNS}. The structure is read from the
   * tree file, numbering its nodes in preorder.
   */
  SIMPLIFIED("_simplified");

  public static final String FULL_COLUMNS =
      "nodeId, parentId, label, branchLength, support, gbifId, scientificName, taxonKey,"
          + " matchIssues";

  public static final String SIMPLIFIED_COLUMNS =
      "nodeId, taxonKey, scientificName, gbifId, matchIssues";

  /** The extension of the stored CSVs: only gzipped CSVs are served, see {@link #CONTENT_ENCODING} */
  public static final String STORED_EXTENSION = ".csv.gz";

  /** How the CSVs are sent, as stored */
  public static final String CONTENT_ENCODING = "gzip";

  private final String fileSuffix;

  InterpretedTreeFormat(String fileSuffix) {
    this.fileSuffix = fileSuffix;
  }

  /** Added to the tree index in the names of its CSVs, e.g. {@code 0_simplified.csv.gz} */
  public String fileSuffix() {
    return fileSuffix;
  }

  /** The name a CSV is downloaded with, e.g. {@code my tree.nex_0_simplified.csv} */
  public String downloadName(String fileName, int index) {
    return fileName + "_" + index + fileSuffix + ".csv";
  }
}
