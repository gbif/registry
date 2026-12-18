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
import org.gbif.registry.ws.phylogeny.InterpretedTreeFormat;
import org.gbif.ws.NotFoundException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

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
  private static final String FULL_CSV =
      "nodeId,parentId,label,branchLength,support,gbifId,scientificName,taxonKey,matchIssues\n"
          + "0,,Felidae,,,,Felidae,9703,\n";
  private static final String SIMPLIFIED_CSV =
      "nodeId,taxonKey,scientificName,gbifId,matchIssues\n0,9703,Felidae,,\n";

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
            baseDirectory.toString(),
            100,
            interpreted.toString(),
            "",
            0,
            "https://api.gbif.org/v1/");
    resource = new DatasetPhylogenyResource(service, datasetMapper);
  }

  @Test
  public void testGetInterpretedTree() throws IOException {
    writeGzipped("my tree.nex", "my_tree.nex", 0);

    ResponseEntity<Resource> response =
        resource.getInterpretedPhylogenyTree(
            DATASET_KEY, "my tree.nex", 0, InterpretedTreeFormat.FULL);

    assertEquals(HttpStatus.OK, response.getStatusCode());
    MediaType contentType = response.getHeaders().getContentType();
    assertTrue(new MediaType("text", "csv").isCompatibleWith(contentType));
    assertEquals(StandardCharsets.UTF_8, contentType.getCharset());

    ContentDisposition disposition =
        ContentDisposition.parse(response.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION));
    assertTrue(disposition.isInline());
    assertEquals("my tree.nex_0.csv", disposition.getFilename());

    // as stored, always gzipped
    assertEquals("gzip", response.getHeaders().getFirst(HttpHeaders.CONTENT_ENCODING));
    assertEquals(FULL_CSV, gunzip(response));
  }

  @Test
  public void testGetSimplifiedInterpretedTree() throws IOException {
    writeGzipped("my tree.nex", "my_tree.nex", 0);

    ResponseEntity<Resource> response =
        resource.getInterpretedPhylogenyTree(
            DATASET_KEY, "my tree.nex", 0, InterpretedTreeFormat.SIMPLIFIED);

    ContentDisposition disposition =
        ContentDisposition.parse(response.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION));
    assertEquals("my tree.nex_0_simplified.csv", disposition.getFilename());
    assertEquals("gzip", response.getHeaders().getFirst(HttpHeaders.CONTENT_ENCODING));
    assertEquals(SIMPLIFIED_CSV, gunzip(response));
  }

  @Test
  public void testSimplifiedOfTreeInterpretedBeforeIsNotFound() throws IOException {
    // only the full CSV in the metadata
    writeFullOnly("my tree.nex", "my_tree.nex", 0);

    assertThrows(
        NotFoundException.class,
        () ->
            resource.getInterpretedPhylogenyTree(
                DATASET_KEY, "my tree.nex", 0, InterpretedTreeFormat.SIMPLIFIED));
  }

  private static String gunzip(ResponseEntity<Resource> response) throws IOException {
    try (InputStream body = new GZIPInputStream(response.getBody().getInputStream())) {
      return new String(body.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  @Test
  public void testGetInterpretedTreeNotFound() throws IOException {
    writeFullOnly("my tree.nex", "my_tree.nex", 0);

    // tree not interpreted
    assertThrows(
        NotFoundException.class,
        () ->
            resource.getInterpretedPhylogenyTree(
                DATASET_KEY, "my tree.nex", 1, InterpretedTreeFormat.SIMPLIFIED));
    // file not interpreted
    assertThrows(
        NotFoundException.class,
        () ->
            resource.getInterpretedPhylogenyTree(
                DATASET_KEY, "other.nex", 0, InterpretedTreeFormat.SIMPLIFIED));
    // dataset doesn't exist
    assertThrows(
        NotFoundException.class,
        () ->
            resource.getInterpretedPhylogenyTree(
                UUID.randomUUID(), "my tree.nex", 0, InterpretedTreeFormat.SIMPLIFIED));
  }

  @Test
  public void testInterpretedTreeOfInvalidFileIsUnprocessable() {
    // pipelines doesn't interpret a file that can't be parsed, as for the tree itself it's a 422
    ResponseStatusException e =
        assertThrows(
            ResponseStatusException.class,
            () ->
                resource.getInterpretedPhylogenyTree(
                    DATASET_KEY, "broken.tre", 0, InterpretedTreeFormat.SIMPLIFIED));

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

  /** Writes a tree's gzipped full and simplified CSVs, as pipelines does */
  private void writeGzipped(String fileName, String directory, int index) throws IOException {
    Path trees = Files.createDirectories(interpretedDirectory.resolve("phylogenetics"));
    Path dir = Files.createDirectories(trees.resolve(directory));
    Files.write(dir.resolve(index + ".csv.gz"), gzip(FULL_CSV));
    Files.write(dir.resolve(index + "_simplified.csv.gz"), gzip(SIMPLIFIED_CSV));
    Files.writeString(
        dir.resolve("metadata.json"),
        String.format(
            "{\"fileName\":\"%s\",\"isValid\":true,\"trees\":[{\"index\":%d,"
                + "\"csv\":\"%d.csv.gz\",\"simplifiedCsv\":\"%d_simplified.csv.gz\"}]}",
            fileName, index, index, index));
  }

  private static byte[] gzip(String content) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (GZIPOutputStream out = new GZIPOutputStream(bytes)) {
      out.write(content.getBytes(StandardCharsets.UTF_8));
    }
    return bytes.toByteArray();
  }

  /** Writes a tree with only its gzipped full CSV */
  private void writeFullOnly(String fileName, String directory, int index) throws IOException {
    Path trees = Files.createDirectories(interpretedDirectory.resolve("phylogenetics"));
    Path dir = Files.createDirectories(trees.resolve(directory));
    Files.write(dir.resolve(index + ".csv.gz"), gzip(FULL_CSV));
    Files.writeString(
        dir.resolve("metadata.json"),
        String.format(
            "{\"fileName\":\"%s\",\"isValid\":true,\"trees\":[{\"index\":%d,"
                + "\"csv\":\"%d.csv.gz\"}]}",
            fileName, index, index));
  }
}
