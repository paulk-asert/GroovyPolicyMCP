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

import groovy.concurrent.ParallelScope
import groovy.concurrent.Pool

class Tools {

    private static List<Map> fetchAllParallel(Collection<String> keys) {
        ParallelScope.withPool(Pool.io()) { scope ->
            keys.collectParallel { String key ->
                String url = Sources.POLICY_SOURCES[key].url
                def (text, anchors) = Fetcher.fetchPage(url)
                [key: key, text: text, anchors: anchors, url: url]
            }
        }
    }

    static String listPolicies() {
        def cache = Fetcher.loadCache()
        double now = System.currentTimeMillis() / 1000d
        def bySection = [:].withDefault { [] }
        Sources.POLICY_SOURCES.each { key, meta ->
            bySection[meta.section] << [key, meta]
        }
        def lines = ['# ASF Policy Documents\n']
        bySection.each { section, items ->
            lines << "## $section"
            items.each { key, meta ->
                def cached = cache[key] ?: [:]
                String age = cached.text
                    ? " — cached ${((now - (cached.fetched_at ?: 0d)) / 3600d) as long}h ago"
                    : ' — not yet fetched'
                lines << "- **`${key}`**: ${meta.title}${age}"
                lines << "  ${meta.description}"
                lines << "  <${meta.url}>"
            }
            lines << ''
        }
        lines.join('\n')
    }

    static String getPolicy(String key, boolean forceRefresh = false) {
        if (!Sources.POLICY_SOURCES.containsKey(key)) {
            String available = Sources.POLICY_SOURCES.keySet().collect { "`$it`" }.join(', ')
            return "Unknown policy key **'${key}'**. Available keys: ${available}"
        }
        def cache = Fetcher.loadCache()
        def meta = Sources.POLICY_SOURCES[key]
        String text = Fetcher.getPolicyText(key, cache, forceRefresh)
        """\
# ${meta.title}

**Source:** <${meta.url}>
**Section:** ${meta.section}

---

""" + text
    }

    static String searchPolicies(String query, int maxResults = 10) {
        if (!query?.trim()) {
            return 'Please provide a search query.'
        }
        def cache = Fetcher.loadCache()
        Set<String> queryWords = query.toLowerCase().tokenize()

        def scoreText = { String key ->
            def entry = cache[key] ?: [:]
            String text = entry.text ?: ''
            if (!text || text.startsWith('[Error')) return []
            String[] lines = text.split('\n', -1)
            List hits = []
            lines.eachWithIndex { String line, int i ->
                String lower = line.toLowerCase()
                def score = queryWords.count { lower.contains(it) }
                if (score) {
                    int start = Math.max(0, i - 2)
                    int endLine = Math.min(lines.length, i + 3)
                    hits << [
                        key    : key,
                        title  : Sources.POLICY_SOURCES[key].title,
                        url    : Sources.POLICY_SOURCES[key].url,
                        score  : score,
                        excerpt: lines[start..<endLine].join('\n').trim(),
                        line   : i,
                    ]
                }
            }
            hits
        }

        def (cachedKeys, uncached) = Sources.POLICY_SOURCES.keySet().split { key ->
            def entry = cache[key]
            entry?.text && !entry.text.startsWith('[Error')
        }
        List results = cachedKeys.collectMany(scoreText)

        if (uncached) {
            fetchAllParallel(uncached).each { r ->
                cache[r.key] = [
                    text       : r.text,
                    fetched_at : System.currentTimeMillis() / 1000d,
                    url        : r.url,
                    anchors    : r.anchors,
                ]
                results.addAll(scoreText(r.key))
            }
            Fetcher.saveCache(cache)
        }

        results.sort { -it.score }

        def seen = [:].withDefault { [] }
        List deduped = []
        for (r in results) {
            if (deduped.size() >= maxResults) break
            if (!seen[r.key].any { Math.abs(r.line - it) < 5 }) {
                deduped << r
                seen[r.key] << r.line
            }
        }

        if (!deduped) {
            return "No results found for **'${query}'**."
        }

        def out = ["# Search Results for '${query}'\n"]
        for (r in deduped) {
            def anchors = cache[r.key]?.anchors ?: []
            String anchorId = Fetcher.findAnchor(anchors, r.line)
            String linkUrl = anchorId ? "${r.url}#${anchorId}" : r.url
            out << "## [${r.title}](${linkUrl})  (`${r.key}`)\n"
            out << '```'
            out << r.excerpt
            out << '```\n'
        }
        out.join('\n')
    }

    static String refreshCache(List<String> keys = null) {
        def (targets, unknown) = (keys ?: Sources.POLICY_SOURCES.keySet())
            .split { Sources.POLICY_SOURCES.containsKey(it) }

        def cache = Fetcher.loadCache()
        List refreshed = []
        List errors = unknown.collect { "Unknown key: `$it`" }

        fetchAllParallel(targets).each { r ->
            String text = r.text
            if (text.startsWith('[Error')) {
                errors << "${r.key}: ${text}"
            } else {
                cache[r.key] = [
                    text       : text,
                    fetched_at : System.currentTimeMillis() / 1000d,
                    url        : r.url,
                    anchors    : r.anchors,
                ]
                refreshed << r.key
            }
        }

        Fetcher.saveCache(cache)

        String msg = "Refreshed ${refreshed.size()} policies: ${refreshed.sort().join(', ')}"
        if (errors) msg += '\n\nErrors:\n' + errors.join('\n')
        msg
    }
}
