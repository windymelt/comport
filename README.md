# comport

Deterministic port allocator for git worktrees. Assigns a stable, collision-resistant set of port numbers based on the worktree path so that multiple worktrees of the same project can run their services simultaneously without port conflicts.

## How it works

`comport` hashes the git worktree path (FNV-1a 64-bit over its UTF-8 bytes) and maps it to a slot in a configurable port range (default 10000--59999). Each service gets a consecutive port starting from the slot's base port. Because the hash is deterministic, the same worktree always gets the same ports.

Service names are resolved in the following priority:

1. `--names` flag (comma-separated)
2. Auto-detection from `compose.yaml`, `compose.yml`, `docker-compose.yaml` or
   `docker-compose.yml` (first found in that order)
3. Fallback to `--num-services` (numeric indices)

Each name becomes a variable `<PREFIX>_<NAME>`: the name is upper-cased and
every character other than `A-Z`, `0-9` and `_` is replaced with `_`, so a
service `my-app` is exported as `PORT_MY_APP`.

`--extra` adds variables with names of your choice, such as `PORT` for a
server that runs outside compose. They get the ports after the services, in
the order given, and are exported as given, without the prefix. Ports are
assigned in slots of the number of services plus extras, so adding or removing
an extra, like adding or removing a service, changes every port of the
worktree.

`comport` exits with status 1 and an `Error:` message on stderr when it runs
outside a git repository, when there are no service names, when two names map
to the same variable or a name maps to `BASE` (reserved for `<PREFIX>_BASE`),
when `--prefix` would make an invalid variable name (it may contain only
`A-Z`, `a-z`, `0-9` and `_` and must not start with a digit), when an
`--extra` name is not a valid variable name by the same rule, is repeated, or
is also a service variable or `<PREFIX>_BASE`, when `--project-root` is not an
existing directory or has more `..` segments than parent directories, when
writing to stdout fails, or when the port range is invalid: `--base` must be
at least 1, `--range` at least the number of services plus extras, and the
last port of the range (`--base` + `--range` - 1) at most 65535. A compose
file that exists but cannot be read or parsed, or has no services, is reported
on stderr, and `--num-services` is used instead.

## Installation

Download a prebuilt binary from the [Releases](https://github.com/windymelt/comport/releases) page. Binaries are available for:

- `x86_64-linux`
- `aarch64-linux`
- `x86_64-macos`
- `aarch64-macos`

```sh
# Example: download the latest Linux x86_64 binary. The file keeps its release
# name (comport-<version>-x86_64-linux) so that it can be verified first.
url=$(curl -sL https://api.github.com/repos/windymelt/comport/releases/latest \
  | grep -o 'https://[^"]*comport-[^"]*x86_64-linux')
curl -fLO "$url"
file=$(basename "$url")
```

Optionally [verify](#verifying-a-download) `"$file"` now, then install it as
`comport`:

```sh
chmod +x "$file"
sudo mv "$file" /usr/local/bin/comport
```

### Verifying a download

Every release ships a `checksums.txt`, and each binary carries a
[build provenance attestation](https://docs.github.com/en/actions/security-for-github-actions/using-artifact-attestations/using-artifact-attestations-to-establish-provenance-for-builds)
tying it to the workflow run that produced it.

```sh
# Check the SHA-256 digest. Do this before renaming the file, since
# checksums.txt records the original comport-<version>-<target> names.
curl -sLO https://github.com/windymelt/comport/releases/latest/download/checksums.txt
sha256sum --check --ignore-missing checksums.txt

# Confirm the binary came from this repository's release workflow
# ($file is the release file name from the download example above)
gh attestation verify "$file" --repo windymelt/comport
```

### Build from source

Requires [sbt](https://www.scala-sbt.org/) (2.x), JDK 17+, and Clang/LLVM
for Scala Native linking.

```sh
# Run directly
sbt run

# Build native binary (produces ./comport)
./build.sh
```

## Usage

Run `comport` inside a git repository. It outputs shell `export` statements that you can `eval`:

```sh
eval "$(comport)"
```

### Options

```
  --num-services <int>   Number of services (used when --names is not specified
                         and no compose file is found). Default: 1
  --names <string>       Service names (comma-separated). Overrides compose file
                         auto-detection when specified
  --extra <string>       Extra variable names (comma-separated), each given a
                         port after the services. Exported as given, without
                         the prefix
  --prefix <string>      Environment variable prefix. Default: PORT
  --base <int>           Start of the port range. Default: 10000
  --range <int>          Width of the port range. Default: 50000
  --show                 Show allocation info on stderr
  --dotenv               Output in .env format without export
  --project-root <path>  Directory searched for the compose file. Default: the
                         worktree root. The hash still uses the worktree path
  --version              Print the version and exit
  --agent-instructions   Print usage instructions for AI agents (this README)
                         and exit
```

AI coding agents can run `comport --agent-instructions` to read this README
from the binary itself.

`--version` reports the release tag the binary was built from:

```sh
$ comport --version
comport 0.1.1
```

Binaries built locally with `./build.sh` report `0.0.0-SNAPSHOT` unless
`COMPORT_VERSION` is set in the environment.

### Examples

#### Auto-detect from compose file

If your worktree has a `compose.yaml` with services `web` and `db`:

```sh
$ comport --show
export PORT_BASE=34210
export PORT_DB=34210
export PORT_WEB=34211
```

#### Explicit service names

```sh
$ comport --names api,worker,redis --prefix SVC
export SVC_BASE=28430
export SVC_API=28430
export SVC_WORKER=28431
export SVC_REDIS=28432
```

#### Extra variables for servers outside compose

For a Rails server and a Vite dev server running on the host next to the
`web` and `db` services:

```sh
$ comport --extra PORT,VITE_RUBY_PORT
export PORT_BASE=21436
export PORT_DB=21436
export PORT_WEB=21437
export PORT=21438
export VITE_RUBY_PORT=21439
```

#### .env file output

```sh
comport --dotenv > .env
```

#### Use in docker compose

You can reference the allocated ports in `compose.yaml`:

```yaml
services:
  web:
    ports:
      - "${PORT_WEB}:8080"
  db:
    ports:
      - "${PORT_DB}:5432"
```

```sh
eval "$(comport)" && docker compose up
```

#### Use with direnv

Add the following to your `.envrc`:

```sh
eval "$(comport)"
```

Whenever you `cd` into the worktree, direnv will automatically export the allocated ports.

## Changes since v0.1.1

These changes alter the output for some inputs:

- The hash runs over the UTF-8 bytes of the worktree path. Paths that contain
  non-ASCII characters get different ports than in v0.1.1; ASCII paths keep
  theirs.
- Whitespace at either end of the worktree path is kept as part of the path,
  so such worktrees get different ports than in v0.1.1.
- Characters other than `A-Z`, `0-9` and `_` in service names are replaced
  with `_` in variable names.
- Inputs that used to crash, hang, print ports outside 1-65535 or print
  variables that shells reject (no services, `--range` smaller than the number
  of services, `--base` below 1 or a range ending above 65535, names mapping to
  the same variable or to `BASE`, an invalid `--prefix`, a `--project-root`
  with more `..` segments than parent directories) now exit with status 1
  and an error message.
- A failed write to stdout, such as `comport --dotenv > .env` on a full disk,
  exits with status 1.
- An unusable compose file is reported on stderr even without `--show`.
- A `--project-root` that is not an existing directory exits with status 1
  instead of falling back to `--num-services`.

## License

BSD 3-Clause License. See [LICENSE](LICENSE).
