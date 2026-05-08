<!--
SPDX-License-Identifier: Apache-2.0

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    https://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
-->
# ASF Policy MCP (Groovy)

MCP server for answering questions about Apache Software Foundation policies.

A Groovy 6 port of the Python [PolicyMCP](../PolicyMCP) server, built on the
[Java MCP SDK](https://github.com/modelcontextprotocol/java-sdk) and intended
as a shakedown for the latest Groovy 6 release.

Covers the full set of policies listed at <https://www.apache.org/board/policies>
— releases, licensing, branding, security, infrastructure, incubator, and more.

Policy pages are cached locally for 30 days. Use `force_refresh=true` on read tools
to bypass the cache for a single call.

## Quick start

After cloning the repo:

```sh
./gradlew installDist
```

This produces a runnable launcher at `build/install/asf-policy-mcp/bin/asf-policy-mcp`.
Use that path in your MCP client config below.

## Tools

- `list_policies` — list all available policy documents organised by section, with cache status.
- `get_policy` — retrieve the full text of a policy document by key (e.g. `release_policy`, `branding`, `incubator`).
- `search_policies` — keyword search across all policy documents, returning ranked excerpts with context.
- `refresh_cache` — force re-fetch of one or all policy documents from the ASF website.

## Use with Claude Code

Pick the scope that matches your intent:

```sh
# Available only when you're working in this repo (private to you):
claude mcp add --scope local asf-policy "$(pwd)/build/install/asf-policy-mcp/bin/asf-policy-mcp"

# Available in every project on your machine (private to you):
claude mcp add --scope user asf-policy "$(pwd)/build/install/asf-policy-mcp/bin/asf-policy-mcp"
```

Either form persists to `~/.claude.json`. Use `claude mcp list` to verify, then
restart Claude Code in this directory; on first use the server prompts for approval.

You should then be able to ask questions about ASF policies in natural language,
with answers citing the relevant policy sections, for example:

```
❯ Is it mandatory for a project to have a code of conduct listed on their website?

Called asf-policy (ctrl+o to expand)

⏺ No — not mandatory.

The Project Branding Requirements list the required navigation links on a project website, and Code of Conduct is not among them. The required set is:

- License → www.apache.org/licenses/
- Sponsorship / Donate → www.apache.org/foundation/sponsorship.html
- Sponsors / Thanks → www.apache.org/foundation/thanks.html
- Security → project security page or www.apache.org/security/
- Privacy → privacy.apache.org/policies/privacy-policy-public.html
- A prominent link back to www.apache.org

The ASF Code of Conduct applies foundation-wide regardless — it covers "all spaces the Apache Software Foundation manages, including IRC, public and private mailing lists, issue trackers, wikis, blogs, [social media], and any other communication
channels," and binds everyone "who participates in the Apache community" whether or not the project's website links to it. So a project is governed by it unconditionally; publishing a link to it is not a website branding requirement.

That said, linking to the CoC (and to the event CoC for project events) is widely considered best practice and most active TLPs do it. So: strictly optional, strongly recommended.
```

## Use with OpenCode

OpenCode reads `opencode.json` (no CLI registration command). Pick the scope:

- **User-scoped** (every project): `~/.config/opencode/opencode.json`
- **Project-scoped** (this repo only): `opencode.json` at the project root — project config wins if both exist

Add an `mcp` entry with `type: "local"` and the launcher as an argv array:

```json
{
  "$schema": "https://opencode.ai/config.json",
  "mcp": {
    "asf-policy": {
      "type": "local",
      "command": ["<absolute path to repo>/build/install/asf-policy-mcp/bin/asf-policy-mcp"],
      "enabled": true
    }
  }
}
```

Configs from different scopes are merged, so adding the server globally doesn't conflict with project-specific entries elsewhere.

## Use with Claude Desktop or Codex

Add to your client's MCP config (e.g. `~/Library/Application Support/Claude/claude_desktop_config.json`
on macOS):

```json
{
  "mcpServers": {
    "asf-policy": {
      "command": "<absolute path to repo>/build/install/asf-policy-mcp/bin/asf-policy-mcp"
    }
  }
}
```

## Use with other MCP clients

Other MCP clients (Cursor, Cline, Zed, Continue, Goose, …): any client that
supports stdio MCP servers can spawn the launcher at
`<absolute path to repo>/build/install/asf-policy-mcp/bin/asf-policy-mcp` —
consult your client's MCP config docs for the exact JSON shape.

## Verify locally

Pipe a JSON-RPC sequence at the launcher to confirm it answers (the trailing `sleep`
keeps stdin open while responses drain — without it the transport closes mid-flight):

```sh
(printf '%s\n' \
  '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2024-11-05","capabilities":{},"clientInfo":{"name":"probe","version":"0.1"}}}' \
  '{"jsonrpc":"2.0","method":"notifications/initialized","params":{}}' \
  '{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}'; \
 sleep 3) | build/install/asf-policy-mcp/bin/asf-policy-mcp
```

You should see two JSON-RPC responses on stdout, listing the four tools.

<!--
Or, the equivalent in groovyConsole — parses the responses and prints just
the relevant bits:

```groovy
import groovy.json.JsonOutput
import groovy.json.JsonSlurper

def launcher = '<absolute path to repo>/build/install/asf-policy-mcp/bin/asf-policy-mcp'

def proc = [launcher].execute()
try {
    def stdin = proc.outputStream
    def stdout = proc.inputStream.newReader()
    def slurp = new JsonSlurper()
    def send = { Map msg ->
        stdin << JsonOutput.toJson(msg) + '\n'
        stdin.flush()
    }

    send(jsonrpc: '2.0', id: 1, method: 'initialize',
         params: [protocolVersion: '2024-11-05', capabilities: [:],
                  clientInfo: [name: 'console-probe', version: '0.1']])
    println "server: ${slurp.parseText(stdout.readLine()).result.serverInfo}"

    send(jsonrpc: '2.0', method: 'notifications/initialized', params: [:])

    send(jsonrpc: '2.0', id: 2, method: 'tools/list', params: [:])
    def tools = slurp.parseText(stdout.readLine()).result.tools
    println "tools : ${tools*.name}"
} finally {
    proc.outputStream.close()
    proc.destroy()
    proc.waitForOrKill(2000)
}
```

Expected output:

```
server: [name:asf-policy, version:0.1.0]
tools : [list_policies, get_policy, search_policies, refresh_cache]
```

![](VerifyScreenshot.png)
-->

## Test

```sh
./gradlew test
Gradle Test Run :test: 33 passed (33 tests)
```

The suite exercises HTML extraction, cache TTL semantics, concurrent-write
safety of the on-disk cache, and an in-memory MCP server roundtrip
(`initialize` + `tools/list`) using piped streams.

## Notes

- Cache file: `~/.cache/groovy-policy-mcp/policy_cache.json` (separate from the Python port but could co-exist).
- Compiles and runs on **JDK 25** via Gradle toolchains (auto-detected/auto-downloaded) but would run on other versions.
- Uses the new Groovy 6 `groovy-http-builder` module for HTTP and Jsoup for HTML extraction.
- Parallel policy fetches use Groovy 6's structured concurrency port —
  `ParallelScope.withPool(Pool.io()) { keys.collectParallel { ... } }` — so each
  HTTP request rides its own virtual thread.
- The launcher produced by `installDist` pins `JAVA_HOME` to the toolchain JDK 25
  install, so you don't need JDK 25 on your `PATH` to run it.
