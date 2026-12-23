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
package org.gbif.registry.search.dataset;

import org.gbif.api.model.registry.search.DatasetSearchParameter;
import org.gbif.api.vocabulary.Continent;
import org.gbif.api.vocabulary.Country;
import org.gbif.api.vocabulary.DatasetSubtype;
import org.gbif.api.vocabulary.DatasetType;
import org.gbif.api.vocabulary.EndpointType;
import org.gbif.api.vocabulary.Extension;
import org.gbif.api.vocabulary.IdentifierType;
import org.gbif.api.vocabulary.License;
import org.gbif.registry.search.dataset.common.EsFieldMapper;

import java.util.List;
import java.util.Map;

import com.google.common.collect.ImmutableBiMap;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;

import co.elastic.clients.elasticsearch._types.SortOptions;
import co.elastic.clients.elasticsearch._types.SortOrder;
import co.elastic.clients.elasticsearch._types.query_dsl.FieldValueFactorModifier;
import co.elastic.clients.elasticsearch._types.query_dsl.FunctionBoostMode;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;

public class DatasetEsFieldMapper implements EsFieldMapper<DatasetSearchParameter> {

  // Denormalized machine tag fields; queryable parts are flat keyword arrays, correlated
  // namespace/name/value filters use compound tokens.
  public static final String MACHINE_TAG_NAMESPACES_FIELD = "machineTagNamespaces";
  public static final String MACHINE_TAG_NAMES_FIELD = "machineTagNames";
  public static final String MACHINE_TAG_VALUES_FIELD = "machineTagValues";
  public static final String MACHINE_TAG_TOKENS_FIELD = "machineTagTokens";

  private static final String MACHINE_TAG_TOKEN_DELIMITER = ":";

  /**
   * Builds the compound token stored in {@link #MACHINE_TAG_TOKENS_FIELD}. Absent dimensions are
   * passed as null; at least two dimensions are required (single dimensions use the flat arrays).
   */
  public static String machineTagToken(String namespace, String name, String value) {
    if (namespace != null && name != null && value != null) {
      return namespace + MACHINE_TAG_TOKEN_DELIMITER + name + MACHINE_TAG_TOKEN_DELIMITER + value;
    }
    if (namespace != null && name != null) {
      return namespace + MACHINE_TAG_TOKEN_DELIMITER + name;
    }
    if (namespace != null && value != null) {
      return namespace + MACHINE_TAG_TOKEN_DELIMITER + MACHINE_TAG_TOKEN_DELIMITER + value;
    }
    if (name != null && value != null) {
      return MACHINE_TAG_TOKEN_DELIMITER + name + MACHINE_TAG_TOKEN_DELIMITER + value;
    }
    throw new IllegalArgumentException("Machine tag token requires at least two dimensions");
  }

  // Denormalized identifier fields; queryable parts are flat keyword arrays, correlated
  // type/identifier filters use compound tokens.
  public static final String IDENTIFIER_TYPES_FIELD = "identifierTypes";
  public static final String IDENTIFIER_VALUES_FIELD = "identifierValues";
  public static final String IDENTIFIER_TOKENS_FIELD = "identifierTokens";

  /** Builds the compound token stored in {@link #IDENTIFIER_TOKENS_FIELD}. */
  public static String identifierToken(String type, String identifier) {
    return type + MACHINE_TAG_TOKEN_DELIMITER + identifier;
  }

  private static final ImmutableBiMap<DatasetSearchParameter, String> SEARCH_TO_ES_MAPPING =
      ImmutableBiMap.<DatasetSearchParameter, String>builder()
          .put(DatasetSearchParameter.TAXON_KEY, "taxonKey")
          .put(DatasetSearchParameter.CONTINENT, "continent")
          .put(DatasetSearchParameter.COUNTRY, "country")
          .put(DatasetSearchParameter.PUBLISHING_COUNTRY, "publishingCountry")
          .put(DatasetSearchParameter.PUBLISHING_ORG, "publishingOrganizationKey")
          .put(DatasetSearchParameter.ENDORSING_NODE_KEY, "endorsingNodeKey")
          .put(DatasetSearchParameter.YEAR, "year")
          .put(DatasetSearchParameter.DECADE, "decade")
          .put(DatasetSearchParameter.INSTALLATION_KEY, "installationKey")
          .put(DatasetSearchParameter.HOSTING_ORG, "hostingOrganizationKey")
          .put(DatasetSearchParameter.HOSTING_COUNTRY, "hostingCountry")
          .put(DatasetSearchParameter.KEYWORD, "keyword")
          .put(DatasetSearchParameter.LICENSE, "license")
          .put(DatasetSearchParameter.MODIFIED_DATE, "modified")
          .put(DatasetSearchParameter.CREATED_DATE, "created")
          .put(DatasetSearchParameter.PUBLICATION_DATE, "pubDate")
          .put(DatasetSearchParameter.PROJECT_ID, "project.identifier")
          .put(DatasetSearchParameter.RECORD_COUNT, "occurrenceCount")
          .put(DatasetSearchParameter.SUBTYPE, "subtype")
          .put(DatasetSearchParameter.TYPE, "type")
          .put(DatasetSearchParameter.DATASET_TITLE, "title")
          .put(DatasetSearchParameter.DOI, "doi")
          .put(DatasetSearchParameter.NETWORK_KEY, "networkKeys")
          .put(DatasetSearchParameter.ENDPOINT_TYPE, "endpoints.type")
          .put(DatasetSearchParameter.CATEGORY, "category.lineage")
          .put(DatasetSearchParameter.DWCA_EXTENSION, "dwca.extensions")
          .put(DatasetSearchParameter.DWCA_CORE_TYPE, "dwca.coreType")
          .put(DatasetSearchParameter.CONTACT_USER_ID, "contacts.userId.keyword")
          .put(DatasetSearchParameter.CONTACT_EMAIL, "contacts.email.keyword")
          .put(DatasetSearchParameter.MACHINE_TAG_NAMESPACE, MACHINE_TAG_NAMESPACES_FIELD)
          .put(DatasetSearchParameter.IDENTIFIER_TYPE, IDENTIFIER_TYPES_FIELD)
          .put(DatasetSearchParameter.DWC_DP_RESOURCE_SCHEMA, "dwcdp.resourceSchemas")
          .build();

  public static final Map<String, Integer> CARDINALITIES =
      ImmutableMap.<String, Integer>builder()
          .put("license", License.values().length)
          .put("country", Country.values().length)
          .put("publishingCountry", Country.values().length)
          .put("continent", Continent.values().length)
          .put("type", DatasetType.values().length)
          .put("subtype", DatasetSubtype.values().length)
          .put("endpoints.type", EndpointType.values().length)
          .put("dwcaExtensions", Extension.values().length)
          .put("identifierTypes", IdentifierType.values().length)
          .build();

  private static final String[] EXCLUDE_FIELDS = new String[] {"all"};

  private static final String[] DATASET_TITLE_SUGGEST_FIELDS =
      new String[] {"title", "type", "subtype", "description"};

  private static final String[] DATASET_HIGHLIGHT_FIELDS = new String[] {"title", "description"};

  // Unique sort field that keeps paging stable when the other sort values are equal.
  private static final SortOptions KEY_TIEBREAKER =
      SortOptions.of(sort -> sort.field(field -> field.field("key").order(SortOrder.Asc)));

  private static final SortOptions[] SORT =
      new SortOptions[] {
        SortOptions.of(sort -> sort.field(field -> field.field("dataScore").order(SortOrder.Asc))),
        SortOptions.of(sort -> sort.field(field -> field.field("created").order(SortOrder.Desc))),
        KEY_TIEBREAKER
      };

  private static final SortOptions[] SCORE_SORT =
      new SortOptions[] {
        SortOptions.of(sort -> sort.score(score -> score.order(SortOrder.Desc))), KEY_TIEBREAKER
      };

  public static final List<String> DATE_FIELDS = ImmutableList.of("modified", "created", "pubDate");

  @Override
  public DatasetSearchParameter get(String esField) {
    return SEARCH_TO_ES_MAPPING.inverse().get(esField);
  }

  @Override
  public boolean isDateField(String esFieldName) {
    return DATE_FIELDS.contains(esFieldName);
  }

  @Override
  public Integer getCardinality(String esFieldName) {
    return CARDINALITIES.get(esFieldName);
  }

  @Override
  public String get(DatasetSearchParameter datasetSearchParameter) {
    return SEARCH_TO_ES_MAPPING.get(datasetSearchParameter);
  }

  @Override
  public String[] excludeFields() {
    return EXCLUDE_FIELDS;
  }

  @Override
  public SortOptions[] sorts() {
    return SORT;
  }

  @Override
  public SortOptions[] scoreSorts() {
    return SCORE_SORT;
  }

  @Override
  public String[] includeSuggestFields(DatasetSearchParameter searchParameter) {
    if (DatasetSearchParameter.DATASET_TITLE == searchParameter) {
      return DATASET_TITLE_SUGGEST_FIELDS;
    }
    return new String[] {SEARCH_TO_ES_MAPPING.get(searchParameter)};
  }

  @Override
  public String[] highlightingFields() {
    return DATASET_HIGHLIGHT_FIELDS;
  }

  @Override
  public String[] getMappedFields() {
    return new String[] {
      "title",
      "type",
      "subtype",
      "description",
      "publishingOrganizationKey",
      "publishingOrganizationTitle",
      "publishingCountry",
      "pubDate",
      "modified",
      "endorsingNodeKey",
      "hostingOrganizationKey",
      "hostingOrganizationTitle",
      "hostingCountry",
      "license",
      "project.identifier",
      "nameUsagesCount",
      "occurrenceCount",
      "eventCount",
      "keyword",
      "decade",
      "countryCoverage",
      "doi",
      "networkKeys",
      "networkTitle",
      "category",
      "networkTitle",
      "contacts.userId.keyword",
      "contacts.email.keyword"
    };
  }

  @Override
  public Query fullTextQuery(String q) {
    // Keep fuzzy full-text recall, but strongly boost exact/phrase hits so queries like
    // "eBird" rank datasets containing that term above broader fuzzy matches such as "bird".
    Query broadQuery =
        Query.of(
            query ->
                query.multiMatch(
                    mm ->
                        mm.query(q)
                            .fields(
                                List.of(
                                    "doi^25",
                                    "title^20",
                                    "keyword^10",
                                    "description^8",
                                    "publishingOrganizationTitle^5",
                                    "hostingOrganizationTitle^5",
                                    "networkTitles^4",
                                    "metadata^3",
                                    "projectId^2",
                                    "category.lineage^5",
                                    "all^1"))
                            .tieBreaker(0.2)
                            .minimumShouldMatch("2<100% 3<75% 5<50%")
                            .fuzziness("AUTO")
                            .slop(100)));

    return Query.of(
        qu ->
            qu.functionScore(
                fs ->
                    fs.query(
                            inner ->
                                inner.bool(
                                    b ->
                                        b.minimumShouldMatch("1")
                                            .should(
                                                List.of(
                                                    Query.of(
                                                        sq ->
                                                            sq.term(
                                                                t ->
                                                                    t.field("doi")
                                                                        .value(q)
                                                                        .boost(80.0f))),
                                                    Query.of(
                                                        sq ->
                                                            sq.matchPhrase(
                                                                mp ->
                                                                    mp.field("title")
                                                                        .query(q)
                                                                        .boost(60.0f))),
                                                    Query.of(
                                                        sq ->
                                                            sq.term(
                                                                t ->
                                                                    t.field("keyword")
                                                                        .value(q)
                                                                        .boost(30.0f))),
                                                    Query.of(
                                                        sq ->
                                                            sq.matchPhrase(
                                                                mp ->
                                                                    mp.field("description")
                                                                        .query(q)
                                                                        .boost(14.0f))),
                                                    Query.of(
                                                        sq ->
                                                            sq.matchPhrase(
                                                                mp ->
                                                                    mp.field("publishingOrganizationTitle")
                                                                        .query(q)
                                                                        .boost(20.0f))),
                                                    Query.of(
                                                        sq ->
                                                            sq.matchPhrase(
                                                                mp ->
                                                                    mp.field("hostingOrganizationTitle")
                                                                        .query(q)
                                                                        .boost(20.0f))),
                                                    Query.of(
                                                        sq ->
                                                            sq.matchPhrase(
                                                                mp ->
                                                                    mp.field("networkTitles")
                                                                        .query(q)
                                                                        .boost(16.0f))),
                                                    Query.of(
                                                        sq ->
                                                            sq.matchPhrase(
                                                                mp ->
                                                                    mp.field("metadata")
                                                                        .query(q)
                                                                        .boost(6.0f))),
                                                    broadQuery))))
                        .functions(
                            fns ->
                                fns.fieldValueFactor(
                                    fvf ->
                                        fvf.field("dataScore")
                                            .modifier(FieldValueFactorModifier.Ln2p)
                                            .missing(0.0)))
                        .boostMode(FunctionBoostMode.Multiply)));
  }
}
