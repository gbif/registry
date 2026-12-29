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

import java.util.StringJoiner;

/**
 * Where to read a command's secrets from in Vault. The entries of the KV secret at {@link #path}
 * are paths into the command's configuration, e.g. {@code registry.password} or {@code
 * messaging.password}, see {@link VaultSecrets}.
 *
 * <p>Values not given here are taken from the usual Vault environment variables: {@code
 * VAULT_ADDR}, {@code VAULT_TOKEN} and {@code VAULT_SECRET_ID}.
 */
@SuppressWarnings("PublicField")
public class VaultConfiguration {

  public enum Authentication {
    APPROLE,
    TOKEN
  }

  /** Vault address, e.g. https://vault.gbif.org:8200. Defaults to VAULT_ADDR. */
  public String address;

  public Authentication authentication = Authentication.APPROLE;

  /** AppRole role id. */
  public String roleId;

  /** File holding the AppRole secret id. Defaults to the VAULT_SECRET_ID variable. */
  public String secretIdFile;

  /** Mount path of the AppRole auth method. */
  public String appRolePath = "approle";

  /** KV secrets engine mount. */
  public String backend = "secret";

  /** KV secrets engine version, 1 or 2. */
  public int kvVersion = 2;

  /** Path of the secret within {@link #backend}, e.g. registry-cli/doi-updater. */
  public String path;

  @Override
  public String toString() {
    return new StringJoiner(", ", VaultConfiguration.class.getSimpleName() + "[", "]")
        .add("address='" + address + "'")
        .add("authentication=" + authentication)
        .add("roleId='" + roleId + "'")
        .add("secretIdFile='" + secretIdFile + "'")
        .add("appRolePath='" + appRolePath + "'")
        .add("backend='" + backend + "'")
        .add("kvVersion=" + kvVersion)
        .add("path='" + path + "'")
        .toString();
  }
}
