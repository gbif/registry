# Secrets in Vault

registry-ws and the registry-cli commands can read their secrets (database credentials, app keys,
passwords and signing keys) from [HashiCorp Vault](https://www.vaultproject.io/) instead of configuration
files. Vault is opt-in: without the settings below, everything is read from files as before.

Both log in with [AppRole](https://developer.hashicorp.com/vault/docs/auth/approle) and read static
secrets from the KV v2 engine.

## Layout

| Path                                | Used by                     | Entries                                                |
|-------------------------------------|-----------------------------|--------------------------------------------------------|
| `secret/registry`                   | registry-ws                 | Spring property names, e.g. `registry.datasource.password` |
| `secret/registry/appkeys`           | registry-ws                 | app key → secret, e.g. `gbif.portal=...`               |
| `secret/registry-cli/<command>`     | registry-cli `<command>`    | paths into the command's YAML, e.g. `registry.password` |

## Vault set up

```shell
vault secrets enable -version=2 -path=secret kv   # if not already enabled
vault auth enable approle                          # if not already enabled

vault policy write registry - <<EOF
path "secret/data/registry"   { capabilities = ["read"] }
path "secret/data/registry/*" { capabilities = ["read"] }
EOF
vault write auth/approle/role/registry token_policies=registry token_ttl=1h token_max_ttl=24h \
  secret_id_bound_cidrs=<registry hosts> token_bound_cidrs=<registry hosts>

vault policy write registry-cli - <<EOF
path "secret/data/registry-cli/*" { capabilities = ["read"] }
EOF
vault write auth/approle/role/registry-cli token_policies=registry-cli token_ttl=1h \
  secret_id_bound_cidrs=<cli hosts> token_bound_cidrs=<cli hosts>
```

Services log in again on every restart, so don't limit the secret id's uses (`secret_id_num_uses`). Bind it
to the hosts with the CIDR settings above and replace it on each deploy instead.

### registry-ws secrets

Any Spring property can be stored in `secret/registry`. These are the secrets registry-ws uses:

```shell
vault kv put secret/registry \
  registry.datasource.username=... \
  registry.datasource.password=... \
  jwt.signingKey=... \
  directory.app.secret=... \
  spring.rabbitmq.username=... \
  spring.rabbitmq.password=... \
  spring.mail.username=... \
  spring.mail.password=... \
  pipelines.issues.githubUser=... \
  pipelines.issues.githubPassword=...

vault kv put secret/registry/appkeys gbif.portal=... gbif.registry-ws-client=...
```

Use `vault kv patch` to change some entries and keep the others.

### registry-cli secrets

Each entry is a dot separated path into the command's YAML configuration, so the names follow that
command's configuration. For example, for `doi-updater`:

```shell
vault kv put secret/registry-cli/doi-updater \
  registry.password=... messaging.password=... datacite.password=...
```

An entry that doesn't match the configuration stops the command from starting.

## registry-ws configuration

Add the Vault import to the existing `spring.config.import` list. Spring Cloud Zookeeper refuses to start if
the `zookeeper:` import is removed while it is enabled.

```yaml
spring:
  config:
    import:
      - "optional:zookeeper:"
      - "vault://secret/registry"
  cloud:
    vault:
      enabled: true
      uri: https://vault.gbif.org:8200
      authentication: APPROLE
      app-role:
        role-id: <role id>
        # secret id: see below

appkeys:
  store: vault
  vault:
    path: registry/appkeys
  whitelist: ...
```

Without `optional:`, registry-ws doesn't start if it can't read `secret/registry`. This is the safer choice.

Pass the secret id in the `SPRING_CLOUD_VAULT_APP_ROLE_SECRET_ID` environment variable, for example from a
systemd `EnvironmentFile` readable only by the service user, rather than in the YAML file.

Precedence: properties imported from Vault override the YAML file that imports them, so secrets can be
removed from the file once they are in Vault. Command line arguments and environment variables still
override Vault.

## registry-cli configuration

Add a `vault` block to the command's YAML configuration:

```yaml
vault:
  address: https://vault.gbif.org:8200   # or VAULT_ADDR
  roleId: <role id>
  secretIdFile: /etc/registry-cli/vault-secret-id   # or the VAULT_SECRET_ID variable
  path: registry-cli/doi-updater
  # defaults: authentication: APPROLE, appRolePath: approle, backend: secret, kvVersion: 2
```

`authentication: TOKEN` uses the `VAULT_TOKEN` variable instead, which is handy for local testing.

Secrets are read after the configuration files and command line options, before validation, so required
fields such as `registry.password` can be left out of the YAML file.

## Rotating secrets

- **App keys:** an unknown app key makes registry-ws read `secret/registry/appkeys` again, at most once a
  minute, so new apps work without a restart. A changed secret for an existing key needs a restart.
- **Everything else** is read at startup. Update the secret, then restart the service.

To rotate database passwords automatically, the next step would be Vault's database secrets engine with a
[static role](https://developer.hashicorp.com/vault/docs/secrets/databases#static-roles). Vault rotates the
password of the existing Postgres user, so table ownership is unchanged, but the services would need to
refresh the connection pool password while running.

## Ansible

Per service and environment, Ansible needs to:

1. Write the role id into the configuration file (it isn't secret on its own).
2. On each deploy, create a secret id (ideally response-wrapped:
   `vault write -wrap-ttl=5m -f auth/approle/role/registry/secret-id`) and unwrap it on the host. Write it,
   owned by the service user with mode `0400`, to:
   - registry-ws: the systemd `EnvironmentFile`, as `SPRING_CLOUD_VAULT_APP_ROLE_SECRET_ID=<secret id>`.
   - registry-cli: the file named by `vault.secretIdFile`.
3. Remove the secrets that are now in Vault from the configuration files.
