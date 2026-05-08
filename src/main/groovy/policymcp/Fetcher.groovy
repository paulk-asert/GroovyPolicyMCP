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

import groovy.http.HttpBuilder
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.select.NodeTraversor
import org.jsoup.select.NodeVisitor

import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.time.Duration

class Fetcher {

    // 30 days — ASF policies change infrequently
    static long CACHE_TTL = 30L * 24L * 3600L

    static Path CACHE_FILE = Paths.get(System.getProperty('user.home'),
            '.cache', 'groovy-policy-mcp', 'policy_cache.json')

    static List htmlToTextWithAnchors(String html) {
        def doc = Jsoup.parse(html)
        doc.select('script, style, nav, header, footer, aside').forEach { it.remove() }
        Element root = doc.selectFirst('main') ?:
                doc.getElementById('content') ?:
                doc.selectFirst('.content') ?:
                doc.body() ?:
                doc

        String text = extractText(root).replaceAll(/\n{3,}/, '\n\n')
        String[] lines = text.split('\n', -1)

        List anchors = []
        root.select('h1[id], h2[id], h3[id], h4[id], h5[id], h6[id]').each { Element h ->
            String anchorId = h.attr('id')
            if (!anchorId) return
            String headingText = (extractText(h).split('\n')[0] ?: '').trim()
            if (!headingText) return
            int idx = lines.findIndexOf { it.trim() == headingText }
            if (idx >= 0) anchors << [idx, anchorId]
        }
        [text, anchors]
    }

    private static String extractText(Element root) {
        def parts = []
        NodeTraversor.traverse([
            head: { Node node, int depth ->
                if (node instanceof TextNode) {
                    String t = node.text().trim()
                    if (t) parts << t
                }
            },
            tail: { Node node, int depth -> }
        ] as NodeVisitor, root)
        parts.join('\n')
    }

    static String findAnchor(List anchors, int lineNum) {
        String best = null
        for (entry in anchors) {
            if (entry[0] <= lineNum) best = entry[1]
            else break
        }
        best
    }

    static List fetchPage(String url) {
        try {
            def result = HttpBuilder.http(url).get(null) {
                timeout(Duration.ofSeconds(30))
                header('User-Agent', 'asf-policy-mcp/0.1.0')
            }
            if (result.status >= 400) {
                return ["[Error fetching ${url}: HTTP ${result.status}]".toString(), []]
            }
            return htmlToTextWithAnchors(result.body)
        } catch (Exception ex) {
            return ["[Error fetching ${url}: ${ex.message}]".toString(), []]
        }
    }

    static Map loadCache() {
        if (CACHE_FILE) {
            try {
                return new JsonSlurper().parse(CACHE_FILE)
            } catch (Exception ignored) {
            }
        }
        [:]
    }

    static void saveCache(Map cache) {
        Files.createDirectories(CACHE_FILE.parent)
        Path tmp = Files.createTempFile(CACHE_FILE.parent, '.policy_cache.', '.tmp')
        try {
            tmp.text = JsonOutput.prettyPrint(JsonOutput.toJson(cache))
            try {
                Files.move(tmp, CACHE_FILE,
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(tmp, CACHE_FILE, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    static String getPolicyText(String key, Map cache, boolean force = false) {
        def entry = cache[key] ?: [:]
        double now = System.currentTimeMillis() / 1000.0d
        double fetchedAt = entry.fetched_at ?: 0d
        if (!force && entry.text && now - fetchedAt < CACHE_TTL) {
            return entry.text
        }
        String url = Sources.POLICY_SOURCES[key].url
        def (text, anchors) = fetchPage(url)
        if (!text.startsWith('[Error')) {
            cache[key] = [text: text, fetched_at: now, url: url, anchors: anchors]
            saveCache(cache)
        }
        text
    }
}
