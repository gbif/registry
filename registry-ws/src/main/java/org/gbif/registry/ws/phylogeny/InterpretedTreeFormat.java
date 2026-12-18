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

/** The CSVs pipelines writes for each interpreted tree, the {@code format} of the request. */
public enum InterpretedTreeFormat {

  /**
   * Every column: nodeId, parentId, label, branchLength, support, gbifId, scientificName, taxonKey,
   * matchIssues. The tree can be drawn from it.
   */
  FULL,

  /**
   * Only the taxonomy of each node: nodeId, taxonKey, scientificName, gbifId, matchIssues. The
   * structure is read from the tree file, numbering its nodes in preorder.
   */
  SIMPLIFIED
}
