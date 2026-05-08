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
import groovy.json.JsonSlurper
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapperSupplier
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

import java.util.concurrent.TimeUnit

class ServerSmokeTest {

    @Test
    void 'toolSpecs registers exactly the four expected tools'() {
        def specs = Server.toolSpecs()
        def names = specs.collect { it.tool().name() } as Set
        assert names == ['list_policies', 'get_policy', 'search_policies', 'refresh_cache'] as Set
    }

    @Test
    @Timeout(value = 20, unit = TimeUnit.SECONDS)
    void 'mcp server end-to-end initialize then list tools returns four tools'() {
        // Wire piped streams: client writes to serverIn; server writes to clientIn.
        def serverIn = new PipedInputStream(64 * 1024)
        def clientToServer = new PipedOutputStream(serverIn)
        def clientIn = new PipedInputStream(64 * 1024)
        def serverToClient = new PipedOutputStream(clientIn)

        def jsonMapper = new JacksonMcpJsonMapperSupplier().get()
        def transport = new StdioServerTransportProvider(jsonMapper, serverIn, serverToClient)
        def server = Server.build(transport)
        def reader = new BufferedReader(new InputStreamReader(clientIn))

        try {
            def send = { Map msg ->
                clientToServer.write((JsonOutput.toJson(msg) + '\n').bytes)
                clientToServer.flush()
            }
            def receive = { reader.readLine() }
            def slurper = new JsonSlurper()

            send([
                jsonrpc: '2.0', id: 1, method: 'initialize',
                params : [
                    protocolVersion: '2024-11-05',
                    capabilities   : [:],
                    clientInfo     : [name: 'smoke-test', version: '0.1'],
                ],
            ])
            def initResp = slurper.parseText(receive())
            assert initResp.id == 1
            assert initResp.result.serverInfo.name == 'asf-policy'

            send([jsonrpc: '2.0', method: 'notifications/initialized', params: [:]])

            send([jsonrpc: '2.0', id: 2, method: 'tools/list', params: [:]])
            def listResp = slurper.parseText(receive())
            assert listResp.id == 2
            def names = listResp.result.tools*.name as Set
            assert names == ['list_policies', 'get_policy', 'search_policies', 'refresh_cache'] as Set
        } finally {
            server.closeGracefully()
            clientToServer.close()
            serverToClient.close()
        }
    }
}
