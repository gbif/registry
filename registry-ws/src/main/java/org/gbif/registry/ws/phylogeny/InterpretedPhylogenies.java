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

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.net.MalformedURLException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.fs.FileStatus;
import org.apache.hadoop.fs.FileSystem;
import org.apache.hadoop.fs.LocalFileSystem;
import org.apache.hadoop.fs.Path;
import org.cache2k.Cache;
import org.cache2k.Cache2kBuilder;
import org.cache2k.io.CacheLoaderException;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * Finds the CSVs of the trees interpreted by occurrence pipelines, one row per node with its
 * taxonomy. Pipelines writes them in HDFS, in a {@code phylogenetics} folder of the dataset, next
 * to its attempts, with a folder per tree file:
 *
 * <pre>
 * {interpretedDirectory}/{datasetKey}/
 *   {attempt}/           the interpretation's output
 *   phylogenetics/       complete trees, only ever renamed into place
 *     example_tree.nex/
 *       0.csv.gz         the full CSV of each tree, gzipped, named by the index of the tree
 *       0_simplified.csv.gz  only the taxonomy of each node
 *       metadata.json    name of the tree file, its folder and its trees, with their CSVs
 * </pre>
 *
 * The CSVs are served as stored, so only gzipped ones are served, see {@link
 * InterpretedTreeFormat#STORED_EXTENSION}.
 *
 * Folder names are the file names made safe as paths, so the folder of a file is found by the
 * {@code fileName} of its metadata.json. Pipelines replaces the folder with a rename once new trees
 * are complete, so the previous ones are served while new ones are written or if they fail, and the
 * folder needs no {@code _SUCCESS} marker.
 *
 * <p>Read through Hadoop's file system: {@code interpretedDirectory} is e.g. {@code
 * hdfs://gbif-hdfs/data/ingest}, or a local path in tests. What is found for a dataset is cached
 * for a while, so listings and CSV requests don't go to HDFS each time: new trees are served after
 * at most the cache time.
 */
@Slf4j
class InterpretedPhylogenies {

  static final String PHYLOGENETICS = "phylogenetics";
  static final String METADATA_FILENAME = "metadata.json";

  // a CSV name as pipelines writes it, e.g. 0.csv.gz: a single path segment
  private static final Pattern CSV_NAME = Pattern.compile("[A-Za-z0-9._-]+");

  private static final ObjectMapper MAPPER = new ObjectMapper();

  // datasets whose trees are cached, the entries are small
  private static final int CACHE_SIZE = 1_000;

  // null when not configured, then no tree is interpreted
  private final Path directory;
  private final Configuration conf;

  // the CSVs of each dataset
  private final Cache<UUID, DatasetCsvs> cache;

  /** The CSVs of a tree: the full one, and the simplified one if it was written, else null */
  private record TreeCsvs(Path full, Path simplified) {

    /** The CSV of a format, empty if the tree has none, e.g. interpreted before it existed */
    Optional<Path> of(InterpretedTreeFormat format) {
      return Optional.ofNullable(
          switch (format) {
            case FULL -> full;
            case SIMPLIFIED -> simplified;
          });
    }
  }

  /** The CSVs of the trees of a dataset, by the name of their file and the index of the tree */
  private record DatasetCsvs(Map<String, Map<Integer, TreeCsvs>> files) {

    static final DatasetCsvs NONE = new DatasetCsvs(Map.of());

    Map<Integer, TreeCsvs> trees(String fileName) {
      return files.getOrDefault(fileName, Map.of());
    }
  }

  /**
   * @param directory base of the interpretation's output, empty if not configured
   * @param hdfsSiteConfig path of an hdfs-site.xml, empty to use the default configuration
   * @param cacheSeconds how long what is found for a dataset is kept, 0 to not cache it
   */
  InterpretedPhylogenies(String directory, String hdfsSiteConfig, long cacheSeconds) {
    this.directory = directory == null || directory.isBlank() ? null : new Path(directory);
    this.conf = configuration(hdfsSiteConfig);
    // a failed read throws from the loader, and cache2k doesn't keep exceptions
    this.cache =
        new Cache2kBuilder<UUID, DatasetCsvs>() {}.entryCapacity(CACHE_SIZE)
            .expireAfterWrite(cacheSeconds, TimeUnit.SECONDS)
            .loader(this::read)
            .build();
  }

  /** The indexes of the interpreted trees of a file of a dataset, empty if none, see {@link #csvs} */
  Set<Integer> treeIndexes(UUID datasetKey, String fileName) {
    return csvs(datasetKey).trees(fileName).keySet();
  }

  /**
   * Opens the CSV of an interpreted tree in a format, gzipped as stored. Empty if there is none, see
   * {@link #csvs}, or it was deleted since it was found, e.g. when pipelines replaced the trees: the
   * dataset is then read again on the next request.
   */
  Optional<InputStream> open(
      UUID datasetKey, String fileName, int index, InterpretedTreeFormat format)
      throws IOException {
    Optional<Path> csv = find(datasetKey, fileName, index, format);
    if (csv.isEmpty()) {
      return Optional.empty();
    }
    try {
      return Optional.of(fileSystem().open(csv.get()));
    } catch (FileNotFoundException e) {
      cache.remove(datasetKey);
      return Optional.empty();
    }
  }

  /** The CSV of an interpreted tree in a format, empty if there is none, see {@link #csvs} */
  private Optional<Path> find(
      UUID datasetKey, String fileName, int index, InterpretedTreeFormat format) {
    return Optional.ofNullable(csvs(datasetKey).trees(fileName).get(index))
        .flatMap(tree -> tree.of(format));
  }

  /**
   * The CSVs of a dataset, none if not configured, the dataset wasn't interpreted, or its folder
   * can't be read: the interpreted trees are an extra, they don't break the listing.
   */
  private DatasetCsvs csvs(UUID datasetKey) {
    if (directory == null) {
      return DatasetCsvs.NONE;
    }
    try {
      return cache.get(datasetKey);
    } catch (CacheLoaderException e) {
      // e.g. HDFS can't be reached, or an old attempt is deleted while it's listed
      log.warn("Can't read the interpreted phylogenies of {}", datasetKey, e.getCause());
      return DatasetCsvs.NONE;
    }
  }

  private DatasetCsvs read(UUID datasetKey) throws IOException {
    FileSystem fs = fileSystem();
    Path trees = new Path(new Path(directory, datasetKey.toString()), PHYLOGENETICS);
    Map<String, Map<Integer, TreeCsvs>> files = new HashMap<>();
    for (Path folder : directories(fs, trees)) {
      Optional<Metadata> metadata = readMetadata(fs, folder).filter(Metadata::isUsable);
      if (metadata.isPresent()) {
        files.put(metadata.get().fileName(), csvs(fs, folder, metadata.get()));
      }
    }
    return new DatasetCsvs(Map.copyOf(files));
  }

  /**
   * The local file system is used without checksums: pipelines doesn't write the .crc files it
   * would look for.
   */
  private FileSystem fileSystem() throws IOException {
    FileSystem fs = directory.getFileSystem(conf);
    return fs instanceof LocalFileSystem local ? local.getRawFileSystem() : fs;
  }

  /** Folders directly inside a folder, empty if it doesn't exist. */
  private static List<Path> directories(FileSystem fs, Path parent) throws IOException {
    if (!fs.exists(parent)) {
      return List.of();
    }
    return Arrays.stream(fs.listStatus(parent))
        .filter(FileStatus::isDirectory)
        .map(FileStatus::getPath)
        .sorted(Comparator.comparing(Path::getName))
        .toList();
  }

  /**
   * The metadata of a folder, empty if it has none or it's malformed. Other errors, e.g. HDFS can't
   * be reached, are thrown, so an incomplete read isn't cached.
   */
  private static Optional<Metadata> readMetadata(FileSystem fs, Path folder) throws IOException {
    Path file = new Path(folder, METADATA_FILENAME);
    try (InputStream in = fs.open(file)) {
      return Optional.of(MAPPER.readValue(in, Metadata.class));
    } catch (FileNotFoundException e) {
      return Optional.empty();
    } catch (JsonProcessingException e) {
      log.warn("Can't read interpreted phylogeny metadata {}", file, e);
      return Optional.empty();
    }
  }

  /** The CSVs of the trees, by index. A tree without its full CSV isn't served. */
  private static Map<Integer, TreeCsvs> csvs(FileSystem fs, Path folder, Metadata metadata)
      throws IOException {
    Map<Integer, TreeCsvs> csvs = new HashMap<>();
    for (InterpretedTree tree : metadata.trees()) {
      // without an index the tree is unknown, it isn't taken as tree 0
      if (tree.index() == null) {
        continue;
      }
      Path full = csv(fs, folder, tree.csv());
      if (full != null) {
        csvs.put(tree.index(), new TreeCsvs(full, csv(fs, folder, tree.simplifiedCsv())));
      }
    }
    return Map.copyOf(csvs);
  }

  /** A gzipped CSV of the folder, null if it has no valid name or doesn't exist */
  private static Path csv(FileSystem fs, Path folder, String name) throws IOException {
    if (!isCsvName(name)) {
      return null;
    }
    Path csv = new Path(folder, name);
    return isFile(fs, csv) ? csv : null;
  }

  /**
   * A gzipped CSV directly inside the folder: no path, so no path traversal, and only gzipped, as
   * they're sent as stored with {@link InterpretedTreeFormat#CONTENT_ENCODING}
   */
  private static boolean isCsvName(String name) {
    return name != null
        && name.endsWith(InterpretedTreeFormat.STORED_EXTENSION)
        && CSV_NAME.matcher(name).matches()
        && !name.equals(".")
        && !name.equals("..");
  }

  /** Whether the path is a file, other errors than not finding it are thrown, as in readMetadata */
  private static boolean isFile(FileSystem fs, Path path) throws IOException {
    try {
      return fs.getFileStatus(path).isFile();
    } catch (FileNotFoundException e) {
      return false;
    }
  }

  private static Configuration configuration(String hdfsSiteConfig) {
    Configuration conf = new Configuration();
    if (hdfsSiteConfig == null || hdfsSiteConfig.isBlank()) {
      return conf;
    }
    File hdfsSite = new File(hdfsSiteConfig);
    if (!hdfsSite.isFile()) {
      log.warn("hdfs-site.xml {} does not exist, using the default configuration", hdfsSite);
      return conf;
    }
    try {
      conf.addResource(hdfsSite.toURI().toURL());
    } catch (MalformedURLException e) {
      throw new IllegalArgumentException("Invalid hdfs-site.xml path " + hdfsSite, e);
    }
    return conf;
  }

  /** The fields used of the metadata.json written by pipelines. */
  @JsonIgnoreProperties(ignoreUnknown = true)
  private record Metadata(
      @JsonProperty("fileName") String fileName,
      @JsonProperty("isValid") boolean valid,
      @JsonProperty("trees") List<InterpretedTree> trees) {

    Metadata {
      trees = trees == null ? List.of() : trees;
    }

    /** Valid, and with the file name its trees are found by */
    boolean isUsable() {
      return valid && fileName != null;
    }
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  private record InterpretedTree(
      @JsonProperty("index") Integer index,
      @JsonProperty("csv") String csv,
      @JsonProperty("simplifiedCsv") String simplifiedCsv) {}
}
