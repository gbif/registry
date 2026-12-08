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
package org.gbif.registry.ws.resources;

import org.gbif.api.model.registry.Dataset;
import org.gbif.registry.persistence.mapper.DatasetMapper;
import org.gbif.registry.ws.phylogeny.DatasetPhylogenyService;
import org.gbif.ws.NotFoundException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Tests the HTTP side of the phylogeny resource: status, content type and headers. */
public class DatasetPhylogenyResourceTest {

  private static final UUID DATASET_KEY = UUID.randomUUID();
  private static final String CSV = "nodeId,parentId,label,nodeType,support,gbifId\n0,,,INTERNAL,,\n";

  @TempDir Path baseDirectory;

  private DatasetMapper datasetMapper;
  private DatasetPhylogenyResource resource;
  private Path interpretedDirectory;

  @BeforeEach
  public void setUp() throws IOException {
    Path datasetDirectory = Files.createDirectory(baseDirectory.resolve(DATASET_KEY.toString()));
    try (InputStream in =
        DatasetPhylogenyResourceTest.class.getResourceAsStream("/phylogeny/example_tree.nex")) {
      Files.copy(in, datasetDirectory.resolve("my tree.nex"));
    }
    // a published tree file that can't be parsed
    Files.writeString(datasetDirectory.resolve("broken.tre"), "garbage ((( not a tree");
    Path interpreted = baseDirectory.resolve("interpreted");
    interpretedDirectory = Files.createDirectories(interpreted.resolve(DATASET_KEY.toString()));

    datasetMapper = mock(DatasetMapper.class);
    when(datasetMapper.get(DATASET_KEY)).thenReturn(new Dataset());

    DatasetPhylogenyService service =
        new DatasetPhylogenyService(
            baseDirectory.toString(), 100, interpreted.toString(), "", 0, "https://api.gbif.org/v1/");
    resource = new DatasetPhylogenyResource(service, datasetMapper);
  }

  @Test
  public void testGetInterpretedTree() throws IOException {
    writeInterpreted("my tree.nex", "my_tree.nex", 0);

    ResponseEntity<Resource> response =
        resource.getInterpretedPhylogenyTree(DATASET_KEY, "my tree.nex", 0);

    assertEquals(HttpStatus.OK, response.getStatusCode());
    MediaType contentType = response.getHeaders().getContentType();
    assertTrue(new MediaType("text", "csv").isCompatibleWith(contentType));
    assertEquals(StandardCharsets.UTF_8, contentType.getCharset());

    ContentDisposition disposition =
        ContentDisposition.parse(response.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION));
    assertTrue(disposition.isInline());
    assertEquals("my tree.nex_0.csv", disposition.getFilename());

    try (InputStream body = response.getBody().getInputStream()) {
      assertEquals(CSV, new String(body.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  @Test
  public void testGetInterpretedTreeNotFound() throws IOException {
    writeInterpreted("my tree.nex", "my_tree.nex", 0);

    // tree not interpreted
    assertThrows(
        NotFoundException.class,
        () -> resource.getInterpretedPhylogenyTree(DATASET_KEY, "my tree.nex", 1));
    // file not interpreted
    assertThrows(
        NotFoundException.class,
        () -> resource.getInterpretedPhylogenyTree(DATASET_KEY, "other.nex", 0));
    // dataset doesn't exist
    assertThrows(
        NotFoundException.class,
        () -> resource.getInterpretedPhylogenyTree(UUID.randomUUID(), "my tree.nex", 0));
  }

  @Test
  public void testInterpretedTreeOfInvalidFileIsUnprocessable() {
    // pipelines doesn't interpret a file that can't be parsed, as for the tree itself it's a 422
    ResponseStatusException e =
        assertThrows(
            ResponseStatusException.class,
            () -> resource.getInterpretedPhylogenyTree(DATASET_KEY, "broken.tre", 0));

    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, e.getStatusCode());
    assertTrue(e.getReason().startsWith("Invalid phylogeny file broken.tre: "));
  }

  @Test
  public void testListWithoutArchiveIsNotFound() {
    UUID withoutArchive = UUID.randomUUID();
    when(datasetMapper.get(withoutArchive)).thenReturn(new Dataset());

    assertThrows(NotFoundException.class, () -> resource.listPhylogenies(withoutArchive));
    // the dataset exists, so it's the archive that is missing, not the dataset
    assertEquals(2, resource.listPhylogenies(DATASET_KEY).size());
  }

  @Test
  public void testListNotExistingDatasetIsNotFound() {
    assertThrows(NotFoundException.class, () -> resource.listPhylogenies(UUID.randomUUID()));
  }

  /** Writes the complete trees of an attempt, with the folder of an interpreted file, as pipelines does. */
  private void writeInterpreted(String fileName, String directory, int index) throws IOException {
    Path trees = Files.createDirectories(interpretedDirectory.resolve("1/phylogenetics"));
    Path dir = Files.createDirectories(trees.resolve(directory));
    Files.writeString(dir.resolve(index + ".csv"), CSV);
    Files.writeString(
        dir.resolve("metadata.json"),
        String.format(
            "{\"fileName\":\"%s\",\"isValid\":true,\"trees\":[{\"index\":%d,\"csv\":\"%d.csv\"}]}",
            fileName, index, index));
    Files.createFile(trees.resolve("_SUCCESS"));
  }
}
