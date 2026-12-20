# CompPrehension Toolchain Server

A long-running **JSON-RPC 2.0 HTTP server** that exposes the CompPrehension command-line toolchains
as in-process services:

| Toolchain | Route | What it does |
|-----------|-------|--------------|
| tpg.model | `POST /rpc/domain` | Validate/convert domain models & decision trees (LOQI / XML / RDF / CSV dictionaries) |
| tpg.reasoner | `POST /rpc/reasoner` | Run decision-tree reasoning and LOQI expression queries |
| meaning_tree | `POST /rpc/meaning-tree` | Translate / serialize source code via the universal Meaning Tree |

## Why this exists

Each toolchain ships a CLI packaged as an executable JAR. During development the same operations are
issued **repeatedly and back-to-back** (validate a model, translate a snippet, run the reasoner, …).
Spawning a fresh JVM for every CLI invocation is slow: most of the wall-clock time is JVM start-up and
class loading, not the actual work.

This server starts the JVM **once**, loads all three toolchains as ordinary Maven dependencies, and
calls their library APIs **directly, in-process**. Requests arrive over HTTP and return immediately —
no per-request process spawn. It can be run locally or on a remote host. Every tool call runs with a time limit and bounded
concurrency (see [Execution limits](#execution-limits)); read [Known limitations](#known-limitations)
for what an in-process server still cannot do.

Wherever a CLI printed human-readable text, the server returns **structured JSON** instead. The
`tpg.reasoner` JSON (JSONL) event model is reused as-is.

## Design at a glance

- **Stack:** Kotlin + [Javalin](https://javalin.io) (embedded Jetty, one pool thread per in-flight
  request) + Jackson. Built to a single runnable fat JAR with the Maven Shade plugin.
- **In-process reuse:** the toolchains are consumed as dependencies
  (`com.github.CompPrehension.tpg:model`, `com.github.CompPrehension.tpg:reasoner`,
  `org.vstu.meaningtree:application`), so their logic runs without subprocesses or stdout capture.
- **One route per toolchain**, each hosting a set of JSON-RPC methods that mirror the CLI subcommands.
- **Auto-generated docs:** an [OpenRPC](https://open-rpc.org) document (the JSON-RPC equivalent of
  OpenAPI/Swagger) is generated per route from the same method registry the server dispatches against,
  so the docs can never drift from the implementation. A self-contained HTML docs page is served too.
- **Concurrency:** every tool call (JSON-RPC and MCP alike) runs on a dedicated worker pool, with a
  per-call TTL and per-route (optionally per-client) concurrency limits — see
  [Execution limits](#execution-limits). meaning_tree calls run in parallel: each call numbers its
  nodes and tokens from counters private to its worker thread, so ids stay deterministic. The XML
  writer's global CDATA flag in tpg.model is still guarded by a short (interruptible) lock.

## Execution limits

Every tool call goes through one supervisor, for JSON-RPC and MCP alike:

- **TTL.** A call that does not finish within its time limit is answered with `-32003` (timeout), and
  its worker thread is interrupted. The client never waits longer than the TTL. A client may ask for a
  *shorter or longer* limit with an `X-Request-Timeout: <ms>` header; it is capped by
  `REQUEST_TTL_MAX_MS`.
- **Concurrency.** At most `MAX_CONCURRENT_PER_ROUTE` calls run at once per route. A call that cannot get
  a slot within `QUEUE_WAIT_MS` is answered with `-32004` (busy) instead of queueing forever.
- **Per-client quota (off by default).** With `MAX_CONCURRENT_PER_CLIENT > 0`, each client gets at most
  that many concurrent calls. The client is identified by the `X-Client-Id` header, or by its IP when
  the header is absent. Several agents on one machine (or every client behind a reverse proxy) share
  one IP, so with the quota on they should each send their own `X-Client-Id`. The header is
  self-declared: it gives fairness between cooperating clients, not security.
- **Size limits.** Plain and multipart request bodies are capped at `MAX_REQUEST_SIZE_MB`; a JSON-RPC
  batch at `MAX_BATCH_SIZE` requests.

**What a timeout actually stops.** The JVM cannot kill a thread, so stopping depends on the toolchain:

- **tpg.reasoner** (`reason`, `expression-query`) checks interruption and really stops.
- **meaning_tree and tpg.model** do not check interruption. A timed-out call keeps running on
  its worker until it returns on its own — a *zombie*. It keeps its slot (so limits reflect the CPU
  that is really busy, and zombies cannot pile up beyond the slot count) and its temporary files
  (deleted when it really finishes). These operations are roughly linear in their input, so a call
  that never returns indicates a toolchain bug, not normal load.

`GET /health` reports the counters under `execution` (`inFlight`, `zombies`, `timedOut`, `rejected` per
route) and answers **HTTP 503 with `"status":"degraded"`** while any zombie exists, so a container
healthcheck or watchdog can restart the server. Recommended production flags:

```bash
java -Xmx2g -XX:+ExitOnOutOfMemoryError -jar target/compph-toolchain-server-<version>.jar
```

`-XX:+ExitOnOutOfMemoryError` makes the process exit (and the supervisor restart it) instead of
lingering half-alive after an `OutOfMemoryError`.

## Known limitations

- **Zombies need a restart.** See [Execution limits](#execution-limits): a timed-out meaning_tree or
  tpg.model call cannot be stopped in-process. Only a restart (or, in the future, worker
  processes) reclaims its CPU.
- **Thread safety of tpg.model / tpg.reasoner is not formally audited.** Their calls run in
  parallel; the only known process-global mutable state (the XML writer's CDATA flag) is guarded.
  No other shared mutable state was found, but no exhaustive review was done either.
- **No cancellation by the client.** A client disconnecting, or an MCP `notifications/cancelled`, does
  not stop the computation; the TTL is what bounds it. (Jetty only notices a closed socket when it
  writes the response.)
- **Batches run sequentially.** A JSON-RPC batch array is executed item by item; each item gets its own
  TTL, so the batch can take up to `MAX_BATCH_SIZE × TTL`.

## Prerequisites

- **JDK 25+** (required by TPG).
- **Maven 3.9+**.
- **Git**, to bundle the agent skills during the build (unless `-Dskills.skip=true` is set).
- The three toolchain artifacts must be resolvable — either already installed in your local
  `~/.m2/repository` (run `mvn install` in each project), or available via the configured
  [jitpack.io](https://jitpack.io) repository. The expected versions are pinned in
  [`pom.xml`](pom.xml) (`tpg.version`, `meaningtree.version`).

## Build

When building TPG from a sibling checkout, first run `mvn -pl tpg.reasoner -am install` in the `tpg`
checkout, then build this server.

```bash
mvn -DskipTests package
```

The server needs a meaning_tree build with per-thread id scopes (`Node.enterThreadIdScope` /
`Token.enterThreadIdScope`); if compilation fails on them, run `mvn install` in the `meaning_tree`
checkout first.

This produces the runnable fat JAR `target/compph-toolchain-server-<version>.jar`.

### Bundled agent skills

At `generate-resources`, Maven clones the two skill repositories into `target/skill-repositories/`
and checks out the pinned commits. Subsequent builds reuse matching checkouts; changing a revision
fetches and checks out that commit. The committed files are exported into
`target/generated-resources/skills/` and included in the fat JAR. Git and the skill repositories are
only needed at build time.

| Skill | Repository / revision properties in `pom.xml` |
|-------|-----------------------------------------------|
| `thought-process-graph` | `skills.tpg.repository`, `skills.tpg.revision` |
| `visualize-thought-process-graph` | `skills.visualize.repository`, `skills.visualize.revision` |

Update the revision to a full commit SHA when releasing a new version of either skill. For a build
using local Git repositories, override the repository URLs with `-Dskills.tpg.repository=...` and
`-Dskills.visualize.repository=...`. Build without skills via `mvn -Dskills.skip=true package`;
its MCP skill and resource lists will be empty.

## Run

```bash
java -jar target/compph-toolchain-server-0.2.0.jar [PORT]
```

Configuration comes from process environment variables and/or a `.env` file in the working directory
(real environment variables take precedence; override the `.env` location with `DOTENV_PATH`). Copy
[`.env.example`](.env.example) to `.env` to get started.

| Setting | Source | Default |
|---------|--------|---------|
| Port | first CLI arg, or `PORT` | `8080` |
| Host/bind address | `HOST` | `0.0.0.0` |
| Access secret | `ACCESS_SECRET` | _(disabled)_ |
| Allowed MCP browser origins (comma-separated) | `MCP_ALLOWED_ORIGINS` | _(empty)_ |
| Local path payloads | `LOCAL_FILES_DISCOVERY` | `false` |
| Max request body (JSON and multipart), MiB | `MAX_REQUEST_SIZE_MB` | `64` |
| Default tool-call TTL, ms | `REQUEST_TTL_MS` | `60000` |
| Upper bound for a client-requested TTL, ms | `REQUEST_TTL_MAX_MS` | `300000` |
| Concurrent calls per route | `MAX_CONCURRENT_PER_ROUTE` | number of CPU cores |
| Concurrent calls per client (`0` = no quota) | `MAX_CONCURRENT_PER_CLIENT` | `0` |
| Wait for a free slot before `-32004`, ms | `QUEUE_WAIT_MS` | `10000` |
| Max requests in a JSON-RPC batch | `MAX_BATCH_SIZE` | `100` |

Invalid numeric values stop the server at start-up with an error naming the setting.

On start-up the server prints its address and the available routes. Open `http://<host>:<port>/` for
the documentation index.

## Authentication

The RPC routes (`POST /rpc/*`) can be guarded by an optional shared secret set via `ACCESS_SECRET`
(in the environment or `.env`):

- **If `ACCESS_SECRET` is set** (non-blank): every RPC request must present the matching secret,
  otherwise the server responds with **HTTP 403**. The secret can be sent as:
  - an `X-Access-Secret: <secret>` header, or
  - an `Authorization: Bearer <secret>` header, or
  - an `access_secret=<secret>` query parameter.
- **If `ACCESS_SECRET` is unset/blank:** access is open and any secret a client happens to send is
  ignored.

The documentation and health endpoints (`/`, `/health`, `/{route}/docs`, `/{route}/openrpc.json`)
are always open.

```bash
# With ACCESS_SECRET=s3cret in the environment / .env
curl -s http://localhost:8080/rpc/meaning-tree \
  -H 'X-Access-Secret: s3cret' \
  -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":1,"method":"list-langs","params":{}}'
```

## Documentation endpoints

| Endpoint | Description |
|----------|-------------|
| `GET /` | HTML index listing all routes and the payload conventions |
| `GET /health` | Liveness probe + self-description: server name, version, execution limits and counters, and the registry of available tools with their routes (`{"status":"ok","server":"compph-toolchain-server","version":"…","execution":{"limits":{…},"zombies":0,"activeClients":0,"routes":{"/rpc/domain":{"inFlight":0,"zombies":0,"timedOut":0,"rejected":0,"limit":8}}},"tools":[{"name":"tpg.model","route":"/rpc/domain","docs":"…","openrpc":"…"},…]}`). Answers HTTP 503 with `"status":"degraded"` while a timed-out call is still running. |
| `GET {route}/docs` | Self-contained HTML docs for one toolchain |
| `GET {route}/openrpc.json` | Machine-readable OpenRPC document for one toolchain |
| `POST /mcp` | MCP (Model Context Protocol) endpoint exposing every method as an MCP tool — see below. Behind `ACCESS_SECRET` like the RPC routes. |

The OpenRPC document can also be opened in the hosted
[OpenRPC Playground](https://playground.open-rpc.org) (linked from each `/docs` page).

## MCP endpoint (`POST /mcp`)

The server also speaks the [Model Context Protocol](https://modelcontextprotocol.io) over a single
Streamable-HTTP endpoint, so MCP-aware agents/clients can use the toolchains directly. Every RPC
method becomes an MCP tool named `<module>__<method>` (e.g. `meaning-tree__list-langs`,
`domain__validate-dsm`); the tool list, input schemas, and output schemas are generated from the same
registry that drives the HTTP RPC routes, so **any method or module you add shows up automatically**.

The endpoint is stateless
(no session id, no server-initiated SSE) and is guarded by `ACCESS_SECRET` when set — send it via
`Authorization: Bearer <secret>` (or the other accepted forms). File arguments use the same
FileSource/DirSource convention, minus the multipart `ref` variant (use `text`/`base64`/`path`).
Requests with an `Origin` header must match one of the values in `MCP_ALLOWED_ORIGINS`.

| MCP revision | Discovery | Requests |
|--------------|-----------|----------|
| `2026-07-28` | `server/discover` | `tools/list`, `tools/call`, `resources/list`, `resources/read`, `resources/templates/list`, `skills/list`, `skills/get`, `resources/directory/read` |
| `2025-06-18`, `2025-03-26` | `initialize` | `ping`, `tools/list`, `tools/call`, `resources/list`, `resources/read`, `resources/templates/list` |

Modern requests carry `MCP-Protocol-Version`, `Mcp-Method`, and (for `tools/call` and
`resources/read`) `Mcp-Name` headers, plus protocol and client-capability metadata in `params._meta`.
For legacy clients, send the negotiated revision after initialization; if its header is omitted,
`2025-03-26` is assumed. The server implements the request/response transport for both formats.

```bash
# List the available tools
curl -s http://localhost:8080/mcp -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/list"}'

# Call one (no arguments)
curl -s http://localhost:8080/mcp -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"meaning-tree__list-langs","arguments":{}}}'
```

Point any MCP client (e.g. the [MCP Inspector](https://github.com/modelcontextprotocol/inspector))
at `http://localhost:8080/mcp` using the **Streamable HTTP** transport.

The modern revision also advertises the [MCP Skills extension](https://skills.extensions.modelcontextprotocol.io/specification/beta/skills).
List the bundled skills (with frontmatter, file URIs, SHA-256 digests and sizes):

```bash
curl -s http://localhost:8080/mcp \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2026-07-28' \
  -H 'Mcp-Method: skills/list' \
  -d '{"jsonrpc":"2.0","id":1,"method":"skills/list","params":{"_meta":{
    "io.modelcontextprotocol/protocolVersion":"2026-07-28",
    "io.modelcontextprotocol/clientCapabilities":{}}}}'
```

Use `skills/get` with a skill's `SKILL.md` URI to retrieve its manifest; `resources/read` retrieves
any file by URI as UTF-8 text or Base64 bytes. Clients on legacy revisions can use the regular
resource methods to access those files, for example `skill://thought-process-graph/SKILL.md`.

## Request format

Every route speaks **JSON-RPC 2.0**. A request is either a single request object or a batch (array).
Requests without an `id` are **notifications** and receive no response (a body consisting solely of
notifications returns HTTP `204`).

```jsonc
{ "jsonrpc": "2.0", "id": 1, "method": "<method>", "params": { /* by-name params */ } }
```

Send the request with either content type:

- **`application/json`** — the body is the JSON-RPC request. File payloads must be inline
  (text or base64).
- **`multipart/form-data`** — a form field named **`request`** holds the JSON-RPC body, and any
  number of additional file parts can be uploaded and referenced by name. This is the efficient way
  to send large files (no base64 overhead).

### File & directory payloads

Methods that consume files or directories accept *imitated* payloads that the server materializes into
a real temporary directory for the duration of the request, then deletes.

**FileSource** — one of:

```jsonc
"inline text directly as a string"
{ "text": "inline text" }
{ "base64": "<base64-encoded bytes>" }
{ "ref": "<multipart field name of an uploaded file>" }
```

**DirSource** (an imitated directory) — one of:

```jsonc
{ "files": { "domain.loqi": <FileSource>, "tree_main.xml": <FileSource>, "sub/dir/x.tpg": <FileSource> } }
{ "ref": "<multipart field name of an uploaded .zip archive>" }
```

The toolchains pick up files from a directory by name/extension. The relevant types are:

- **LOQI models:** `domain.loqi`, `tag_<name>.loqi`
- **Decision trees:** `tree.xml` / `tree_<name>.xml` / `tpg_<name>.xml`, the matching `.loqi`
  variants, and `<name>.tpg`
- **CSV-dictionary builds (`buildMethod=DICT_RDF`):** `enums.csv`, `classes.csv`, `properties.csv`,
  `relationships.csv` and `domain.ttl`

You may include other relative paths too; only the names the toolchains look for are read.

## Methods

### `/rpc/domain` (tpg.model)

| Method | Purpose |
|--------|---------|
| `validate-dsm` | Validate a DomainSolvingModel directory |
| `tree-loqi-to-xml` | Convert a decision tree LOQI → XML (optionally validate against a model) |
| `decompile-tree` | Decompile a decision tree XML → LOQI/TPG (experimental) |
| `dict-to-loqi` | Build a domain from CSV dictionaries + `domain.ttl`, emit LOQI |
| `validate-domain-loqi` | Validate an extra domain LOQI merged into a model |
| `merge-domain-loqi` | Merge two domain LOQI files using `DomainModel.addMerge` |
| `subtract-domain-loqi` | Subtract the right domain LOQI from the left using `DomainModel.subtract` |
| `domain-to-rdf` | Build a concrete domain and write it as RDF Turtle |
| `rdf-to-domain-loqi` | Fill a concrete domain from RDF TTL and emit LOQI |

Both binary LOQI operations take required `leftLoqi` and `rightLoqi` FileSource payloads and return
`{"loqi": "..."}`. They work directly on two files, without a DomainSolvingModel directory.
Compatible definitions are merged; incompatible merge definitions or conflicting property values
produce a tool error. For overlapping metadata keys, merge keeps the right operand's value.
Subtraction removes content from matching definitions, deleting definitions when they become empty,
according to the library's structural subtraction rules. References are not removed transitively.
For the same object, subtracting `x = 2; y = 5; next(c);` from `x = 1; y = 5; next(b);`
leaves `x = 1; next(b);`. The object is removed only when its properties, links, and metadata
are all empty. Merge adds new links without duplicating structurally identical links;
link comparisons include their parameter values.
Partial models are allowed by default; `validate: true` also checks the **result** for completeness.
Empty LOQI content represents an empty model, including the result of subtracting a model from itself.
Optional `separateMetadata` and `separateClassPropertyValues` control LOQI output sections.

Example request to `POST /rpc/domain`:

```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "method": "subtract-domain-loqi",
  "params": {
    "leftLoqi": {"text": "class Thing\nobj a : Thing"},
    "rightLoqi": {"text": "class Thing"}
  }
}
```

The result contains `obj a : Thing` without the class declaration. Set `validate: true` to reject
this incomplete result. The same methods are available over MCP as
`domain__merge-domain-loqi` and `domain__subtract-domain-loqi`; their schemas and OpenRPC docs
are generated from the method registry.

### `/rpc/reasoner` (tpg.reasoner)

| Method | Purpose |
|--------|---------|
| `reason` | Run decision-tree reasoning; returns result, variables, exceptions, trace, metrics |
| `expression-query` | Evaluate a LOQI expression and return matching object names |

### `/rpc/meaning-tree` (meaning_tree)

| Method | Purpose |
|--------|---------|
| `translate` | Translate code between languages, or serialize its Meaning Tree |
| `generate` | Generate code / re-serialize / tokenize from a serialized Meaning Tree |
| `list-langs` | List supported languages |
| `node-hierarchy` | Return the Meaning Tree node type hierarchy |

See each route's `/docs` (or `/openrpc.json`) for the full parameter set and schemas.

## Examples

Translate Python to Java (inline):

```bash
curl -s http://localhost:8080/rpc/meaning-tree \
  -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":1,"method":"translate",
       "params":{"from":"python","to":"java","code":"a = 1 + 2"}}'
```

Translate a file via multipart upload (no base64):

```bash
curl -s http://localhost:8080/rpc/meaning-tree \
  -F 'request={"jsonrpc":"2.0","id":1,"method":"translate","params":{"from":"python","to":"c++","code":{"ref":"src"}}}' \
  -F 'src=@snippet.py'
```

Build a domain from CSV dictionaries (imitated directory, inline files):

```bash
curl -s http://localhost:8080/rpc/domain \
  -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":1,"method":"dict-to-loqi",
       "params":{"model":{"files":{
         "classes.csv":"Item|\n","enums.csv":"","properties.csv":"","relationships.csv":"",
         "domain.ttl":"@prefix poas: <http://vstu.ru/poas/code#> .\n"}}}}'
```

Run a LOQI expression query:

```bash
curl -s http://localhost:8080/rpc/reasoner \
  -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":1,"method":"expression-query",
       "params":{"domainLoqi":"class Item\nobj a: Item\n","query":"1 < 2","trace":true}}'
```

## Error model

Errors follow JSON-RPC 2.0. In addition to the standard codes
(`-32700` parse, `-32600` invalid request, `-32601` method not found, `-32602` invalid params,
`-32603` internal), the server uses:

- `-32000` — a toolchain raised an exception while processing valid params. The `error.data` carries
  `exceptionName`, `rootCause`, `rootCauseMessage` and a trimmed `stackTrace`.
- `-32001` — a file/directory payload could not be resolved or materialized.
- `-32002` — a `{"path": …}` payload was sent but `LOCAL_FILES_DISCOVERY` is disabled.
- `-32003` — the tool call exceeded its TTL. `error.data` carries `ttlMs`, `route` and `method`.
- `-32004` — no free execution slot (route or client limit) within `QUEUE_WAIT_MS`; retry later.

Over MCP, these errors are reported in-band as a tool result with `isError: true`.

## License

Part of the CompPrehension project; see the individual toolchain repositories for their licenses.
