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
package org.gbif.registry.cli.common.vault;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Map;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.vault.authentication.AppRoleAuthentication;
import org.springframework.vault.authentication.AppRoleAuthenticationOptions;
import org.springframework.vault.authentication.ClientAuthentication;
import org.springframework.vault.authentication.TokenAuthentication;
import org.springframework.vault.client.VaultClients;
import org.springframework.vault.client.VaultEndpoint;
import org.springframework.vault.core.VaultKeyValueOperationsSupport.KeyValueBackend;
import org.springframework.vault.core.VaultOperations;
import org.springframework.vault.core.VaultTemplate;
import org.springframework.vault.support.VaultResponse;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Fills in a command's configuration with secrets read from a Vault KV secret.
 *
 * <p>Each entry of the secret is a dot separated path into the configuration object, as it would
 * be written in the YAML configuration file, e.g. {@code registry.password=...} sets the {@code
 * password} of the {@code registry} database configuration. Unknown paths are rejected.
 */
public final class VaultSecrets {

  private static final Logger LOG = LoggerFactory.getLogger(VaultSecrets.class);

  private static final ObjectMapper MAPPER = new ObjectMapper();

  static {
    // update nested configuration objects in place instead of replacing them
    MAPPER.setDefaultMergeable(Boolean.TRUE);
  }

  private VaultSecrets() {}

  /** Reads the secrets configured in {@code vault} into {@code config}; does nothing if null. */
  public static void apply(Object config, VaultConfiguration vault) {
    apply(config, vault, System::getenv);
  }

  static void apply(Object config, VaultConfiguration vault, Function<String, String> env) {
    if (vault == null) {
      return;
    }
    VaultTemplate template = createTemplate(vault, env);
    try {
      applySecrets(config, read(template, vault));
    } finally {
      try {
        template.destroy();
      } catch (Exception e) {
        LOG.debug("Failed to close Vault client", e);
      }
    }
  }

  static Map<String, Object> read(VaultOperations operations, VaultConfiguration vault) {
    if (vault.path == null || vault.path.isBlank()) {
      throw new IllegalArgumentException("vault.path is required");
    }
    KeyValueBackend backend =
        switch (vault.kvVersion) {
          case 1 -> KeyValueBackend.KV_1;
          case 2 -> KeyValueBackend.KV_2;
          default ->
              throw new IllegalArgumentException(
                  "vault.kvVersion must be 1 or 2, not " + vault.kvVersion);
        };
    VaultResponse response = operations.opsForKeyValue(vault.backend, backend).get(vault.path);
    if (response == null || response.getData() == null) {
      throw new IllegalStateException(
          "No secret found in Vault at " + vault.backend + "/" + vault.path);
    }
    LOG.info(
        "Read {} configuration secrets from Vault {}/{}",
        response.getData().size(),
        vault.backend,
        vault.path);
    return response.getData();
  }

  /** Sets each dot separated path of {@code secrets} in {@code config}. */
  static void applySecrets(Object config, Map<String, ?> secrets) {
    ObjectNode tree = MAPPER.createObjectNode();
    secrets.forEach(
        (path, value) -> {
          String[] parts = path.split("\\.");
          ObjectNode node = tree;
          for (int i = 0; i < parts.length - 1; i++) {
            node = node.has(parts[i]) ? (ObjectNode) node.get(parts[i]) : node.putObject(parts[i]);
          }
          node.set(parts[parts.length - 1], MAPPER.valueToTree(value));
        });
    try {
      MAPPER.readerForUpdating(config).readValue(tree);
    } catch (IOException e) {
      // don't include the exception message, it may contain a secret value
      throw new IllegalArgumentException(
          "Vault secret keys "
              + secrets.keySet()
              + " don't match the configuration of "
              + config.getClass().getSimpleName());
    }
  }

  private static VaultTemplate createTemplate(
      VaultConfiguration vault, Function<String, String> env) {
    String address = vault.address != null ? vault.address : env.apply("VAULT_ADDR");
    if (address == null) {
      throw new IllegalArgumentException("vault.address or VAULT_ADDR is required");
    }
    VaultEndpoint endpoint = VaultEndpoint.from(URI.create(address));
    return new VaultTemplate(endpoint, authentication(vault, endpoint, env));
  }

  private static ClientAuthentication authentication(
      VaultConfiguration vault, VaultEndpoint endpoint, Function<String, String> env) {
    if (vault.authentication == VaultConfiguration.Authentication.TOKEN) {
      return new TokenAuthentication(required(env.apply("VAULT_TOKEN"), "VAULT_TOKEN"));
    }
    AppRoleAuthenticationOptions options =
        AppRoleAuthenticationOptions.builder()
            .path(vault.appRolePath)
            .roleId(
                AppRoleAuthenticationOptions.RoleId.provided(
                    required(vault.roleId, "vault.roleId")))
            .secretId(AppRoleAuthenticationOptions.SecretId.provided(secretId(vault, env)))
            .build();
    return new AppRoleAuthentication(
        options, VaultClients.createRestTemplate(endpoint, new SimpleClientHttpRequestFactory()));
  }

  private static String secretId(VaultConfiguration vault, Function<String, String> env) {
    if (vault.secretIdFile != null) {
      try {
        return Files.readString(Paths.get(vault.secretIdFile), StandardCharsets.UTF_8).trim();
      } catch (IOException e) {
        throw new IllegalArgumentException(
            "Cannot read vault.secretIdFile " + vault.secretIdFile, e);
      }
    }
    return required(env.apply("VAULT_SECRET_ID"), "vault.secretIdFile or VAULT_SECRET_ID");
  }

  private static String required(String value, String name) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(name + " is required");
    }
    return value;
  }
}
