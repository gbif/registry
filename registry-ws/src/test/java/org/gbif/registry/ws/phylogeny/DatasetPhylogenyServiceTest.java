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

import org.gbif.api.model.common.paging.PagingRequest;
import org.gbif.api.model.common.paging.PagingResponse;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import javax.xml.parsers.DocumentBuilderFactory;

import org.forester.io.parsers.phyloxml.PhyloXmlParser;
import org.forester.phylogeny.Phylogeny;
import org.forester.phylogeny.data.PhylogenyDataUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class DatasetPhylogenyServiceTest {

  private static final UUID DATASET_KEY = UUID.randomUUID();
  private static final int MAX_TREES_PER_FILE = 2;
  private static final String API_ROOT_URL = "https://api.gbif.org/v1/";
  // the tests change the interpreted trees between calls
  private static final long NOT_CACHED = 0;
  private static final String CSV = "nodeId,parentId,label,nodeType,support,gbifId\n0,,,INTERNAL,,\n";
  private static final String PHYLOGENETICS = InterpretedPhylogenies.PHYLOGENETICS;
  private static final String METADATA = InterpretedPhylogenies.METADATA_FILENAME;

  @TempDir Path baseDirectory;

  private DatasetPhylogenyService service;
  private Path datasetDirectory;
  private Path interpretedDirectory;

  @BeforeEach
  public void setUp() throws IOException {
    Path interpreted = baseDirectory.resolve("interpreted");
    service =
        new DatasetPhylogenyService(
            baseDirectory.toString(),
            MAX_TREES_PER_FILE,
            interpreted.toString(),
            "",
            NOT_CACHED,
            API_ROOT_URL);
    datasetDirectory = Files.createDirectory(baseDirectory.resolve(DATASET_KEY.toString()));
    interpretedDirectory = Files.createDirectories(interpreted.resolve(DATASET_KEY.toString()));

    try (InputStream in =
        DatasetPhylogenyServiceTest.class.getResourceAsStream("/phylogeny/example_tree.nex")) {
      Files.copy(in, datasetDirectory.resolve("example_tree.nex"));
    }
    Files.writeString(datasetDirectory.resolve("tree.nwk"), "((A:1,B:2)AB:3,C:4);");
    Files.writeString(
        datasetDirectory.resolve("posterior.trees"),
        "#NEXUS\nBEGIN TREES;\n"
            + "  TREE t0 = ((A:1,B:1):1,C:2);\n"
            + "  TREE t1 = ((A:1,C:1):1,B:2);\n"
            + "  TREE t2 = ((B:1,C:1):1,A:2);\n"
            + "END;\n");
    Files.writeString(datasetDirectory.resolve("broken.tre"), "garbage ((( not a tree");
    Files.writeString(
        datasetDirectory.resolve("tree.xml"),
        "<?xml version=\"1.0\"?><phyloxml xmlns=\"http://www.phyloxml.org\">"
            + "<phylogeny rooted=\"true\"><name>px</name><clade>"
            + "<clade><name>A</name></clade><clade><name>B</name></clade>"
            + "</clade></phylogeny></phyloxml>");
    // files of the archive that are not phylogenies
    Files.writeString(
        datasetDirectory.resolve("eml.xml"),
        "<?xml version=\"1.0\"?><eml:eml xmlns:eml=\"eml://ecoinformatics.org/eml-2.1.1\"/>");
    Files.writeString(datasetDirectory.resolve("occurrence.txt"), "id\tscientificName\n1\tPuma");
  }

  @Test
  public void testList() {
    Map<String, PhylogenyFile> files =
        service.list(DATASET_KEY).stream()
            .collect(Collectors.toMap(PhylogenyFile::getFileName, Function.identity()));

    assertEquals(5, files.size());
    assertFalse(files.containsKey("eml.xml"));
    assertFalse(files.containsKey("occurrence.txt"));

    PhylogenyFile nexus = files.get("example_tree.nex");
    assertTrue(nexus.isValid());
    assertEquals(PhylogenyFormat.NEXUS, nexus.getFormat());
    assertEquals(1, nexus.getTrees().size());
    PhylogenyTree tree = nexus.getTrees().get(0);
    assertEquals("example_tree", tree.getName());
    assertTrue(tree.getRooted());
    assertEquals(9, tree.getExternalNodeCount());
    assertEquals(3, tree.getRootChildCount());
    assertEquals(0.51, tree.getHeight(), 0.0001);

    PhylogenyFile newick = files.get("tree.nwk");
    assertTrue(newick.isValid());
    assertEquals(PhylogenyFormat.NEWICK, newick.getFormat());
    assertEquals(3, newick.getTrees().get(0).getExternalNodeCount());
    assertFalse(newick.isTreesTruncated());

    PhylogenyFile posterior = files.get("posterior.trees");
    assertTrue(posterior.isValid());
    assertEquals(MAX_TREES_PER_FILE, posterior.getTrees().size());
    assertTrue(posterior.isTreesTruncated());

    PhylogenyFile phyloXml = files.get("tree.xml");
    assertTrue(phyloXml.isValid());
    assertEquals(PhylogenyFormat.PHYLOXML, phyloXml.getFormat());
    assertEquals("px", phyloXml.getTrees().get(0).getName());

    PhylogenyFile broken = files.get("broken.tre");
    assertFalse(broken.isValid());
    assertNotNull(broken.getError());
  }

  @Test
  public void testJson() {
    PhylogenyFile file =
        service.list(DATASET_KEY).stream()
            .filter(f -> f.getFileName().equals("tree.nwk"))
            .findFirst()
            .orElseThrow();
    JsonNode json = new ObjectMapper().valueToTree(file);

    assertEquals("tree.nwk", json.get("fileName").asText());
    assertTrue(json.get("isValid").asBoolean());
    assertFalse(json.has("valid"));
    assertEquals(3, json.get("trees").get(0).get("externalNodeCount").asInt());
    assertFalse(json.get("trees").get(0).has("externalNodeNames"));
  }

  @Test
  public void testListIsRefreshedWhenFileChanges() throws IOException {
    Path file = datasetDirectory.resolve("tree.nwk");
    assertEquals(3, newickExternalNodeCount());

    Files.writeString(file, "((A:1,B:2)AB:3,(C:4,D:5):1);");
    // the modification time can have a coarse resolution
    Files.setLastModifiedTime(file, FileTime.from(Instant.now().plusSeconds(10)));
    assertEquals(4, newickExternalNodeCount());
  }

  private int newickExternalNodeCount() {
    return service.list(DATASET_KEY).stream()
        .filter(f -> f.getFileName().equals("tree.nwk"))
        .findFirst()
        .orElseThrow()
        .getTrees()
        .get(0)
        .getExternalNodeCount();
  }

  @Test
  public void testListDatasetWithoutArchive() {
    UUID withoutArchive = UUID.randomUUID();
    assertFalse(service.hasArchive(withoutArchive));
    assertTrue(service.list(withoutArchive).isEmpty());
    assertTrue(service.hasArchive(DATASET_KEY));
  }

  @Test
  public void testGetFile() {
    assertEquals(
        datasetDirectory.resolve("example_tree.nex").toAbsolutePath().normalize(),
        service.getFile(DATASET_KEY, "example_tree.nex").orElseThrow());
    assertTrue(service.getFile(DATASET_KEY, "tree.xml").isPresent());

    // not phylogenies
    assertTrue(service.getFile(DATASET_KEY, "eml.xml").isEmpty());
    assertTrue(service.getFile(DATASET_KEY, "occurrence.txt").isEmpty());
    assertTrue(service.getFile(DATASET_KEY, "missing.nex").isEmpty());
    // outside the dataset directory
    assertTrue(service.getFile(DATASET_KEY, "../" + DATASET_KEY + "/example_tree.nex").isPresent());
    assertTrue(service.getFile(DATASET_KEY, "../other.nex").isEmpty());
    assertTrue(service.getFile(DATASET_KEY, "/etc/passwd.nex").isEmpty());
  }

  @Test
  public void testPhyloXmlDetection() throws IOException {
    String declaration = "<?xml version=\"1.0\"?>";
    String tree = "<phylogeny><clade><clade/><clade/></clade></phylogeny>";

    Files.write(
        datasetDirectory.resolve("utf16.xml"),
        ("<?xml version=\"1.0\" encoding=\"UTF-16\"?>"
                + "<phyloxml xmlns=\"http://www.phyloxml.org\">" + tree + "</phyloxml>")
            .getBytes(StandardCharsets.UTF_16));
    Files.writeString(
        datasetDirectory.resolve("prefixed.xml"),
        declaration + "<px:phyloxml xmlns:px=\"http://www.phyloxml.org\"/>");
    Files.writeString(
        datasetDirectory.resolve("long-comment.xml"),
        declaration + "<!-- " + "x".repeat(4096) + " --><phyloxml>" + tree + "</phyloxml>");
    // DTDs and external entities are not resolved
    Files.writeString(
        datasetDirectory.resolve("external-dtd.xml"),
        declaration
            + "<!DOCTYPE phyloxml SYSTEM \"http://localhost:1/phyloxml.dtd\">"
            + "<phyloxml>" + tree + "</phyloxml>");
    Files.writeString(
        datasetDirectory.resolve("external-entity.xml"),
        declaration
            + "<!DOCTYPE phyloxml [<!ENTITY x SYSTEM \"file:///etc/passwd\">]>"
            + "<phyloxml>&x;</phyloxml>");

    // not phylogenies
    Files.writeString(
        datasetDirectory.resolve("commented.xml"),
        declaration + "<!-- <phyloxml --><eml:eml xmlns:eml=\"eml://ecoinformatics.org/eml-2.1.1\"/>");
    Files.writeString(
        datasetDirectory.resolve("other-namespace.xml"),
        declaration + "<phyloxml xmlns=\"http://example.org/other\"/>");
    Files.writeString(datasetDirectory.resolve("malformed.xml"), "not xml <<< <phyloxml");

    for (String fileName :
        List.of(
            "utf16.xml", "prefixed.xml", "long-comment.xml", "external-dtd.xml",
            "external-entity.xml")) {
      assertTrue(service.getFile(DATASET_KEY, fileName).isPresent(), fileName);
    }
    for (String fileName : List.of("commented.xml", "other-namespace.xml", "malformed.xml")) {
      assertTrue(service.getFile(DATASET_KEY, fileName).isEmpty(), fileName);
    }
  }

  @Test
  public void testSymbolicLinksAreIgnored() throws IOException {
    Path outside = Files.writeString(baseDirectory.resolve("secret.txt"), "not a tree");
    Files.createSymbolicLink(datasetDirectory.resolve("link.nwk"), outside);

    assertTrue(service.getFile(DATASET_KEY, "link.nwk").isEmpty());
    assertTrue(service.list(DATASET_KEY).stream().noneMatch(f -> f.getFileName().equals("link.nwk")));
  }

  @Test
  public void testGetTree() throws Exception {
    Phylogeny tree = service.getTree(DATASET_KEY, "example_tree.nex", 0).orElseThrow();
    assertEquals("example_tree", tree.getName());
    assertEquals(
        "((Human:0.12,Chimpanzee:0.1):0.08,(Gorilla:0.15,(Orangutan:0.18,Gibbon:0.2):0.07):0.06,"
            + "((Mouse:0.22,Rat:0.21):0.09,(Chicken:0.3,Lizard:0.28):0.11):0.1);",
        PhylogenyFormat.NEWICK.write(tree));
    assertTrue(PhylogenyFormat.NEXUS.write(tree).startsWith("#NEXUS"));
    assertPhyloXmlDocument(PhylogenyFormat.PHYLOXML.write(tree), "example_tree", 9);

    assertTrue(service.getTree(DATASET_KEY, "example_tree.nex", 1).isEmpty());
    assertTrue(service.getTree(DATASET_KEY, "example_tree.nex", -1).isEmpty());
    assertTrue(service.getTree(DATASET_KEY, "missing.nex", 0).isEmpty());
    assertTrue(service.getTree(DATASET_KEY, "occurrence.txt", 0).isEmpty());
    assertThrows(IOException.class, () -> service.getTree(DATASET_KEY, "broken.tre", 0));

    // trees after the listing limit can be retrieved
    assertEquals("t2", service.getTree(DATASET_KEY, "posterior.trees", 2).orElseThrow().getName());
    assertTrue(service.getTree(DATASET_KEY, "posterior.trees", 3).isEmpty());
  }

  @Test
  public void testLabelledNodeCount() throws Exception {
    // the tips and a named clade, not the unlabelled root
    Files.writeString(datasetDirectory.resolve("named.nwk"), "((A:1,B:2)AB:3,C:4);");
    // support values on internal nodes aren't labels, a blank tip isn't either
    Files.writeString(datasetDirectory.resolve("support.nwk"), "((A,B)95,(C, )0.95/88)NA;");

    assertEquals(5, listedTree("named.nwk", 0).getNodeCount());
    assertEquals(4, listedTree("named.nwk", 0).getLabelledNodeCount());
    assertEquals(7, listedTree("support.nwk", 0).getNodeCount());
    assertEquals(3, listedTree("support.nwk", 0).getLabelledNodeCount());
  }

  private PhylogenyTree listedTree(String fileName, int index) {
    return service.list(DATASET_KEY).stream()
        .filter(f -> f.getFileName().equals(fileName))
        .findFirst()
        .orElseThrow()
        .getTrees()
        .get(index);
  }

  /**
   * Forester takes the branch lengths for bootstrap values when every tip has the same length of 10
   * or more, and moves them all, also the internal ones. They are moved back.
   */
  @Test
  public void testBranchLengthsTakenForBootstrapValues() throws Exception {
    Files.writeString(datasetDirectory.resolve("dated.nwk"), "((A:10,B:10):3,C:10);");
    Files.writeString(
        datasetDirectory.resolve("dated.nex"),
        "#NEXUS\nBEGIN TREES;\n  TREE dated = ((A:10,B:10):3,C:10);\nEND;\n");

    for (String fileName : List.of("dated.nwk", "dated.nex")) {
      PhylogenyTree summary =
          service.list(DATASET_KEY).stream()
              .filter(f -> f.getFileName().equals(fileName))
              .findFirst()
              .orElseThrow()
              .getTrees()
              .get(0);
      assertEquals(13.0, summary.getHeight(), fileName);

      Phylogeny tree = service.getTree(DATASET_KEY, fileName, 0).orElseThrow();
      assertEquals("((A:10.0,B:10.0):3.0,C:10.0);", PhylogenyFormat.NEWICK.write(tree), fileName);
    }

    // NHX bootstrap tags on the tips look like moved lengths, but the root has no confidence
    Files.writeString(datasetDirectory.resolve("nhx.nwk"), "(A[&&NHX:B=50],B[&&NHX:B=50]);");
    assertEquals(
        PhylogenyDataUtil.BRANCH_LENGTH_DEFAULT,
        service
            .getTree(DATASET_KEY, "nhx.nwk", 0)
            .orElseThrow()
            .getFirstExternalNode()
            .getDistanceToParent());

    // not guessed: lengths under 10
    Files.writeString(datasetDirectory.resolve("short.nwk"), "(A:5,B:5);");
    assertEquals(
        "(A:5.0,B:5.0);",
        PhylogenyFormat.NEWICK.write(service.getTree(DATASET_KEY, "short.nwk", 0).orElseThrow()));
  }

  /** A complete phyloXML document, readable by a phyloXML parser. */
  private static void assertPhyloXmlDocument(String xml, String name, int externalNodeCount)
      throws Exception {
    DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
    factory.setNamespaceAware(true);
    Element root =
        factory.newDocumentBuilder().parse(new InputSource(new StringReader(xml))).getDocumentElement();
    assertEquals("phyloxml", root.getLocalName());
    assertEquals("http://www.phyloxml.org", root.getNamespaceURI());

    PhyloXmlParser parser = PhyloXmlParser.createPhyloXmlParser();
    parser.setSource(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
    Phylogeny[] parsed = parser.parse();
    assertEquals(1, parsed.length);
    assertEquals(name, parsed[0].getName());
    assertEquals(externalNodeCount, parsed[0].getNumberOfExternalNodes());
  }

  @Test
  public void testGetTipNames() throws IOException {
    PagingResponse<String> all =
        service
            .getTipNames(DATASET_KEY, "example_tree.nex", 0, new PagingRequest(0, 20))
            .orElseThrow();
    assertEquals(9, all.getCount());
    assertEquals(9, all.getResults().size());
    assertEquals("Human", all.getResults().get(0));
    assertTrue(all.isEndOfRecords());

    PagingResponse<String> page =
        service.getTipNames(DATASET_KEY, "tree.nwk", 0, new PagingRequest(1, 1)).orElseThrow();
    assertEquals(3, page.getCount());
    assertEquals(List.of("B"), page.getResults());
    assertFalse(page.isEndOfRecords());

    assertTrue(
        service.getTipNames(DATASET_KEY, "tree.nwk", 1, new PagingRequest(0, 20)).isEmpty());
    assertThrows(
        IOException.class,
        () -> service.getTipNames(DATASET_KEY, "broken.tre", 0, new PagingRequest(0, 20)));
  }

  @Test
  public void testOpenInterpretedCsv() throws IOException {
    writeInterpreted("2", "example_tree.nex", "example_tree.nex", true, 0, 1);

    assertEquals(csv("2", "example_tree.nex", 0), served(DATASET_KEY, "example_tree.nex", 0));
    assertEquals(csv("2", "example_tree.nex", 1), served(DATASET_KEY, "example_tree.nex", 1));
    assertNull(served(DATASET_KEY, "example_tree.nex", 2));
    assertNull(served(DATASET_KEY, "missing.nex", 0));
    assertNull(served(UUID.randomUUID(), "example_tree.nex", 0));
  }

  @Test
  public void testOpenGzippedAndSimplifiedCsvs() throws IOException {
    Path dir = Files.createDirectories(trees().resolve("tree.nex"));
    Files.write(dir.resolve("0.csv.gz"), gzip("nodeId,parentId,label\n0,,A\n"));
    Files.write(dir.resolve("0_simplified.csv.gz"), gzip("nodeId,taxonKey\n0,9703\n"));
    Files.writeString(
        dir.resolve(METADATA),
        "{\"fileName\":\"tree.nex\",\"isValid\":true,\"trees\":[{\"index\":0,"
            + "\"csv\":\"0.csv.gz\",\"simplifiedCsv\":\"0_simplified.csv.gz\"}]}");

    assertEquals("nodeId,parentId,label\n0,,A\n", served(DATASET_KEY, "tree.nex", 0));
    assertEquals(
        "nodeId,taxonKey\n0,9703\n",
        served(DATASET_KEY, "tree.nex", 0, InterpretedTreeFormat.SIMPLIFIED));
  }

  @Test
  public void testTreeWithoutSimplifiedCsv() throws IOException {
    // only the full CSV in the metadata
    writeInterpreted("1", "tree.nex", "tree.nex", true, 0);

    assertEquals(csv("1", "tree.nex", 0), served(DATASET_KEY, "tree.nex", 0));
    assertNull(served(DATASET_KEY, "tree.nex", 0, InterpretedTreeFormat.SIMPLIFIED));
  }

  private static byte[] gzip(String content) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (GZIPOutputStream out = new GZIPOutputStream(bytes)) {
      out.write(content.getBytes(StandardCharsets.UTF_8));
    }
    return bytes.toByteArray();
  }

  @Test
  public void testListInterpretedFilesUrls() throws IOException {
    writeInterpreted("1", "example_tree.nex", "example_tree.nex", true, 0);

    assertEquals(
        API_ROOT_URL
            + "experimental/dataset/"
            + DATASET_KEY
            + "/phylogeny/example_tree.nex/0/interpreted",
        listedTree("example_tree.nex").getInterpretedUrl());
    assertNull(listedTree("tree.nwk").getInterpretedUrl());

    // the cached summaries don't keep the URL
    Files.delete(trees().resolve("example_tree.nex/0.csv.gz"));
    assertNull(listedTree("example_tree.nex").getInterpretedUrl());
  }

  @Test
  public void testListWithUnreadableInterpretedFolder() throws IOException {
    writeInterpreted("1", "example_tree.nex", "example_tree.nex", true, 0);
    // the dataset folder can't be read
    Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(interpretedDirectory);
    Files.setPosixFilePermissions(interpretedDirectory, Set.of());
    try {
      // listed without the interpreted URL instead of failing
      assertNull(listedTree("example_tree.nex").getInterpretedUrl());
      assertNull(served(DATASET_KEY, "example_tree.nex", 0));
    } finally {
      Files.setPosixFilePermissions(interpretedDirectory, permissions);
    }
  }

  private PhylogenyTree listedTree(String fileName) {
    return service.list(DATASET_KEY).stream()
        .filter(f -> f.getFileName().equals(fileName))
        .findFirst()
        .orElseThrow()
        .getTrees()
        .get(0);
  }

  @Test
  public void testTreesInAnAttemptAreNotServed() throws IOException {
    // the layout before the trees moved to the dataset folder
    Path dir = Files.createDirectories(interpretedDirectory.resolve("1/" + PHYLOGENETICS + "/tree.nex"));
    Files.write(dir.resolve("0.csv.gz"), gzip(CSV));
    Files.writeString(
        dir.resolve(METADATA),
        "{\"fileName\":\"tree.nex\",\"isValid\":true,\"trees\":[{\"index\":0,\"csv\":\"0.csv.gz\"}]}");

    assertNull(served(DATASET_KEY, "tree.nex", 0));
  }

  @Test
  public void testPlainCsvIsNotServed() throws IOException {
    // it would be sent as gzip, as the CSVs are stored
    Path dir = Files.createDirectories(trees().resolve("tree.nex"));
    Files.writeString(dir.resolve("0.csv"), CSV);
    Files.writeString(
        dir.resolve(METADATA),
        "{\"fileName\":\"tree.nex\",\"isValid\":true,\"trees\":[{\"index\":0,\"csv\":\"0.csv\"}]}");

    assertNull(served(DATASET_KEY, "tree.nex", 0));
  }

  @Test
  public void testAttemptsAreIgnored() throws IOException {
    writeInterpreted("1", "tree.nex", "tree.nex", true, 0);
    // a newer attempt, interpreted without trees
    Files.createDirectories(interpretedDirectory.resolve("2/simple_occurrence"));

    assertEquals(csv("1", "tree.nex", 0), served(DATASET_KEY, "tree.nex", 0));
  }

  @Test
  public void testInterpretedFolderIsFoundByFileName() throws IOException {
    // the folders of files with the same safe name get a number
    writeInterpreted("1", "my tree.nex", "my_tree.nex", true, 0);
    writeInterpreted("1", "my_tree.nex", "my_tree.nex_2", true, 0);

    assertEquals(csv("1", "my_tree.nex", 0), served(DATASET_KEY, "my tree.nex", 0));
    assertEquals(csv("1", "my_tree.nex_2", 0), served(DATASET_KEY, "my_tree.nex", 0));
  }

  @Test
  public void testInvalidInterpretedFilesAreSkipped() throws IOException {
    writeInterpreted("1", "broken.nex", "broken.nex", false);
    Files.writeString(
        Files.createDirectories(trees().resolve("garbage")).resolve(METADATA), "not json");

    assertNull(served(DATASET_KEY, "broken.nex", 0));
  }

  @Test
  public void testInterpretedCsvOutsideTheFolderIsIgnored() throws IOException {
    Path dir = Files.createDirectories(trees().resolve("tree.nex"));
    Files.writeString(baseDirectory.resolve("secret.csv"), CSV);
    Files.writeString(
        dir.resolve(METADATA),
        "{\"fileName\":\"tree.nex\",\"isValid\":true,\"trees\":["
            + "{\"index\":0,\"csv\":\"../../../../../secret.csv\"},{\"index\":1}]}");

    assertNull(served(DATASET_KEY, "tree.nex", 0));
    assertNull(served(DATASET_KEY, "tree.nex", 1));
  }

  @Test
  public void testInterpretedCsvWithoutIndexIsIgnored() throws IOException {
    Path dir = Files.createDirectories(trees().resolve("tree.nex"));
    Files.writeString(dir.resolve("0.csv"), CSV);
    Files.writeString(
        dir.resolve(METADATA),
        "{\"fileName\":\"tree.nex\",\"isValid\":true,\"trees\":[{\"csv\":\"0.csv\"}]}");

    assertNull(served(DATASET_KEY, "tree.nex", 0));
  }

  @Test
  public void testInterpretedNotConfigured() throws IOException {
    writeInterpreted("1", "example_tree.nex", "example_tree.nex", true, 0);

    DatasetPhylogenyService notConfigured =
        new DatasetPhylogenyService(
            baseDirectory.toString(), MAX_TREES_PER_FILE, "", "", NOT_CACHED, API_ROOT_URL);
    assertTrue(
        notConfigured
            .openInterpretedCsv(DATASET_KEY, "example_tree.nex", 0, InterpretedTreeFormat.FULL)
            .isEmpty());
  }

  @Test
  public void testInterpretedTreesAreCached() throws IOException {
    service = cachedService();
    writeInterpreted("1", "tree.nex", "tree.nex", true, 0);
    assertEquals(csv("1", "tree.nex", 0), served(DATASET_KEY, "tree.nex", 0));

    // new trees are served once the cache expires
    writeInterpreted("2", "new.nex", "new.nex", true, 0);
    assertNull(served(DATASET_KEY, "new.nex", 0));
  }

  @Test
  public void testDeletedCsvIsReadAgain() throws IOException {
    service = cachedService();
    writeInterpreted("1", "tree.nex", "tree.nex", true, 0);
    assertEquals(csv("1", "tree.nex", 0), served(DATASET_KEY, "tree.nex", 0));

    // pipelines replaces the trees, tree.nex isn't published anymore: its cached CSV is gone
    Files.delete(trees().resolve("tree.nex/0.csv.gz"));
    writeInterpreted("2", "new.nex", "new.nex", true, 0);

    assertNull(served(DATASET_KEY, "tree.nex", 0));
    // read again on the next request
    assertEquals(csv("2", "new.nex", 0), served(DATASET_KEY, "new.nex", 0));
  }

  @Test
  public void testFailedReadIsNotCached() throws IOException {
    service = cachedService();
    writeInterpreted("1", "tree.nex", "tree.nex", true, 0);
    // the folder is found, but the trees can't be listed
    Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(trees());
    Files.setPosixFilePermissions(trees(), Set.of(PosixFilePermission.OWNER_EXECUTE));
    try {
      assertNull(served(DATASET_KEY, "tree.nex", 0));
    } finally {
      Files.setPosixFilePermissions(trees(), permissions);
    }

    assertEquals(csv("1", "tree.nex", 0), served(DATASET_KEY, "tree.nex", 0));
  }

  @Test
  public void testMetadataWithoutFileNameIsIgnored() throws IOException {
    writeInterpreted("1", "tree.nex", "tree.nex", true, 0);
    Path dir = Files.createDirectories(trees().resolve("unnamed"));
    Files.writeString(dir.resolve("0.csv"), CSV);
    Files.writeString(
        dir.resolve(METADATA), "{\"isValid\":true,\"trees\":[{\"index\":0,\"csv\":\"0.csv\"}]}");

    // it doesn't hide the other trees
    assertEquals(csv("1", "tree.nex", 0), served(DATASET_KEY, "tree.nex", 0));
  }

  @Test
  public void testUnavailableMetadataIsNotCached() throws IOException {
    assertUnavailableIsNotCached(trees().resolve("tree.nex").resolve(METADATA));
  }

  @Test
  public void testUnavailableCsvIsNotCached() throws IOException {
    assertUnavailableIsNotCached(trees().resolve("tree.nex").resolve("0.csv.gz"));
  }

  /** A read that fails, e.g. HDFS can't be reached, is read again, not cached as missing */
  private void assertUnavailableIsNotCached(Path unavailable) throws IOException {
    Path hdfsSite = baseDirectory.resolve("hdfs-site.xml");
    Files.writeString(
        hdfsSite,
        "<configuration>"
            + property("fs." + FailingFileSystem.SCHEME + ".impl", FailingFileSystem.class.getName())
            + property("fs." + FailingFileSystem.SCHEME + ".impl.disable.cache", "true")
            + "</configuration>");
    service =
        new DatasetPhylogenyService(
            baseDirectory.toString(),
            MAX_TREES_PER_FILE,
            FailingFileSystem.SCHEME + "://" + interpretedDirectory.getParent(),
            hdfsSite.toString(),
            60,
            API_ROOT_URL);
    writeInterpreted("1", "tree.nex", "tree.nex", true, 0);

    FailingFileSystem.failing = unavailable.toString();
    try {
      assertNull(served(DATASET_KEY, "tree.nex", 0));
    } finally {
      FailingFileSystem.failing = null;
    }
    assertEquals(csv("1", "tree.nex", 0), served(DATASET_KEY, "tree.nex", 0));
  }

  private static String property(String name, String value) {
    return "<property><name>" + name + "</name><value>" + value + "</value></property>";
  }

  private DatasetPhylogenyService cachedService() {
    return new DatasetPhylogenyService(
        baseDirectory.toString(),
        MAX_TREES_PER_FILE,
        interpretedDirectory.getParent().toString(),
        "",
        60,
        API_ROOT_URL);
  }

  /** The content of the full CSV the service serves, null if none */
  private String served(UUID datasetKey, String fileName, int index) throws IOException {
    return served(datasetKey, fileName, index, InterpretedTreeFormat.FULL);
  }

  /** The content of a CSV the service serves, decompressed, null if none */
  private String served(UUID datasetKey, String fileName, int index, InterpretedTreeFormat format)
      throws IOException {
    Optional<InputStream> csv = service.openInterpretedCsv(datasetKey, fileName, index, format);
    if (csv.isEmpty()) {
      return null;
    }
    try (InputStream in = new GZIPInputStream(csv.get())) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  /** A CSV that says where it was written, so the served one can be told apart */
  private static String csv(String attempt, String directory, int index) {
    return CSV + "1,0," + attempt + "/" + directory + "/" + index + ",TIP,,\n";
  }

  /** The folder of the trees of the dataset, as pipelines writes it */
  private Path trees() {
    return interpretedDirectory.resolve(PHYLOGENETICS);
  }

  /**
   * Writes the folder of an interpreted tree file as pipelines does, with a gzipped full CSV per
   * index.
   */
  private void writeInterpreted(
      String attempt, String fileName, String directory, boolean valid, int... indexes)
      throws IOException {
    Path dir = Files.createDirectories(trees().resolve(directory));
    StringBuilder trees = new StringBuilder();
    for (int index : indexes) {
      Files.write(dir.resolve(index + ".csv.gz"), gzip(csv(attempt, directory, index)));
      trees
          .append(trees.length() > 0 ? "," : "")
          .append(
              String.format(
                  "{\"index\":%d,\"treeName\":\"t%d\",\"csv\":\"%d.csv.gz\",\"tips\":1}",
                  index, index, index));
    }
    Files.writeString(
        dir.resolve(METADATA),
        String.format(
            "{\"datasetKey\":\"%s\",\"attempt\":%s,\"fileName\":\"%s\",\"directory\":\"%s\","
                + "\"format\":\"NEXUS\",\"isValid\":%s,\"warnings\":[],\"trees\":[%s],"
                + "\"created\":\"2026-12-01T12:00:00Z\"}",
            DATASET_KEY, attempt.matches("\\d+") ? attempt : "0", fileName, directory, valid, trees));
  }
}
