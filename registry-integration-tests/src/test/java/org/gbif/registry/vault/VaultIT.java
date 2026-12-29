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
package org.gbif.registry.vault;

import org.gbif.ws.security.AppkeysConfigurationProperties;
import org.gbif.ws.security.FileSystemKeyStore;
import org.gbif.ws.security.KeyStore;
import org.gbif.ws.security.VaultKeyStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.cloud.vault.config.VaultAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/**
 * Checks the Vault set up used by registry-ws: AppRole login, configuration properties imported
 * from a KV secret and application keys read by {@link VaultKeyStore}.
 */
class VaultIT {

  private static final GenericContainer<?> VAULT =
      new GenericContainer<>("hashicorp/vault:1.18")
          .withEnv("VAULT_DEV_ROOT_TOKEN_ID", "root")
          .withEnv("VAULT_DEV_LISTEN_ADDRESS", "0.0.0.0:8200")
          .withEnv("VAULT_ADDR", "http://127.0.0.1:8200")
          .withEnv("VAULT_TOKEN", "root")
          .withExposedPorts(8200)
          .waitingFor(Wait.forHttp("/v1/sys/health").forStatusCode(200))
          .withStartupTimeout(Duration.ofMinutes(2));

  private static String roleId;
  private static String secretId;

  @BeforeAll
  static void startVault() throws Exception {
    VAULT.start();
    vault(
        "kv", "put", "secret/registry",
        "registry.datasource.password=dbpw",
        "jwt.signingKey=jwtkey");
    vault("kv", "put", "secret/registry/appkeys", "gbif.app.it=s3cret", "gbif.portal=p0rtal");
    vault("kv", "put", "secret/other", "registry.datasource.password=not-allowed");
    vault(
        "write", "sys/policy/registry",
        "policy=path \"secret/data/registry\" { capabilities = [\"read\"] }\n"
            + "path \"secret/data/registry/*\" { capabilities = [\"read\"] }");
    vault("auth", "enable", "approle");
    vault("write", "auth/approle/role/registry", "token_policies=registry", "token_ttl=1h");
    roleId = vault("read", "-field=role_id", "auth/approle/role/registry/role-id");
    secretId = vault("write", "-f", "-field=secret_id", "auth/approle/role/registry/secret-id");
  }

  @AfterAll
  static void stopVault() {
    VAULT.stop();
  }

  private static String vault(String... args) throws Exception {
    String[] cmd = new String[args.length + 1];
    cmd[0] = "vault";
    System.arraycopy(args, 0, cmd, 1, args.length);
    ExecResult result = VAULT.execInContainer(cmd);
    if (result.getExitCode() != 0) {
      throw new IllegalStateException(String.join(" ", args) + ": " + result.getStderr());
    }
    return result.getStdout().trim();
  }

  private static ConfigurableApplicationContext start(String... properties) {
    return new SpringApplicationBuilder(TestApp.class)
        .web(WebApplicationType.NONE)
        .run(properties);
  }

  /**
   * Arguments pointing at a configuration file, as deployed, which imports {@code configImport}
   * and also sets the database password.
   */
  private static String[] vaultProperties(String configImport, String... extra)
      throws IOException {
    Path config = Files.createTempFile("registry-vault", ".yml");
    config.toFile().deleteOnExit();
    Files.writeString(
        config,
        String.join(
            "\n",
            "spring:",
            "  config:",
            "    import: \"" + configImport + "\"",
            "  cloud:",
            "    zookeeper:",
            "      enabled: false",
            "    vault:",
            "      enabled: true",
            "      uri: http://" + VAULT.getHost() + ":" + VAULT.getMappedPort(8200),
            "      authentication: APPROLE",
            "      app-role:",
            "        role-id: " + roleId,
            "        secret-id: " + secretId,
            "registry:",
            "  datasource:",
            "    password: from-file",
            ""));
    String[] all = new String[extra.length + 1];
    all[0] = "--spring.config.location=file:" + config;
    System.arraycopy(extra, 0, all, 1, extra.length);
    return all;
  }

  @Test
  void importsPropertiesAndAppKeysFromVault() throws IOException {
    try (ConfigurableApplicationContext ctx =
        start(
            vaultProperties(
                "vault://secret/registry",
                "--appkeys.store=vault",
                "--appkeys.vault.path=registry/appkeys"))) {
      // properties imported from Vault take precedence over the importing configuration file
      assertEquals("dbpw", ctx.getEnvironment().getProperty("registry.datasource.password"));
      assertEquals("jwtkey", ctx.getEnvironment().getProperty("jwt.signingKey"));

      KeyStore keyStore = ctx.getBean(KeyStore.class);
      assertInstanceOf(VaultKeyStore.class, keyStore);
      assertEquals("s3cret", keyStore.getPrivateKey("gbif.app.it"));
      assertEquals("p0rtal", keyStore.getPrivateKey("gbif.portal"));
    }
  }

  @Test
  void policyDeniesOtherSecrets() throws IOException {
    try (ConfigurableApplicationContext ctx =
        start(
            vaultProperties(
                "optional:vault://secret/other",
                "--appkeys.file=src/test/resources/appkeys-test.properties"))) {
      assertEquals(
          "from-file", ctx.getEnvironment().getProperty("registry.datasource.password"));
      assertInstanceOf(FileSystemKeyStore.class, ctx.getBean(KeyStore.class));
    }
  }

  @SpringBootConfiguration
  @ImportAutoConfiguration(VaultAutoConfiguration.class)
  @EnableConfigurationProperties(AppkeysConfigurationProperties.class)
  @Import({FileSystemKeyStore.class, VaultKeyStore.class})
  static class TestApp {}
}
