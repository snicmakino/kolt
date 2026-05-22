# Publishing to Maven Central

`kolt publish` can publish a library to [Maven Central](https://central.sonatype.com)
through the Sonatype Central Portal. Compared to publishing to a generic Maven
repository, Central additionally requires a verified namespace, a GPG signature on
every artifact, a sources JAR and a javadoc JAR, a complete POM, and an upload via
the Portal's bundle API.

This page covers the one-time manual setup you do before your first publish, then
the `kolt.toml` configuration that selects the Central path. It assumes you already
have a `kolt` project with `kind = "lib"` that builds.

## What kolt does on the Central path

When `[publish.central]` is present, `kolt publish`:

- builds the project in the release profile,
- assembles the main JAR, the generated POM, a sources JAR, and a (currently empty)
  stub javadoc JAR — the sources and javadoc JARs are always included regardless of
  the `[publish] sources` flag,
- signs every artifact with `gpg --detach-sign --armor`,
- generates `.md5` and `.sha1` checksums for every artifact and signature,
- packs everything into a Maven-layout bundle zip and uploads it to the Central
  Portal,
- polls the deployment status until it reaches a terminal state and reports the
  result.

The default publishing mode is **user-managed**: kolt uploads, the Portal validates,
and the deployment stops at the validated state for you to release manually in the
Portal UI. Opt into **automatic** publishing only when you want a validated
deployment to be released to Central without a manual step.

## 1. Register and verify a namespace

Your `[publish] group` (the Maven groupId) must fall under a namespace you have
verified in the Central Portal.

1. Create an account at <https://central.sonatype.com>.
2. Claim a namespace and verify ownership. There are two kinds:
   - **Domain namespace** (e.g. `com.example`): the Portal shows a verification key;
     add it as a DNS `TXT` record on the domain. Once the Portal confirms the record,
     the namespace is verified.
   - **Code-host namespace** (e.g. `io.github.<user>`): when you sign up by logging in
     with GitHub, the `io.github.<your-github-username>` namespace is granted
     automatically. Other code hosts verify by creating a temporary repository with a
     name the Portal supplies.
3. Make sure your `[publish] group` is equal to, or nested under, a verified
   namespace. For example, with the verified namespace `io.github.alice`, a group of
   `io.github.alice` or `io.github.alice.widgets` is allowed.

## 2. Create a GPG key and publish the public key

Central verifies a detached PGP signature on every artifact, so you need a key pair
whose public key is on an accepted keyserver.

1. Generate a key pair:

   ```sh
   gpg --gen-key            # quick path
   # or, to choose key type/size/expiry:
   gpg --full-generate-key
   ```

2. Find the key id:

   ```sh
   gpg --list-secret-keys --keyid-format=long
   ```

   The long hex id after `sec   rsa3072/` (for example `A1B2C3D4E5F6A7B8`) is your
   key id.

3. Publish the **public** key to an accepted keyserver — `keyserver.ubuntu.com`,
   `keys.openpgp.org`, or `pgp.mit.edu`:

   ```sh
   gpg --keyserver keyserver.ubuntu.com --send-keys A1B2C3D4E5F6A7B8
   ```

Sign with the **primary** key; Central does not accept signatures made with a subkey.

kolt invokes `gpg --detach-sign --armor` and **does not handle your passphrase**. Key
selection and passphrase supply are left to `gpg` and its agent. If you configure a
signing key id in `kolt.toml` (see below), kolt passes it to `gpg --local-user`;
otherwise `gpg` uses its default signing key.

## 3. Generate a Portal token

The Portal authenticates uploads with a user token, which is a **username/password
pair** (not a single opaque string).

1. Go to <https://central.sonatype.com/usertoken> and generate a token. The token
   username and password are shown **once** — copy them now.
2. The token username is not a secret; you put it in `kolt.toml` as `username`.
3. Put the token password in an environment variable and reference it from
   `kolt.toml` with `password = { env = "VAR" }`. kolt refuses a literal secret in
   `kolt.toml` / `kolt.local.toml` and tells you to use an environment-variable
   reference instead.

   ```sh
   export CENTRAL_TOKEN_PASSWORD='the-token-password'
   ```

## 4. Non-interactive GPG signing in CI

In CI there is no interactive pinentry, so `gpg` must be able to sign without
prompting. kolt does not pass the passphrase — you configure `gpg`/`gpg-agent` to
supply it. A copy-pasteable recipe:

```sh
# --- Secrets provided by the CI system (e.g. GitHub Actions secrets) ---
#   GPG_PRIVATE_KEY        ASCII-armored private key (output of `gpg --armor --export-secret-keys <KEYID>`)
#   GPG_PASSPHRASE         the key's passphrase
#   CENTRAL_TOKEN_USERNAME the Portal token username
#   CENTRAL_TOKEN_PASSWORD the Portal token password

# Import the secret key non-interactively.
echo "$GPG_PRIVATE_KEY" | gpg --batch --import

# Allow gpg to take the passphrase from the command line / agent.
mkdir -p ~/.gnupg
echo "allow-loopback-pinentry" >> ~/.gnupg/gpg-agent.conf
echo "pinentry-mode loopback"  >> ~/.gnupg/gpg.conf
gpg-connect-agent reloadagent /bye

# Preset the passphrase so subsequent signing is non-interactive.
KEYGRIP=$(gpg --with-keygrip --list-secret-keys | awk '/Keygrip/ { print $3; exit }')
gpg-connect-agent "PRESET_PASSPHRASE $KEYGRIP -1 $(echo -n "$GPG_PASSPHRASE" | od -A n -t x1 | tr -d ' \n')" /bye

# The Portal token password is read from the env var referenced by kolt.toml.
export CENTRAL_TOKEN_PASSWORD

kolt publish
```

A passphrase-less key is an alternative: generate the key without a passphrase and
skip the preset step. Either way, the requirement is the same — by the time
`kolt publish` runs, `gpg` must be able to produce a signature without prompting.

## 5. Configure `kolt.toml` and publish

A complete `[publish]` + `[publish.central]` example. The artifactId and version of
the published library come from the project's top-level `name` and `version`; the
`[publish]` table adds the groupId, the Portal token, and the Central-required POM
metadata.

```toml
name = "widgets"
version = "1.0.0"
kind = "lib"

[publish]
group = "io.github.alice"
username = "the-token-username"
password = { env = "CENTRAL_TOKEN_PASSWORD" }

# POM metadata required by Maven Central:
description = "A small widgets library"
url = "https://github.com/alice/widgets"

[[publish.licenses]]
name = "Apache-2.0"
url = "https://www.apache.org/licenses/LICENSE-2.0"

[[publish.developers]]
name = "Alice"
email = "alice@example.com"

[publish.scm]
url = "https://github.com/alice/widgets"
connection = "scm:git:https://github.com/alice/widgets.git"

[publish.central]
publishing = "user_managed"        # default; use "automatic" to release on validation
signing_key = "A1B2C3D4E5F6A7B8"   # optional; omit to use gpg's default signing key
```

Notes on the keys:

- The presence of `[publish.central]` is what selects the Central path. Without it,
  `kolt publish` uses the generic Maven repository PUT path.
- `[publish.central]` does **not** allow a `repository` URL in `[publish]` — the
  Central upload target is fixed. Setting both is rejected.
- The Portal token must be declared as `username` + `password = { env = "VAR" }`.
  Central does not accept the Bearer `token = { env = "VAR" }` form.
- `publishing` is `"user_managed"` (the default if omitted) or `"automatic"`:
  - **`user_managed`**: kolt uploads and waits until the deployment is *validated*,
    then stops. You release it manually in the Central Portal. This is the safe
    default for a first publish.
  - **`automatic`**: a deployment that passes validation is released to Maven Central
    without a manual step.
- `signing_key` is optional. When set, kolt passes it to `gpg --local-user`; when
  omitted, `gpg` chooses its default signing key.

Central requires a complete POM. kolt enforces the required fields — `description`,
`url`, at least one license (with `name` and `url`), at least one developer, and
`[publish.scm]` — before signing or uploading, and fails naming any missing field.

Then publish:

```sh
kolt publish
```

kolt builds, signs, uploads the bundle, prints the deployment id, and polls the
deployment status. With `user_managed`, it stops at the validated state and reminds
you to release the deployment in the Portal; with `automatic`, it reports the version
as published to Maven Central. If validation fails, kolt surfaces the Portal's
validation errors and exits non-zero. Interrupting the command does not undo the
deployment — you can check or release it later in the Portal by its deployment id.
