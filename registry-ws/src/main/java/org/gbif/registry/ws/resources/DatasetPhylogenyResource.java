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

import org.gbif.api.model.common.paging.Pageable;
import org.gbif.api.model.common.paging.PagingResponse;
import org.gbif.registry.persistence.mapper.DatasetMapper;
import org.gbif.registry.ws.phylogeny.DatasetPhylogenyService;
import org.gbif.registry.ws.phylogeny.InterpretedTreeFormat;
import org.gbif.registry.ws.phylogeny.PhylogenyFile;
import org.gbif.registry.ws.phylogeny.PhylogenyFormat;
import org.gbif.ws.NotFoundException;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.forester.phylogeny.Phylogeny;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriUtils;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.extensions.Extension;
import io.swagger.v3.oas.annotations.extensions.ExtensionProperty;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;

/** Phylogenetic trees published in dataset archives. */
@io.swagger.v3.oas.annotations.tags.Tag(
    name = "Datasets",
    extensions =
        @Extension(
            name = "Order",
            properties = @ExtensionProperty(name = "Order", value = "0100")))
@Validated
@RestController
@RequestMapping(value = "experimental/dataset", produces = MediaType.APPLICATION_JSON_VALUE)
public class DatasetPhylogenyResource {

  private static final MediaType TEXT_CSV = new MediaType("text", "csv", StandardCharsets.UTF_8);

  private final DatasetPhylogenyService phylogenyService;
  private final DatasetMapper datasetMapper;

  public DatasetPhylogenyResource(
      DatasetPhylogenyService phylogenyService, DatasetMapper datasetMapper) {
    this.phylogenyService = phylogenyService;
    this.datasetMapper = datasetMapper;
  }

  @Operation(
      operationId = "listDatasetPhylogenies",
      summary = "List the phylogenetic trees of a dataset",
      description =
          "Lists the phylogeny files (Nexus, Newick or phyloXML) published in the dataset archive, "
              + "with a summary of the trees each file contains and, for the trees interpreted by "
              + "occurrence processing, the URL of the interpreted tree. A dataset without an "
              + "archive, e.g. metadata-only or not crawled yet, returns 404, so it can be told "
              + "apart from an archive without trees.",
      extensions =
          @Extension(
              name = "Order",
              properties = @ExtensionProperty(name = "Order", value = "0600")))
  @Docs.DefaultEntityKeyParameter
  @ApiResponse(responseCode = "200", description = "List of phylogeny files")
  @Docs.DefaultUnsuccessfulReadResponses
  @GetMapping("{key}/phylogeny")
  public List<PhylogenyFile> listPhylogenies(@PathVariable("key") UUID datasetKey) {
    checkDatasetExists(datasetKey);
    // so clients can tell a dataset without trees from one whose trees can't be known
    if (!phylogenyService.hasArchive(datasetKey)) {
      throw new NotFoundException(
          "Archive of dataset " + datasetKey + " not found",
          URI.create("/experimental/dataset/" + datasetKey + "/phylogeny"));
    }
    return phylogenyService.list(datasetKey);
  }

  @Operation(
      operationId = "getDatasetPhylogeny",
      summary = "Retrieve a phylogenetic tree file of a dataset",
      description = "Streams the content of a phylogeny file published in the dataset archive.",
      extensions =
          @Extension(
              name = "Order",
              properties = @ExtensionProperty(name = "Order", value = "0601")))
  @Docs.DefaultEntityKeyParameter
  @Parameter(
      name = "fileName",
      description = "Name of the phylogeny file, as returned by the list of phylogenies",
      in = ParameterIn.PATH)
  @ApiResponse(
      responseCode = "200",
      description = "Phylogeny file",
      content = {
        @Content(mediaType = MediaType.TEXT_PLAIN_VALUE),
        @Content(mediaType = MediaType.APPLICATION_XML_VALUE)
      })
  @Docs.DefaultUnsuccessfulReadResponses
  @GetMapping(value = "{key}/phylogeny/{fileName}", produces = MediaType.ALL_VALUE)
  public ResponseEntity<Resource> getPhylogeny(
      @PathVariable("key") UUID datasetKey, @PathVariable("fileName") String fileName) {
    checkDatasetExists(datasetKey);
    Path file =
        phylogenyService
            .getFile(datasetKey, fileName)
            .orElseThrow(
                () ->
                    new NotFoundException(
                        "Phylogeny " + fileName + " not found for dataset " + datasetKey,
                        URI.create("/experimental/dataset/" + datasetKey + "/phylogeny")));

    MediaType mediaType =
        DatasetPhylogenyService.format(file)
            .map(PhylogenyFormat::getMediaType)
            .orElse(MediaType.TEXT_PLAIN);

    return ResponseEntity.ok()
        .contentType(mediaType)
        .header(
            HttpHeaders.CONTENT_DISPOSITION,
            ContentDisposition.inline().filename(file.getFileName().toString()).build().toString())
        .body(new FileSystemResource(file));
  }

  @Operation(
      operationId = "getDatasetPhylogenyTree",
      summary = "Retrieve a single tree of a phylogeny file of a dataset",
      description =
          "Returns one tree of a phylogeny file, by its index in the file as returned by the list "
              + "of phylogenies. Useful for files containing many trees, e.g. Nexus files with "
              + "posterior samples.",
      extensions =
          @Extension(
              name = "Order",
              properties = @ExtensionProperty(name = "Order", value = "0602")))
  @Docs.DefaultEntityKeyParameter
  @Parameter(
      name = "fileName",
      description = "Name of the phylogeny file, as returned by the list of phylogenies",
      in = ParameterIn.PATH)
  @Parameter(
      name = "index",
      description = "Position of the tree in the file, starting at 0",
      in = ParameterIn.PATH)
  @Parameter(
      name = "format",
      description = "Format of the returned tree. Defaults to the format of the file.",
      schema = @Schema(implementation = PhylogenyFormat.class),
      in = ParameterIn.QUERY)
  @ApiResponse(
      responseCode = "200",
      description = "Phylogenetic tree",
      content = {
        @Content(mediaType = MediaType.TEXT_PLAIN_VALUE),
        @Content(mediaType = MediaType.APPLICATION_XML_VALUE)
      })
  @ApiResponse(
      responseCode = "422",
      description = "The phylogeny file can't be parsed",
      content = @Content)
  @Docs.DefaultUnsuccessfulReadResponses
  @GetMapping(value = "{key}/phylogeny/{fileName}/{index}", produces = MediaType.ALL_VALUE)
  public ResponseEntity<String> getPhylogenyTree(
      @PathVariable("key") UUID datasetKey,
      @PathVariable("fileName") String fileName,
      @PathVariable("index") int index,
      @RequestParam(value = "format", required = false) PhylogenyFormat format) {
    checkDatasetExists(datasetKey);
    Phylogeny tree;
    try {
      tree =
          phylogenyService
              .getTree(datasetKey, fileName, index)
              .orElseThrow(
                  () ->
                      new NotFoundException(
                          "Tree " + index + " of phylogeny " + fileName + " not found for dataset "
                              + datasetKey,
                          phylogenyUri(datasetKey, fileName)));
    } catch (IOException e) {
      throw new ResponseStatusException(
          HttpStatus.UNPROCESSABLE_ENTITY, "Invalid phylogeny file " + fileName, e);
    }

    if (format == null) {
      format =
          phylogenyService
              .getFile(datasetKey, fileName)
              .flatMap(DatasetPhylogenyService::format)
              .orElse(PhylogenyFormat.NEWICK);
    }

    try {
      return ResponseEntity.ok()
          .contentType(new MediaType(format.getMediaType(), StandardCharsets.UTF_8))
          .body(format.write(tree));
    } catch (IOException e) {
      throw new ResponseStatusException(
          HttpStatus.INTERNAL_SERVER_ERROR, "Error writing tree " + index + " of " + fileName, e);
    }
  }

  @Operation(
      operationId = "getDatasetPhylogenyTreeTips",
      summary = "List the tip names of a tree of a phylogeny file of a dataset",
      description =
          "Returns a page of the names of the external nodes (tips/leaves) of one tree of a "
              + "phylogeny file, in the order they appear in the tree.",
      extensions =
          @Extension(
              name = "Order",
              properties = @ExtensionProperty(name = "Order", value = "0603")))
  @Docs.DefaultEntityKeyParameter
  @Parameter(
      name = "fileName",
      description = "Name of the phylogeny file, as returned by the list of phylogenies",
      in = ParameterIn.PATH)
  @Parameter(
      name = "index",
      description = "Position of the tree in the file, starting at 0",
      in = ParameterIn.PATH)
  @Pageable.OffsetLimitParameters
  @ApiResponse(responseCode = "200", description = "Tip names of the tree")
  @ApiResponse(
      responseCode = "422",
      description = "The phylogeny file can't be parsed",
      content = @Content)
  @Docs.DefaultUnsuccessfulReadResponses
  @GetMapping("{key}/phylogeny/{fileName}/{index}/tips")
  public PagingResponse<String> getPhylogenyTreeTips(
      @PathVariable("key") UUID datasetKey,
      @PathVariable("fileName") String fileName,
      @PathVariable("index") int index,
      Pageable page) {
    checkDatasetExists(datasetKey);
    try {
      return phylogenyService
          .getTipNames(datasetKey, fileName, index, page)
          .orElseThrow(
              () ->
                  new NotFoundException(
                      "Tree " + index + " of phylogeny " + fileName + " not found for dataset "
                          + datasetKey,
                      phylogenyUri(datasetKey, fileName)));
    } catch (IOException e) {
      throw new ResponseStatusException(
          HttpStatus.UNPROCESSABLE_ENTITY, "Invalid phylogeny file " + fileName, e);
    }
  }

  @Operation(
      operationId = "getDatasetPhylogenyTreeInterpreted",
      summary = "Retrieve the interpreted tree of a phylogeny file of a dataset",
      description =
          "Returns one tree of a phylogeny file as interpreted by occurrence processing: a CSV "
              + "with a row per node and its taxonomy. See interpretedUrl in the list of "
              + "phylogenies. The simplified CSV (default) only has nodeId, taxonKey, "
              + "scientificName, gbifId and matchIssues, for clients that read the tree file: "
              + "nodeId numbers its nodes in preorder. The full CSV also has parentId, label, "
              + "branchLength and support, so the tree can be drawn from it. A node with a "
              + "label or an occurrence but no taxonKey matched no taxon. Always sent gzipped "
              + "(Content-Encoding: gzip), e.g. use curl --compressed.",
      extensions =
          @Extension(
              name = "Order",
              properties = @ExtensionProperty(name = "Order", value = "0604")))
  @Docs.DefaultEntityKeyParameter
  @Parameter(
      name = "fileName",
      description = "Name of the phylogeny file, as returned by the list of phylogenies",
      in = ParameterIn.PATH)
  @Parameter(
      name = "index",
      description = "Position of the tree in the file, starting at 0",
      in = ParameterIn.PATH)
  @Parameter(
      name = "format",
      description = "Columns of the CSV: SIMPLIFIED (default) or FULL",
      schema = @Schema(implementation = InterpretedTreeFormat.class),
      in = ParameterIn.QUERY)
  @ApiResponse(
      responseCode = "200",
      description = "Interpreted tree",
      content = @Content(mediaType = "text/csv"))
  @ApiResponse(responseCode = "400", description = "Unknown format", content = @Content)
  @ApiResponse(
      responseCode = "422",
      description = "The phylogeny file can't be parsed, so it isn't interpreted",
      content = @Content)
  @Docs.DefaultUnsuccessfulReadResponses
  @GetMapping(value = "{key}/phylogeny/{fileName}/{index}/interpreted", produces = "text/csv")
  public ResponseEntity<Resource> getInterpretedPhylogenyTree(
      @PathVariable("key") UUID datasetKey,
      @PathVariable("fileName") String fileName,
      @PathVariable("index") int index,
      @RequestParam(value = "format", defaultValue = "SIMPLIFIED") InterpretedTreeFormat format) {
    checkDatasetExists(datasetKey);
    InputStream csv =
        openInterpretedCsv(datasetKey, fileName, index, format)
            .orElseThrow(() -> notInterpreted(datasetKey, fileName, index));

    String name =
        fileName + "_" + index + (format == InterpretedTreeFormat.SIMPLIFIED ? "_simplified" : "");
    // as stored, gzipped: the client decompresses it
    return ResponseEntity.ok()
        .contentType(TEXT_CSV)
        .header(HttpHeaders.CONTENT_ENCODING, "gzip")
        .header(
            HttpHeaders.CONTENT_DISPOSITION,
            ContentDisposition.inline()
                .filename(name + ".csv", StandardCharsets.UTF_8)
                .build()
                .toString())
        .body(new InputStreamResource(csv));
  }

  /**
   * Opens the CSV before the response is sent, so a CSV deleted since it was found, when pipelines
   * replaces the trees, is not found rather than an error while sending it.
   */
  private Optional<InputStream> openInterpretedCsv(
      UUID datasetKey, String fileName, int index, InterpretedTreeFormat format) {
    try {
      return phylogenyService.openInterpretedCsv(datasetKey, fileName, index, format);
    } catch (IOException e) {
      throw new ResponseStatusException(
          HttpStatus.INTERNAL_SERVER_ERROR, "Error reading interpreted tree " + index, e);
    }
  }

  /**
   * 422 if the file can't be parsed, as for the tree itself: it's never interpreted until it's
   * fixed. Otherwise 404, e.g. not interpreted yet.
   */
  private RuntimeException notInterpreted(UUID datasetKey, String fileName, int index) {
    Optional<PhylogenyFile> file = phylogenyService.getSummary(datasetKey, fileName);
    if (file.isPresent() && !file.get().isValid()) {
      return new ResponseStatusException(
          HttpStatus.UNPROCESSABLE_ENTITY,
          "Invalid phylogeny file " + fileName + ": " + file.get().getError());
    }
    return new NotFoundException(
        "Interpreted tree " + index + " of phylogeny " + fileName + " not found for dataset "
            + datasetKey,
        phylogenyUri(datasetKey, fileName));
  }

  private static URI phylogenyUri(UUID datasetKey, String fileName) {
    // the file name is decoded and can contain spaces or other characters not allowed in a URI
    return URI.create(
        "/experimental/dataset/"
            + datasetKey
            + "/phylogeny/"
            + UriUtils.encodePathSegment(fileName, StandardCharsets.UTF_8));
  }

  private void checkDatasetExists(UUID datasetKey) {
    if (datasetMapper.get(datasetKey) == null) {
      throw new NotFoundException(
          "Dataset " + datasetKey + " not found", URI.create("/dataset/" + datasetKey));
    }
  }
}
