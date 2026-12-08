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
 * taxonomy. Pipelines writes them in HDFS, in a {@code phylogenetics} folder of the attempt, next
 * to the rest of its output, with a folder per tree file:
 *
 * <pre>
 * {interpretedDirectory}/{datasetKey}/{attempt}/
 *   simple_occurrence/   the rest of the interpretation's output
 *   phylogenetics/
 *     _SUCCESS           written once all the files are
 *     example_tree.nex/
 *       0.csv            a CSV per tree, named by the index of the tree in the file
 *       metadata.json    name of the tree file, its folder and its trees
 * </pre>
 *
 * Folder names are the file names made safe as paths, so the folder of a file is found by the
 * {@code fileName} of its metadata.json. The trees of the latest attempt with {@code
 * phylogenetics/_SUCCESS} are used, so the previous ones are served while new ones are written or
 * if they fail.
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
  static final String SUCCESS_FILENAME = "_SUCCESS";

  private static final Pattern ATTEMPT = Pattern.compile("\\d+");

  // a CSV name as pipelines writes it, e.g. 0.csv: a single path segment
  private static final Pattern CSV_NAME = Pattern.compile("[A-Za-z0-9._-]+");

  private static final ObjectMapper MAPPER = new ObjectMapper();

  // datasets whose trees are cached, the entries are small
  private static final int CACHE_SIZE = 1_000;

  // null when not configured, then no tree is interpreted
  private final Path directory;
  private final Configuration conf;

  // CSVs by file name and tree index, by dataset
  private final Cache<UUID, Map<String, Map<Integer, Path>>> cache;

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
        new Cache2kBuilder<UUID, Map<String, Map<Integer, Path>>>() {}.entryCapacity(CACHE_SIZE)
            .expireAfterWrite(cacheSeconds, TimeUnit.SECONDS)
            .loader(this::read)
            .build();
  }

  /**
   * CSVs of the interpreted trees of a dataset, by the name of their file and the index of the
   * tree. Empty if not configured, the dataset wasn't interpreted, or its folder can't be read: the
   * interpreted trees are an extra, they don't break the listing.
   */
  Map<String, Map<Integer, Path>> list(UUID datasetKey) {
    if (directory == null) {
      return Map.of();
    }
    try {
      return cache.get(datasetKey);
    } catch (CacheLoaderException e) {
      // e.g. HDFS can't be reached, or an old attempt is deleted while it's listed
      log.warn("Can't read the interpreted phylogenies of {}", datasetKey, e.getCause());
      return Map.of();
    }
  }

  /**
   * Opens a CSV of a dataset, empty if it was deleted since it was found, e.g. when pipelines
   * replaced the trees. The dataset is then read again on the next request.
   */
  Optional<InputStream> open(UUID datasetKey, Path csv) throws IOException {
    try {
      return Optional.of(fileSystem().open(csv));
    } catch (FileNotFoundException e) {
      cache.remove(datasetKey);
      return Optional.empty();
    }
  }

  private Map<String, Map<Integer, Path>> read(UUID datasetKey) throws IOException {
    FileSystem fs = fileSystem();
    Optional<Path> trees = latestTrees(fs, new Path(directory, datasetKey.toString()));
    if (trees.isEmpty()) {
      return Map.of();
    }
    Map<String, Map<Integer, Path>> files = new HashMap<>();
    for (Path folder : directories(fs, trees.get())) {
      Optional<Metadata> metadata = readMetadata(fs, folder).filter(Metadata::isUsable);
      if (metadata.isPresent()) {
        files.put(metadata.get().fileName(), csvs(fs, folder, metadata.get()));
      }
    }
    return Map.copyOf(files);
  }

  /**
   * The local file system is used without checksums: pipelines doesn't write the .crc files it
   * would look for.
   */
  private FileSystem fileSystem() throws IOException {
    FileSystem fs = directory.getFileSystem(conf);
    return fs instanceof LocalFileSystem local ? local.getRawFileSystem() : fs;
  }

  /** The {@code phylogenetics} folder of the latest attempt whose trees are complete. */
  private static Optional<Path> latestTrees(FileSystem fs, Path datasetDirectory)
      throws IOException {
    Path latest = null;
    long latestAttempt = -1;
    for (Path attempt : directories(fs, datasetDirectory)) {
      String name = attempt.getName();
      Path trees = new Path(attempt, PHYLOGENETICS);
      if (ATTEMPT.matcher(name).matches()
          && Long.parseLong(name) > latestAttempt
          && fs.exists(new Path(trees, SUCCESS_FILENAME))) {
        latest = trees;
        latestAttempt = Long.parseLong(name);
      }
    }
    return Optional.ofNullable(latest);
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

  private static Map<Integer, Path> csvs(FileSystem fs, Path folder, Metadata metadata)
      throws IOException {
    Map<Integer, Path> csvs = new HashMap<>();
    for (InterpretedTree tree : metadata.trees()) {
      // without an index the tree is unknown, it isn't taken as tree 0
      if (tree.index() == null || !isCsvName(tree.csv())) {
        continue;
      }
      Path csv = new Path(folder, tree.csv());
      if (isFile(fs, csv)) {
        csvs.put(tree.index(), csv);
      }
    }
    return Map.copyOf(csvs);
  }

  /** A file name directly inside the folder: no path, so no path traversal */
  private static boolean isCsvName(String name) {
    return name != null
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
      @JsonProperty("index") Integer index, @JsonProperty("csv") String csv) {}
}
