/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package policymcp

import groovy.json.JsonOutput
import io.modelcontextprotocol.json.McpJsonMapper
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapperSupplier
import io.modelcontextprotocol.server.McpServer
import io.modelcontextprotocol.server.McpServerFeatures
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider
import io.modelcontextprotocol.spec.McpSchema

import java.util.function.BiFunction

class Server {

    static final String LIST_SCHEMA = JsonOutput.toJson([
        type: 'object', properties: [:], required: [],
    ])

    static final String GET_SCHEMA = JsonOutput.toJson([
        type      : 'object',
        properties: [
            key          : [type: 'string', description: 'Policy key (e.g. release_policy, branding, incubator).'],
            force_refresh: [type: 'boolean', description: 'Force re-fetch from source, bypassing the 30-day cache.', default: false],
        ],
        required  : ['key'],
    ])

    static final String SEARCH_SCHEMA = JsonOutput.toJson([
        type      : 'object',
        properties: [
            query      : [type: 'string', description: 'Search term or phrase.'],
            max_results: [type: 'integer', description: 'Maximum number of ranked excerpts to return.', default: 10],
        ],
        required  : ['query'],
    ])

    static final String REFRESH_SCHEMA = JsonOutput.toJson([
        type      : 'object',
        properties: [
            keys: [
                type       : 'array',
                items      : [type: 'string'],
                description: 'Optional list of policy keys to refresh; omit to refresh all.',
            ],
        ],
        required  : [],
    ])

    static McpServerFeatures.SyncToolSpecification spec(McpJsonMapper mapper, String name, String description, String schema, BiFunction call) {
        def tool = McpSchema.Tool.builder()
            .name(name)
            .description(description)
            .inputSchema(mapper, schema)
            .build()
        new McpServerFeatures.SyncToolSpecification(tool, call)
    }

    static McpSchema.CallToolResult ok(String text) {
        McpSchema.CallToolResult.builder().addTextContent(text).build()
    }

    static List<McpServerFeatures.SyncToolSpecification> toolSpecs(McpJsonMapper mapper = new JacksonMcpJsonMapperSupplier().get()) {
        [
            spec(mapper,
                'list_policies',
                'List all available ASF policy documents organised by section.',
                LIST_SCHEMA,
                { exchange, McpSchema.CallToolRequest req -> ok(Tools.listPolicies()) } as BiFunction,
            ),
            spec(mapper,
                'get_policy',
                'Retrieve the full text of a specific ASF policy document.\n\n' +
                    "Use list_policies to discover valid policy keys such as 'release_policy', " +
                    "'branding', 'resolved_licenses', 'incubator', etc.",
                GET_SCHEMA,
                { exchange, McpSchema.CallToolRequest req ->
                    def args = req.arguments() ?: [:]
                    ok(Tools.getPolicy(args.key, args.force_refresh ?: false))
                } as BiFunction,
            ),
            spec(mapper,
                'search_policies',
                'Search across all ASF policy documents for a query term or phrase.  ' +
                    'Returns ranked excerpts with surrounding context.  Policies not yet in the ' +
                    'local cache are fetched automatically so every policy is always searched.',
                SEARCH_SCHEMA,
                { exchange, McpSchema.CallToolRequest req ->
                    def args = req.arguments() ?: [:]
                    ok(Tools.searchPolicies(args.query, args.max_results ?: 10))
                } as BiFunction,
            ),
            spec(mapper,
                'refresh_cache',
                'Re-fetch policy documents from the ASF website in parallel, bypassing the 30-day cache.  ' +
                    'Omit keys to refresh all policies.',
                REFRESH_SCHEMA,
                { exchange, McpSchema.CallToolRequest req ->
                    def args = req.arguments() ?: [:]
                    ok(Tools.refreshCache(args.keys))
                } as BiFunction,
            ),
        ]
    }

    static build(transport, McpJsonMapper mapper = new JacksonMcpJsonMapperSupplier().get()) {
        McpServer.sync(transport)
            .serverInfo('asf-policy', '0.1.0')
            .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
            .tools(*toolSpecs(mapper))
            .build()
    }

    static void main(String[] args) {
        def mapper = new JacksonMcpJsonMapperSupplier().get()
        def server = build(new StdioServerTransportProvider(mapper, System.in, System.out), mapper)
        Runtime.runtime.addShutdownHook(new Thread({ server.closeGracefully() }))
        // Keep the JVM alive while the stdio transport reader runs in the background.
        Thread.currentThread().join()
    }
}
