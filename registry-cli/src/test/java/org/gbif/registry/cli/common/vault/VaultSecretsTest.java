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

import org.gbif.registry.cli.doiupdater.DoiUpdaterConfiguration;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.vault.core.VaultKeyValueOperations;
import org.springframework.vault.core.VaultKeyValueOperationsSupport.KeyValueBackend;
import org.springframework.vault.core.VaultOperations;
import org.springframework.vault.support.VaultResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class VaultSecretsTest {

  @Test
  void setsNestedSecretsAndKeepsOtherValues() {
    DoiUpdaterConfiguration config = new DoiUpdaterConfiguration();
    config.registry.serverName = "pg.gbif.org";
    config.registry.user = "registry";
    config.messaging.host = "rabbit.gbif.org";
    config.queueName = "doi";
    Object registry = config.registry;

    VaultSecrets.applySecrets(
        config,
        Map.of(
            "registry.password", "dbpw",
            "messaging.password", "mqpw",
            "datacite.username", "GBIF.GBIF",
            "datacite.password", "dcpw"));

    assertSame(registry, config.registry);
    assertEquals("dbpw", config.registry.password);
    assertEquals("pg.gbif.org", config.registry.serverName);
    assertEquals("registry", config.registry.user);
    assertEquals("mqpw", config.messaging.password);
    assertEquals("rabbit.gbif.org", config.messaging.host);
    assertEquals("GBIF.GBIF", config.datacite.username);
    assertEquals("dcpw", config.datacite.password);
    assertEquals("doi", config.queueName);
  }

  @Test
  void rejectsUnknownKeysWithoutLeakingValues() {
    DoiUpdaterConfiguration config = new DoiUpdaterConfiguration();
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> VaultSecrets.applySecrets(config, Map.of("registry.passwd", "topsecret")));
    assertTrue(e.getMessage().contains("registry.passwd"));
    assertFalse(e.getMessage().contains("topsecret"));
  }

  @Test
  void readsKvSecret() {
    VaultOperations operations = mock(VaultOperations.class);
    VaultKeyValueOperations kv = mock(VaultKeyValueOperations.class);
    when(operations.opsForKeyValue("secret", KeyValueBackend.KV_2)).thenReturn(kv);
    VaultResponse response = new VaultResponse();
    response.setData(Map.of("registry.password", "dbpw"));
    when(kv.get("registry-cli/doi-updater")).thenReturn(response);

    VaultConfiguration vault = new VaultConfiguration();
    vault.path = "registry-cli/doi-updater";

    assertEquals(Map.of("registry.password", "dbpw"), VaultSecrets.read(operations, vault));
  }

  @Test
  void requiresPathAndSecret() {
    VaultOperations operations = mock(VaultOperations.class);
    VaultKeyValueOperations kv = mock(VaultKeyValueOperations.class);
    when(operations.opsForKeyValue("secret", KeyValueBackend.KV_2)).thenReturn(kv);
    VaultConfiguration vault = new VaultConfiguration();

    assertThrows(IllegalArgumentException.class, () -> VaultSecrets.read(operations, vault));
    vault.path = "missing";
    assertThrows(IllegalStateException.class, () -> VaultSecrets.read(operations, vault));
  }

  @Test
  void noVaultConfigurationIsNoOp() {
    DoiUpdaterConfiguration config = new DoiUpdaterConfiguration();
    VaultSecrets.apply(config, (VaultConfiguration) null);
    assertEquals(null, config.registry.password);
  }

  @Test
  void appRoleNeedsRoleAndSecretId() {
    VaultConfiguration vault = new VaultConfiguration();
    vault.address = "http://localhost:8200";
    vault.path = "p";
    Object config = new DoiUpdaterConfiguration();
    assertThrows(
        IllegalArgumentException.class, () -> VaultSecrets.apply(config, vault, k -> null));
    vault.roleId = "role";
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class, () -> VaultSecrets.apply(config, vault, k -> null));
    assertTrue(e.getMessage().contains("VAULT_SECRET_ID"));
  }
}
